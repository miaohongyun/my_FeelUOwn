package org.feeluown.mobile

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException

/**
 * K6.24-E 播放器错误结构化分类。
 *
 * 把 Media3 PlaybackException 与解析异常映射为稳定枚举，避免上层只靠中文文案字符串猜测原因，
 * 从而准确决定「同曲换线重试」还是「按用户策略跳过」。
 */
enum class PlaybackErrorKind {
    /** 地址过期 / HTTP 403 / 401 / 签名失效。 */
    ADDRESS_EXPIRED,

    /** 其它 HTTP 错误（404、5xx 等）。 */
    HTTP_ERROR,

    /** 连接或读取超时。 */
    TIMEOUT,

    /** 网络连接失败 / IO 中断。 */
    NETWORK,

    /** 音频解码失败（codec 不支持或数据损坏）。 */
    DECODE,

    /** 容器/播放列表解析失败或格式不支持（如 HLS 不兼容）。 */
    PARSING,

    /** 试听片段、会员/版权明确不可播或版权不可用（同曲换线也不应伪造播放）。 */
    RIGHTS_OR_PREVIEW,

    /** K6.25-C：解析阶段候选全部为空/无可用来源，重跑 4 轮同曲换线无意义。 */
    NO_SOURCE,

    /** K6.29-A1：全局限流；同一批后端都在限流时同曲换线只是重复撞墙。 */
    RATE_LIMITED,

    UNKNOWN,
}

/** 是否属于「优先尝试同曲换线，而不是立刻推进队列下一首」的可恢复播放错误。 */
fun PlaybackErrorKind.prefersSameTrackSwitch(): Boolean = when (this) {
    PlaybackErrorKind.ADDRESS_EXPIRED,
    PlaybackErrorKind.HTTP_ERROR,
    PlaybackErrorKind.TIMEOUT,
    PlaybackErrorKind.NETWORK,
    PlaybackErrorKind.DECODE,
    PlaybackErrorKind.PARSING,
    PlaybackErrorKind.UNKNOWN,
    -> true
    PlaybackErrorKind.RIGHTS_OR_PREVIEW,
    PlaybackErrorKind.NO_SOURCE,
    PlaybackErrorKind.RATE_LIMITED,
    -> false
}

/** 根据 Media3 errorCodeName 与用户可读错误文案做确定性分类（不含 URL、不含凭据）。 */
fun classifyPlaybackError(errorMessage: String?, errorCodeName: String? = null): PlaybackErrorKind {
    val code = errorCodeName.orEmpty().uppercase()
    val msg = errorMessage.orEmpty().lowercase()
    if (code.contains("HTTP_DATA_SOURCE_RESPONSE_CODE") || code.contains("HTTP_403") ||
        code.contains("401") || code.contains("403") || msg.contains("403") || msg.contains("401") ||
        msg.contains("expired") || msg.contains("链接失效") || msg.contains("地址失效") || msg.contains("地址过期")
    ) {
        if (code.contains("403") || code.contains("401") || msg.contains("403") || msg.contains("401") ||
            msg.contains("expired") || msg.contains("失效") || msg.contains("过期")
        ) return PlaybackErrorKind.ADDRESS_EXPIRED
        return PlaybackErrorKind.HTTP_ERROR
    }
    // K6.26-A：无源关键词必须先于通用「网络/timeout」匹配，避免「网络原因导致无可用音源」被误判为 NETWORK。
    if (msg.contains("没有可播放的来源") || msg.contains("没有可用来源") ||
        msg.contains("无可用音源") || msg.contains("无可用来源") || msg.contains("暂时无法播放的来源") ||
        msg.contains("候选全部失败") || msg.contains("no source") || msg.contains("no playable") ||
        msg.contains("no available source") || msg.contains("media not found")
    ) {
        return PlaybackErrorKind.NO_SOURCE
    }
    if (code.contains("TIMEOUT") || msg.contains("timeout") || msg.contains("超时")) return PlaybackErrorKind.TIMEOUT
    if (code.contains("NETWORK") || code.contains("DATA_SOURCE_IO") || msg.contains("network") ||
        msg.contains("网络") || msg.contains("io error")
    ) return PlaybackErrorKind.NETWORK
    if (code.contains("DECODER") || code.contains("DECOD") || msg.contains("decoding") ||
        msg.contains("解码") || msg.contains("格式暂时无法播放")
    ) return PlaybackErrorKind.DECODE
    if (code.contains("PARSING") || code.contains("UNSUPPORTED") || msg.contains("parse") ||
        msg.contains("解析失败") || msg.contains("不支持")
    ) return PlaybackErrorKind.PARSING
    if (msg.contains("试听") || msg.contains("preview") || msg.contains("会员") || msg.contains("版权")) {
        return PlaybackErrorKind.RIGHTS_OR_PREVIEW
    }
    if (msg.contains("http")) return PlaybackErrorKind.HTTP_ERROR
    return PlaybackErrorKind.UNKNOWN
}

