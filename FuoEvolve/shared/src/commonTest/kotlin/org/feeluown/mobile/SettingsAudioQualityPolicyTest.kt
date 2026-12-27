package org.feeluown.mobile

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class SettingsAudioQualityPolicyTest {
    @Test
    fun freshInstallDefaultsToHighOnWifiAndCellular() {
        // K6.25-B：新装零配置默认 320k 优先（High），不再默认请求稳定性较差的 flac 档。
        assertEquals(AudioQualityPolicy.High, AppSettings().wifiAudioQualityPolicy)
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
