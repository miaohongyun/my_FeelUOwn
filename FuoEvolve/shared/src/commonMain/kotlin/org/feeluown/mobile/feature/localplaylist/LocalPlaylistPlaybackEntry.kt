package org.feeluown.mobile

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 本地歌单播放入口（K6.23）：点击歌曲、播放整张歌单与后续自动切歌共用同一份来源解析结果。
 *
 * 在线条目进入播放队列前逐条调用 [LocalPlaylistIdentitySupport.resolveMissingSourceCandidate]：
 * - 原来源仍在用户启用集合内：播原曲目，不改歌单文件；
 * - 原来源不可用且存在严格候选：本次播放用候选并标注“正在使用替代线路”，不回写歌单文件；
 * - 找不到候选：不调用播放，展示函数返回的暂不可播原因，歌单条目原样保留。
 */
interface LocalPlaylistPlaybackEntry {
    /** 最近一次歌单播放解析的用户可见提示（暂不可播原因或替代线路提示）。 */
    val playbackMessage: StateFlow<String?>

    /** 点击歌单中的某一条目开始播放；点击条目暂不可播时不会调用播放。 */
    fun playTrack(
        playlist: LocalPlaylist,
        tracks: List<MusicTrack>,
        index: Int,
        context: PlaybackContextSnapshot? = null,
    )

    /** 播放整张歌单：逐条解析在线条目，暂不可播条目跳过并提示原因。 */
    fun playAll(
        playlist: LocalPlaylist,
        tracks: List<MusicTrack>,
        context: PlaybackContextSnapshot? = null,
    )

    fun clearPlaybackMessage()
}

private const val PLAYLIST_SOURCE_SEARCH_TIMEOUT_MS = 4_000L
private const val PLAYLIST_SINGLE_TRACK_BUDGET_MS = 6_000L
private const val PLAYLIST_ITEM_TOTAL_BUDGET_MS = 5_500L

private data class ResolvedPlaylistEntry(
    val originalTrack: MusicTrack,
    val resolution: LocalPlaylistSourceResolution?,
    val playableTrack: MusicTrack?,
)

/**
 * 歌单播放控制器：包装既有本地歌单 owner，并在真实播放入口执行来源失效严格重搜。
 *
 * 身份规则只调用 [LocalPlaylistIdentitySupport]，这里只负责把解析结果交给播放队列。
 */
