package org.feeluown.mobile

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * K6.24-E 错误分类与同曲换线决策测试。
 *
 * 覆盖：403/超时/网络/解码优先同曲换线而非跳下一首；换线预算耗尽后非单曲循环推进队列、单曲循环停留错误态；
 * 用户主动暂停与迟到错误回调不抢歌；Skip 策略保留跳歌；本地文件不替换在线。
 */
class PlaybackErrorClassificationTest {

    @Test
    fun classifiesHttpTimeoutNetworkDecodeAndPreviewErrors() {
        assertEquals(PlaybackErrorKind.ADDRESS_EXPIRED, classifyPlaybackError("音频资源暂时无法访问", "HTTP_403"))
        assertEquals(PlaybackErrorKind.ADDRESS_EXPIRED, classifyPlaybackError("HTTP 401 Unauthorized", "HTTP_401"))
        assertEquals(PlaybackErrorKind.HTTP_ERROR, classifyPlaybackError("HTTP 500 error", "HTTP_500"))
        assertEquals(PlaybackErrorKind.TIMEOUT, classifyPlaybackError("音频加载超时，请稍后重试", "CONNECT_TIMEOUT"))
        assertEquals(PlaybackErrorKind.NETWORK, classifyPlaybackError("网络连接失败，请检查网络后重试", "IO_NETWORK"))
        assertEquals(PlaybackErrorKind.DECODE, classifyPlaybackError("音频格式暂时无法播放", "DECODER_INIT_FAILED"))
        assertEquals(PlaybackErrorKind.PARSING, classifyPlaybackError("解析失败", "PARSING_CONTAINER_UNSUPPORTED"))
        assertEquals(PlaybackErrorKind.RIGHTS_OR_PREVIEW, classifyPlaybackError("该歌曲仅支持试听 30 秒"))
    }

    @Test
    fun noSourceKeywordsWinOverGenericNetworkWording() {
        assertEquals(PlaybackErrorKind.NO_SOURCE, classifyPlaybackError("网络原因导致无可用音源，请稍后再试"))
        assertEquals(PlaybackErrorKind.NO_SOURCE, classifyPlaybackError("网络波动，当前歌曲没有可播放的来源"))
        assertEquals(PlaybackErrorKind.TIMEOUT, classifyPlaybackError(null, "CONNECT_TIMEOUT"))
        assertEquals(PlaybackErrorKind.TIMEOUT, ChainedThrowable("outer", PlaybackResolveTimeoutException("解析超时")).toPlaybackErrorKind())
    }

    /** 跨端可用的带 cause 异常（Kotlin/Native 无 Throwable.initCause）。 */
    private class ChainedThrowable(message: String, override val cause: Throwable) : Exception(message)

    @Test
    fun expiredLinkAndTimeoutRetrySameTrackInsteadOfAdvancingQueue() {
        listOf(PlaybackErrorKind.ADDRESS_EXPIRED, PlaybackErrorKind.TIMEOUT, PlaybackErrorKind.NETWORK).forEach { kind ->
            val action = decideSameTrackSwitch(
                SameTrackSwitchDecisionInput(
                    policy = UnavailablePlaybackPolicy.SmartReplace,
                    errorKind = kind,
                    alreadyRetriedCount = 0,
                    isLocalOrDownloaded = false,
                    activeTrackId = "t1",
                    failedTrackId = "t1",
                    isRepeatSingle = true, // 单曲循环下也应允许同曲换线而不是卡死或跳走
                ),
            )
            assertEquals(SameTrackSwitchAction.RETRY_SAME_TRACK, action)
        }
    }

    @Test
    fun exhaustedSwitchBudgetAdvancesQueueUnlessSingleRepeat() {
        val action = decideSameTrackSwitch(
            SameTrackSwitchDecisionInput(
                policy = UnavailablePlaybackPolicy.SmartReplace,
                errorKind = PlaybackErrorKind.ADDRESS_EXPIRED,
                alreadyRetriedCount = 4,
                maxRetries = 4,
                isLocalOrDownloaded = false,
                activeTrackId = "t1",
                failedTrackId = "t1",
            ),
        )
        assertEquals(SameTrackSwitchAction.ADVANCE_QUEUE, action)
        val singleRepeat = decideSameTrackSwitch(
            SameTrackSwitchDecisionInput(
                policy = UnavailablePlaybackPolicy.SmartReplace,
                errorKind = PlaybackErrorKind.ADDRESS_EXPIRED,
                alreadyRetriedCount = 4,
                maxRetries = 4,
                isLocalOrDownloaded = false,
                activeTrackId = "t1",
                failedTrackId = "t1",
                isRepeatSingle = true,
            ),
        )
        assertEquals(SameTrackSwitchAction.HOLD_ERROR, singleRepeat)
    }

    @Test
    fun userPauseAndLateErrorCallbackNeverStealPlayback() {
        val paused = decideSameTrackSwitch(
            SameTrackSwitchDecisionInput(
                policy = UnavailablePlaybackPolicy.SmartReplace,
                errorKind = PlaybackErrorKind.ADDRESS_EXPIRED,
                alreadyRetriedCount = 0,
                isLocalOrDownloaded = false,
                activeTrackId = "t1",
                failedTrackId = "t1",
                isUserControlledPause = true,
            ),
        )
        assertEquals(SameTrackSwitchAction.HOLD_ERROR, paused)

        val staleCallback = decideSameTrackSwitch(
            SameTrackSwitchDecisionInput(
                policy = UnavailablePlaybackPolicy.SmartReplace,
                errorKind = PlaybackErrorKind.NETWORK,
                alreadyRetriedCount = 0,
                isLocalOrDownloaded = false,
                activeTrackId = "new-track",
                failedTrackId = "old-track",
            ),
        )
        assertEquals(SameTrackSwitchAction.HOLD_ERROR, staleCallback)
    }

    @Test
    fun skipPolicyStillAdvancesAndLocalFileNeverGoesOnline() {
        assertEquals(
            SameTrackSwitchAction.ADVANCE_QUEUE,
            decideSameTrackSwitch(
                SameTrackSwitchDecisionInput(
                    policy = UnavailablePlaybackPolicy.Skip,
                    errorKind = PlaybackErrorKind.NETWORK,
                    alreadyRetriedCount = 0,
                    isLocalOrDownloaded = false,
                    activeTrackId = "t1",
                    failedTrackId = "t1",
                ),
            ),
        )
        assertEquals(
            SameTrackSwitchAction.HOLD_ERROR,
            decideSameTrackSwitch(
                SameTrackSwitchDecisionInput(
                    policy = UnavailablePlaybackPolicy.SmartReplace,
                    errorKind = PlaybackErrorKind.ADDRESS_EXPIRED,
                    alreadyRetriedCount = 0,
                    isLocalOrDownloaded = true,
                    activeTrackId = "local1",
                    failedTrackId = "local1",
                ),
            ),
        )
    }
}
