package org.feeluown.mobile

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class SettingsAudioQualityPolicyTest {
    @Test
    fun freshInstallDefaultsToHighestOnWifiAndHighOnCellular() {
        assertEquals(AudioQualityPolicy.Highest, AppSettings().wifiAudioQualityPolicy)
        // K6.22-J（12.2）：移动网络默认使用高音质而非「最高可用」，避免默认拉取无损消耗大流量。
        assertEquals(AudioQualityPolicy.High, AppSettings().cellularAudioQualityPolicy)
    }

    @Test
    fun savedWifiAndCellularPoliciesAreAppliedTogether() = runTest {
        val settings = AppSettings(
            wifiAudioQualityPolicy = AudioQualityPolicy.Highest,
            cellularAudioQualityPolicy = AudioQualityPolicy.Low,
        )
        var applied: Pair<AudioQualityPolicy, AudioQualityPolicy>? = null

        applySavedAudioQualityPolicies(
            loadSettings = { settings },
            applyPolicies = { wifi, cellular -> applied = wifi to cellular },
        )

        assertEquals(AudioQualityPolicy.Highest to AudioQualityPolicy.Low, applied)
    }
}