internal class DefaultLocalPlaylistFeatureController(
    private val owner: LocalPlaylistFeatureOwner,
    private val scope: CoroutineScope,
    private val providers: () -> List<ProviderInfo>,
    private val enabledProviderIds: () -> Set<String>,
    private val providerSearch: ProviderSearchRepository?,
    private val playbackQueue: PlaybackQueueUiPort?,
) : LocalPlaylistFeatureController, LocalPlaylistFeatureOwner by owner {

    private val mutablePlaybackMessage = MutableStateFlow<String?>(null)
    override val playbackMessage: StateFlow<String?> = mutablePlaybackMessage.asStateFlow()
    private var playbackJob: Job? = null

    override fun open(playlist: LocalPlaylist) {
        clearPlaybackMessage()
        owner.open(playlist)
    }

    override fun close() {
        clearPlaybackMessage()
        owner.close()
    }

    override fun clearPlaybackMessage() {
        mutablePlaybackMessage.value = null
    }

    override fun playTrack(
        playlist: LocalPlaylist,
        tracks: List<MusicTrack>,
        index: Int,
        context: PlaybackContextSnapshot?,
    ) {
        if (tracks.isEmpty() || index !in tracks.indices) return
        launchPlayback(playlist, tracks, index, playAll = false, context = context)
    }

    override fun playAll(
        playlist: LocalPlaylist,
        tracks: List<MusicTrack>,
        context: PlaybackContextSnapshot?,
    ) {
        if (tracks.isEmpty()) return
        launchPlayback(playlist, tracks, index = 0, playAll = true, context = context)
    }

    private fun launchPlayback(
        playlist: LocalPlaylist,
        tracks: List<MusicTrack>,
        index: Int,
        playAll: Boolean,
        context: PlaybackContextSnapshot?,
    ) {
        playbackJob?.cancel()
        playbackJob = scope.launch {
            val queue = playbackQueue
            if (queue == null) {
                publishMessage("当前环境暂不支持播放本地歌单")
                return@launch
            }
            if (!playAll) {
                // K6.24-E（计划书 E.4 方案 2）：只对点击项立即解析起播，其余队列项保留原曲交由主播放链换线容错。
                // 点击第 1 首时第 50 首的慢搜索完全不发起、绝不阻塞起播。
                val clicked = resolveEntryWithBudget(tracks[index], timeoutMillis = PLAYLIST_SINGLE_TRACK_BUDGET_MS)
                val clickedReason = (clicked.resolution as? LocalPlaylistSourceResolution.TemporarilyUnplayable)?.reason
                if (clickedReason != null) {
                    publishMessage(clickedReason)
                    return@launch
                }
                val playableTracks = tracks.mapIndexed { itemIndex, track ->
                    if (itemIndex == index) clicked.playableTrack ?: track else track
                }
                if (clicked.resolution is LocalPlaylistSourceResolution.StrictCandidate) {
                    publishMessage(LOCAL_PLAYLIST_SUBSTITUTE_LABEL)
                } else {
                    clearPlaybackMessage()
                }
                if (context != null) {
                    queue.playPlaylistTracks(playableTracks, index, playlist.id, context)
                } else {
                    queue.playPlaylistTracks(playableTracks, index, playlist.id)
                }
                return@launch
            }

            // playAll：所有来源失效条目并发解析（单源 4s、单条目与整单总预算 6s），不再全表 for 串行搜索。
            val entries = resolveEntriesConcurrently(tracks)
            val playableTracks = entries.mapNotNull { it.playableTrack }
            if (playableTracks.isEmpty()) {
                val reason = entries.firstNotNullOfOrNull { entry ->
                    (entry.resolution as? LocalPlaylistSourceResolution.TemporarilyUnplayable)?.reason
                } ?: "歌单暂无可播放歌曲"
                publishMessage(reason)
                return@launch
            }
            val skipped = entries.filter { it.playableTrack == null }
            if (skipped.isNotEmpty()) {
                val first = skipped.first()
                val reason = (first.resolution as? LocalPlaylistSourceResolution.TemporarilyUnplayable)?.reason
                    ?: "暂不可播"
                publishMessage(
                    if (skipped.size == 1) {
                        "《${first.originalTrack.title}》暂不可播：$reason"
                    } else {
                        "已跳过 ${skipped.size} 首暂不可播歌曲：$reason"
                    },
                )
            } else {
                clearPlaybackMessage()
            }
            // 只把本次解析后的队列交给播放器；绝不改写歌单文件，写入替代 URI 必须等用户明确确认。
            if (context != null) {
                queue.playAllPlaylistTracks(playableTracks, playlist.id, context)
            } else {
                queue.playAllPlaylistTracks(playableTracks, playlist.id)
            }
        }
    }

    private suspend fun resolveEntryWithBudget(
        track: MusicTrack,
        timeoutMillis: Long,
    ): ResolvedPlaylistEntry = withTimeoutOrNull(timeoutMillis) {
        resolveEntry(track)
    } ?: unavailableTimeoutEntry(track)

    private suspend fun resolveEntriesConcurrently(tracks: List<MusicTrack>): List<ResolvedPlaylistEntry> {
        val enabled = enabledProviderIds()
        val availableProviderIds = providers().mapTo(mutableSetOf()) { it.providerId }
        return supervisorScope {
            tracks.map { track ->
                async {
                    withTimeoutOrNull(PLAYLIST_ITEM_TOTAL_BUDGET_MS) {
                        resolveEntry(track, enabled, availableProviderIds)
                    } ?: unavailableTimeoutEntry(track)
                }
            }.map { it.await() }
        }
    }

    private fun unavailableTimeoutEntry(track: MusicTrack): ResolvedPlaylistEntry {
        val reason = LocalPlaylistIdentitySupport.TEMPORARY_UNPLAYABLE_REASON
        return ResolvedPlaylistEntry(
            originalTrack = track,
            resolution = LocalPlaylistSourceResolution.TemporarilyUnplayable(reason),
            playableTrack = null,
        )
    }

    private suspend fun resolveEntry(
        track: MusicTrack,
        enabled: Set<String> = enabledProviderIds(),
        availableProviderIds: Set<String> = providers().mapTo(mutableSetOf()) { it.providerId },
    ): ResolvedPlaylistEntry {
        if (track.sourceType != TrackSourceType.Provider) {
            return ResolvedPlaylistEntry(track, null, track)
        }
        val item = track.toLocalPlaylistTrackForFeature()
        if (item == null) {
            val missingReason = LocalPlaylistIdentitySupport.resolveMissingSourceCandidate(
                item = LocalPlaylistTrack(
                    uri = track.id,
                    providerId = track.providerIdentity(),
                    identifier = track.id,
                    title = "",
                    artists = "",
                ),
                sourceStillAvailable = false,
                enabledProviderIds = enabled,
                candidates = emptyList(),
            )
            return ResolvedPlaylistEntry(track, missingReason, null)
        }
        val sourceStillAvailable = item.providerId in enabled && item.providerId in availableProviderIds
        if (sourceStillAvailable) {
            val resolution = LocalPlaylistIdentitySupport.resolveMissingSourceCandidate(
                item = item,
                sourceStillAvailable = true,
                enabledProviderIds = enabled,
                candidates = emptyList(),
            )
            return ResolvedPlaylistEntry(track, resolution, track)
        }
        val hasIdentity = !LocalPlaylistIdentitySupport.enrichTrack(item).recordingKey.isNullOrBlank()
        val candidates = if (hasIdentity) {
            searchCandidates(item, enabled, availableProviderIds)
        } else {
            emptyList()
        }
        return when (val resolution = LocalPlaylistIdentitySupport.resolveMissingSourceCandidate(
            item = item,
            sourceStillAvailable = false,
            enabledProviderIds = enabled,
            candidates = candidates,
        )) {
            is LocalPlaylistSourceResolution.StrictCandidate -> {
                val substitute = resolution.track.copy(
                    providerTags = (resolution.track.providerTags + LOCAL_PLAYLIST_SUBSTITUTE_TAG).distinct(),
                )
                ResolvedPlaylistEntry(track, resolution, substitute)
            }
            is LocalPlaylistSourceResolution.TemporarilyUnplayable ->
                ResolvedPlaylistEntry(track, resolution, null)
            is LocalPlaylistSourceResolution.OriginalAvailable ->
                ResolvedPlaylistEntry(track, resolution, track)
        }
    }

    /**
     * 只在用户启用且已注册的来源中重搜候选（含允许启用的中文聚合源，排除脚本与纯试听源）；
     * 各来源并发搜索且单源超时 4s，不临时打开任何未启用来源。
     */
    private suspend fun searchCandidates(
        item: LocalPlaylistTrack,
        enabledProviderIds: Set<String>,
        availableProviderIds: Set<String>,
    ): List<MusicTrack> {
        val search = providerSearch ?: return emptyList()
        val keyword = listOf(item.title.trim(), item.artists.trim())
            .filter { it.isNotBlank() }
            .joinToString(" ")
        if (keyword.isBlank()) return emptyList()
        val queryProviderIds = enabledProviderIds.filter { providerId ->
            providerId in availableProviderIds &&
                providerId !in LOCAL_PLAYLIST_SUBSTITUTE_EXCLUDED_PROVIDER_IDS
        }
        return supervisorScope {
            queryProviderIds.map { providerId ->
                async {
                    withTimeoutOrNull(PLAYLIST_SOURCE_SEARCH_TIMEOUT_MS) {
                        try {
                            search.search(keyword, providerId)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            emptyList()
                        }
                    }.orEmpty()
                }
            }.map { deferred -> deferred.await() }.flatten()
        }
    }

    private fun publishMessage(message: String) {
        mutablePlaybackMessage.value = message
    }
}
