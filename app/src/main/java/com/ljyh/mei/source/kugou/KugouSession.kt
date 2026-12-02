package com.ljyh.mei.source.kugou

import android.content.Context
import dev.lanmusic.app.embedded.ApiVariant

/**
 * 会话：Cookie 串、昵称、音质。登录 token/userid 由响应的 Set-Cookie 合并进来。
 * 正式版与概念版的 token 不通用，因此按 variant 分库保存。
 */
class KugouSession(context: Context, private val variant: ApiVariant = ApiVariant.LITE) {
    private val prefs = context.applicationContext
        .getSharedPreferences("kugou_session_v1_${variant.name}", Context.MODE_PRIVATE)

    var cookie: String
        get() = prefs.getString("cookie", null).orEmpty()
        set(value) { prefs.edit().putString("cookie", value).apply() }

    var nickname: String
        get() = prefs.getString("nickname", null).orEmpty()
        set(value) { prefs.edit().putString("nickname", value).apply() }

    var quality: String
        get() = prefs.getString("quality", null) ?: "320"
        set(value) { prefs.edit().putString("quality", value).apply() }

    val loggedIn: Boolean
        get() = cookie.contains("token=") && cookie.contains("userid=")

    @Synchronized
    fun mergeSetCookies(values: List<String>) {
        if (values.isEmpty()) return
        val map = LinkedHashMap<String, String>()
        cookie.split(';').map { it.trim() }.filter { it.contains('=') }.forEach {
            val i = it.indexOf('=')
            if (i > 0) map[it.substring(0, i).trim()] = it.substring(i + 1).trim()
        }
        for (raw in values) {
            val first = raw.substringBefore(';')
            val i = first.indexOf('=')
            if (i <= 0) continue
            val key = first.substring(0, i).trim()
            val value = first.substring(i + 1).trim()
            if (key.isNotEmpty() && value.isNotEmpty()) map[key] = value
        }
        cookie = map.entries.joinToString("; ") { it.key + "=" + it.value }
    }

    fun clear() { prefs.edit().clear().apply() }
}
