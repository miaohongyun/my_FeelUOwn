package org.feeluown.mobile

internal const val MAX_AUTOMATIC_UNAVAILABLE_SKIPS = 5
internal const val SAME_TRACK_FAILOVER_BUDGET_MS = 20_000L
internal const val SAME_TRACK_MIN_REMAINING_MS = 2_500L
internal const val SAME_TRACK_RESOLVE_BUDGET_CAP_MS = 8_000L

/** 连续无源跳过上界后展示给用户的统一终止文案。 */
const val PLAYBACK_UNAVAILABLE_STOP_MESSAGE = "连续多首歌曲暂时无法播放，已停止自动跳转，请稍后再试或手动选择歌曲"

/** 单曲循环下本曲无源/不可用时的明确提示文案。 */
const val PLAYBACK_SINGLE_UNAVAILABLE_MESSAGE = "当前单曲暂时无法播放，请手动换歌或重试"

/**
 * K6.26-A：跨 `playRequestSerial` 保留的「无源/失败连跳」守卫。
 *
 * 只有两类事件允许清零连跳计数与已访问集合：
 * 1. 对应队列项真实进入 `PlayerStatus.Playing`（说明已成功起播出声，而不是 Loading 或新 Plan）；
 * 2. 用户在 App 内主动点播/切歌（`USER_SELECTION` / `PLAYLIST_REPLACE` / `SOURCE_SWITCH`）。
 */
internal class UnavailableAdvanceGuard {
    var consecutiveFailedAdvances: Int = 0
        private set

    val visitedQueueEntryIds: MutableSet<Long> = linkedSetOf()
    private val visitedFallbackKeys: MutableSet<String> = linkedSetOf()

    var sameTrackFailoverDeadlineMs: Long? = null
        private set
    var sameTrackEpisodeTrackId: String? = null
        private set
    val failedBackendKeysForTrack: MutableSet<String> = linkedSetOf()

    /** 返回（或开启）指定曲目的同曲换线 episode 截止墙钟时间。 */
    fun ensureSameTrackEpisode(trackId: String, nowMs: Long): Long {
        val existingDeadline = sameTrackFailoverDeadlineMs
        if (sameTrackEpisodeTrackId == trackId && existingDeadline != null) return existingDeadline
        val deadline = nowMs + SAME_TRACK_FAILOVER_BUDGET_MS
        sameTrackEpisodeTrackId = trackId
        sameTrackFailoverDeadlineMs = deadline
        failedBackendKeysForTrack.clear()
        return deadline
    }

    /** 计算同曲换线剩余墙钟预算；尚无 episode 时返回 null。 */
    fun remainingSameTrackBudgetMs(nowMs: Long): Long? {
        val deadline = sameTrackFailoverDeadlineMs ?: return null
        return (deadline - nowMs).coerceAtLeast(0L)
    }

    /** 当前曲目真实进入 Playing 时清零失败推进计数。 */
    fun onTrackPlaying() {
        resetFailureCounters()
    }

    /** 用户主动点播/切歌时清零失败推进计数。 */
    fun onUserInitiatedStart() {
        resetFailureCounters()
    }

    private fun resetFailureCounters() {
        consecutiveFailedAdvances = 0
        visitedQueueEntryIds.clear()
        visitedFallbackKeys.clear()
        sameTrackFailoverDeadlineMs = null
        sameTrackEpisodeTrackId = null
        failedBackendKeysForTrack.clear()
    }

    fun isVisited(entryId: Long?, fallbackKey: String): Boolean =
        (entryId != null && entryId in visitedQueueEntryIds) || fallbackKey in visitedFallbackKeys

    fun recordFailedAdvance(entryId: Long?, fallbackKey: String) {
        markVisited(entryId, fallbackKey)
        consecutiveFailedAdvances += 1
    }

    fun markVisited(entryId: Long?, fallbackKey: String) {
        if (entryId != null) visitedQueueEntryIds.add(entryId)
        visitedFallbackKeys.add(fallbackKey)
    }

    companion object {
        /** 无 `queueEntryId` 时的兜底访问键。 */
        fun fallbackKey(trackId: String, occurrenceIndex: Int): String = "$trackId@$occurrenceIndex"
    }
}
