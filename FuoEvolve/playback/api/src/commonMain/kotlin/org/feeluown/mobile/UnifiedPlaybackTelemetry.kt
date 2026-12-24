package org.feeluown.mobile

import kotlinx.serialization.Serializable

/** K6.22-I（11.2）统一播放状态；与底层播放器 PlayerStatus 解耦，覆盖搜索/解析/缓冲阶段。 */
@Serializable
enum class UnifiedPlaybackStage {
    IDLE,
    SEARCHING,
    RESOLVING,
    PREPARING,
    BUFFERING,
    PLAYING,
    PAUSED,
    COMPLETED,
    FAILED,
    STOPPED,
}

/**
 * K6.22-I（11.3）结构化播放错误码。
 * [userMessage] 面向普通用户且不含 URL/token/状态码原文；[diagnosticCode] 供开发诊断。
 */
@Serializable
enum class PlaybackErrorCode(val userMessage: String) {
    SEARCH_EMPTY("未找到匹配的歌曲，可尝试更换关键词"),
    IDENTITY_MISMATCH("找到的内容与目标歌曲版本不一致，未自动替换"),
    LICENSE_REJECTED("当前来源的授权范围不允许播放这首歌曲"),
    URL_RESOLVE_FAILED("暂时无法获取播放地址，可切换其他来源重试"),
    HTTP_FORBIDDEN("播放地址访问被拒绝，链接可能已过期"),
    HTTP_NOT_FOUND("对应的音频文件已不存在"),
    HTTP_RATE_LIMITED("当前来源请求过于频繁，请稍后再试"),
    NETWORK_TIMEOUT("网络响应超时，请检查网络连接"),
    NETWORK_UNAVAILABLE("网络连接不可用，请检查网络设置"),
    INVALID_MEDIA("音频内容无效或并非完整歌曲"),
    DECODER_ERROR("当前音频编码暂时无法解码"),
    PLAYER_ERROR("播放器运行异常，可尝试切换来源"),
    OUTPUT_UNAVAILABLE("音频输出设备不可用，请检查耳机或蓝牙连接"),
    USER_CANCELLED("已取消播放");

    /** 结构化诊断码（不含敏感参数）。 */
    val diagnosticCode: String get() = name
}

@Serializable
data class PlaybackErrorInfo(
    val code: PlaybackErrorCode,
    val userMessage: String = code.userMessage,
    val diagnosticCode: String = code.diagnosticCode,
)

/** 状态迁移记录：只记录状态与结构化错误码，不存播放 URL。 */
@Serializable
data class PlaybackStageTransition(
    val from: UnifiedPlaybackStage,
    val to: UnifiedPlaybackStage,
    val atMillis: Long,
    val errorCode: PlaybackErrorCode? = null,
)

@Serializable
data class PlaybackTelemetrySnapshot(
    val stage: UnifiedPlaybackStage,
    val lastError: PlaybackErrorInfo? = null,
    val transitions: List<PlaybackStageTransition> = emptyList(),
)

/**
 * K6.22-I 统一播放遥测状态机。
 *
 * 统一各 Provider / 播放内核的播放状态与错误口径；非法阶段跳转会收敛到合法路径，
 * 保证 UI、历史记录与播放统计读取同一事实来源。
 */
class UnifiedPlaybackTelemetry(
    private val clock: () -> Long = { 0L },
) {
    private var currentStage: UnifiedPlaybackStage = UnifiedPlaybackStage.IDLE
    private var lastError: PlaybackErrorInfo? = null
    private val transitions = mutableListOf<PlaybackStageTransition>()

    fun snapshot(): PlaybackTelemetrySnapshot = PlaybackTelemetrySnapshot(
        stage = currentStage,
        lastError = lastError,
        transitions = transitions.toList(),
    )

    fun onSearchStarted() {
        transitionTo(UnifiedPlaybackStage.SEARCHING)
    }

    fun onSearchCompleted(hasCandidates: Boolean) {
        if (!hasCandidates) fail(PlaybackErrorCode.SEARCH_EMPTY) else transitionTo(UnifiedPlaybackStage.RESOLVING)
    }

    fun onResolveStarted() {
        transitionTo(UnifiedPlaybackStage.RESOLVING)
    }

    /** 拿到可播放地址只进入 PREPARING，绝不直接标记 PLAYING。 */
    fun onUrlResolved() {
        transitionTo(UnifiedPlaybackStage.PREPARING)
    }

    fun onBuffering() {
        if (currentStage == UnifiedPlaybackStage.PLAYING || currentStage == UnifiedPlaybackStage.PREPARING) {
            transitionTo(UnifiedPlaybackStage.BUFFERING)
        }
    }

    fun onPlayerStatus(status: PlayerStatus) {
        when (status) {
            PlayerStatus.Idle -> if (currentStage != UnifiedPlaybackStage.SEARCHING) {
                transitionTo(UnifiedPlaybackStage.IDLE)
            }
            PlayerStatus.Loading -> if (currentStage !in setOf(
                    UnifiedPlaybackStage.RESOLVING,
                    UnifiedPlaybackStage.SEARCHING,
                )
            ) {
                transitionTo(UnifiedPlaybackStage.PREPARING)
            }
            PlayerStatus.Playing -> transitionTo(UnifiedPlaybackStage.PLAYING)
            PlayerStatus.Paused -> transitionTo(UnifiedPlaybackStage.PAUSED)
            PlayerStatus.Error -> fail(PlaybackErrorCode.PLAYER_ERROR)
            PlayerStatus.Ended -> transitionTo(UnifiedPlaybackStage.COMPLETED)
        }
    }

    fun fail(code: PlaybackErrorCode) {
        lastError = PlaybackErrorInfo(code)
        transitionTo(UnifiedPlaybackStage.FAILED, code)
    }

    fun failHttp(httpStatusCode: Int?) {
        fail(httpStatusToPlaybackErrorCode(httpStatusCode))
    }

    fun stopByUser() {
        lastError = PlaybackErrorInfo(PlaybackErrorCode.USER_CANCELLED)
        transitionTo(UnifiedPlaybackStage.STOPPED, PlaybackErrorCode.USER_CANCELLED)
    }

    fun resetToIdle() {
        lastError = null
        transitionTo(UnifiedPlaybackStage.IDLE)
    }

    private fun transitionTo(target: UnifiedPlaybackStage, errorCode: PlaybackErrorCode? = null) {
        val from = currentStage
        if (from != target || errorCode != null) {
            transitions += PlaybackStageTransition(from, target, clock(), errorCode)
        }
        currentStage = target
    }
}

