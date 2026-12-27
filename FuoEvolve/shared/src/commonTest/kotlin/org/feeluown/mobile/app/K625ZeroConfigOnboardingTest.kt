package org.feeluown.mobile

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * K6.25-D 包 D 必写单测：新装零配置直达主界面，不强制 3 页引导。
 */
class K625ZeroConfigOnboardingTest {

    @Test
    fun `新装默认设置已完成引导且未标记为手动选源`() {
        val settings = AppSettings()
        assertTrue(settings.onboardingCompleted)
        assertFalse(settings.providerSelectionUserControlled)
        assertEquals(DEFAULT_ENABLED_PROVIDER_IDS, settings.enabledProviderIds)
    }

    @Test
    fun `初始路由状态与已加载状态均不触发强制引导`() {
        assertFalse(shouldShowOnboarding(AppUiState()))
        assertFalse(shouldShowOnboarding(AppUiState(isInitialized = true)))
    }

    @Test
    fun `显式未完成引导且已初始化的老用户仍可进入引导`() {
        assertTrue(shouldShowOnboarding(AppUiState(isInitialized = true, onboardingCompleted = false)))
    }
}
