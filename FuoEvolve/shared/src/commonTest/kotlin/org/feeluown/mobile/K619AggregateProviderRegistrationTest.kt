package org.feeluown.mobile

import org.feeluown.mobile.provider.core.InMemoryProviderCredentialStore
import org.feeluown.mobile.provider.core.ProviderRuntimeDependencies
import org.feeluown.mobile.provider.core.network.ProviderHttpClient
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * K6.19 星澜/全豆要合规聚合适配器注册验证；K6.24 收敛为统一中文后端池。
 *
 * 验证两个独立适配器已挂进生产组合、工厂可创建且身份正确，并确认：
 * - `stellarwave-aggregate` 升级为默认主中文聚合源，用户可见名「在线音乐」，承载统一后端池；
 * - `quandouya-aggregate` 保留注册与默认顺序（手动开启可用），不默认启用；
 * - 二者版权许可信息均未核实，`canProvideLicenseInfo = false`、`canDownload = false`。
 */
class K619AggregateProviderRegistrationTest {

    private val ids = listOf("stellarwave-aggregate", "quandouya-aggregate")

    @Test
    fun k619_bothProvidersRegisteredWithIndependentIds() {
        val infos = ProviderComposition.providerInfos()
        ids.forEach { id ->
            val info = infos.firstOrNull { it.providerId == id }
            assertNotNull(info, "$id 必须注册进 ProviderComposition")
            assertTrue(info.providerName == "在线音乐" || info.providerName.contains("全豆要"))
        }
    }

    @Test
    fun k624_primaryAggregateIsDefaultAndQuandouyaIsOptIn() {
        assertTrue(PRIMARY_CHINESE_AGGREGATE_PROVIDER_ID in DEFAULT_ENABLED_PROVIDER_IDS,
            "K6.24 主中文聚合源必须默认启用")
        assertEquals(PRIMARY_CHINESE_AGGREGATE_PROVIDER_ID, DEFAULT_PROVIDER_ORDER_IDS.first())
        assertFalse("quandouya-aggregate" in DEFAULT_ENABLED_PROVIDER_IDS,
            "重复搜索壳 quandouya-aggregate 不得默认启用，需用户显式开启")
        assertTrue("quandouya-aggregate" in DEFAULT_PROVIDER_ORDER_IDS, "用户手动开启时保留默认顺序")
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
    fun k624_capabilityRegistryDeclaresPrimaryAndConservativeProfiles() {
        val registry = createProductionSourceCapabilityRegistry()
        val primary = registry.resolve(PRIMARY_CHINESE_AGGREGATE_PROVIDER_ID)
        assertTrue(primary.canSearch)
        assertTrue(primary.canResolvePlayback)
        assertTrue(primary.canProvideFullTrack)
        assertTrue(primary.canProvideHighQuality, "统一后端池有 320k/无损解析能力，质量证据在 payload 层区分")
        assertFalse(primary.canProvideLicenseInfo)
        assertFalse(primary.canDownload)

        val quandouya = registry.resolve("quandouya-aggregate")
        assertTrue(quandouya.canSearch)
        assertTrue(quandouya.canResolvePlayback)
        assertFalse(quandouya.canProvideHighQuality)
        assertFalse(quandouya.canProvideLicenseInfo)
        assertFalse(quandouya.canDownload)
    }
}
