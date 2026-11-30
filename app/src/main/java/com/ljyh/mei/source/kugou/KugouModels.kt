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

enum class KugouQuality(val apiValue: String, val label: String) {
    STANDARD("128", "标准"),
    HIGH("320", "高品"),
    LOSSLESS("flac", "无损"),
    HIRES("high", "高阶无损");

    companion object {
        fun from(value: String): KugouQuality = entries.firstOrNull { it.apiValue == value } ?: HIGH
    }
}

class KugouException(message: String) : Exception(message)

/** 本地内置 API 服务不可达（进程被回收 / 端口变化），需要重新获取端点。 */
class KugouServiceOfflineException(message: String) : Exception(message)
