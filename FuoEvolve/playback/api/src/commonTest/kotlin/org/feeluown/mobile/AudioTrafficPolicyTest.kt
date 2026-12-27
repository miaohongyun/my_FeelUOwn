package org.feeluown.mobile

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AudioTrafficPolicyTest {
    @Test
    fun losslessOptionHiddenWithoutVerifiedSupportAndDowngradedIfNoEvidence() {
        val hidden = UserQualityPreference.visibleOptions(hasVerifiedLosslessSupport = false)
        assertFalse(UserQualityPreference.Lossless in hidden)
        assertEquals(
            listOf(UserQualityPreference.Auto, UserQualityPreference.Standard, UserQualityPreference.High),
            hidden,
        )
        assertTrue(UserQualityPreference.Lossless in UserQualityPreference.visibleOptions(true))

        val downgraded = AudioQualitySelectionPolicy.resolvePolicy(
            preference = UserQualityPreference.Lossless,
            isCellular = false,
            trackHasVerifiedLosslessEvidence = false,
        )
        assertTrue(downgraded.losslessRequestedButDowngraded)
        assertEquals(AudioQualityPolicy.High, downgraded.policy)

        val verified = AudioQualitySelectionPolicy.resolvePolicy(
            preference = UserQualityPreference.Lossless,
            isCellular = false,
            trackHasVerifiedLosslessEvidence = true,
        )
        assertFalse(verified.losslessRequestedButDowngraded)
        assertEquals(AudioQualityPolicy.Highest, verified.policy)
    }

    @Test
    fun cellularLosslessEnhanceGateBlocksBackgroundFlacDownloadAndImmediateFallback() {
        val cellular = LosslessEnhanceTrafficGate.evaluate(
            enhanceEnabled = true,
            isLocalTrack = false,
            hasLocalVerifiedCache = false,
            prefetchWifiOnly = true,
            isCellular = true,
        )
        assertFalse(cellular.allowed)
        assertFalse(cellular.startsBackgroundDownload)

        // 本地缓存命中零流量可用，且不触发后台下载
        val cached = LosslessEnhanceTrafficGate.evaluate(true, false, true, true, true)
        assertTrue(cached.allowed)
        assertFalse(cached.startsBackgroundDownload)

        // Wi-Fi 下正常允许增强
        val wifi = LosslessEnhanceTrafficGate.evaluate(true, false, false, true, false)
        assertTrue(wifi.allowed)
        assertTrue(wifi.startsBackgroundDownload)

        // K6.25-B：默认 Wi-Fi 与移动网络音质策略均为高音质（320k 优先），不再默认拉 FLAC
        assertEquals(AudioQualityPolicy.High, DEFAULT_CELLULAR_AUDIO_QUALITY_POLICY)
        assertEquals(AudioQualityPolicy.High, DEFAULT_WIFI_AUDIO_QUALITY_POLICY)
        val autoCellular = AudioQualitySelectionPolicy.resolvePolicy(UserQualityPreference.Auto, isCellular = true)
        assertEquals(AudioQualityPolicy.High, autoCellular.policy)
    }

    @Test
    fun mobileTrafficPreloadBackgroundDownloadAndAutoNextRespectNetworkState() {
        assertFalse(AudioTrafficPolicyEvaluator.allowsPreload(isCellular = true, prefetchWifiOnly = true))
        assertTrue(AudioTrafficPolicyEvaluator.allowsPreload(isCellular = false, prefetchWifiOnly = true))
        assertFalse(AudioTrafficPolicyEvaluator.allowsBackgroundLosslessDownload(isCellular = true, wifiOnly = true))
        assertTrue(AudioTrafficPolicyEvaluator.allowsBackgroundLosslessDownload(isCellular = true, wifiOnly = false))

        assertTrue(AudioTrafficPolicyEvaluator.allowsAutoPlayNext(userAutoPlayNextEnabled = true, networkAvailable = true))
        assertFalse(AudioTrafficPolicyEvaluator.allowsAutoPlayNext(userAutoPlayNextEnabled = true, networkAvailable = false))
        assertFalse(AudioTrafficPolicyEvaluator.allowsAutoPlayNext(userAutoPlayNextEnabled = false, networkAvailable = true))

        assertEquals("约 30.0 MB", AudioTrafficPolicyEvaluator.estimatedTrafficLabel(30L * 1024 * 1024))
        assertTrue(AudioTrafficPolicyEvaluator.estimatedTrafficLabel(null).contains("Wi-Fi"))
    }

    @Test
    fun networkSwitchDegradesAndCancelsPrefetchAndLossRecoveryHoldsPosition() {
        // Wi-Fi → 移动网络：当前 Highest 降到 cellularPolicy（High），取消在途预载
        val toCellular = AudioTrafficPolicyEvaluator.evaluateNetworkTransition(
            previousIsCellular = false,
            currentIsCellular = true,
            networkAvailable = true,
            prefetchWifiOnly = true,
            isPrefetchInFlight = true,
            cellularPolicy = AudioQualityPolicy.High,
            currentQualityPolicy = AudioQualityPolicy.Highest,
        )
        assertTrue(NetworkTransitionAction.DOWNGRADE_TO_CELLULAR_POLICY in toCellular)
        assertTrue(NetworkTransitionAction.CANCEL_PREFETCH_AND_HIGH_DOWNLOAD in toCellular)

        // 移动网络 → Wi-Fi：允许恢复高音质
        val toWifi = AudioTrafficPolicyEvaluator.evaluateNetworkTransition(
            previousIsCellular = true,
            currentIsCellular = false,
            networkAvailable = true,
            prefetchWifiOnly = true,
            isPrefetchInFlight = false,
            cellularPolicy = AudioQualityPolicy.High,
            currentQualityPolicy = AudioQualityPolicy.High,
        )
        assertEquals(listOf(NetworkTransitionAction.ALLOW_HIGHER_QUALITY_ON_WIFI), toWifi)

        // 网络中断：保持当前播放位置等待恢复，不误推进队列
        val offline = AudioTrafficPolicyEvaluator.evaluateNetworkTransition(
            previousIsCellular = true,
            currentIsCellular = true,
            networkAvailable = false,
            prefetchWifiOnly = true,
            isPrefetchInFlight = true,
            cellularPolicy = AudioQualityPolicy.High,
            currentQualityPolicy = AudioQualityPolicy.High,
        )
        assertEquals(listOf(NetworkTransitionAction.HOLD_PLAYBACK_AND_WAIT_NETWORK), offline)

        // 音质切换保持进度
        val switchPlan = planQualitySwitchPosition(currentPositionMs = 45_600L, targetIsDifferentTrack = false)
        assertEquals(45_600L, switchPlan.preservePositionMs)
        assertTrue(switchPlan.shouldSeekAfterPrepare)
        val crossTrack = planQualitySwitchPosition(currentPositionMs = 45_600L, targetIsDifferentTrack = true)
        assertFalse(crossTrack.shouldSeekAfterPrepare)
    }

    @Test
    fun verifiedQualityProfileLabelAndDisplayLabelGateLossless() {
        val declared = AudioQualityProfile(
            tier = AudioQualityTier.Lossless,
            isLossless = true,
            evidence = AudioQualityEvidence.ProviderDeclared,
        )
        assertEquals("未验证", declared.displayLabel())
        assertEquals("未验证", declared.userFacingQualityLabel())
        assertFalse(declared.hasVerifiedLosslessEvidence)

        val verified = declared.copy(evidence = AudioQualityEvidence.ContainerVerified)
        assertEquals("SHQ", verified.displayLabel())
        assertEquals("无损", verified.userFacingQualityLabel())
        assertEquals("高品质", AudioQualityProfile(tier = AudioQualityTier.High).userFacingQualityLabel())
        assertEquals("普通音质", AudioQualityProfile(tier = AudioQualityTier.Standard).userFacingQualityLabel())
        assertEquals("未验证", AudioQualityProfile().userFacingQualityLabel())
    }
}
