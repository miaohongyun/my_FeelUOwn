package org.feeluown.mobile

import kotlinx.coroutines.flow.StateFlow

data class ReplacementCandidate(
    val track: MusicTrack,
    val score: Double,
)

data class ReplacementCandidateState(
    val trackId: String? = null,
    val candidates: List<ReplacementCandidate> = emptyList(),
    val isLoading: Boolean = false,
    val errorMessage: String? = null,
)

/**
 * A logical request for the platform playback runtime. The runtime, rather
 * than the UI controller, resolves provider media into a playable URL.
 *
 * [queueEntryId] identifies the concrete occurrence in the live queue. Multiple requests may
 * reference the same logical track id, so platform runtimes must not use `track.id` as queue identity.
 */
data class PlaybackRequest(
    val track: MusicTrack,
    val resolveTrack: MusicTrack = track,
    val queueEntryId: Long? = null,
    val requestedPartIndex: Int? = null,
    val unavailablePolicy: UnavailablePlaybackPolicy = DEFAULT_UNAVAILABLE_PLAYBACK_POLICY,
    val smartReplacementProviderIds: Set<String> = emptySet(),
    val smartReplacementMinScore: Double = DEFAULT_SMART_REPLACEMENT_MIN_SCORE,
    val smartReplacementUseOriginalMetadata: Boolean = true,
    val smartReplacementUseOriginalLyrics: Boolean = true,
    val resolveOnlySelectedReplacement: Boolean = false,
    /** K6.24-E：本次起播需排除的聚合后端/线路键（仅作用于当前请求）。 */
    val excludedBackendKeys: Set<String> = emptySet(),
    /** K6.24-E：本次起播需排除的跨源候选 track.id（仅作用于当前请求）。 */
    val excludedCandidateTrackIds: Set<String> = emptySet(),
    /** K6.24-E：起播期望位置（毫秒），0 表示从头播放。 */
    val startPositionMs: Long = 0L,
    /** K6.26-A：本次解析允许使用的墙钟预算上限（毫秒）；null 表示使用平台默认预算。 */
    val resolveBudgetMs: Long? = null,
)

/**
 * The current item plus its ordered look-ahead window. The first entry is
 * always the item that must start immediately.
 */
data class PlaybackPlan(
    val generation: Long,
    val requests: List<PlaybackRequest>,
    /** K6.26-A：本计划对应的列表循环模式，供内部解析引擎同步原生时间线与单曲循环策略。 */
    val repeatMode: RepeatMode = RepeatMode.QUEUE,
)

data class PlaybackState(
    val status: PlayerStatus = PlayerStatus.Idle,
    val currentTrack: MusicTrack? = null,
    val resolvedSource: ResolvedPlaybackSource? = null,
    val positionMs: Long = 0,
    val durationMs: Long = 0,
    val bufferedMs: Long = 0,
    val volume: Double = 1.0,
    val queue: List<MusicTrack> = emptyList(),
    val queueIndex: Int = -1,
    val playMode: PlayMode = PlayMode.ListLoop,
    val lyrics: String? = null,
    val lyricsAlignmentOffsetMs: Long = 0L,
    val audioQuality: String? = null,
    val audioFormatInfo: AudioFormatInfo? = null,
    val audioDecoderInfo: AudioDecoderInfo? = null,
    val playbackParts: List<PlaybackPart> = emptyList(),
    val currentPartIndex: Int = -1,
    val playbackGeneration: Long = 0,
    val playbackQueueEntryId: Long? = null,
    val errorMessage: String? = null,
    /** K6.24-E：结构化播放错误分类，用于同曲换线决策，避免仅靠文案猜测。 */
    val errorKind: PlaybackErrorKind? = null,
    val errorBackendId: String? = null,
    val errorUpstreamKey: String? = null,
    val errorLineAttemptKey: String? = null,
    /** 当前引擎活动线路实例键与后端 ID，供迟到回调匹配。 */
    val activeLineAttemptKey: String? = null,
    val activeBackendId: String? = null,
    /** K6.26-A：当状态为 Ended 时明确标识刚播完的队列项 ID，便于唯一推进发号方幂等裁决。 */
    val endedQueueEntryId: Long? = null,
    /**
     * K6.27-C1：后台预载已就绪（媒体源已解析但未进 ExoPlayer 时间线）的队列项 ID。
     * 供 Owner 在自然播完/无源跳过时判断下一首能否本地秒起。
     */
    val preloadReadyEntryIds: Set<Long> = emptySet(),
    /**
     * K6.27-C1：后台预载已判定失败的队列项 ID（单周期内重试上限内）。
     * 自动推进必须跳过这些项，避免切到必然失败的下一首。
     */
    val preloadFailedEntryIds: Set<Long> = emptySet(),
    /**
     * K6.28-A2：仅确定全池无源（NO_SOURCE）的预载失败队列项 ID，自然切歌时允许预跳过；
     * 瞬时 TIMEOUT / NETWORK 失败不在此集合，仍应获得试播机会。
     */
    val preloadSkippableEntryIds: Set<Long> = emptySet(),
)

