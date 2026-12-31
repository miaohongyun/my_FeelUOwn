package org.feeluown.mobile

import kotlinx.coroutines.TimeoutCancellationException

/**
 * K6.25-C 预加载失败隔离与「无源下一首」有限连跳纯状态机。
 *
 * 从 Android Service 中剥离，便于 JVM 单测确定性覆盖：
 * - 预加载失败绝不写 `pendingPreloadError`，当前首保持 Playing，不会被下一首的解析失败污染；
 * - 切到下一首时才执行受限预算重解析，仍无源时按「单次自动连跳上限」有限跳过，
 *   单曲循环不连跳，达到上限发布清晰结束状态，不死循环；
 * - 失败分类全部基于结构化错误类型（[PlaybackErrorKind.NO_SOURCE] / [TIMEOUT] / [PARSING]），
 *   不再依赖只匹配英文的 `media not found` 文案。
 */
class NextTrackRecoveryPolicy(
    private val maxConsecutiveSkips: Int = 5,
) {
    private var consecutiveSkips: Int = 0

    /** 用户手动点播/切歌时重置连跳计数。 */
    fun resetOnManualPlay() {
        consecutiveSkips = 0
    }

    /** 解析阶段失败的结构化分类（显式识别 TimeoutCancellationException 与类型化超时异常）。 */
    fun classifyResolveFailure(throwable: Throwable): PlaybackErrorKind {
        val chain = generateSequence(throwable) { it.cause }.toList()
        // K6.29-A1：结构化来源失败优先于文案猜测，避免限流/用户关源被误判成 PARSING 或 NO_SOURCE。
        val structured = chain.firstNotNullOfOrNull { it as? PlaybackSourceResolveException }
        if (structured != null) return structured.toPlaybackErrorKind()
        val budgetExceeded = chain.firstNotNullOfOrNull { it as? CrossProviderPlaybackFailure }
        if (budgetExceeded != null && budgetExceeded.overallBudgetExceeded) {
            return budgetExceeded.toPlaybackErrorKind()
        }
        val messages = chain.mapNotNull { it.message }
        val joined = messages.joinToString(" ").lowercase()
        val explicitTimeout = chain.any { it is TimeoutCancellationException || it is PlaybackResolveTimeoutException }
        return when {
            explicitTimeout || joined.contains("超时") || joined.contains("timeout") -> PlaybackErrorKind.TIMEOUT
            // K6.28-B2：后端冷却中暂不可用属于「当前无源」，不得按网络超时进入 20s 同曲空转。
            joined.contains("冷却中") ||
                chain.any { it is CrossProviderPlaybackFailure } ||
                joined.contains("候选全部失败") ||
                joined.contains("没有可播放的来源") ||
                joined.contains("没有可用来源") ||
                joined.contains("无可用音源") ||
                joined.contains("无可用来源") ||
                joined.contains("no source") ||
                joined.contains("media not found") -> PlaybackErrorKind.NO_SOURCE
            else -> PlaybackErrorKind.PARSING
        }
    }

    /** 预加载失败只做内部记录，绝不向当前首发布 Error。 */
    fun preloadFailureOutcome(throwable: Throwable): PreloadFailureOutcome = PreloadFailureOutcome(
        kind = classifyResolveFailure(throwable),
        shouldPublishCurrentTrackError = false,
    )

    /** 用户可见的解析阶段错误文案，不暴露域名、API、Provider 名或后端 ID。 */
    fun userFacingResolveError(throwable: Throwable): String = when (classifyResolveFailure(throwable)) {
        PlaybackErrorKind.TIMEOUT -> "网络不佳，换线仍未成功"
        PlaybackErrorKind.NO_SOURCE -> "这首歌暂时没有可播放的来源"
        PlaybackErrorKind.RATE_LIMITED -> "当前线路请求较忙，稍后自动重试或切下一首"
        else -> "音频资源加载失败，请稍后重试"
    }

    /**
     * 当前首播完、自动切下一首且下一首无源时的决策。
     *
     * [hasMoreTracks] 表示队列里在当前位置之后还有可继续尝试的曲目。
     */
    fun decideAtEndOfTrack(
        isRepeatSingle: Boolean,
        hasMoreTracks: Boolean,
        failureKind: PlaybackErrorKind,
    ): NextTrackEndDecision {
        if (isRepeatSingle) return NextTrackEndDecision.HoldNoSource
        val recoverable = failureKind == PlaybackErrorKind.NO_SOURCE ||
            failureKind == PlaybackErrorKind.TIMEOUT ||
            failureKind == PlaybackErrorKind.RATE_LIMITED ||
            failureKind == PlaybackErrorKind.PARSING
        if (!recoverable) return NextTrackEndDecision.StopWithError("音频资源加载失败，请稍后重试")
        if (!hasMoreTracks || consecutiveSkips >= maxConsecutiveSkips) {
            return NextTrackEndDecision.StopWithError("这首歌暂时没有可播放的来源")
        }
        consecutiveSkips += 1
        return NextTrackEndDecision.SkipToNext(
            consecutiveSkips = consecutiveSkips,
            userMessage = "已跳过暂时无法播放的歌曲",
        )
    }
}

data class PreloadFailureOutcome(
    val kind: PlaybackErrorKind,
    val shouldPublishCurrentTrackError: Boolean,
)

sealed interface NextTrackEndDecision {
    /** 单曲循环下无源：不连跳，停留在当前曲无源提示。 */
    data object HoldNoSource : NextTrackEndDecision

    /** 有限连跳：跳过当前无源曲目，尝试队列中更靠后的一首。 */
    data class SkipToNext(
        val consecutiveSkips: Int,
        val userMessage: String,
    ) : NextTrackEndDecision

    /** 达到连跳上限或队列耗尽：发布清晰结束状态，不卡死。 */
    data class StopWithError(val userMessage: String) : NextTrackEndDecision
}
