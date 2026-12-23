package org.feeluown.mobile

import org.feeluown.mobile.provider.core.InMemoryProviderCredentialStore
import org.feeluown.mobile.provider.core.ProviderRuntimeDependencies
import org.feeluown.mobile.provider.core.network.ProviderHttpClient
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * K6.20 公开网络音源（xunhuisi / bileizhen / xinghai）注册验证。
 *
 * 验证新适配器已挂进生产组合、不进入默认启用集与默认顺序、能力注册表保守声明，
 * 且与 K6.19 星澜/全豆要保持独立 Provider ID。
 */
class K620PublicWebRegistrationTest {

    private val id = "publicweb-aggregate"

    @Test
    fun k620_providerRegisteredWithIndependentId() {
        val infos = ProviderComposition.providerInfos()
        val info = infos.firstOrNull { it.providerId == id }
        assertNotNull(info, "$id 必须注册进 ProviderComposition")
        assertTrue(info.providerName.contains("公开网络音源"))
        assertTrue(infos.any { it.providerId == "stellarwave-aggregate" })
        assertTrue(infos.any { it.providerId == "quandouya-aggregate" })
    }

    @Test
    fun k620_providerNotDefaultEnabledNorInDefaultOrder() {
        assertFalse(id in DEFAULT_ENABLED_PROVIDER_IDS, "$id 不得默认启用，需用户显式开启")
        assertFalse(id in DEFAULT_PROVIDER_ORDER_IDS, "$id 不得抢占默认搜索顺序")
    }

    @Test
    fun k620_factoryCreatesProvider() {
        val http = ProviderHttpClient()
        val credentials = InMemoryProviderCredentialStore()
        val factories = ProviderComposition.createProviderFactories(http, credentials)
        assertTrue(factories.containsKey(id), "组合必须能创建 $id")
        val provider = factories[id]!!()
        assertTrue(provider.id == id)
        assertTrue(provider.features.isEmpty())
    }

    @Test
    fun k620_capabilityRegistryDeclaresConservativeProfile() {
        val declaration = createProductionSourceCapabilityRegistry().resolve(id)
        assertTrue(declaration.canSearch)
        assertTrue(declaration.canResolvePlayback)
        assertFalse(declaration.canProvideHighQuality)
        assertFalse(declaration.canProvideLicenseInfo)
        assertFalse(declaration.canDownload)
    }
}