data class PlaybackQueueSnapshot(
    val mainQueue: List<MusicTrack> = emptyList(),
    val originalMainQueue: List<MusicTrack> = emptyList(),
    val upNextQueue: List<MusicTrack> = emptyList(),
    val queueIndex: Int = -1,
    val shuffleEnabled: Boolean = false,
    val repeatMode: RepeatMode = RepeatMode.QUEUE,
    val isFmQueue: Boolean = false,
    val shuffleBeforeFm: Boolean? = null,
    val mainQueueEntryIds: List<Long> = emptyList(),
    val originalMainQueueEntryIds: List<Long> = emptyList(),
    val upNextQueueEntryIds: List<Long> = emptyList(),
    val queueEntrySequence: Long = 0L,
    /** Ephemeral hydration hint; never encoded into the durable v2 queue payload. */
    val restoredActiveQueueEntryId: Long? = null,
)

data class PlaybackQueueIdentitySnapshot(
    val mainQueueEntryIds: List<Long> = emptyList(),
    val originalMainQueueEntryIds: List<Long> = emptyList(),
    val upNextQueueEntryIds: List<Long> = emptyList(),
    val queueEntrySequence: Long = 0L,
)

fun PlaybackQueueSnapshot.toIdentitySnapshot(): PlaybackQueueIdentitySnapshot =
    PlaybackQueueIdentitySnapshot(
        mainQueueEntryIds = mainQueueEntryIds,
        originalMainQueueEntryIds = originalMainQueueEntryIds,
        upNextQueueEntryIds = upNextQueueEntryIds,
        queueEntrySequence = queueEntrySequence,
    )

fun PlaybackQueueSnapshot.withIdentitySnapshot(
    identity: PlaybackQueueIdentitySnapshot?,
): PlaybackQueueSnapshot = identity?.let { value ->
    copy(
        mainQueueEntryIds = value.mainQueueEntryIds,
        originalMainQueueEntryIds = value.originalMainQueueEntryIds,
        upNextQueueEntryIds = value.upNextQueueEntryIds,
        queueEntrySequence = value.queueEntrySequence,
    )
} ?: this

interface PlaybackQueueStore {
    suspend fun load(): PlaybackQueueSnapshot
    suspend fun save(snapshot: PlaybackQueueSnapshot)
}

object NoOpPlaybackQueueStore : PlaybackQueueStore {
    override suspend fun load(): PlaybackQueueSnapshot = PlaybackQueueSnapshot()

    override suspend fun save(snapshot: PlaybackQueueSnapshot) = Unit
}

/** Durable queue payload. Keep this format at v2 for backward compatibility. */
object PlaybackQueueCodec {
    private const val CURRENT_VERSION = "v2"

    fun encode(snapshot: PlaybackQueueSnapshot): String {
        return buildList {
            add(CURRENT_VERSION)
            add(
                listOf(
                    snapshot.queueIndex.toString(),
                    snapshot.shuffleEnabled.toString(),
                    snapshot.repeatMode.name,
                    snapshot.isFmQueue.toString(),
                    snapshot.shuffleBeforeFm?.toString().orEmpty(),
                ).joinToString("\t")
            )
            addTracks("main", snapshot.mainQueue)
            addTracks("original", snapshot.originalMainQueue)
            addTracks("upNext", snapshot.upNextQueue)
        }.joinToString("\n")
    }

