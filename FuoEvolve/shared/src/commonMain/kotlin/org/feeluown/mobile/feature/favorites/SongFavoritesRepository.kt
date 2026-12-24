package org.feeluown.mobile

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.feeluown.mobile.provider.core.network.currentTimeMillis

/** K6.22-B：歌曲级收藏快照，以统一录音键为主键，来源信息仅作关联，不作为收藏身份。 */
@Serializable
data class FavoriteSongRecord(
    val recordingKey: String,
    val playbackResourceKey: String,
    val title: String,
    val artists: String,
    val album: String = "",
    val durationMs: Long? = null,
    val coverUrl: String? = null,
    val isPreview: Boolean = false,
    val versionKinds: List<String> = emptyList(),
    val sourceProviderId: String? = null,
    val sourceTrackId: String? = null,
    val sourceUri: String? = null,
    val favoritedAtMillis: Long = 0L,
    val updatedAtMillis: Long = 0L,
    val sourceAssociations: List<String> = emptyList(),
    val schemaVersion: Int = 1,
)

/** 收藏操作结果：changed 为 false 表示幂等无变化，不产生重复收藏。 */
data class SongFavoriteOperationResult(
    val success: Boolean,
    val message: String,
    val record: FavoriteSongRecord? = null,
    val changed: Boolean = false,
)

/** 收藏来源恢复判定：原来源失效时按统一身份严格匹配替代线路，找不到明确返回暂不可播。 */
sealed interface SongFavoriteReplacement {
    data class Available(val track: MusicTrack) : SongFavoriteReplacement
    data class Unavailable(val reason: String) : SongFavoriteReplacement
}

/** 歌曲级收藏仓储契约。 */
interface SongFavoritesRepository {
    suspend fun list(): List<FavoriteSongRecord>
    suspend fun findByRecordingKey(recordingKey: String): FavoriteSongRecord?
    suspend fun isFavorite(recordingKey: String): Boolean
    suspend fun favorite(track: MusicTrack, isPreview: Boolean = false): SongFavoriteOperationResult
    suspend fun unfavorite(recordingKey: String): SongFavoriteOperationResult
    suspend fun toggle(track: MusicTrack, isPreview: Boolean = false): SongFavoriteOperationResult
    suspend fun replaceSource(recordingKey: String, track: MusicTrack, isPreview: Boolean): SongFavoriteOperationResult
}

object NoOpSongFavoritesRepository : SongFavoritesRepository {
    override suspend fun list(): List<FavoriteSongRecord> = emptyList()
    override suspend fun findByRecordingKey(recordingKey: String): FavoriteSongRecord? = null
    override suspend fun isFavorite(recordingKey: String): Boolean = false
    override suspend fun favorite(track: MusicTrack, isPreview: Boolean) =
        SongFavoriteOperationResult(false, "当前平台不支持歌曲收藏")
    override suspend fun unfavorite(recordingKey: String) =
        SongFavoriteOperationResult(false, "当前平台不支持歌曲收藏")
    override suspend fun toggle(track: MusicTrack, isPreview: Boolean) =
        SongFavoriteOperationResult(false, "当前平台不支持歌曲收藏")
    override suspend fun replaceSource(recordingKey: String, track: MusicTrack, isPreview: Boolean) =
        SongFavoriteOperationResult(false, "当前平台不支持歌曲收藏")
}

/**
 * 文件支撑的歌曲收藏仓储：复用平台已实现的 [LocalPlaylistFileStorage] 原子写入能力，
 * 以统一录音键去重，持久化快照并在进程重建后原样恢复；损坏文件只报告不静默覆盖。
 */
