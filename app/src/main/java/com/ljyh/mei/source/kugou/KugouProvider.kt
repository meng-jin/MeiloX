package com.ljyh.mei.source.kugou

import android.content.Context
import com.ljyh.mei.source.api.AccountCapability
import com.ljyh.mei.source.api.AlbumRef
import com.ljyh.mei.source.api.AudioResource
import com.ljyh.mei.source.api.CatalogCapability
import com.ljyh.mei.source.api.FeedCapability
import com.ljyh.mei.source.api.FeedKind
import com.ljyh.mei.source.api.LibraryCapability
import com.ljyh.mei.source.api.LibraryCollection
import com.ljyh.mei.source.api.LyricsCapability
import com.ljyh.mei.source.api.MusicProvider
import com.ljyh.mei.source.api.PageRequest
import com.ljyh.mei.source.api.PlaybackCapability
import com.ljyh.mei.source.api.PlaylistCapability
import com.ljyh.mei.source.api.PlaylistEditAction
import com.ljyh.mei.source.api.PlaylistEditCapability
import com.ljyh.mei.source.api.PlaylistRef
import com.ljyh.mei.source.api.ProviderAccountId
import com.ljyh.mei.source.api.ProviderInstanceId
import com.ljyh.mei.source.api.QualityCapability
import com.ljyh.mei.source.api.SourceAccount
import com.ljyh.mei.source.api.SourceAccountRef
import com.ljyh.mei.source.api.SourceAlbum
import com.ljyh.mei.source.api.SourceArtist
import com.ljyh.mei.source.api.SourceCapability
import com.ljyh.mei.source.api.SourceErrorCode
import com.ljyh.mei.source.api.SourceException
import com.ljyh.mei.source.api.SourceFeedLayout
import com.ljyh.mei.source.api.SourceFeedPage
import com.ljyh.mei.source.api.SourceFeedSection
import com.ljyh.mei.source.api.SourceItem
import com.ljyh.mei.source.api.SourceLyrics
import com.ljyh.mei.source.api.SourcePage
import com.ljyh.mei.source.api.SourcePlaylist
import com.ljyh.mei.source.api.SourceStatus
import com.ljyh.mei.source.api.Track
import com.ljyh.mei.source.api.TrackRef
import dev.lanmusic.app.embedded.ApiVariant
import dev.lanmusic.app.embedded.EmbeddedApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Collections

/**
 * 内置 KuGouMusicApi 的原生音源。
 *
 * 与 .meisource 插件不同，本 provider 直接访问本机 Node 运行时提供的 loopback HTTP 端点，
 * 因为 MeiloX 的脚本沙箱明确禁止 localhost / 非 443 / 私有地址。
 */