    fun decode(raw: String): PlaybackQueueSnapshot {
        val lines = raw.lineSequence().filter { it.isNotBlank() }.toList()
        if (lines.isEmpty()) return PlaybackQueueSnapshot()

        val version = lines.first()
        val flags = lines.getOrNull(1)?.split("\t") ?: return PlaybackQueueSnapshot()

        val repeatMode = when (version) {
            "v1" -> {
                val boolValue = flags.getOrNull(2)?.toBooleanStrictOrNull() ?: true
                if (boolValue) RepeatMode.QUEUE else RepeatMode.OFF
            }
            CURRENT_VERSION -> {
                runCatching { RepeatMode.valueOf(flags.getOrNull(2) ?: "QUEUE") }
                    .getOrDefault(RepeatMode.QUEUE)
            }
            else -> RepeatMode.QUEUE
        }

        val tracksBySection = lines.drop(2)
            .mapNotNull { line ->
                val fields = line.split("\t")
                if (fields.size < 2 || fields[0] != "track") return@mapNotNull null
                decodeTrack(fields.drop(2))?.let { track -> fields[1] to track }
            }
            .groupBy({ it.first }, { it.second })
        return PlaybackQueueSnapshot(
            mainQueue = tracksBySection["main"].orEmpty(),
            originalMainQueue = tracksBySection["original"].orEmpty(),
            upNextQueue = tracksBySection["upNext"].orEmpty(),
            queueIndex = flags.getOrNull(0)?.toIntOrNull() ?: -1,
            shuffleEnabled = flags.getOrNull(1)?.toBooleanStrictOrNull() ?: false,
            repeatMode = repeatMode,
            isFmQueue = flags.getOrNull(3)?.toBooleanStrictOrNull() ?: false,
            shuffleBeforeFm = flags.getOrNull(4)?.takeIf { it.isNotBlank() }?.toBooleanStrictOrNull(),
        )
    }

    private fun MutableList<String>.addTracks(section: String, tracks: List<MusicTrack>) {
        tracks.forEach { track ->
            add((listOf("track", section) + encodeTrack(track)).joinToString("\t"))
        }
    }

    private fun encodeTrack(track: MusicTrack): List<String> = listOf(
        track.id,
        track.title,
        track.artists,
        track.album,
        track.source,
        track.sourceType.name,
        track.coverUrl.orEmpty(),
        track.durationMs?.toString().orEmpty(),
        track.localUri.orEmpty(),
        track.lyrics.orEmpty(),
        track.providerId.orEmpty(),
        track.providerName.orEmpty(),
        track.isSmartReplacement.toString(),
        track.originalTitle.orEmpty(),
        track.originalProviderName.orEmpty(),
        track.isUnavailable.toString(),
        track.artistItemId.orEmpty(),
        track.albumItemId.orEmpty(),
        track.originalCoverUrl.orEmpty(),
        track.replacementTitle.orEmpty(),
        track.replacementArtists.orEmpty(),
        track.replacementSource.orEmpty(),
        track.replacementProviderName.orEmpty(),
        track.replacementCoverUrl.orEmpty(),
        track.replacementStrategy.orEmpty(),
        track.replacementScore?.toString().orEmpty(),
        track.localDirectoryId.orEmpty(),
        track.originalId.orEmpty(),
        track.originalArtists.orEmpty(),
        track.originalAlbum.orEmpty(),
        track.originalSource.orEmpty(),
        track.replacementId.orEmpty(),
        track.replacementAlbum.orEmpty(),
    ).map(::escape)

    private fun decodeTrack(fields: List<String>): MusicTrack? {
        if (fields.size < 18) return null
        return runCatching {
            MusicTrack(
                id = unescape(fields[0]),
                title = unescape(fields[1]),
                artists = unescape(fields[2]),
                album = unescape(fields[3]),
                source = unescape(fields[4]),
                sourceType = TrackSourceType.valueOf(unescape(fields[5])),
                coverUrl = unescape(fields[6]).ifBlank { null },
                durationMs = unescape(fields[7]).toLongOrNull(),
                localUri = unescape(fields[8]).ifBlank { null },
                lyrics = unescape(fields[9]).ifBlank { null },
                providerId = unescape(fields[10]).ifBlank { null },
                providerName = unescape(fields[11]).ifBlank { null },
                isSmartReplacement = unescape(fields[12]).toBooleanStrictOrNull() ?: false,
                originalTitle = unescape(fields[13]).ifBlank { null },
                originalProviderName = unescape(fields[14]).ifBlank { null },
                originalCoverUrl = fields.unescapedOrNull(18),
                originalId = fields.unescapedOrNull(27),
                originalArtists = fields.unescapedOrNull(28),
                originalAlbum = fields.unescapedOrNull(29),
                originalSource = fields.unescapedOrNull(30),
                replacementId = fields.unescapedOrNull(31),
                replacementTitle = fields.unescapedOrNull(19),
                replacementArtists = fields.unescapedOrNull(20),
                replacementAlbum = fields.unescapedOrNull(32),
                replacementSource = fields.unescapedOrNull(21),
                replacementProviderName = fields.unescapedOrNull(22),
                replacementCoverUrl = fields.unescapedOrNull(23),
                replacementStrategy = fields.unescapedOrNull(24),
                replacementScore = fields.unescapedOrNull(25)?.toDoubleOrNull(),
                localDirectoryId = fields.unescapedOrNull(26),
                isUnavailable = unescape(fields[15]).toBooleanStrictOrNull() ?: false,
                artistItemId = unescape(fields[16]).ifBlank { null },
                albumItemId = unescape(fields[17]).ifBlank { null },
            )
        }.getOrNull()
    }

