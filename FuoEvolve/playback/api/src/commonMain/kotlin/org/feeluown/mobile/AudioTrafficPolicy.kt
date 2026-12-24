package org.feeluown.mobile

import kotlinx.serialization.Serializable

/** K6.22-J（12.1）普通用户可选音质偏好：自动 / 标准音质 / 高音质 / 无损。 */
@Serializable
enum class UserQualityPreference(val label: String) {
    Auto("自动"),
    Standard("标准音质"),
    High("高音质"),
    Lossless("无损");

    /** 映射到现有 AudioQualityPolicy（Auto 由网络策略决定，不在此映射）。 */
    fun toAudioQualityPolicy(): AudioQualityPolicy? = when (this) {
        Auto -> null
        Standard -> AudioQualityPolicy.Standard
        High -> AudioQualityPolicy.High
        Lossless -> AudioQualityPolicy.Highest
    }

    companion object {
        /** 仅在有可靠无损证据且真实支持时才展示「无损」选项。 */
        fun visibleOptions(hasVerifiedLosslessSupport: Boolean): List<UserQualityPreference> =
            if (hasVerifiedLosslessSupport) entries.toList() else entries.filter { it != Lossless }
    }
}

@Serializable
data class QualitySelectionDecision(
    val policy: AudioQualityPolicy,
    val losslessRequestedButDowngraded: Boolean = false,
    val userReasonLabel: String,
)

/** K6.22-J 用户音质选择与网络默认策略协调（不强制每首都有无损）。 */
object AudioQualitySelectionPolicy {
    fun resolvePolicy(
        preference: UserQualityPreference,
        isCellular: Boolean,
        wifiPolicy: AudioQualityPolicy = DEFAULT_WIFI_AUDIO_QUALITY_POLICY,
        cellularPolicy: AudioQualityPolicy = DEFAULT_CELLULAR_AUDIO_QUALITY_POLICY,
        trackHasVerifiedLosslessEvidence: Boolean = false,
    ): QualitySelectionDecision = when (preference) {
        UserQualityPreference.Auto -> QualitySelectionDecision(
            policy = if (isCellular) cellularPolicy else wifiPolicy,
            userReasonLabel = if (isCellular) "自动（移动网络）" else "自动（Wi-Fi）",
        )
        UserQualityPreference.Standard -> QualitySelectionDecision(
            policy = AudioQualityPolicy.Standard,
            userReasonLabel = UserQualityPreference.Standard.label,
        )
        UserQualityPreference.High -> QualitySelectionDecision(
            policy = AudioQualityPolicy.High,
            userReasonLabel = UserQualityPreference.High.label,
        )
        UserQualityPreference.Lossless -> if (trackHasVerifiedLosslessEvidence) {
            QualitySelectionDecision(
                policy = AudioQualityPolicy.Highest,
                userReasonLabel = UserQualityPreference.Lossless.label,
            )
        } else {
            QualitySelectionDecision(
                policy = AudioQualityPolicy.High,
                losslessRequestedButDowngraded = true,
                userReasonLabel = "无可靠无损证据，已用高音质",
            )
        }
    }
}

@Serializable
data class LosslessEnhanceGateResult(
    val allowed: Boolean,
    val startsBackgroundDownload: Boolean,
    val reason: String,
)

/**
 * K6.22-J（12.2）播放期无损增强流量门禁（纯函数，供 Android LosslessEnhancer 调用）。
 *
 * 核心修复：原 `enhanceForPlayback` 缓存未命中时不检查 `losslessPrefetchWifiOnly`，
 * 导致移动数据下后台下载整首 FLAC 并最多等待 10s。此处统一规则：
 * - 本地已校验缓存命中：零网络流量，直接允许（立即返回，不等后台下载）；
 * - 移动网络且启用仅 Wi-Fi 无损策略：拒绝发起增强会话与后台下载，立即回退原音源；
 * - Wi-Fi 或用户显式关闭 wifiOnly：允许增强。
 */
object LosslessEnhanceTrafficGate {
    fun evaluate(
        enhanceEnabled: Boolean,
        isLocalTrack: Boolean,
        hasLocalVerifiedCache: Boolean,
        prefetchWifiOnly: Boolean,
        isCellular: Boolean,
    ): LosslessEnhanceGateResult = when {
        !enhanceEnabled -> LosslessEnhanceGateResult(false, false, "无损增强已关闭")
        isLocalTrack -> LosslessEnhanceGateResult(false, false, "本地曲目无需无损增强")
        hasLocalVerifiedCache -> LosslessEnhanceGateResult(true, false, "命中本地无损缓存，零额外下载")
        prefetchWifiOnly && isCellular -> LosslessEnhanceGateResult(
            allowed = false,
            startsBackgroundDownload = false,
            reason = "移动网络仅 Wi-Fi 无损策略：跳过后台 FLAC 下载并立即使用原音源",
        )
        else -> LosslessEnhanceGateResult(true, true, "允许无损增强（网络策略允许后台校验下载）")
    }
}

@Serializable
enum class NetworkTransitionAction {
    KEEP_CURRENT,
    DOWNGRADE_TO_CELLULAR_POLICY,
    CANCEL_PREFETCH_AND_HIGH_DOWNLOAD,
    ALLOW_HIGHER_QUALITY_ON_WIFI,
    HOLD_PLAYBACK_AND_WAIT_NETWORK,
}

