package org.feeluown.mobile

import org.feeluown.mobile.provider.core.InMemoryProviderCredentialStore
import org.feeluown.mobile.provider.core.ProviderRuntimeDependencies
import org.feeluown.mobile.provider.core.network.ProviderHttpClient
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** K6.5：长青独立 Provider 已从 Jamendo 整改为 Audius，并进入默认启用集。 */
class ChangqingIndependentProviderRegistrationTest {

    private val providerId = "changqing-independent"

    @Test
    fun registeredInProviderComposition() {
        val infos = ProviderComposition.providerInfos()
        val info = infos.firstOrNull { it.providerId == providerId }
        assertNotNull(info, "长青独立 Provider 必须注册：${infos.map { it.providerId }}")
        assertTrue(info.providerName.contains("长青替代"))
        assertTrue(info.providerName.contains("Audius"), "K6.5 起必须明确标识实际来源为 Audius")
    }

    @Test
    fun registeredAndOrderedAfterK624Convergence() {
        // K6.24：CC 开放目录源移出新装默认启用集，保留生产注册、默认顺序与老用户迁移常量。
        assertTrue(providerId in K624_OPT_IN_OPEN_CATALOG_PROVIDER_IDS)
        assertTrue(providerId !in DEFAULT_ENABLED_PROVIDER_IDS)
        assertTrue(providerId in DEFAULT_PROVIDER_ORDER_IDS, "保留默认顺序，用户可手动开启")
        assertTrue(providerId in PROVIDER_DEFAULTS_ADDED_IN_V2, "老用户 v2 迁移常量保留")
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
        assertTrue(provider.name.contains("Audius"))
        assertTrue(provider.features.isEmpty(), "不声明未实现的登录/下载等能力")
    }
}