/** 同曲换线决策输入：全部来自已持久化或引擎状态，纯函数便于确定性测试。 */
data class SameTrackSwitchDecisionInput(
    val policy: UnavailablePlaybackPolicy,
    val errorKind: PlaybackErrorKind,
    /** 本次起播以来该曲目已触发的同曲换线次数。 */
    val alreadyRetriedCount: Int,
    /** 单次逻辑曲目最大同曲换线次数（防坏源之间无限循环）。 */
    val maxRetries: Int = 2,
    val isLocalOrDownloaded: Boolean,
    /** 当前正在播放（队列里 active）的曲目 id 与本次失败曲目 id。 */
    val activeTrackId: String?,
    val failedTrackId: String,
    val isRepeatSingle: Boolean = false,
    val isUserControlledPause: Boolean = false,
    /** K6.29-A1：自动连播推进时下一首可能走不同平台 ID 与未冷却后端，避免同曲空转重试。 */
    val isAutoAdvance: Boolean = false,
)

enum class SameTrackSwitchAction {
    /** 立即对同一逻辑曲目发起跨源换线重试，不推进队列。 */
    RETRY_SAME_TRACK,

    /** 用户策略为 Skip 且不可换线时，按既有语义推进队列下一首。 */
    ADVANCE_QUEUE,

    /** 停留在当前曲目可重试错误态，绝不把整条歌单误跳光。 */
    HOLD_ERROR,
}

/**
 * 纯函数：引擎播放失败后的同曲换线/推进决策。
 *
 * 规则：
 * 1. 用户主动暂停、或当前 active 曲目已不是失败曲目（旧错误回调迟到）→ HOLD_ERROR（不抢歌、不切歌）；
 * 2. 本地/下载文件绝不自动替换为在线曲目 → 按用户策略 HOLD_ERROR 或 ADVANCE_QUEUE；
 * 3. SmartReplace 策略下，非试听/版权错误且未超次数上限 → RETRY_SAME_TRACK（优先换线而非跳歌）；
 * 4. 换线额度耗尽后：单曲循环停留当前错误态（HOLD_ERROR），普通列表返回 ADVANCE_QUEUE
 *    （由 FeatureOwner 复核队列可播数 >1 后推进下一首，队列仅 1 首时仍停留错误态不循环）；
 * 5. Skip 策略明确按用户意愿跳过（ADVANCE_QUEUE），单曲循环保持不连跳（HOLD_ERROR）。
 */
