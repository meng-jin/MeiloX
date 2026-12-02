package com.ljyh.mei.source.kugou

/** 在线歌曲：hash 是酷狗唯一标识，配合 albumAudioId / albumId 取流。 */
data class KugouSong(
    val hash: String,
    val title: String,
    val artist: String,
    val album: String,
    val cover: String,
    val albumId: Long,
    val albumAudioId: Long,
    val durationMs: Long,
    val fileId: Long,
)

/** 账号云歌单。 */
data class KugouPlaylist(
    val listId: Long,
    val globalCollectionId: String,
    val name: String,
    val cover: String,
    val songCount: Int,
)

data class KugouUser(val userId: Long, val nickname: String)

/** 二维码登录状态：0 过期 / 1 待扫 / 2 待确认 / 4 成功。 */
data class QrState(val status: Int, val message: String)

/** 已解析的酷狗音频直链及其实际生效音质（API 原始值）。 */
data class KugouStream(
    val url: String,
    val apiQuality: String,
) {
    val quality: KugouQuality get() = KugouQuality.from(apiQuality)
}

enum class KugouQuality(
    val apiValue: String,
    val canonicalValue: String,
    val label: String,
) {
    STANDARD("128", "standard", "标准"),
    HIGH("320", "exhigh", "高品"),
    LOSSLESS("flac", "lossless", "无损"),
    HIRES("high", "hires", "高阶无损");

    companion object {
        fun from(value: String): KugouQuality = when (value.trim().lowercase()) {
            "128", "128k", "standard" -> STANDARD
            "320", "320k", "higher", "exhigh" -> HIGH
            "flac", "lossless" -> LOSSLESS
            "high", "hires", "flac24bit", "jyeffect", "sky", "jymaster", "dolby" -> HIRES
            else -> HIGH
        }

        /** 将 MeiloX 或酷狗音质标识映射为按优先级降级的酷狗 API 音质序列。 */
        fun fallbackChain(requestedQuality: String): List<String> = when (requestedQuality.trim().lowercase()) {
            "128", "128k", "standard" -> listOf(STANDARD.apiValue)
            "320", "320k", "higher", "exhigh", "" -> listOf(HIGH.apiValue, STANDARD.apiValue)
            "flac", "lossless" -> listOf(LOSSLESS.apiValue, HIGH.apiValue, STANDARD.apiValue)
            "high", "hires", "flac24bit", "jyeffect", "sky", "jymaster", "dolby" ->
                listOf(HIRES.apiValue, LOSSLESS.apiValue, HIGH.apiValue, STANDARD.apiValue)
            else -> listOf(HIGH.apiValue, STANDARD.apiValue)
        }
    }
}

class KugouException(message: String) : Exception(message)

/** 本地内置 API 服务不可达（进程被回收 / 端口变化），需要重新获取端点。 */
class KugouServiceOfflineException(message: String) : Exception(message)
