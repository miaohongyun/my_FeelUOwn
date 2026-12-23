package org.feeluown.mobile

import org.feeluown.mobile.provider.core.InMemoryProviderCredentialStore
import org.feeluown.mobile.provider.core.ProviderRuntimeDependencies
import org.feeluown.mobile.provider.core.network.ProviderHttpClient
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * K6.19 星澜/全豆要合规聚合适配器注册验证。
 *
 * 验证两个独立适配器已挂进生产组合、不进入默认启用集与默认顺序、工厂可创建且身份正确，
 * 并确认能力注册表给出保守声明（高音质/许可/下载均为 false）。
 */
class K619AggregateProviderRegistrationTest {

    private val ids = listOf("stellarwave-aggregate", "quandouya-aggregate")

    @Test
    fun k619_bothProvidersRegisteredWithIndependentIds() {
        val infos = ProviderComposition.providerInfos()
        ids.forEach { id ->
            val info = infos.firstOrNull { it.providerId == id }
            assertNotNull(info, "$id 必须注册进 ProviderComposition")
            assertTrue(info.providerName.contains("星澜") || info.providerName.contains("全豆要"))
        }
    }

    @Test
    fun k619_neitherProviderDefaultEnabledNorInDefaultOrder() {
        ids.forEach { id ->
            assertFalse(id in DEFAULT_ENABLED_PROVIDER_IDS, "$id 不得默认启用，需用户显式开启")
            assertFalse(id in DEFAULT_PROVIDER_ORDER_IDS, "$id 不得抢占默认搜索顺序")
        }
    }

    @Test
    fun k619_factoryCreatesIndependentProviders() {
        val http = ProviderHttpClient()
        val credentials = InMemoryProviderCredentialStore()
        val factories = ProviderComposition.createProviderFactories(http, credentials)
        ids.forEach { id ->
            assertTrue(factories.containsKey(id), "组合必须能创建 $id")
            val provider = factories[id]!!()
            assertTrue(provider.id == id)
            assertTrue(provider.features.isEmpty())
        }
    }

    @Test
    fun k619_capabilityRegistryDeclaresConservativeProfile() {
        val registry = createProductionSourceCapabilityRegistry()
        ids.forEach { id ->
            val declaration = registry.resolve(id)
            assertTrue(declaration.canSearch)
            assertTrue(declaration.canResolvePlayback)
            assertFalse(declaration.canProvideHighQuality)
            assertFalse(declaration.canProvideLicenseInfo)
            assertFalse(declaration.canDownload)
        }
    }
}