/** 将 HTTP 状态码映射为统一错误码；不得把 200 当播放成功证据。 */
fun httpStatusToPlaybackErrorCode(httpStatusCode: Int?): PlaybackErrorCode = when (httpStatusCode) {
    403, 401 -> PlaybackErrorCode.HTTP_FORBIDDEN
    404, 410 -> PlaybackErrorCode.HTTP_NOT_FOUND
    429 -> PlaybackErrorCode.HTTP_RATE_LIMITED
    in 500..599 -> PlaybackErrorCode.NETWORK_UNAVAILABLE
    else -> PlaybackErrorCode.URL_RESOLVE_FAILED
}

/** 既有 UnifiedPlaybackRouter 失败类型到统一错误码的映射。 */
fun PlaybackRouteFailureKind.toPlaybackErrorCode(): PlaybackErrorCode = when (this) {
    PlaybackRouteFailureKind.ADDRESS_EXPIRED,
    PlaybackRouteFailureKind.UNAVAILABLE,
    PlaybackRouteFailureKind.NO_RESOLVER,
    PlaybackRouteFailureKind.CAPABILITY_MISSING,
    PlaybackRouteFailureKind.SKIPPED_DUPLICATE,
    -> PlaybackErrorCode.URL_RESOLVE_FAILED

    PlaybackRouteFailureKind.NETWORK_FAILURE,
    PlaybackRouteFailureKind.SOURCE_UNHEALTHY,
    -> PlaybackErrorCode.NETWORK_UNAVAILABLE

    PlaybackRouteFailureKind.TIMEOUT -> PlaybackErrorCode.NETWORK_TIMEOUT
    PlaybackRouteFailureKind.DECODE_FAILURE -> PlaybackErrorCode.DECODER_ERROR
    PlaybackRouteFailureKind.RIGHTS_REJECTED,
    PlaybackRouteFailureKind.LOGIN_REQUIRED,
    PlaybackRouteFailureKind.MEMBERSHIP_REQUIRED,
    PlaybackRouteFailureKind.REGION_UNSUPPORTED,
    -> PlaybackErrorCode.LICENSE_REJECTED

    PlaybackRouteFailureKind.PREVIEW_NOT_FULL_TRACK,
    PlaybackRouteFailureKind.VERSION_MISMATCH,
    -> PlaybackErrorCode.IDENTITY_MISMATCH

    PlaybackRouteFailureKind.SOURCE_DISABLED -> PlaybackErrorCode.URL_RESOLVE_FAILED
}

/** 路由门禁拦截原因（用于诊断与测试断言，不向普通用户直接展示内部术语）。 */
enum class PlaybackRouteGuardBlock {
    PROVIDER_DISABLED_BY_USER,
    LICENSE_OR_RIGHTS_REJECTED,
    IDENTITY_MISMATCH,
    PREVIEW_NOT_FULL_TRACK,
    ADDRESS_INVALID,
    SOURCE_UNHEALTHY,
    CURRENT_ROUTE_NOT_FAILED_YET,
}

/**
 * K6.22-I（11.4）线路切换顺序与门禁纯校验器。
 *
 * 切换顺序严格遵循：用户启用范围 → 来源合法性/播放许可 → 歌曲身份严格匹配与完整曲目 →
 * 当前线路播放资格 → 来源健康状态 → 且仅在当前线路播放失败后考虑下一线路（首次选路除外）。
 * 来源健康检查通过绝不跳过许可与身份校验；用户主动关闭的来源不能被自动重新启用。
 */
