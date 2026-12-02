package com.ljyh.mei.ui.screen.setting

import android.graphics.BitmapFactory
import android.util.Base64
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ljyh.mei.ui.local.LocalNavController
import com.ljyh.mei.ui.local.LocalPlayerAwareWindowInsets
import com.ljyh.mei.ui.navigation.MeiloXPinnedListPage
import dev.lanmusic.app.embedded.ApiVariant
import dev.lanmusic.app.embedded.EmbeddedApi
import dev.lanmusic.app.embedded.RuntimeState
import dev.lanmusic.app.embedded.RuntimeStatus
import com.ljyh.mei.source.kugou.KugouAuth
import com.ljyh.mei.source.kugou.KugouQrTicket
import io.github.neoruaa.glasmio.core.LocalGlassColors
import io.github.neoruaa.glasmio.ui.GlasmioAlertButtonRole
import io.github.neoruaa.glasmio.ui.GlasmioAlertButtonSpec
import io.github.neoruaa.glasmio.ui.GlasmioAlertDialog
import io.github.neoruaa.glasmio.ui.GlasmioAlertFieldGroup
import io.github.neoruaa.glasmio.ui.GlasmioAlertTextField
import io.github.neoruaa.glasmio.ui.GlasmioListRow
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
internal fun KugouSettings() {
    val context = LocalContext.current
    val nav = LocalNavController.current
    val scope = rememberCoroutineScope()
    var variant by rememberSaveable { mutableStateOf(ApiVariant.LITE) }
    var status by remember { mutableStateOf<RuntimeStatus?>(null) }
    var account by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var qrTicket by remember { mutableStateOf<KugouQrTicket?>(null) }
    var qrMessage by remember { mutableStateOf("等待扫描") }
    var showPhoneDialog by rememberSaveable { mutableStateOf(false) }
    var mobile by rememberSaveable(stateSaver = TextFieldValue.Saver) { mutableStateOf(TextFieldValue()) }
    var smsCode by rememberSaveable(stateSaver = TextFieldValue.Saver) { mutableStateOf(TextFieldValue()) }

    suspend fun refresh() {
        status = EmbeddedApi.status(context, variant)
        account = KugouAuth.nickname(context, variant)
            .ifBlank { if (KugouAuth.loggedIn(context, variant)) "已登录" else "未登录" }
    }

    LaunchedEffect(variant) {
        refresh()
    }

    val ticket = qrTicket
    LaunchedEffect(variant, ticket?.key) {
        val current = ticket ?: return@LaunchedEffect
        while (true) {
            delay(2000)
            val state = try {
                KugouAuth.qrPoll(context, variant, current.key)
            } catch (e: Exception) {
                qrMessage = "轮询失败：${e.message?.take(60).orEmpty()}"
                break
            }
            qrMessage = state.message
            if (state.status == 4) {
                refresh()
                qrTicket = null
                message = "二维码登录成功"
                break
            }
            if (state.status == 0) {
                qrTicket = null
                message = "二维码已过期，请重试"
                break
            }
        }
    }

    val qrBitmap = remember(ticket?.qrBase64) {
        ticket?.qrBase64?.let { encoded ->
            runCatching {
                val raw = encoded.substringAfter("base64,", encoded)
                val bytes = Base64.decode(raw, Base64.DEFAULT)
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
            }.getOrNull()
        }
    }

    MeiloXPinnedListPage(
        title = "酷狗音乐",
        onNavigateBack = nav::navigateUp,
        bottomPadding = LocalPlayerAwareWindowInsets.current.asPaddingValues().calculateBottomPadding(),
    ) {
        item {
            SettingsGroupedList {
                GlasmioListRow(
                    title = "平台",
                    detail = variant.displayName,
                    onClick = {
                        variant = if (variant == ApiVariant.LITE) ApiVariant.STANDARD else ApiVariant.LITE
                    },
                )
                GlasmioListRow(
                    title = "API 服务状态",
                    subtitle = status?.baseUrl,
                    trailing = { KugouStatusBadge(status?.state) },
                )
                GlasmioListRow(
                    title = "重启 API 服务",
                    detail = if (busy) "正在重启…" else null,
                    onClick = {
                        if (!busy) {
                            scope.launch {
                                busy = true
                                message = "正在重启内置 API…"
                                val restarted = EmbeddedApi.restart(context, variant)
                                refresh()
                                busy = false
                                message = if (restarted.state == RuntimeState.RUNNING) {
                                    "API 服务已重启"
                                } else {
                                    "API 服务重启失败，请重试"
                                }
                            }
                        }
                    },
                )
            }
        }
        item {
            SettingsGroup("账号") {
                GlasmioListRow(title = "账号", detail = account)
                GlasmioListRow(
                    title = "二维码登录",
                    detail = "使用酷狗 App 扫码",
                    onClick = {
                        scope.launch {
                            message = "正在获取二维码…"
                            try {
                                qrMessage = "等待扫描"
                                qrTicket = KugouAuth.qrStart(context, variant)
                            } catch (e: Exception) {
                                message = "获取二维码失败：${e.message?.take(60).orEmpty()}"
                            }
                        }
                    },
                )
                GlasmioListRow(
                    title = "手机号登录",
                    detail = "短信验证码",
                    onClick = { showPhoneDialog = true },
                )
                if (KugouAuth.loggedIn(context, variant)) {
                    GlasmioListRow(
                        title = "退出登录",
                        onClick = {
                            KugouAuth.logout(context, variant)
                            scope.launch { refresh() }
                        },
                    )
                }
            }
        }
        if (message.isNotBlank()) {
            item {
                Text(
                    message,
                    modifier = Modifier.padding(start = 16.dp, top = 8.dp, end = 16.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = LocalGlassColors.current.secondaryContent,
                )
            }
        }
    }

    GlasmioAlertDialog(
        visible = qrTicket != null,
        onDismissRequest = { qrTicket = null },
        title = "扫一扫登录${variant.displayName}",
        buttons = listOf(
            GlasmioAlertButtonSpec("取消", role = GlasmioAlertButtonRole.Cancel, onClick = { qrTicket = null }),
        ),
    ) {
        if (qrBitmap != null) {
            Image(
                bitmap = qrBitmap,
                contentDescription = "登录二维码",
                modifier = Modifier
                    .size(232.dp)
                    .background(Color.White, RoundedCornerShape(12.dp))
                    .padding(12.dp),
            )
        }
        Text(qrMessage, style = MaterialTheme.typography.bodySmall)
    }

    GlasmioAlertDialog(
        visible = showPhoneDialog,
        onDismissRequest = { showPhoneDialog = false },
        title = "手机号登录",
        buttons = listOf(
            GlasmioAlertButtonSpec("取消", role = GlasmioAlertButtonRole.Cancel, onClick = { showPhoneDialog = false }),
            GlasmioAlertButtonSpec("发送验证码", enabled = mobile.text.length == 11, onClick = {
                scope.launch {
                    try {
                        KugouAuth.requestCode(context, variant, mobile.text)
                        Toast.makeText(context, "验证码已发送", Toast.LENGTH_SHORT).show()
                    } catch (e: Exception) {
                        Toast.makeText(context, "发送失败：${e.message?.take(40).orEmpty()}", Toast.LENGTH_SHORT).show()
                    }
                }
            }),
            GlasmioAlertButtonSpec("登录", enabled = mobile.text.length == 11 && smsCode.text.isNotBlank(), onClick = {
                scope.launch {
                    try {
                        val user = KugouAuth.loginByPhone(context, variant, mobile.text, smsCode.text)
                        showPhoneDialog = false
                        message = "登录成功：${user.nickname}"
                        refresh()
                    } catch (e: Exception) {
                        Toast.makeText(context, "登录失败：${e.message?.take(40).orEmpty()}", Toast.LENGTH_SHORT).show()
                    }
                }
            }),
        ),
    ) {
        GlasmioAlertFieldGroup {
            GlasmioAlertTextField(
                value = mobile,
                onValueChange = { if (it.text.length <= 11 && it.text.all(Char::isDigit)) mobile = it },
                placeholder = "手机号",
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = KeyboardType.Number),
            )
            GlasmioAlertTextField(
                value = smsCode,
                onValueChange = { if (it.text.length <= 8) smsCode = it },
                placeholder = "验证码",
            )
        }
    }
}

@Composable
private fun KugouStatusBadge(state: RuntimeState?) {
    val (label, tint) = when (state) {
        RuntimeState.RUNNING -> "运行中" to LocalGlassColors.current.accent
        RuntimeState.FAILED -> "异常" to MaterialTheme.colorScheme.error
        RuntimeState.STOPPED -> "未启动" to LocalGlassColors.current.secondaryContent
        null -> "检测中" to LocalGlassColors.current.secondaryContent
    }
    Surface(shape = RoundedCornerShape(50), color = tint.copy(alpha = 0.12f), contentColor = tint) {
        Text(label, Modifier.padding(horizontal = 8.dp, vertical = 3.dp), style = MaterialTheme.typography.labelMedium)
    }
}
