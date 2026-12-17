package org.feeluown.mobile

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DefaultProviderConfigurationTest {
    @Test
    fun freshInstallEnablesChineseMusicDiscoverySources() {
        assertEquals(
            setOf(
                "netease", "qqmusic", "bilibili", "modeb", "jamendo",
                "changqing-independent", "stellarwave-independent", "yuanli-independent",
            ),
            DEFAULT_ENABLED_PROVIDER_IDS,
        )
        assertTrue(DEFAULT_PROVIDER_ORDER_IDS.containsAll(DEFAULT_ENABLED_PROVIDER_IDS))
        assertTrue("ytmusic" in DEFAULT_PROVIDER_ORDER_IDS)
        assertTrue("ytmusic" !in DEFAULT_ENABLED_PROVIDER_IDS)
        assertTrue("nianxin-preview" !in DEFAULT_ENABLED_PROVIDER_IDS, "30 秒试听不是完整曲目，不默认启用")
    }

    @Test
    fun jamendoIsEnabledByDefaultForOutOfBoxUse() {
        assertTrue("jamendo" in DEFAULT_ENABLED_PROVIDER_IDS,
            "开放曲库应默认启用，家人安装后无需进设置页找开关")
        assertTrue(DEFAULT_ENABLED_PROVIDER_IDS.containsAll(PROVIDER_DEFAULTS_ADDED_IN_V1))
    }

    @Test
    fun k65VerifiedIndependentProvidersAreEnabledByDefault() {
        assertTrue(
            DEFAULT_ENABLED_PROVIDER_IDS.containsAll(PROVIDER_DEFAULTS_ADDED_IN_V2),
            "通过真实搜索 / URL 重取 / 音频响应验收的独立替代 Provider 必须开箱即用",
        )
        val orderIndex = DEFAULT_PROVIDER_ORDER_IDS.withIndex().associate { it.value to it.index }
        val expected = listOf("changqing-independent", "stellarwave-independent", "yuanli-independent")
        assertEquals(expected, expected.sortedBy { orderIndex[it] ?: Int.MAX_VALUE }, "默认搜索顺序必须稳定")
    }

    @Test
    fun defaultSettingsUseTheConfiguredProviderSet() {
        assertEquals(DEFAULT_ENABLED_PROVIDER_IDS, AppSettings().enabledProviderIds)
        assertEquals(DEFAULT_PROVIDER_ORDER_IDS, AppSettings().providerOrderIds)
    }
}
