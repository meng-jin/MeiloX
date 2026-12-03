package com.ljyh.mei.source.kugou

import com.ljyh.mei.source.api.SourceLyrics
import dev.lanmusic.app.embedded.KugouLog
import dev.lanmusic.app.embedded.LocalEndpoint
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import java.net.URLEncoder
import java.util.Base64
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * 面向澜音内嵌 KuGouMusicApi 的客户端：请求发往 http://127.0.0.1:port，
 * 带 X-LanMusic-Key 与会话 Cookie；响应 Set-Cookie 合并回会话。
 * 端点与参数均按 assets/kugou-api.zip 内 module 目录的 js 实现核实。
 */
class KugouClient(
    private val endpoint: LocalEndpoint,
    private val session: KugouSession,
) {
    private fun enc(v: String): String = URLEncoder.encode(v, "UTF-8")

    private fun request(path: String, params: Map<String, String?> = emptyMap()): JSONObject {
        val all = LinkedHashMap<String, String?>(params)
        all["_t"] = System.currentTimeMillis().toString()
        val sb = StringBuilder(endpoint.baseUrl)
        if (!path.startsWith("/")) sb.append('/')
        sb.append(path)
        val query = all.entries.filter { it.value != null }
            .joinToString("&") { enc(it.key) + "=" + enc(it.value ?: "") }
        if (query.isNotEmpty()) sb.append('?').append(query)
        val started = android.os.SystemClock.elapsedRealtime()
        val args = all.entries.filter { it.key != "_t" }
            .joinToString("&") { it.key + "=" + KugouLog.sanitize(it.value.orEmpty()) }
        KugouLog.d("HTTP", "→ GET " + path + (if (args.isBlank()) "" else " ? " + args))
        val conn = (URL(sb.toString()).openConnection(Proxy.NO_PROXY) as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15000
            readTimeout = 25000
            setRequestProperty("X-LanMusic-Key", endpoint.secret)
            setRequestProperty("Accept", "application/json")
            setRequestProperty("Cache-Control", "no-cache")
            if (session.cookie.isNotBlank()) setRequestProperty("Cookie", session.cookie)
        }
        try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.let { BufferedInputStream(it).bufferedReader(Charsets.UTF_8).use { r -> r.readText() } }.orEmpty()
            val ms = android.os.SystemClock.elapsedRealtime() - started
            KugouLog.i("HTTP", "← " + path + " " + code + " " + ms + "ms " + text.length + "B")
            val preview = KugouLog.bodyPreview(text)
            if (preview.isNotBlank()) KugouLog.d("HTTP", "  body=" + preview)
            val setCookies = conn.headerFields["Set-Cookie"].orEmpty()
            if (setCookies.isNotEmpty()) KugouLog.d("SESSION", "Set-Cookie 字段数=" + setCookies.size)
            runCatching { session.mergeSetCookies(setCookies) }
            if (code !in 200..299) {
                KugouLog.w("HTTP", "业务错误 " + path + " → " + text.take(300))
                throw KugouException("HTTP $code: " + text.take(500))
            }
            if (text.isBlank()) return JSONObject()
            return JSONObject(text)
        } catch (e: java.net.ConnectException) {
            KugouLog.e("HTTP", "连接失败 " + path + " → " + (e.message ?: ""), e)
            throw KugouServiceOfflineException(e.message ?: "内置服务未连接")
        } catch (e: java.net.SocketException) {
            KugouLog.e("HTTP", "连接中断 " + path + " → " + (e.message ?: ""), e)
            throw KugouServiceOfflineException(e.message ?: "内置服务连接中断")
        } catch (e: Exception) {
            KugouLog.e("HTTP", "请求异常 " + path + " → " + (e.message ?: ""), e)
            throw e
        } finally { conn.disconnect() }
    }

    private fun ensureOk(root: JSONObject) {
        val status = str(root, "status", "code")
        val err = str(root, "error_code", "err_code")
        if ((status == "0") || (err.isNotEmpty() && err != "0" && err != "200")) {
            throw KugouException(str(root, "errmsg", "error_msg", "message", "msg", "error")
                .ifBlank { "酷狗 API 请求失败（status=$status, error_code=$err）" })
        }
    }

    // ---------- 设备与登录 ----------

    fun registerDevice() {
        runCatching { request("/register/dev") }
    }

    fun qrKey(): String {
        val root = request("/login/qr/key")
        return str(data(root), "qrcode", "key", "unikey").ifBlank { throw KugouException("未取得二维码 key") }
    }

    fun qrCreate(key: String): Pair<String, String> {
        val d = data(request("/login/qr/create", mapOf("key" to key, "qrimg" to "true")))
        return str(d, "url") to str(d, "base64")
    }

    fun qrCheck(key: String): QrState {
        val root = request("/login/qr/check", mapOf("key" to key))
        val d = root.optJSONObject("data") ?: data(root)
        val s = d.optInt("status", 1)
        if (s == 4) {
            val token = str(d, "token")
            val userid = str(d, "userid")
            if (token.isNotBlank() && userid.isNotBlank()) {
                session.mergeSetCookies(listOf("token=$token", "userid=$userid"))
                runCatching { userDetail() }
            }
        }
        val message = str(d, "message", "msg").ifBlank {
            when (s) {
                0 -> "二维码已过期，请刷新"
                1 -> "等待酷狗 App 扫码"
                2 -> "已扫码，请在酷狗 App 确认"
                4 -> "登录成功"
                else -> "状态 $s"
            }
        }
        return QrState(s, message)
    }

    fun sendCode(mobile: String) {
        request("/captcha/sent", mapOf("mobile" to mobile))
    }

    fun loginCellphone(mobile: String, code: String, userid: String? = null): KugouUser {
        registerDevice()
        val params = LinkedHashMap<String, String?>()
        params["mobile"] = mobile
        params["code"] = code
        if (!userid.isNullOrBlank()) params["userid"] = userid
        val root = request("/login/cellphone", params)
        ensureOk(root)
        return userFrom(root)
    }

    fun userDetail(): KugouUser = userFrom(request("/user/detail"))

    fun refreshLogin() { runCatching { request("/login/token") } }

    private fun userFrom(root: JSONObject): KugouUser {
        val d = data(root)
        val userid = str(d, "userid").toLongOrNull() ?: str(root, "userid").toLongOrNull() ?: 0L
        val token = str(d, "token").ifBlank { str(root, "token") }
        if (userid > 0 && token.isNotBlank()) session.mergeSetCookies(listOf("userid=$userid", "token=$token"))
        val info = d.optJSONObject("user_info") ?: d.optJSONObject("user") ?: d
        val nick = str(info, "nickname", "nick_name", "username", "user_name")
            .ifBlank { "酷狗用户 $userid" }
        session.nickname = nick
        return KugouUser(userid, nick)
    }

    // ---------- 今日 / 发现 ----------

    /** 澜音「今日」：每日推荐。 */
    fun daily(): List<KugouSong> {
        KugouLog.i("API", "加载今日每日推荐 /everyday/recommend")
        return parseSongs(request("/everyday/recommend"))
    }

    /** 澜音「发现」：推荐卡片 1~5。 */
    fun recommend(cardId: Int): List<KugouSong> {
        KugouLog.i("API", "加载发现推荐卡 /top/card card_id=" + cardId)
        return parseSongs(request("/top/card", mapOf("card_id" to cardId.toString())))
    }

    // ---------- 搜索 ----------

    fun search(keywords: String, page: Int = 1, pageSize: Int = 30): List<KugouSong> =
        parseSongs(request("/search", mapOf(
            "keywords" to keywords, "type" to "song",
            "page" to page.toString(), "pagesize" to pageSize.toString(),
        )))

    fun hotKeywords(): List<String> {
        val root = runCatching { request("/search/hot") }.getOrNull() ?: return emptyList()
        val out = ArrayList<String>()
        fun scan(o: JSONObject, depth: Int) {
            if (depth > 4) return
            val word = str(o, "keyword", "word", "name", "title")
            if (word.isNotBlank()) out.add(word)
            val arr = o.optJSONArray("keywords") ?: o.optJSONArray("list") ?: o.optJSONArray("info")
            if (arr != null) for (i in 0 until minOf(arr.length(), 20)) {
                val v = arr.opt(i)
                if (v is String && v.isNotBlank()) out.add(v)
                else if (v is JSONObject) scan(v, depth + 1)
            }
            o.optJSONObject("data")?.let { scan(it, depth + 1) }
        }
        scan(root, 0)
        return out.distinct().take(12)
    }

    // ---------- 云歌单 ----------

    fun userPlaylists(): List<KugouPlaylist> {
        val root = request("/user/playlist", mapOf("page" to "1", "pagesize" to "100"))
        val d = data(root)
        val arr = d.optJSONArray("info") ?: d.optJSONArray("list") ?: d.optJSONArray("lists")
            ?: root.optJSONArray("info") ?: JSONArray()
        val out = ArrayList<KugouPlaylist>()
        for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { playlistOf(it)?.let(out::add) }
        return out
    }

    fun createPlaylist(name: String, isPrivate: Boolean = false): Long {
        request("/playlist/add", mapOf(
            "name" to name, "type" to "0", "source" to "1",
            "is_pri" to if (isPrivate) "1" else "0",
        ))
        return userPlaylists().lastOrNull { it.name == name }?.listId ?: -1L
    }

    fun deletePlaylist(listId: Long) {
        request("/playlist/del", mapOf("listid" to listId.toString()))
    }

    /** data 格式：歌名|hash|album_id|mixsongid，多首用逗号分隔。 */
    fun addTracks(listId: Long, songs: List<KugouSong>) {
        if (songs.isEmpty()) return
        val data = songs.joinToString(",") {
            it.title.replace("|", " ").replace(",", " ") + "|" + it.hash + "|" + it.albumId + "|" + it.albumAudioId
        }
        request("/playlist/tracks/add", mapOf("listid" to listId.toString(), "data" to data))
    }

    fun removeTracks(listId: Long, fileIds: List<Long>) {
        if (fileIds.isEmpty()) return
        request("/playlist/tracks/del", mapOf(
            "listid" to listId.toString(), "fileids" to fileIds.joinToString(","),
        ))
    }

    fun playlistTracks(playlist: KugouPlaylist, own: Boolean): List<KugouSong> {
        val root = if (own) request("/playlist/track/all/new", mapOf(
            "listid" to playlist.listId.toString(), "page" to "1", "pagesize" to "300",
        )) else request("/playlist/track/all", mapOf(
            "id" to playlist.globalCollectionId, "page" to "1", "pagesize" to "300",
        ))
        return parseSongs(root)
    }

    // ---------- 取流（与澜音官方同款授权链） ----------

    /** 所选音质取不到时按档位依次降级；复用账号与歌曲授权，大幅降低切音质耗时。 */
    fun streamUrl(song: KugouSong, quality: String): KugouStream {
        val candidates = KugouQuality.fallbackChain(quality)
        KugouLog.i("STREAM", "开始取流 " + song.title + " hash=" + song.hash + " req=" + quality + " chain=" + candidates)
        var (songAuth, openTime) = resolveSongAuth(song, forceRefresh = false)
        var refreshedAuth = false
        var lastError = ""
        for (q in candidates) {
            try {
                val url = requestStreamUrl(song, q, songAuth, openTime)
                KugouLog.i("STREAM", "取流成功 q=" + q + " → " + KugouLog.sanitize(url.take(120)))
                return KugouStream(url = url, apiQuality = q)
            } catch (e: KugouServiceOfflineException) {
                KugouLog.w("STREAM", "服务掉线，交由仓库层重连")
                throw e
            } catch (e: Exception) {
                // 若缓存的歌曲授权已过期，首次失败时强制刷新一次授权并重试当前档位。
                if (!refreshedAuth) {
                    refreshedAuth = true
                    val refreshed = runCatching { resolveSongAuth(song, forceRefresh = true) }.getOrNull()
                    if (refreshed != null) {
                        songAuth = refreshed.first
                        openTime = refreshed.second
                        try {
                            val retryUrl = requestStreamUrl(song, q, songAuth, openTime)
                            KugouLog.i("STREAM", "刷新授权后取流成功 q=" + q + " → " + KugouLog.sanitize(retryUrl.take(120)))
                            return KugouStream(url = retryUrl, apiQuality = q)
                        } catch (offline: KugouServiceOfflineException) {
                            throw offline
                        } catch (retryErr: Exception) {
                            lastError = retryErr.message.orEmpty().take(300)
                            KugouLog.w("STREAM", "音质 " + q + " 重试失败：" + lastError)
                            continue
                        }
                    }
                }
                lastError = e.message.orEmpty().take(300)
                KugouLog.w("STREAM", "音质 " + q + " 取流失败：" + lastError)
            }
        }
        throw KugouException("所有音质均未取到直链：" + lastError.ifBlank {
            "可能需要 VIP、歌曲下架，或需重新登录"
        })
    }

    private fun userAuthCacheKey(): String = "${endpoint.variant.name}:${session.cookie.hashCode()}"

    private fun songAuthCacheKey(song: KugouSong): String =
        "${userAuthCacheKey()}:${song.hash.lowercase()}:${song.albumAudioId}"

    private fun resolveUserAuth(forceRefresh: Boolean): String {
        val key = userAuthCacheKey()
        val now = System.currentTimeMillis()
        if (!forceRefresh) {
            userAuthCache[key]?.takeIf { now < it.expiresAtMs }?.let { return it.value }
        }
        KugouLog.d("STREAM", "① /user/verify")
        val verified = request("/user/verify")
        val auth = str(data(verified), "auth").ifBlank { str(verified, "auth") }
            .ifBlank { throw KugouException("账号验证未返回 auth，请重新登录") }
        KugouLog.d("STREAM", "   auth 长度=" + auth.length)
        if (userAuthCache.size > 32) userAuthCache.clear()
        userAuthCache[key] = TimedCache(auth, now + USER_AUTH_TTL_MS)
        return auth
    }

    private fun resolveSongAuth(song: KugouSong, forceRefresh: Boolean): Pair<String, String> {
        val key = songAuthCacheKey(song)
        val now = System.currentTimeMillis()
        if (!forceRefresh) {
            songAuthCache[key]?.takeIf { now < it.expiresAtMs }?.let { return it.value }
        }
        val auth = resolveUserAuth(forceRefresh)
        KugouLog.d("STREAM", "② /song/auth")
        val authorization = request("/song/auth", mapOf(
            "hash" to song.hash.lowercase(),
            "album_audio_id" to song.albumAudioId.toString(),
            "auth" to auth,
        ))
        val pair = authorizationOf(authorization)
        if (pair.first.isBlank() || pair.second.isBlank()) {
            if (!forceRefresh) return resolveSongAuth(song, forceRefresh = true)
            throw KugouException("歌曲授权失败：" + KugouLog.bodyPreview(authorization.toString()))
        }
        KugouLog.d("STREAM", "   songAuth / openTime 已取得")
        if (songAuthCache.size > 128) songAuthCache.clear()
        songAuthCache[key] = TimedCache(pair, now + SONG_AUTH_TTL_MS)
        return pair
    }

    /**
     * 澜音官方同款第三步取直链。
     * 不使用 /song/url/auth/merge：该模块的 async Promise executor 在上游失败时
     * 会抛未捕获的 TypeError，Node 18 遇到未处理 rejection 会直接退出 :kugou 进程。
     */
    private fun requestStreamUrl(
        song: KugouSong,
        quality: String,
        songAuth: String,
        openTime: String,
    ): String {
        KugouLog.d("STREAM", "③ /song/url/auth（音质 " + quality + "）")
        val root = request("/song/url/auth", mapOf(
            "hash" to song.hash.lowercase(),
            "album_audio_id" to song.albumAudioId.toString(),
            "album_id" to song.albumId.toString(),
            "quality" to quality,
            "auth" to songAuth,
            "open_time" to openTime,
        ))
        val url = extractUrl(root)
            ?: throw KugouException("未返回播放地址：" + KugouLog.bodyPreview(root.toString()))
        KugouLog.i("STREAM", "   直链已解析 " + url.take(120))
        return url
    }

    /** 与官方 ApiParser.parseSongAuthorization 一致：从最内层找 auth / open_time。 */
    private fun authorizationOf(root: JSONObject): Pair<String, String> {
        var songAuth = ""
        var openTime = ""
        for (layer in layers(root).asReversed()) {
            if (songAuth.isBlank()) songAuth = str(layer, "auth")
            if (openTime.isBlank()) openTime = str(layer, "open_time")
        }
        return songAuth to openTime
    }

    /** 上游的 url 既可能是字符串也可能是数组；backupUrl / play_url 等字段名也不统一。 */
    private fun extractUrl(root: JSONObject): String? {
        KugouLog.d("STREAM", "解析直链字段（url / backupUrl / play_url …）") 
        val keys = listOf("url", "play_url", "playUrl", "backupUrl", "backup_url", "downurl", "urls", "backupUrls")
        for (layer in layers(root).asReversed()) {
            for (k in keys) {
                val v = layer.opt(k) ?: continue
                if (v is String && v.startsWith("http")) return v
                if (v is JSONArray) for (i in 0 until v.length()) {
                    val e = v.opt(i)
                    if (e is String && e.startsWith("http")) return e
                    if (e is JSONObject) {
                        val u = str(e, "url", "play_url", "backupUrl")
                        if (u.startsWith("http")) return u
                    }
                }
            }
            layer.optJSONArray("data")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val u = str(arr.optJSONObject(i), "url", "play_url", "backupUrl")
                    if (u.startsWith("http")) return u
                }
            }
        }
        return null
    }

    /** 逐步展示官方三步取流链路，便于定位失败在哪一步。 */
    fun diagnose(song: KugouSong, quality: String): String {
        val sb = StringBuilder()
        sb.append("歌曲：").append(song.title).append(" / ").append(song.artist).append("\n")
        sb.append("hash=").append(song.hash).append("\n")
        sb.append("albumId=").append(song.albumId)
            .append("  albumAudioId=").append(song.albumAudioId).append("\n")
        sb.append("音质=").append(quality).append("\n")
        val common = mapOf(
            "hash" to song.hash.lowercase(),
            "album_audio_id" to song.albumAudioId.toString(),
        )
        try {
            val v = request("/user/verify")
            val auth = str(data(v), "auth").ifBlank { str(v, "auth") }
            sb.append("① user/verify：status=").append(str(v, "status"))
                .append("  auth=").append(if (auth.isBlank()) "空" else "已取得(" + auth.length + ")").append("\n")

            val a = request("/song/auth", common + ("auth" to auth))
            val (songAuth, openTime) = authorizationOf(a)
            sb.append("② song/auth：status=").append(str(a, "status"))
                .append("  error_code=").append(str(a, "error_code"))
                .append("  auth=").append(if (songAuth.isBlank()) "空" else "已取得")
                .append("  open_time=").append(if (openTime.isBlank()) "空" else "已取得").append("\n")
            sb.append("   body=").append(KugouLog.sanitize(a.toString().take(400))).append("\n")
            if (songAuth.isBlank() || openTime.isBlank()) {
                sb.append("③ 授权未完成，跳过取直链\n")
                return sb.toString()
            }

            val m = request("/song/url/auth", common + mapOf(
                "album_id" to song.albumId.toString(),
                "quality" to quality,
                "auth" to songAuth,
                "open_time" to openTime,
            ))
            sb.append("③ song/url/auth：status=").append(str(m, "status"))
                .append("  error_code=").append(str(m, "error_code")).append("\n")
            sb.append("   body=").append(KugouLog.sanitize(m.toString().take(500))).append("\n")
            sb.append("④ 直链：").append(extractUrl(m)?.take(120) ?: "未解析到").append("\n")
        } catch (e: Exception) {
            sb.append("异常：").append(e.message?.take(400)).append("\n")
        }
        return sb.toString()
    }

    // ---------- JSON 工具 ----------

    private fun data(root: JSONObject): JSONObject = root.optJSONObject("data") ?: JSONObject()

    private fun str(o: JSONObject?, vararg keys: String): String {
        if (o == null) return ""
        for (k in keys) {
            val v = o.opt(k) ?: continue
            if (v is String || v is Number) {
                val s = v.toString().trim()
                if (s.isNotEmpty() && s != "null" && s != "undefined") return s
            }
        }
        return ""
    }

    private fun longOf(o: JSONObject?, vararg keys: String): Long {
        if (o == null) return 0L
        for (k in keys) {
            val v = o.opt(k) ?: continue
            val n = when (v) { is Number -> v.toLong(); is String -> v.trim().toLongOrNull(); else -> null }
            if (n != null) return n
        }
        return 0L
    }

    private fun layers(root: JSONObject): List<JSONObject> {
        val out = ArrayList<JSONObject>()
        fun visit(o: JSONObject, depth: Int) {
            if (depth > 4) return
            out.add(o)
            for (k in listOf("body", "data", "result")) {
                val v = o.opt(k)
                if (v is JSONObject) visit(v, depth + 1)
                else if (k == "body" && v is String && v.trimStart().startsWith("{")) {
                    runCatching { JSONObject(v) }.getOrNull()?.let { visit(it, depth + 1) }
                }
            }
        }
        visit(root, 0)
        return out
    }

    /** 兼容搜索 / 每日推荐 / 推荐卡片 / 云歌单四种响应结构。 */
    private fun parseSongs(root: JSONObject): List<KugouSong> {
        KugouLog.d("PARSE", "解析歌曲列表开始") 
        val keys = listOf("song_list", "songlist", "songs", "list", "info", "lists", "data")
        val arrays = ArrayList<JSONArray>()
        for (layer in layers(root)) {
            for (k in keys) {
                val v = layer.opt(k)
                if (v is JSONArray) arrays.add(v)
                else if (v is JSONObject) for (n in keys) v.optJSONArray(n)?.let(arrays::add)
            }
            layer.optJSONArray("tag_list")?.let { tags ->
                for (i in 0 until tags.length()) tags.optJSONObject(i)?.optJSONArray("song_list")?.let(arrays::add)
            }
        }
        val out = LinkedHashMap<String, KugouSong>()
        var invalid = 0
        for (arr in arrays) for (i in 0 until arr.length()) {
            val song = arr.optJSONObject(i)?.let(::songFrom)
            if (song == null) { invalid++; continue }
            out.putIfAbsent(song.hash.lowercase(), song)
        }
        KugouLog.d("PARSE", "歌曲数组=" + arrays.size + " 有效=" + out.size + " 无法识别=" + invalid)
        return out.values.toList()
    }

    private fun songFrom(o: JSONObject): KugouSong? {
        val audio = o.optJSONObject("audio_info") ?: o.optJSONObject("base")
        val album = o.optJSONObject("album_info") ?: o.optJSONObject("albuminfo")
        val trans = o.optJSONObject("trans_param")
        val hash = str(o, "hash", "FileHash", "HQFileHash", "SQFileHash", "Hash", "filehash")
            .ifBlank { str(audio, "hash", "audio_hash") }
        var title = str(o, "SongName", "songname", "song_name", "title", "audio_name", "ori_audio_name")
            .ifBlank { str(audio, "songname", "song_name", "audio_name") }
        var artist = str(o, "SingerName", "singername", "singer_name", "author_name", "artist", "Singer")
            .ifBlank { str(audio, "singername", "author_name") }
        if (artist.isBlank()) {
            // 云歌单用 singerinfo[].name；推荐/搜索用 authors[] / singers[]
            val singers = o.optJSONArray("singerinfo") ?: o.optJSONArray("authors") ?: o.optJSONArray("singers")
            if (singers != null) artist = (0 until singers.length()).mapNotNull { i ->
                val a = singers.optJSONObject(i)
                str(a, "name", "author_name", "singername")
                    .ifBlank { str(a?.optJSONObject("base"), "author_name", "name") }
                    .takeIf { it.isNotBlank() }
            }.distinct().joinToString(" / ")
        }
        // 云歌单歌曲项是 name："黄霄雲 - 星辰大海.mp3"；搜索/推荐是 filename
        val filename = str(o, "FileName", "filename", "file_name", "name").ifBlank { str(audio, "filename") }
        if (title.isBlank() && filename.isNotBlank()) {
            val clean = if (filename.contains('.')) filename.substringBeforeLast('.') else filename
            val split = clean.indexOf(" - ")
            if (split > 0) {
                title = clean.substring(split + 3).trim()
                if (artist.isBlank()) artist = clean.substring(0, split).trim()
            } else title = clean
        }
        if (hash.isBlank() || title.isBlank()) return null
        val dur = longOf(o, "Duration", "duration", "timelen")
        val cover = str(o, "Image", "AlbumImage", "album_image", "img", "cover", "union_cover",
                "sizable_cover", "album_sizable_cover")
            .ifBlank { str(trans, "union_cover") }
            .ifBlank { str(album, "sizable_cover", "cover", "img") }
            .replace("{size}", "400")
        return KugouSong(
            hash = hash.lowercase(),
            title = title,
            artist = artist.ifBlank { "未知歌手" },
            album = str(o, "AlbumName", "album_name", "Album")
                .ifBlank { str(album, "name", "album_name") },
            cover = cover,
            albumId = longOf(o, "AlbumID", "album_id", "AlbumId").takeIf { it > 0 }
                ?: longOf(album, "id", "album_id"),
            albumAudioId = longOf(o, "AlbumAudioId", "album_audio_id", "MixSongID", "mixsongid")
                .takeIf { it > 0 } ?: longOf(audio, "album_audio_id"),
            durationMs = if (dur > 10000L) dur else dur * 1000L,
            fileId = longOf(o, "FileID", "Fileid", "fileid", "file_id"),
        )
    }

    /**
     * 在线歌词：先搜 candidate(id/accesskey)，优先直接解析同一份 KRC 得到严格对齐的主歌词与独立译文，
     * 避免 LRC 与 KRC 行数不一致导致译文错位/延迟；KRC 不可用时再回退纯 LRC。
     */
    fun lyrics(song: KugouSong): SourceLyrics? {
        val list = request("/search/lyric", mapOf(
            "hash" to song.hash,
            "album_audio_id" to song.albumAudioId.toString(),
            "duration" to song.durationMs.toString(),
            "keyword" to song.title,
        ))
        val candidates = list.optJSONArray("candidates")
            ?: data(list).optJSONArray("candidates") ?: return null
        val first = candidates.optJSONObject(0) ?: return null
        val id = str(first, "id")
        val accesskey = str(first, "accesskey")
        if (id.isBlank() || accesskey.isBlank()) return null

        val krcLyrics = runCatching {
            val krcResp = request("/lyric", mapOf(
                "id" to id, "accesskey" to accesskey, "fmt" to "krc", "decode" to "1",
            ))
            val krc = str(krcResp, "decodeContent")
            if (krc.isBlank()) null else parseKrcLyrics(krc)
        }.getOrNull()
        if (krcLyrics != null) return krcLyrics

        val lyric = request("/lyric", mapOf(
            "id" to id, "accesskey" to accesskey, "fmt" to "lrc", "decode" to "1",
        ))
        val decoded = str(lyric, "decodeContent")
        val lrc = when {
            decoded.isNotBlank() -> decoded
            else -> {
                val base64 = str(lyric, "content")
                if (base64.isBlank()) return null
                runCatching {
                    String(Base64.getMimeDecoder().decode(base64), Charsets.UTF_8)
                }.getOrNull() ?: return null
            }
        }
        return lrc.takeIf { it.isNotBlank() }?.let { SourceLyrics(text = it, translation = null) }
    }

    companion object {
        private data class TimedCache<T>(val value: T, val expiresAtMs: Long)

        private const val USER_AUTH_TTL_MS = 3 * 60_000L
        private const val SONG_AUTH_TTL_MS = 90_000L
        private val userAuthCache = ConcurrentHashMap<String, TimedCache<String>>()
        private val songAuthCache = ConcurrentHashMap<String, TimedCache<Pair<String, String>>>()

        private val KRC_TIMED_LINE = Regex("""^\s*\[(\d+),(\d+)\](.*)$""")
        private val KRC_WORD_TAG = Regex("""<(\d+),(\d+),\d+>""")
        private val KRC_OFFSET = Regex("""^\s*\[offset:([+-]?\d+)\]\s*$""", setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE))
        private val KRC_LANGUAGE = Regex("""\[language:([^\]]+)\]""")

        /**
         * 直接从单份解码后的 KRC 提取逐字主歌词（转为 MeiloX 原生支持的 YRC 格式）与独立翻译歌词：
         * - KRC 的 `<wordOffset,wordDuration,0>字` 转为 YRC 的 `(wordStartMs,wordDuration,0)字`，保留完整逐字时间轴；
         * - `[language:...]` 的 `lyricContent` 与同一 KRC 的 `[startMs,durationMs]` 行严格按索引 1:1 对应，
         *   不会出现 LRC/KRC 混用时的错行与延迟，也不会把译文拼进原文文本中。
         */
        internal fun parseKrcLyrics(krc: String): SourceLyrics? {
            val offsetHeader = KRC_OFFSET.find(krc)?.groupValues?.get(1)?.let { "[offset:$it]" }
            val translations = extractKrcTranslations(krc)

            val yrcLines = ArrayList<String>()
            val lrcLines = ArrayList<String>()
            val transLines = ArrayList<String>()
            if (offsetHeader != null) {
                yrcLines += offsetHeader
                lrcLines += offsetHeader
                if (translations != null) transLines += offsetHeader
            }

            var lineIndex = 0
            var hasVerbatim = false
            var hasNonBlankMain = false
            var hasNonBlankTrans = false
            for (rawLine in krc.lineSequence()) {
                val match = KRC_TIMED_LINE.matchEntire(rawLine) ?: continue
                val startMs = match.groupValues[1].toLongOrNull() ?: continue
                val durationMs = match.groupValues[2].toLongOrNull()?.coerceAtLeast(1L) ?: 1L
                val body = match.groupValues[3]
                val plainText = KRC_WORD_TAG.replace(body, "").trim()

                val transText = translations?.getOrNull(lineIndex)
                    ?.trim()
                    ?.takeUnless { it.startsWith("TME享有") || it.contains("著作权") }
                    .orEmpty()
                lineIndex++

                if (plainText.isEmpty()) continue
                hasNonBlankMain = true

                val wordMatches = KRC_WORD_TAG.findAll(body).toList()
                val firstWordStartMs: Long
                if (wordMatches.isNotEmpty()) {
                    hasVerbatim = true
                    var firstStart: Long? = null
                    val yrcBody = buildString {
                        for (idx in wordMatches.indices) {
                            val wm = wordMatches[idx]
                            val wordOffset = wm.groupValues[1].toLongOrNull() ?: 0L
                            val wordDuration = wm.groupValues[2].toLongOrNull()?.coerceAtLeast(1L) ?: 1L
                            val textStart = wm.range.last + 1
                            val textEnd = wordMatches.getOrNull(idx + 1)?.range?.first ?: body.length
                            val tokenText = body.substring(textStart, textEnd)
                            if (tokenText.isEmpty()) continue
                            val wordStart = startMs + wordOffset
                            if (firstStart == null) firstStart = wordStart
                            append('(').append(wordStart).append(',').append(wordDuration).append(",0)")
                            append(tokenText)
                        }
                    }
                    firstWordStartMs = firstStart ?: startMs
                    if (yrcBody.isNotEmpty()) {
                        yrcLines += "[$startMs,$durationMs]$yrcBody"
                    } else {
                        yrcLines += "[$startMs,$durationMs]($startMs,$durationMs,0)$plainText"
                    }
                } else {
                    firstWordStartMs = startMs
                    yrcLines += "[$startMs,$durationMs]($startMs,$durationMs,0)$plainText"
                }

                val ts = formatLrcTimestamp(firstWordStartMs)
                lrcLines += "[$ts]$plainText"
                if (translations != null) {
                    if (transText.isNotEmpty()) hasNonBlankTrans = true
                    // 保留空译文时间戳占位，防止 LRCParser 把下一行译文吸附到当前行。
                    transLines += "[$ts]$transText"
                }
            }

            if (!hasNonBlankMain) return null
            val mainText = (if (hasVerbatim) yrcLines else lrcLines).joinToString("\n")
            return SourceLyrics(
                text = mainText,
                translation = if (hasNonBlankTrans) transLines.joinToString("\n") else null,
            )
        }

        private fun extractKrcTranslations(krc: String): List<String>? {
            val encoded = KRC_LANGUAGE.find(krc)?.groupValues?.get(1) ?: return null
            val json = runCatching {
                String(Base64.getMimeDecoder().decode(encoded), Charsets.UTF_8)
            }.getOrNull() ?: return null
            val blocks = runCatching { JSONObject(json).optJSONArray("content") }.getOrNull() ?: return null

            // KRC 的 content 可能同时含「罗马音」(type=0) 与「中文翻译」(type=1 / language=0) 多个块：
            // 优先选择 type=1 且含汉字最多的块，纯拉丁字母的罗马音块直接丢弃。
            val candidates = mutableListOf<Pair<List<String>, Int>>()
            for (i in 0 until blocks.length()) {
                val block = blocks.optJSONObject(i) ?: continue
                val rows = block.optJSONArray("lyricContent") ?: continue
                val parts = (0 until rows.length()).map { j ->
                    val row = rows.optJSONArray(j)
                    if (row == null) "" else buildString {
                        for (k in 0 until row.length()) {
                            append(row.optString(k))
                        }
                    }
                }
                if (parts.all(String::isBlank)) continue
                val han = parts.sumOf { text -> text.count { it in '\u4e00'..'\u9fff' } }
                val isTranslationType = block.optInt("type", -1) == 1
                val isChinese = block.optInt("language", -1) == 0
                val score = han + (if (isTranslationType) 1_000_000 else 0) + (if (isChinese) 100_000 else 0)
                candidates += parts to score
            }
            return candidates
                .filter { (parts, _) -> parts.any { text -> text.any { ch -> ch in '\u4e00'..'\u9fff' } } }
                .maxByOrNull { it.second }?.first
        }

        private fun formatLrcTimestamp(timeMs: Long): String {
            val clamped = timeMs.coerceAtLeast(0L)
            val minutes = clamped / 60_000L
            val seconds = (clamped / 1_000L) % 60L
            val millis = clamped % 1_000L
            return String.format(Locale.ROOT, "%02d:%02d.%03d", minutes, seconds, millis)
        }
    }

    private fun playlistOf(o: JSONObject): KugouPlaylist? {
        val name = str(o, "listname", "name", "list_name")
        val id = longOf(o, "listid", "list_create_listid", "list_id")
        if (name.isBlank() || id <= 0L) return null
        return KugouPlaylist(
            listId = id,
            globalCollectionId = str(o, "global_collection_id", "gcid"),
            name = name,
            cover = str(o, "pic", "cover", "list_pic").replace("{size}", "400"),
            songCount = longOf(o, "list_count", "song_count", "count").toInt(),
        )
    }
}