class FileBackedSongFavoritesRepository(
    private val storage: LocalPlaylistFileStorage,
    private val fileName: String = "song-favorites.json",
    private val clock: () -> Long = { currentTimeMillis() },
) : SongFavoritesRepository {
    private val mutex = Mutex()
    private var cached: List<FavoriteSongRecord>? = null
    private var lastLoadErrorInternal: String? = null

    /** 最近一次读取或保存失败的可见原因；正常为 null。 */
    val lastLoadError: String? get() = lastLoadErrorInternal

    override suspend fun list(): List<FavoriteSongRecord> = mutex.withLock { loadLocked() }

    override suspend fun findByRecordingKey(recordingKey: String): FavoriteSongRecord? =
        mutex.withLock { loadLocked().firstOrNull { it.recordingKey == recordingKey } }

    override suspend fun isFavorite(recordingKey: String): Boolean =
        mutex.withLock { loadLocked().any { it.recordingKey == recordingKey } }

    /** 收藏歌曲（幂等）；同录音不同来源只更新来源关联，完整曲目优先于试听资源。 */
    override suspend fun favorite(track: MusicTrack, isPreview: Boolean) = mutex.withLock {
        favoriteLocked(track, isPreview)
    }

    /** 按统一录音键取消收藏；来源失效时该记录仍存在，用户可主动取消。 */
    override suspend fun unfavorite(recordingKey: String) = mutex.withLock {
        unfavoriteLocked(recordingKey)
    }

    /** 按当前收藏状态切换；不依赖外部 UI 态，避免并发点击导致状态漂移。 */
    override suspend fun toggle(track: MusicTrack, isPreview: Boolean) = mutex.withLock {
        val identity = LibraryTrackIdentityResolver.ofTrack(track, isPreview)
        if (loadLocked().any { it.recordingKey == identity.recordingKey }) {
            unfavoriteLocked(identity.recordingKey)
        } else {
            favoriteLocked(track, isPreview)
        }
    }

    /** 来源重搜成功后更新收藏关联，不删除或复制收藏记录；身份不一致或试听资源一律拒绝。 */
    override suspend fun replaceSource(
        recordingKey: String,
        track: MusicTrack,
        isPreview: Boolean,
    ): SongFavoriteOperationResult = mutex.withLock {
        val current = loadLocked()
        val existing = current.firstOrNull { it.recordingKey == recordingKey }
            ?: return@withLock SongFavoriteOperationResult(false, "收藏记录不存在")
        val identity = LibraryTrackIdentityResolver.ofTrack(track, isPreview)
        if (identity.recordingKey != recordingKey || isPreview) {
            return@withLock SongFavoriteOperationResult(false, "替代来源与收藏歌曲身份不一致，已拒绝更新")
        }
        val association = sourceAssociationOf(identity.playbackResourceKey, track, false)
        val updated = existing.copy(
            playbackResourceKey = identity.playbackResourceKey,
            isPreview = false,
            sourceProviderId = track.providerId ?: track.source,
            sourceTrackId = track.originalId ?: track.id,
            sourceUri = track.toSharePayload()?.fuoUri,
            updatedAtMillis = clock(),
            sourceAssociations = (existing.sourceAssociations + association).distinct(),
        )
        val next = current.map { if (it.recordingKey == recordingKey) updated else it }
        if (!saveLocked(next)) {
            return@withLock SongFavoriteOperationResult(false, "更新收藏来源失败，请重试")
        }
        SongFavoriteOperationResult(true, "已切换到可用来源：${updated.title}", updated, changed = true)
    }

    /** 读取并归一化收藏快照；重复键按首次出现保留，按收藏时间倒序稳定排序。 */
    private suspend fun loadLocked(): List<FavoriteSongRecord> {
        cached?.let { return it }
        val raw = runCatching { storage.readText(fileName) }.getOrElse { error ->
            lastLoadErrorInternal = "读取收藏失败：${error.message ?: "未知错误"}"
            null
        }
        if (raw == null) {
            lastLoadErrorInternal = null
            return emptyList<FavoriteSongRecord>().also { cached = it }
        }
        val decoded = runCatching { Json.decodeFromString<List<FavoriteSongRecord>>(raw) }
        decoded.onFailure { error ->
            lastLoadErrorInternal = "收藏数据损坏，已只读保护：${error.message ?: "未知错误"}"
        }
        val normalized = decoded.getOrDefault(emptyList())
            .distinctBy { it.recordingKey }
            .sortedWith(compareByDescending<FavoriteSongRecord> { it.favoritedAtMillis }
                .thenBy { it.recordingKey })
        cached = normalized
        return normalized
    }

    /** 先落盘再更新内存缓存，确保写入失败不会伪造收藏成功。 */
    private suspend fun saveLocked(records: List<FavoriteSongRecord>): Boolean {
        val ok = runCatching {
            storage.writeTextAtomically(fileName, Json.encodeToString(records))
        }.isSuccess
        if (ok) {
            cached = records
            lastLoadErrorInternal = null
        } else {
            lastLoadErrorInternal = "保存收藏失败，请稍后重试"
        }
        return ok
    }

    private suspend fun favoriteLocked(
        track: MusicTrack,
        isPreview: Boolean,
    ): SongFavoriteOperationResult {
        val current = loadLocked()
        val identity = LibraryTrackIdentityResolver.ofTrack(track, isPreview)
        val now = clock()
        val association = sourceAssociationOf(identity.playbackResourceKey, track, isPreview)
        val existing = current.firstOrNull { it.recordingKey == identity.recordingKey }
        if (existing == null) {
            val created = FavoriteSongRecord(
                recordingKey = identity.recordingKey,
                playbackResourceKey = identity.playbackResourceKey,
                title = track.title,
                artists = track.artists,
                album = track.album,
                durationMs = track.durationMs,
                coverUrl = track.coverUrl,
                isPreview = isPreview,
                versionKinds = identity.versionKinds.map { it.name },
                sourceProviderId = track.providerId ?: track.source,
                sourceTrackId = track.originalId ?: track.id,
                sourceUri = track.toSharePayload()?.fuoUri,
                favoritedAtMillis = now,
                updatedAtMillis = now,
                sourceAssociations = listOf(association),
            )
            if (!saveLocked(listOf(created) + current)) {
                return SongFavoriteOperationResult(false, "收藏保存失败，请重试")
            }
            return SongFavoriteOperationResult(true, "已收藏：${created.title}", created, changed = true)
        }
        val preferNewResource = (existing.isPreview && !isPreview) ||
            existing.playbackResourceKey == identity.playbackResourceKey ||
            (existing.isPreview == isPreview &&
                existing.sourceProviderId == (track.providerId ?: track.source))
        val candidate = existing.copy(
            playbackResourceKey = if (preferNewResource) identity.playbackResourceKey else existing.playbackResourceKey,
            isPreview = if (preferNewResource) isPreview else existing.isPreview,
            sourceProviderId = if (preferNewResource) (track.providerId ?: track.source) else existing.sourceProviderId,
            sourceTrackId = if (preferNewResource) (track.originalId ?: track.id) else existing.sourceTrackId,
            sourceUri = if (preferNewResource) track.toSharePayload()?.fuoUri else existing.sourceUri,
            durationMs = existing.durationMs ?: track.durationMs,
            coverUrl = existing.coverUrl ?: track.coverUrl,
            sourceAssociations = (existing.sourceAssociations + association).distinct(),
        )
        // 同录音、同资源、同来源且无新增来源关联时完全幂等：不写盘、不刷新收藏时间。
        if (candidate == existing) {
            return SongFavoriteOperationResult(true, "已收藏：${existing.title}", existing, changed = false)
        }
        val updated = candidate.copy(updatedAtMillis = now)
        val next = current.map { if (it.recordingKey == updated.recordingKey) updated else it }
        if (!saveLocked(next)) {
            return SongFavoriteOperationResult(false, "收藏保存失败，请重试")
        }
        return SongFavoriteOperationResult(true, "已更新收藏来源：${updated.title}", updated, changed = true)
    }

    private suspend fun unfavoriteLocked(recordingKey: String): SongFavoriteOperationResult {
        val current = loadLocked()
        val removed = current.firstOrNull { it.recordingKey == recordingKey }
            ?: return SongFavoriteOperationResult(true, "未收藏该歌曲", changed = false)
        val next = current.filterNot { it.recordingKey == recordingKey }
        if (!saveLocked(next)) return SongFavoriteOperationResult(false, "取消收藏失败，请重试")
        return SongFavoriteOperationResult(true, "已取消收藏：${removed.title}", null, changed = true)
    }

    private fun sourceAssociationOf(resourceKey: String, track: MusicTrack, isPreview: Boolean): String =
        "${track.providerId ?: track.source}|${track.originalId ?: track.id}|preview=$isPreview|$resourceKey"
}