object PlaybackRouteSwitchGuard {
    fun checkCandidate(
        candidate: PlaybackRouteCandidate,
        request: PlaybackRouteRequest,
        isInitialAttempt: Boolean,
        previousRouteFailed: Boolean,
        licenseAllowed: Boolean = true,
        isSourceHealthy: Boolean = true,
    ): PlaybackRouteGuardBlock? {
        // 1. 用户明确启用的来源范围
        val enabledIds = request.enabledProviderIds
        if (enabledIds != null && candidate.candidate.providerId !in enabledIds) {
            return PlaybackRouteGuardBlock.PROVIDER_DISABLED_BY_USER
        }
        // 2. 来源合法性准入（许可拒绝永远优先于健康状态）
        if (!licenseAllowed || !candidate.loginSatisfied || !candidate.membershipSatisfied ||
            !candidate.regionAllowed || !candidate.candidate.capability.canResolvePlayback
        ) {
            return PlaybackRouteGuardBlock.LICENSE_OR_RIGHTS_REJECTED
        }
        // 3. 歌曲身份严格匹配与完整曲目
        val matchStatus = RecordingIdentityMatcher.compare(
            request.target,
            RecordingIdentityMatcher.identityOf(candidate.candidate),
        ).status
        if (matchStatus != RecordingMatchStatus.SAME_RECORDING &&
            matchStatus != RecordingMatchStatus.LIKELY_SAME_RECORDING
        ) {
            return PlaybackRouteGuardBlock.IDENTITY_MISMATCH
        }
        if (!candidate.candidate.isFullTrack || candidate.candidate.source.isPreview) {
            return PlaybackRouteGuardBlock.PREVIEW_NOT_FULL_TRACK
        }
        // 4. 当前线路播放资格（地址有效）
        if (!candidate.addressValid) {
            return PlaybackRouteGuardBlock.ADDRESS_INVALID
        }
        // 5. 来源健康状态（健康通过也不能跳过前面的许可与身份门禁）
        if (!isSourceHealthy) {
            return PlaybackRouteGuardBlock.SOURCE_UNHEALTHY
        }
        // 6. 线路切换仅在失败后（首次选路除外）
        if (!isInitialAttempt && !previousRouteFailed) {
            return PlaybackRouteGuardBlock.CURRENT_ROUTE_NOT_FAILED_YET
        }
        return null
    }
}

/** K6.22-I（11.5）真实播放成功证据级别：播放器播放验证不等于设备输出验证。 */
@Serializable
enum class PlaybackSuccessLevel {
    UNVERIFIED,
    PLAYER_PLAYBACK_VERIFIED,
    DEVICE_OUTPUT_VERIFIED,
}

/** 11.5 评估输入信号：由播放器内核事件与真实读流计数喂入。 */
@Serializable
data class PlaybackSuccessSignals(
    val enteredPlayingState: Boolean,
    val mediaBytesReadObserved: Boolean,
    val continuousPlayedMs: Long,
    val minimumEffectivePlayMs: Long = 3_000L,
    val decoderOrPlayerFailedImmediately: Boolean = false,
    val deviceAudioOutputConfirmed: Boolean = false,
    val cancelledByUser: Boolean = false,
)

@Serializable
data class PlaybackSuccessAssessment(
    val level: PlaybackSuccessLevel,
    val isPlayerPlaybackVerified: Boolean,
    val isDeviceOutputVerified: Boolean,
    val notes: List<String>,
)

/** 11.5 真实播放成功判定纯函数。 */
object PlaybackSuccessEvaluator {
    fun evaluate(signals: PlaybackSuccessSignals): PlaybackSuccessAssessment {
        val minMs = signals.minimumEffectivePlayMs.coerceAtLeast(0L)
        val playerVerified = signals.enteredPlayingState &&
            signals.mediaBytesReadObserved &&
            signals.continuousPlayedMs >= minMs &&
            !signals.decoderOrPlayerFailedImmediately &&
            !signals.cancelledByUser
        val notes = buildList {
            if (!signals.enteredPlayingState) add("未进入 PLAYING")
            if (!signals.mediaBytesReadObserved) add("未观测到实际媒体字节读取")
            if (signals.continuousPlayedMs < minMs) add("持续播放未达有效阈值(${signals.continuousPlayedMs}ms < ${minMs}ms)")
            if (signals.decoderOrPlayerFailedImmediately) add("发生解码或播放器立即错误")
            if (signals.cancelledByUser) add("用户主动取消")
            if (!signals.deviceAudioOutputConfirmed) add("无真实设备音频输出证据")
        }
        val level = when {
            playerVerified && signals.deviceAudioOutputConfirmed -> PlaybackSuccessLevel.DEVICE_OUTPUT_VERIFIED
            playerVerified -> PlaybackSuccessLevel.PLAYER_PLAYBACK_VERIFIED
            else -> PlaybackSuccessLevel.UNVERIFIED
        }
        return PlaybackSuccessAssessment(
            level = level,
            isPlayerPlaybackVerified = playerVerified,
            isDeviceOutputVerified = level == PlaybackSuccessLevel.DEVICE_OUTPUT_VERIFIED,
            notes = notes,
        )
    }
}
