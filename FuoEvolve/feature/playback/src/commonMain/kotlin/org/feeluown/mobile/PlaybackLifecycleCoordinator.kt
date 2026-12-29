package org.feeluown.mobile

internal enum class PlaybackEndAction {
    None,
    CompleteSleepTimer,
    AutoAdvance,
}

internal interface PlaybackEndSleepTimer {
    fun onTrackChanged(trackId: String?)
    fun shouldCompleteEndOfTrack(trackId: String, isFinalPlaybackPart: Boolean): Boolean
    fun completeEndOfTrack()
}

/**
 * Owns the state machine that turns engine Playing/Ended transitions into either sleep-timer
 * completion or queue auto-advance. The caller publishes the engine snapshot first, then executes
 * the returned action, preserving the existing playback-state ordering without keeping lifecycle
 * policy in the app controller.
 */
internal class PlaybackLifecycleCoordinator(
    private val sleepTimer: PlaybackEndSleepTimer,
    private val fallbackPlaybackParts: () -> List<PlaybackPart>,
    private val fallbackCurrentPartIndex: () -> Int,
    private val autoAdvance: () -> Unit,
) {
    private var lastEndedTrackId: String? = null
    private var autoAdvanceEligibleTrackId: String? = null

    fun evaluate(
        engineState: PlaybackState,
        currentQueueTrackId: String?,
        isRepeatSingle: Boolean = engineState.playMode == PlayMode.SingleLoop,
        currentQueueEntryId: Long? = null,
    ): PlaybackEndAction {
        sleepTimer.onTrackChanged(currentQueueTrackId)
        return when (engineState.status) {
            PlayerStatus.Playing -> {
                autoAdvanceEligibleTrackId = currentQueueTrackId ?: engineState.currentTrack?.id
                lastEndedTrackId = null
                PlaybackEndAction.None
            }
            // 防御性分支：单曲循环正常应由原生 REPEAT_MODE_ONE 循环不发 Ended；
            // 若仍收到 Ended，autoAdvance 内部 queueOwner.next() 只会重播当前曲，绝不跳别的歌。
            PlayerStatus.Ended -> evaluateEnded(engineState, currentQueueTrackId, isRepeatSingle, currentQueueEntryId)
            else -> {
                lastEndedTrackId = null
                PlaybackEndAction.None
            }
        }
    }

    /** 守卫停止自动推进时清空自动推进资格，避免迟到的重复 Ended 再次触发连跳。 */
    fun clearAutoAdvanceEligibility() {
        autoAdvanceEligibleTrackId = null
    }

    fun execute(action: PlaybackEndAction) {
        when (action) {
            PlaybackEndAction.None -> Unit
            PlaybackEndAction.CompleteSleepTimer -> sleepTimer.completeEndOfTrack()
            PlaybackEndAction.AutoAdvance -> autoAdvance()
        }
    }

    private fun evaluateEnded(
        engineState: PlaybackState,
        currentQueueTrackId: String?,
        @Suppress("UNUSED_PARAMETER") isRepeatSingle: Boolean,
        currentQueueEntryId: Long? = null,
    ): PlaybackEndAction {
        // K6.28-A4：迟到的 Ended（标识仍是旧队列项）不得推进当前队列。
        val endedEntryId = engineState.endedQueueEntryId
        if (endedEntryId != null && currentQueueEntryId != null && endedEntryId != currentQueueEntryId) {
            return PlaybackEndAction.None
        }
        val endedTrackId = currentQueueTrackId ?: return PlaybackEndAction.None
        if (
            endedTrackId != autoAdvanceEligibleTrackId ||
            endedTrackId == lastEndedTrackId
        ) {
            return PlaybackEndAction.None
        }
        autoAdvanceEligibleTrackId = null
        lastEndedTrackId = endedTrackId
        val activeParts = engineState.playbackParts.ifEmpty(fallbackPlaybackParts)
        val activePartIndex = engineState.currentPartIndex
            .takeIf { it >= 0 }
            ?: fallbackCurrentPartIndex()
        val isFinalPlaybackPart = activeParts.isEmpty() ||
            activePartIndex !in activeParts.indices ||
            activePartIndex >= activeParts.lastIndex
        return if (
            sleepTimer.shouldCompleteEndOfTrack(
                trackId = endedTrackId,
                isFinalPlaybackPart = isFinalPlaybackPart,
            )
        ) {
            PlaybackEndAction.CompleteSleepTimer
        } else {
            PlaybackEndAction.AutoAdvance
        }
    }
}
