package com.ljyh.mei.source.kugou

import android.content.Context
import dev.lanmusic.app.embedded.ApiVariant
import dev.lanmusic.app.embedded.EmbeddedApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

data class KugouQrTicket(val key: String, val url: String, val qrBase64: String)

/** 设置页使用的酷狗账号入口，直接走内置 API；两个平台的会话互相隔离。 */
object KugouAuth {
    private val sessions = ConcurrentHashMap<ApiVariant, KugouSession>()

    private fun session(context: Context, variant: ApiVariant): KugouSession =
        sessions.getOrPut(variant) { KugouSession(context.applicationContext, variant) }

    private suspend fun client(context: Context, variant: ApiVariant): KugouClient = withContext(Dispatchers.IO) {
        KugouClient(EmbeddedApi.endpoint(context, variant), session(context, variant))
    }

    suspend fun qrStart(context: Context, variant: ApiVariant): KugouQrTicket = withContext(Dispatchers.IO) {
        val api = client(context, variant)
        val key = api.qrKey()
        val (url, base64) = api.qrCreate(key)
        KugouQrTicket(key, url, base64)
    }

    suspend fun qrPoll(context: Context, variant: ApiVariant, key: String): QrState = withContext(Dispatchers.IO) {
        client(context, variant).qrCheck(key)
    }

    suspend fun requestCode(context: Context, variant: ApiVariant, mobile: String) = withContext(Dispatchers.IO) {
        client(context, variant).sendCode(mobile)
    }

    suspend fun loginByPhone(
        context: Context,
        variant: ApiVariant,
        mobile: String,
        code: String,
    ): KugouUser = withContext(Dispatchers.IO) {
        client(context, variant).loginCellphone(mobile, code)
    }

    fun loggedIn(context: Context, variant: ApiVariant): Boolean =
        session(context, variant).loggedIn

    fun nickname(context: Context, variant: ApiVariant): String =
        session(context, variant).nickname

    fun logout(context: Context, variant: ApiVariant) {
        session(context, variant).clear()
    }
}