    private fun List<String>.unescapedOrNull(index: Int): String? {
        return getOrNull(index)?.let(::unescape)?.ifBlank { null }
    }

    private fun escape(value: String): String = buildString {
        value.forEach { char ->
            when (char) {
                '%' -> append("%25")
                '\t' -> append("%09")
                '\n' -> append("%0A")
                '\r' -> append("%0D")
                else -> append(char)
            }
        }
    }

    private fun unescape(value: String): String {
        val result = StringBuilder()
        var index = 0
        while (index < value.length) {
            if (value[index] == '%' && index + 2 < value.length) {
                when (value.substring(index + 1, index + 3)) {
                    "25" -> {
                        result.append('%')
                        index += 3
                    }
                    "09" -> {
                        result.append('\t')
                        index += 3
                    }
                    "0A" -> {
                        result.append('\n')
                        index += 3
                    }
                    "0D" -> {
                        result.append('\r')
                        index += 3
                    }
                    else -> {
                        result.append(value[index])
                        index += 1
                    }
                }
            } else {
                result.append(value[index])
                index += 1
            }
        }
        return result.toString()
    }
}

/** Separate sidecar for occurrence identity; the queue payload above remains byte-compatible v2. */
object PlaybackQueueIdentityCodec {
    private const val CURRENT_VERSION = "i1"

    fun encode(snapshot: PlaybackQueueIdentitySnapshot): String = buildList {
        add(CURRENT_VERSION)
        add(snapshot.queueEntrySequence.toString())
        addIds("main", snapshot.mainQueueEntryIds)
        addIds("original", snapshot.originalMainQueueEntryIds)
        addIds("upNext", snapshot.upNextQueueEntryIds)
    }.joinToString("\n")

    fun decode(raw: String): PlaybackQueueIdentitySnapshot? {
        val lines = raw.lineSequence().filter { it.isNotBlank() }.toList()
        if (lines.firstOrNull() != CURRENT_VERSION) return null
        val sequence = lines.getOrNull(1)?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
        val sections = lines.drop(2).mapNotNull { line ->
            val parts = line.split("\t", limit = 2)
            if (parts.size != 2) return@mapNotNull null
            parts[0] to parts[1]
                .split(',')
                .mapNotNull(String::toLongOrNull)
                .filter { it > 0L }
        }.toMap()
        return PlaybackQueueIdentitySnapshot(
            mainQueueEntryIds = sections["main"].orEmpty(),
            originalMainQueueEntryIds = sections["original"].orEmpty(),
            upNextQueueEntryIds = sections["upNext"].orEmpty(),
            queueEntrySequence = sequence,
        )
    }

    private fun MutableList<String>.addIds(section: String, ids: List<Long>) {
        add("$section\t${ids.joinToString(",")}")
    }
}

interface PlaybackEngine {
    val state: StateFlow<PlaybackState>

    /**
     * Whether [resume] can continue the current session without resolving and loading a new
     * media source. Persistent wrappers may expose a restored logical track before native media
     * has been recreated, so they must override this capability.
     */
    val hasEstablishedPlaybackSession: Boolean
        get() = state.value.currentTrack != null

    val resolvesResourcesInternally: Boolean
        get() = false
    fun prepareLoading(track: MusicTrack) = Unit
    fun play(track: MusicTrack, payload: PlaybackPayload)
    fun play(plan: PlaybackPlan) = Unit
    fun pause()
    fun resume()
    fun stop()
    fun seekTo(positionMs: Long)
    fun setVolume(volume: Double) = Unit
    fun setStopAfterCurrentTrack(enabled: Boolean) = Unit

    /**
     * 滚动更新当前曲之后的预载窗口（不重启当前曲）。
     * 默认空实现供非内部引擎与测试 FakeEngine 使用。
     */
    fun updateLookaheadPlan(plan: PlaybackPlan) = Unit

    /**
     * 即时同步列表循环模式到平台播放器（例如单曲循环切 REPEAT_MODE_ONE）。
     * 默认空实现供非 Android 引擎使用。
     */
    fun setRepeatMode(repeatMode: RepeatMode) = Unit
}
