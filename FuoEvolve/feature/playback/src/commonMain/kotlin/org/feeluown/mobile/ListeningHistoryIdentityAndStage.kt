package org.feeluown.mobile

/**
 * K6.22-D：播放历史阶段分级。
 *
 * 只依据已真实记录的证据推断，不把「点击播放」写成「成功听过」：
 * - 播放器位置只在读到音频流且解码渲染推进后才会增长，因此 playedMs > 0 可推出
 *   [STREAM_READ] 与 [DECODED]；
 * - 是否达到「有效播放」由历史记录既有 qualified 门槛（30s 或达标比例）判定；
 * - 未达门槛或失败/主动停止 remains distinct，不混同为完成。
 */
enum class ListeningPlaybackStage {
    CLICKED,
    PREPARED,
    STREAM_READ,
    DECODED,
    EFFECTIVE_PLAYBACK,
    COMPLETED,
    USER_STOPPED,
    FAILED,
}

/** 单条历史记录的可核实阶段证据，供 UI 区分「点过」与「听过」。 */
data class ListeningStageSignals(
    val clicked: Boolean,
    val prepared: Boolean,
    val streamRead: Boolean,
    val decoded: Boolean,
    val effectivePlayback: Boolean,
    val completed: Boolean,
    val userStopped: Boolean,
    val failed: Boolean,
)

/** 按统一录音键归并后的历史播放条目；保留原始 sessionKeys 供单条删除与回滚追溯。 */
data class MergedListeningHistory(
    val recordingKey: String,
    val title: String,
    val artists: String,
    val eventCount: Int,
    val qualifiedPlayCount: Int,
    val totalPlayedMs: Long,
    val lastPlayedAtMillis: Long,
    val sessionKeys: List<String>,
    val versionKinds: Set<String>,
    val previewOnly: Boolean,
)

/** 播放历史阶段分类与跨来源身份归并（纯逻辑，不改动原始事件表）。 */
object ListeningHistoryIdentityAndStage {
    private val recordingKeyPattern = Regex(""""recordingKey"\s*:\s*"([^"]+)"""")
    private val isPreviewPattern = Regex(""""isPreview"\s*:\s*(true|false)""")
    private val versionKindsPattern = Regex(""""versionKinds"\s*:\s*\[([^\]]*)]""")
    private val quotedTokenPattern = Regex(""""([^"]+)"""")

    /** 从历史快照 metadataJson 提取统一录音键；老记录缺失时按标题/歌手保守推导。 */
    fun recordingKeyOf(event: ListeningHistoryEvent): String {
        val fromMetadata = event.primaryResource.metadataJson
            ?.let { recordingKeyPattern.find(it)?.groupValues?.getOrNull(1) }
            ?.takeIf { it.startsWith("lib-rec-") }
        if (fromMetadata != null) return fromMetadata
        val title = event.primaryResource.title
        val artists = event.primaryResource.subtitle
        if (title.isBlank() || artists.isBlank()) {
            return LibraryTrackIdentityResolver.playbackResourceKeyFor(
                event.primaryResource.sourceId,
                event.primaryResource.sourceResourceId,
                isPreview = isPreviewOf(event),
            )
        }
        return LibraryTrackIdentityResolver.recordingKeyFor(
            title = title,
            artists = artists,
            album = null,
            providerId = event.primaryResource.sourceId,
            trackId = event.primaryResource.sourceResourceId,
        )
    }

    /** 从历史快照 metadataJson 读取试听标记；老记录按缺省完整曲目处理。 */
    fun isPreviewOf(event: ListeningHistoryEvent): Boolean =
        event.primaryResource.metadataJson
            ?.let { isPreviewPattern.find(it)?.groupValues?.getOrNull(1)?.equals("true", ignoreCase = true) }
            ?: false

    /** 从历史快照读取版本标签；Live/Remix 与录音室版本不得归并为同一条。 */
    fun versionKindsOf(event: ListeningHistoryEvent): Set<String> {
        val fromMetadata = event.primaryResource.metadataJson
            ?.let { versionKindsPattern.find(it)?.groupValues?.getOrNull(1) }
            ?.let { content -> quotedTokenPattern.findAll(content).map { it.groupValues[1] }.toSet() }
        if (!fromMetadata.isNullOrEmpty()) return fromMetadata
        return LibraryTrackIdentityResolver.resolve(
            title = event.primaryResource.title,
            artists = event.primaryResource.subtitle,
        ).versionKinds.map { it.name }.toSet()
    }

    /** 计算一条历史记录已确认的阶段证据集合。 */
    fun signalsOf(event: ListeningHistoryEvent): ListeningStageSignals {
        val played = event.playedMs > 0L
        val failed = event.completionReason == ListeningCompletionReason.Error
        val stopped = event.completionReason == ListeningCompletionReason.Stopped
        val completed = event.qualified && event.completionReason == ListeningCompletionReason.Ended
        return ListeningStageSignals(
            clicked = true,
            prepared = played || event.completionReason != null,
            streamRead = played || event.completionReason == ListeningCompletionReason.Error,
            decoded = played,
            effectivePlayback = event.qualified,
            completed = completed,
            userStopped = stopped,
            failed = failed,
        )
    }

    /** 取最高可确认播放阶段；点击但未播放出声绝不返回 COMPLETED/EFFECTIVE_PLAYBACK。 */
    fun stageOf(event: ListeningHistoryEvent): ListeningPlaybackStage = when {
        signalsOf(event).failed -> ListeningPlaybackStage.FAILED
        signalsOf(event).userStopped && event.playedMs <= 0L -> ListeningPlaybackStage.USER_STOPPED
        signalsOf(event).completed -> ListeningPlaybackStage.COMPLETED
        signalsOf(event).effectivePlayback -> ListeningPlaybackStage.EFFECTIVE_PLAYBACK
        signalsOf(event).decoded -> ListeningPlaybackStage.DECODED
        signalsOf(event).streamRead -> ListeningPlaybackStage.STREAM_READ
        signalsOf(event).prepared -> ListeningPlaybackStage.PREPARED
        else -> ListeningPlaybackStage.CLICKED
    }

    /** 按统一录音键归并跨来源播放历史，保留版本差异与全部原始 sessionKeys。 */
    fun mergeByRecording(events: List<ListeningHistoryEvent>): List<MergedListeningHistory> {
        val grouped = LinkedHashMap<String, MutableList<ListeningHistoryEvent>>()
        events.forEach { event ->
            grouped.getOrPut(recordingKeyOf(event)) { mutableListOf() } += event
        }
        return grouped.map { (key, group) ->
            MergedListeningHistory(
                recordingKey = key,
                title = group.maxByOrNull { it.startedAtMillis }?.primaryResource?.title.orEmpty(),
                artists = group.maxByOrNull { it.startedAtMillis }?.primaryResource?.subtitle.orEmpty(),
                eventCount = group.size,
                qualifiedPlayCount = group.count { it.qualified },
                totalPlayedMs = group.sumOf { it.playedMs },
                lastPlayedAtMillis = group.maxOf { it.startedAtMillis },
                sessionKeys = group.map { it.sessionKey },
                versionKinds = group.flatMap { versionKindsOf(it) }.toSet(),
                previewOnly = group.all(::isPreviewOf),
            )
        }.sortedByDescending { it.lastPlayedAtMillis }
    }
}