class KugouProvider(
    private val context: Context,
    val variant: ApiVariant,
) : MusicProvider, CatalogCapability, PlaybackCapability, LyricsCapability, QualityCapability,
    FeedCapability, AccountCapability, LibraryCapability, PlaylistCapability,
    PlaylistEditCapability {

    override val id: String = if (variant == ApiVariant.LITE) "kugou_lite" else "kugou"
    override val instanceId: ProviderInstanceId = ProviderInstanceId("$id:default")
    override val displayName: String = variant.displayName
    override val isBuiltIn: Boolean = true
    override val capabilities: Set<SourceCapability> = setOf(
        SourceCapability.SEARCH,
        SourceCapability.TRACK,
        SourceCapability.PLAYBACK,
        SourceCapability.LYRICS,
        SourceCapability.FEED,
        SourceCapability.ACCOUNT,
        SourceCapability.LIBRARY,
        SourceCapability.PLAYLIST,
        SourceCapability.PLAYLIST_EDIT,
    )
    override val feedKinds: Set<FeedKind> = setOf(FeedKind.HOME, FeedKind.DISCOVER)
    override val collections: Set<LibraryCollection> = setOf(LibraryCollection.CREATED_PLAYLISTS)
    override val playlistEditActions: Set<PlaylistEditAction> = setOf(
        PlaylistEditAction.CREATE,
        PlaylistEditAction.DELETE,
        PlaylistEditAction.ADD_TRACKS,
        PlaylistEditAction.REMOVE_TRACKS,
    )
    override val status: SourceStatus get() = SourceStatus.READY

    private val session = KugouSession(context, variant)

    /** 搜索结果缓存：trackId 自描述，无需后端即可恢复取流所需三元组。 */
    private val songs: MutableMap<String, KugouSong> = Collections.synchronizedMap(
        object : LinkedHashMap<String, KugouSong>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, KugouSong>?): Boolean = size > 512
        },
    )

    private val playlists: MutableMap<String, KugouPlaylist> = Collections.synchronizedMap(LinkedHashMap())

    private suspend fun client(): KugouClient = withContext(Dispatchers.IO) {
        KugouClient(EmbeddedApi.endpoint(context, variant), session)
    }

    override suspend fun search(query: String, page: PageRequest): SourcePage<Track> = withContext(Dispatchers.IO) {
        if (query.isBlank()) return@withContext SourcePage(emptyList())
        try {
            val result = client().search(query, page.offset / page.limit + 1, page.limit)
            result.forEach {
                songs[it.hash] = it
                songs[it.refValue()] = it
            }
            SourcePage(result.map { it.toTrack() }, hasMore = result.size >= page.limit)
        } catch (e: KugouServiceOfflineException) {
            throw SourceException(SourceErrorCode.UNAVAILABLE, e.message.orEmpty(), outcomeUnknown = true)
        } catch (e: SourceException) {
            throw e
        } catch (e: Exception) {
            throw SourceException(SourceErrorCode.NETWORK, e.message?.take(160) ?: "酷狗 API 请求失败")
        }
    }

    override suspend fun getTrack(ref: TrackRef): Track? = withContext(Dispatchers.IO) {
        songs[ref.trackId]?.toTrack()
    }

    override suspend fun resolve(ref: TrackRef, requestedQuality: String): AudioResource = withContext(Dispatchers.IO) {
        val song = songs[ref.trackId] ?: songFromRef(ref)
            ?: throw SourceException(SourceErrorCode.NOT_FOUND, "未找到该曲目的酷狗标识")
        try {
            val stream = client().streamUrl(song, requestedQuality)
            AudioResource(
                uri = stream.url,
                quality = stream.quality.canonicalValue,
                mimeType = mimeTypeFor(stream.url, stream.quality),
                cachePolicy = com.ljyh.mei.source.api.CachePolicy.NO_STORE,
            )
        } catch (e: KugouServiceOfflineException) {
            throw SourceException(SourceErrorCode.UNAVAILABLE, e.message.orEmpty(), outcomeUnknown = true)
        } catch (e: SourceException) {
            throw e
        } catch (e: Exception) {
            throw SourceException(SourceErrorCode.UNAVAILABLE, e.message?.take(160) ?: "取流失败")
        }
    }

    override suspend fun getLyrics(ref: TrackRef): SourceLyrics? = withContext(Dispatchers.IO) {
        val song = songs[ref.trackId] ?: songFromRef(ref) ?: return@withContext null
        try {
            client().lyrics(song)
        } catch (_: KugouServiceOfflineException) {
            null
        } catch (_: Exception) {
            null
        }
    }

    override suspend fun getFeed(
        kind: FeedKind,
        categoryId: String?,
        page: PageRequest,
    ): SourceFeedPage = withContext(Dispatchers.IO) {
        try {
            val feedSongs = when (kind) {
                FeedKind.HOME -> client().daily()
                FeedKind.DISCOVER -> client().recommend(categoryId?.toIntOrNull()?.coerceIn(1, 5) ?: 1)
            }
            feedSongs.forEach {
                this@KugouProvider.songs[it.hash] = it
                this@KugouProvider.songs[it.refValue()] = it
            }
            val section = SourceFeedSection(
                id = "kugou_${kind.operation}",
                title = if (kind == FeedKind.HOME) "每日推荐" else "发现推荐",
                layout = SourceFeedLayout.TRACKS,
                items = feedSongs.map { SourceItem.TrackItem(it.toTrack()) },
            )
            SourceFeedPage(sections = listOf(section))
        } catch (e: KugouServiceOfflineException) {
            throw SourceException(SourceErrorCode.UNAVAILABLE, e.message.orEmpty(), outcomeUnknown = true)
        } catch (e: SourceException) {
            throw e
        } catch (e: Exception) {
            throw SourceException(SourceErrorCode.NETWORK, e.message?.take(160) ?: "获取推荐失败")
        }
    }

    override suspend fun availableQualities(ref: TrackRef): List<String> =
        KugouQuality.entries.map { it.canonicalValue }

    override suspend fun account(): SourceAccount? = withContext(Dispatchers.IO) {
        if (!session.loggedIn) return@withContext null
        val userId = Regex("""(?:^|;\s*)userid=([^;\s]+)""")
            .find(session.cookie)?.groupValues?.get(1)?.takeIf { it.isNotBlank() }
            ?: return@withContext null
        val name = session.nickname.ifBlank { "酷狗用户 $userId" }
        SourceAccount(
            ref = SourceAccountRef(instanceId, ProviderAccountId(userId)),
            displayName = name,
            sessionRevision = session.cookie.hashCode().toString(),
        )
    }

    override suspend fun library(collection: LibraryCollection, page: PageRequest): SourcePage<SourceItem> =
        withContext(Dispatchers.IO) {
            if (!session.loggedIn) {
                throw SourceException(SourceErrorCode.AUTH_REQUIRED, "请先在设置 → 酷狗音乐中登录账号")
            }
            if (collection != LibraryCollection.CREATED_PLAYLISTS) return@withContext SourcePage(emptyList())
            try {
                val list = client().userPlaylists()
                list.forEach {
                    playlists[it.refValue()] = it
                    playlists[it.listId.toString()] = it
                }
                SourcePage(
                    items = list.map { SourceItem.PlaylistItem(it.toSourcePlaylist()) },
                    hasMore = false,
                )
            } catch (e: KugouServiceOfflineException) {
                throw SourceException(SourceErrorCode.UNAVAILABLE, e.message.orEmpty(), outcomeUnknown = true)
            } catch (e: SourceException) {
                throw e
            } catch (e: Exception) {
                throw SourceException(SourceErrorCode.NETWORK, e.message?.take(160) ?: "获取酷狗歌单失败")
            }
        }

    override suspend fun playlist(ref: PlaylistRef): SourcePlaylist = withContext(Dispatchers.IO) {
        val cached = playlists[ref.playlistId] ?: playlistFromRef(ref)?.let { playlists[it.listId.toString()] }
        if (cached != null) return@withContext cached.toSourcePlaylist()
        val parsed = playlistFromRef(ref)
            ?: throw SourceException(SourceErrorCode.NOT_FOUND, "无效的酷狗歌单标识")
        if (session.loggedIn) {
            runCatching { client().userPlaylists() }.getOrNull()?.forEach {
                playlists[it.refValue()] = it
                playlists[it.listId.toString()] = it
            }
            playlists[ref.playlistId]?.let { return@withContext it.toSourcePlaylist() }
            playlists[parsed.listId.toString()]?.let { return@withContext it.toSourcePlaylist() }
        }
        parsed.toSourcePlaylist()
    }

    override suspend fun playlistTracks(ref: PlaylistRef, page: PageRequest): SourcePage<Track> =
        withContext(Dispatchers.IO) {
            val pl = playlists[ref.playlistId]
                ?: playlistFromRef(ref)?.let { playlists[it.listId.toString()] ?: it }
                ?: throw SourceException(SourceErrorCode.NOT_FOUND, "无效的酷狗歌单标识")
            try {
                val api = client()
                val fetched = buildList {
                    if (pl.listId > 0L) addAll(runCatching { api.playlistTracks(pl, own = true) }.getOrDefault(emptyList()))
                    if (isEmpty() && pl.globalCollectionId.isNotBlank()) {
                        addAll(api.playlistTracks(pl, own = false))
                    }
                }
                fetched.forEach {
                    songs[it.hash] = it
                    songs[it.refValue()] = it
                }
                SourcePage(items = fetched.map { it.toTrack() }, hasMore = false)
            } catch (e: KugouServiceOfflineException) {
                throw SourceException(SourceErrorCode.UNAVAILABLE, e.message.orEmpty(), outcomeUnknown = true)
            } catch (e: SourceException) {
                throw e
            } catch (e: Exception) {
                throw SourceException(SourceErrorCode.NETWORK, e.message?.take(160) ?: "获取歌单歌曲失败")
            }
        }

    override suspend fun createPlaylist(title: String, description: String?): SourcePlaylist =
        withContext(Dispatchers.IO) {
            if (!session.loggedIn) throw SourceException(SourceErrorCode.AUTH_REQUIRED, "请先登录酷狗账号")
            try {
                val listId = client().createPlaylist(title, isPrivate = false)
                val created = KugouPlaylist(listId = listId.coerceAtLeast(1L), globalCollectionId = "", name = title, cover = "", songCount = 0)
                playlists[created.refValue()] = created
                playlists[created.listId.toString()] = created
                created.toSourcePlaylist()
            } catch (e: KugouServiceOfflineException) {
                throw SourceException(SourceErrorCode.UNAVAILABLE, e.message.orEmpty(), outcomeUnknown = true)
            } catch (e: SourceException) {
                throw e
            } catch (e: Exception) {
                throw SourceException(SourceErrorCode.NETWORK, e.message?.take(160) ?: "创建歌单失败")
            }
        }

    override suspend fun deletePlaylist(ref: PlaylistRef) = withContext(Dispatchers.IO) {
        if (!session.loggedIn) throw SourceException(SourceErrorCode.AUTH_REQUIRED, "请先登录酷狗账号")
        val pl = playlistFromRef(ref) ?: throw SourceException(SourceErrorCode.NOT_FOUND, "无效的酷狗歌单标识")
        try {
            client().deletePlaylist(pl.listId)
            playlists.remove(ref.playlistId)
            playlists.remove(pl.listId.toString())
            Unit
        } catch (e: KugouServiceOfflineException) {
            throw SourceException(SourceErrorCode.UNAVAILABLE, e.message.orEmpty(), outcomeUnknown = true)
        } catch (e: SourceException) {
            throw e
        } catch (e: Exception) {
            throw SourceException(SourceErrorCode.NETWORK, e.message?.take(160) ?: "删除歌单失败")
        }
    }

    override suspend fun addTracks(ref: PlaylistRef, tracks: List<TrackRef>) = withContext(Dispatchers.IO) {
        if (!session.loggedIn) throw SourceException(SourceErrorCode.AUTH_REQUIRED, "请先登录酷狗账号")
        val pl = playlistFromRef(ref) ?: throw SourceException(SourceErrorCode.NOT_FOUND, "无效的酷狗歌单标识")
        val targets = tracks.mapNotNull { songs[it.trackId] ?: songFromRef(it) }
        if (targets.isEmpty()) return@withContext
        try {
            client().addTracks(pl.listId, targets)
        } catch (e: KugouServiceOfflineException) {
            throw SourceException(SourceErrorCode.UNAVAILABLE, e.message.orEmpty(), outcomeUnknown = true)
        } catch (e: SourceException) {
            throw e
        } catch (e: Exception) {
            throw SourceException(SourceErrorCode.NETWORK, e.message?.take(160) ?: "添加到歌单失败")
        }
    }

    override suspend fun removeTracks(ref: PlaylistRef, tracks: List<TrackRef>) = withContext(Dispatchers.IO) {
        if (!session.loggedIn) throw SourceException(SourceErrorCode.AUTH_REQUIRED, "请先登录酷狗账号")
        val pl = playlistFromRef(ref) ?: throw SourceException(SourceErrorCode.NOT_FOUND, "无效的酷狗歌单标识")
        val fileIds = tracks.mapNotNull { songs[it.trackId]?.fileId?.takeIf { id -> id > 0L } }
        if (fileIds.isEmpty()) return@withContext
        try {
            client().removeTracks(pl.listId, fileIds)
        } catch (e: KugouServiceOfflineException) {
            throw SourceException(SourceErrorCode.UNAVAILABLE, e.message.orEmpty(), outcomeUnknown = true)
        } catch (e: SourceException) {
            throw e
        } catch (e: Exception) {
            throw SourceException(SourceErrorCode.NETWORK, e.message?.take(160) ?: "从歌单移除失败")
        }
    }

    private fun KugouPlaylist.refValue(): String = "$listId|$globalCollectionId"

    private fun KugouPlaylist.toSourcePlaylist(): SourcePlaylist = SourcePlaylist(
        ref = PlaylistRef(id, refValue()),
        title = name.ifBlank { "酷狗歌单 $listId" },
        artworkUrl = cover,
        creatorName = session.nickname,
        trackCount = songCount,
        editableActions = playlistEditActions,
    )

    private fun playlistFromRef(ref: PlaylistRef): KugouPlaylist? {
        val parts = ref.playlistId.split('|')
        val listId = parts.getOrNull(0)?.toLongOrNull() ?: return null
        val gcid = parts.getOrNull(1).orEmpty()
        return KugouPlaylist(listId = listId, globalCollectionId = gcid, name = "", cover = "", songCount = 0)
    }

    private fun mimeTypeFor(url: String, quality: KugouQuality): String? {
        val path = url.substringBefore('?').lowercase()
        return when {
            path.endsWith(".flac") -> "audio/flac"
            path.endsWith(".mp3") -> "audio/mpeg"
            path.endsWith(".m4a") || path.endsWith(".mp4") -> "audio/mp4"
            path.endsWith(".ogg") -> "audio/ogg"
            quality == KugouQuality.LOSSLESS || quality == KugouQuality.HIRES -> "audio/flac"
            else -> "audio/mpeg"
        }
    }

    private fun KugouSong.toTrack(): Track = Track(
        ref = TrackRef(id, refValue()),
        title = title,
        artists = listOf(SourceArtist(artist)),
        album = SourceAlbum(album, if (albumId > 0) AlbumRef(id, albumId.toString()) else null),
        durationMs = durationMs,
        artworkUrl = cover,
    )

    /** trackId 自描述：hash|albumAudioId|albumId，保证跨会话也能取流。 */
    private fun KugouSong.refValue(): String = listOf(hash, albumAudioId.toString(), albumId.toString()).joinToString("|")

    private fun songFromRef(ref: TrackRef): KugouSong? {
        val parts = ref.trackId.split('|')
        if (parts.size < 3) return null
        val hash = parts[0].ifBlank { return null }
        val audioId = parts[1].toLongOrNull() ?: return null
        val albumId = parts[2].toLongOrNull() ?: 0L
        return KugouSong(hash, "", "", "", "", albumId, audioId, 0L, 0L)
    }
}