/** 歌曲收藏来源恢复：原来源不可用且无严格身份完整候选时明确提示，绝不删除收藏。 */
object SongFavoriteSourceRecovery {
    fun resolve(
        favorite: FavoriteSongRecord,
        sourceStillAvailable: Boolean,
        enabledProviderIds: Set<String>,
        candidates: List<MusicTrack>,
    ): SongFavoriteReplacement {
        if (sourceStillAvailable) {
            val original = candidates.firstOrNull { candidate ->
                (candidate.providerId ?: candidate.source) == favorite.sourceProviderId &&
                    (candidate.originalId ?: candidate.id) == favorite.sourceTrackId &&
                    !isPreviewCandidate(candidate)
            }
            if (original != null) return SongFavoriteReplacement.Available(original)
        }
        val strictMatch = candidates.firstOrNull { candidate ->
            val provider = candidate.providerId ?: candidate.source
            provider in enabledProviderIds &&
                !isPreviewCandidate(candidate) &&
                LibraryTrackIdentityResolver.ofTrack(candidate, isPreview = false).recordingKey == favorite.recordingKey
        }
        return if (strictMatch != null) {
            SongFavoriteReplacement.Available(strictMatch)
        } else {
            SongFavoriteReplacement.Unavailable("原音乐来源暂不可用，且未找到身份严格匹配的替代歌曲")
        }
    }

    private fun isPreviewCandidate(track: MusicTrack): Boolean =
        track.providerTags.any { it.contains("试听", ignoreCase = true) || it.equals("preview", ignoreCase = true) } ||
            (track.durationMs != null && track.durationMs!! in 1..60_000L &&
                track.title.contains("试听", ignoreCase = true))
}
