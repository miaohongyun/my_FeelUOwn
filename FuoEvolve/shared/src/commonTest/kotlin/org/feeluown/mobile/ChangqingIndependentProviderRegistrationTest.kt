package org.feeluown.mobile

import org.feeluown.mobile.provider.core.InMemoryProviderCredentialStore
import org.feeluown.mobile.provider.core.ProviderRuntimeDependencies
import org.feeluown.mobile.provider.core.network.ProviderHttpClient
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** K6.4：长青独立 Provider 必须进入生产组合，但不能绕过默认启用门禁。 */
class ChangqingIndependentProviderRegistrationTest {

    private val providerId = "changqing-independent"

    @Test
    fun registeredInProviderComposition() {
        val infos = ProviderComposition.providerInfos()
        val info = infos.firstOrNull { it.providerId == providerId }
        assertNotNull(info, "长青独立 Provider 必须注册：${infos.map { it.providerId }}")
        assertTrue(info.providerName.contains("长青替代"))
    }

    @Test
    fun notDefaultEnabledUntilRealAcceptance() {
        assertFalse(providerId in DEFAULT_ENABLED_PROVIDER_IDS, "真实播放验收前不得默认启用")
        assertFalse(providerId in DEFAULT_PROVIDER_ORDER_IDS, "不得抢占既有来源的默认搜索优先级")
    }

    @Test
    fun factoryCreatesProviderWithIndependentIdentity() {
        val http = ProviderHttpClient()
        val dependencies = ProviderRuntimeDependencies(
            http = http,
            credentials = InMemoryProviderCredentialStore(),
        )
        val factories = ProviderComposition.createProviderFactories(
            http = http,
            credentials = dependencies.credentials,
            dynamic = DynamicProviderDependencies(jamendoClientId = { "test-client" }),
        )
        val factory = factories[providerId]
        assertNotNull(factory, "组合必须能创建长青独立 Provider")
        val provider = factory()
        assertEquals(providerId, provider.id)
        assertTrue(provider.name.contains("长青替代"))
        assertTrue(provider.features.isEmpty(), "不声明未实现的登录/下载等能力")
    }
}