/**
 * K6.22-J（12.2、12.3）移动网络流量策略：高音质/预加载/自动下一首/后台下载/流量预估/网络切换。
 */
object AudioTrafficPolicyEvaluator {
    /**
     * 移动网络是否允许请求高规格（含无损/最高可用）：默认仅允许到 cellularPolicy 上限；
     * 只有用户在移动网络下显式选择高音质或无损才放行，后台增强仍受 LosslessEnhanceTrafficGate 约束。
     */
    fun allowsRequestedQualityOnNetwork(
        preference: UserQualityPreference,
        isCellular: Boolean,
        cellularPolicy: AudioQualityPolicy,
    ): Boolean {
        if (!isCellular) return true
        if (preference == UserQualityPreference.Standard) return true
        // 用户在移动网络显式选无损：允许其主动选择，但报告中明确流量风险；默认 Auto 走 cellularPolicy。
        if (preference == UserQualityPreference.Lossless || preference == UserQualityPreference.High) return true
        return cellularPolicy != AudioQualityPolicy.Low
    }

    /** 移动网络是否允许后台预加载下一首（默认移动网络仅 Wi-Fi 预加载开启时不允许）。 */
    fun allowsPreload(
        isCellular: Boolean,
        prefetchWifiOnly: Boolean,
        networkAvailable: Boolean = true,
    ): Boolean = networkAvailable && !(isCellular && prefetchWifiOnly)

    /** 后台无损大文件下载在移动网络下默认禁止（除非用户显式关闭 wifiOnly）。 */
    fun allowsBackgroundLosslessDownload(isCellular: Boolean, wifiOnly: Boolean): Boolean =
        !(isCellular && wifiOnly)

    /**
     * 自动播放下一首：流量策略本身不强制关闭连播，只在用户未开启自动下一首或网络不可用时禁止；
     * 连播切下一首的音质由网络策略决定。
     */
    fun allowsAutoPlayNext(userAutoPlayNextEnabled: Boolean, networkAvailable: Boolean): Boolean =
        userAutoPlayNextEnabled && networkAvailable

    /** 下载大小 / 预估流量展示文本（普通用户可读）。 */
    fun estimatedTrafficLabel(sizeBytes: Long?): String {
        val bytes = sizeBytes?.takeIf { it > 0 } ?: return "大小未知，建议 Wi-Fi 下下载"
        val mb = bytes.toDouble() / (1024.0 * 1024.0)
        return if (mb < 1.0) {
            "约 ${(bytes / 1024).coerceAtLeast(1)} KB"
        } else {
            val rounded = kotlin.math.round(mb * 10.0) / 10.0
            "约 $rounded MB"
        }
    }

    /** Wi-Fi 与移动网络状态变化、网络中断与恢复决策。 */
    fun evaluateNetworkTransition(
        previousIsCellular: Boolean?,
        currentIsCellular: Boolean,
        networkAvailable: Boolean,
        prefetchWifiOnly: Boolean,
        isPrefetchInFlight: Boolean,
        cellularPolicy: AudioQualityPolicy,
        currentQualityPolicy: AudioQualityPolicy,
    ): List<NetworkTransitionAction> {
        if (!networkAvailable) return listOf(NetworkTransitionAction.HOLD_PLAYBACK_AND_WAIT_NETWORK)
        val actions = linkedSetOf<NetworkTransitionAction>()
        val switchedToCellular = currentIsCellular && previousIsCellular != true
        if (switchedToCellular && cellularPolicy.rank() < currentQualityPolicy.rank()) {
            actions += NetworkTransitionAction.DOWNGRADE_TO_CELLULAR_POLICY
        }
        if (isPrefetchInFlight && !allowsPreload(currentIsCellular, prefetchWifiOnly, networkAvailable)) {
            actions += NetworkTransitionAction.CANCEL_PREFETCH_AND_HIGH_DOWNLOAD
        }
        if (!currentIsCellular && previousIsCellular == true) {
            actions += NetworkTransitionAction.ALLOW_HIGHER_QUALITY_ON_WIFI
        }
        if (actions.isEmpty()) actions += NetworkTransitionAction.KEEP_CURRENT
        return actions.toList()
    }

    private fun AudioQualityPolicy.rank(): Int = when (this) {
        AudioQualityPolicy.Low -> 1
        AudioQualityPolicy.Standard -> 2
        AudioQualityPolicy.High -> 3
        AudioQualityPolicy.Highest -> 4
    }
}

/** 12.3 音质切换保持播放进度的计划（纯数据与计算，防止重头播放）。 */
@Serializable
data class QualitySwitchPlan(
    val preservePositionMs: Long,
    val shouldSeekAfterPrepare: Boolean,
)

fun planQualitySwitchPosition(currentPositionMs: Long, targetIsDifferentTrack: Boolean): QualitySwitchPlan {
    val safePosition = currentPositionMs.coerceAtLeast(0L)
    return QualitySwitchPlan(
        preservePositionMs = safePosition,
        shouldSeekAfterPrepare = !targetIsDifferentTrack && safePosition > 0L,
    )
}