fun decideSameTrackSwitch(input: SameTrackSwitchDecisionInput): SameTrackSwitchAction {
    if (input.isUserControlledPause) return SameTrackSwitchAction.HOLD_ERROR
    if (input.activeTrackId != null && input.activeTrackId != input.failedTrackId) {
        return SameTrackSwitchAction.HOLD_ERROR
    }
    if (input.policy == UnavailablePlaybackPolicy.Skip) {
        if (input.isLocalOrDownloaded || input.errorKind == PlaybackErrorKind.RIGHTS_OR_PREVIEW) {
            return if (input.isRepeatSingle) SameTrackSwitchAction.HOLD_ERROR else SameTrackSwitchAction.ADVANCE_QUEUE
        }
        if (input.isRepeatSingle) return SameTrackSwitchAction.HOLD_ERROR
        return SameTrackSwitchAction.ADVANCE_QUEUE
    }
    if (input.policy != UnavailablePlaybackPolicy.SmartReplace) return SameTrackSwitchAction.HOLD_ERROR
    if (input.isLocalOrDownloaded || input.errorKind == PlaybackErrorKind.RIGHTS_OR_PREVIEW) {
        return SameTrackSwitchAction.HOLD_ERROR
    }
    // K6.29-A1：限流与自动连播的超时/网络失败直接推进队列，不先卡在同曲重试上耗尽预算。
    if (input.errorKind == PlaybackErrorKind.RATE_LIMITED ||
        (input.isAutoAdvance && input.errorKind in setOf(
            PlaybackErrorKind.TIMEOUT, PlaybackErrorKind.NETWORK, PlaybackErrorKind.HTTP_ERROR,
        ))
    ) {
        return if (input.isRepeatSingle) SameTrackSwitchAction.HOLD_ERROR else SameTrackSwitchAction.ADVANCE_QUEUE
    }
    if (input.errorKind.prefersSameTrackSwitch() && input.alreadyRetriedCount < input.maxRetries.coerceAtLeast(1)) {
        return SameTrackSwitchAction.RETRY_SAME_TRACK
    }
    // 换线额度耗尽：单曲循环保持停留；普通列表交由 FeatureOwner 复核队列后推进下一首（队列仅 1 首仍停留）。
    return if (input.isRepeatSingle) SameTrackSwitchAction.HOLD_ERROR else SameTrackSwitchAction.ADVANCE_QUEUE
}

/** 供 FeatureOwner 按分类结果修正原「仅 media not found 才换线」的门槛判断。 */
fun shouldRecoverEngineErrorByKind(policy: UnavailablePlaybackPolicy, errorKind: PlaybackErrorKind): Boolean {
    if (policy == UnavailablePlaybackPolicy.Skip) return true
    if (policy == UnavailablePlaybackPolicy.SmartReplace) return errorKind.prefersSameTrackSwitch()
    return false
}

/** K6.26-A：带明确类型与错误分类的解析超时异常，替代拼接中文超时文案猜测。 */
class PlaybackResolveTimeoutException(message: String) : Exception(message)

/** 将异常对象（含异常链）归类为结构化 [PlaybackErrorKind]，优先识别结构化来源失败。 */
fun Throwable.toPlaybackErrorKind(): PlaybackErrorKind {
    var current: Throwable? = this
    // K6.29-A1：先全链扫描结构化来源失败，避免被外层 CrossProviderPlaybackFailure 塌缩成 NO_SOURCE。
    while (current != null) {
        if (current is PlaybackSourceResolveException) {
            return when (current.reasonKind) {
                PlaybackSourceFailureKind.NO_SOURCE -> PlaybackErrorKind.NO_SOURCE
                PlaybackSourceFailureKind.SOURCE_TRANSIENT -> PlaybackErrorKind.TIMEOUT
                PlaybackSourceFailureKind.RATE_LIMITED -> PlaybackErrorKind.RATE_LIMITED
                PlaybackSourceFailureKind.USER_DISABLED_SOURCE -> PlaybackErrorKind.NO_SOURCE
            }
        }
        current = current.cause
    }
    current = this
    while (current != null) {
        if (current is PlaybackResolveTimeoutException || current is TimeoutCancellationException) {
            return PlaybackErrorKind.TIMEOUT
        }
        if (current is CrossProviderPlaybackFailure) {
            return if (current.overallBudgetExceeded &&
                current.attempts.any { it.outcome == PlaybackFailoverAttemptOutcome.EXCEPTION }
            ) {
                PlaybackErrorKind.TIMEOUT
            } else {
                PlaybackErrorKind.NO_SOURCE
            }
        }
        current = current.cause
    }
    return classifyPlaybackError(message)
}

/** 忽略非取消异常的轻量包装（测试 fake 抛错不吞取消）。 */
internal inline fun <T> runCatchingNonCancellation(block: () -> T): Result<T> =
    try {
        Result.success(block())
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Throwable) {
        Result.failure(error)
    }
