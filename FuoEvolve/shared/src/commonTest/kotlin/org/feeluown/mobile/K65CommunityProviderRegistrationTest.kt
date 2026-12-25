package org.feeluown.mobile

import org.feeluown.mobile.provider.core.InMemoryProviderCredentialStore
import org.feeluown.mobile.provider.core.network.ProviderHttpClient
import org.feeluown.mobile.sourceupdate.K65CommunityTargetMatrix
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * K6.5：社区目标独立替代 Provider 的生产注册与默认启用边界。
 *
 * 已通过真实搜索 / URL 重取 / 音频响应验证的三个来源必须开箱即用；
 * 只提供 30 秒试听的念心部分实现必须注册但不得默认启用。
 */
class K65CommunityProviderRegistrationTest {

    private val verifiedIds = linkedSetOf(
        "changqing-independent",
        "stellarwave-independent",
        "yuanli-independent",
    )
    private val previewId = "nianxin-preview"
    private val allNewIds = verifiedIds + previewId

    @Test
    fun allK65ProvidersAreRegisteredInProductionComposition() {
        val ids = ProviderComposition.providerInfos().map { it.providerId }.toSet()
        allNewIds.forEach { id ->
            assertTrue(id in ids, "K6.5 Provider $id 必须注册：$ids")
        }
    }

    @Test
    fun verifiedProvidersAreRegisteredAndOrderedAfterK624Convergence() {
        verifiedIds.forEach { id ->
            assertTrue(id in K624_OPT_IN_OPEN_CATALOG_PROVIDER_IDS, "$id 移出默认启用集但保留手动开启")
            assertTrue(id !in DEFAULT_ENABLED_PROVIDER_IDS, "K6.24 CC 开放目录源不默认启用")
            assertTrue(id in DEFAULT_PROVIDER_ORDER_IDS, "$id 必须保留默认搜索顺序")
            assertTrue(id in PROVIDER_DEFAULTS_ADDED_IN_V2, "$id 必须保留 v2 迁移新增集合常量")
        }
        assertFalse(previewId in DEFAULT_ENABLED_PROVIDER_IDS, "30 秒试听不是完整播放，不默认启用")
        assertFalse(previewId in PROVIDER_DEFAULTS_ADDED_IN_V2)
        assertFalse(previewId in DEFAULT_PROVIDER_ORDER_IDS, "未默认启用的试听源不占用默认搜索顺序")
    }

    @Test
    fun factoriesCreateProvidersWithDistinctSources() {
        val http = ProviderHttpClient()
        val credentials = InMemoryProviderCredentialStore()
        val factories = ProviderComposition.createProviderFactories(
            http = http,
            credentials = credentials,
            dynamic = DynamicProviderDependencies(jamendoClientId = { "test-client" }),
        )
        val namesById = allNewIds.associateWith { id ->
            val factory = factories[id]
            assertNotNull(factory, "缺少工厂：$id")
            val provider = factory()
            assertEquals(id, provider.id)
            provider.name
        }
        assertTrue(namesById.getValue("changqing-independent").contains("Audius"))
        assertTrue(namesById.getValue("stellarwave-independent").contains("ccMixter"))
        assertTrue(namesById.getValue("yuanli-independent").contains("open.audio"))
        assertTrue(namesById.getValue("nianxin-preview").contains("30 秒试听"))
        assertEquals(allNewIds.size, namesById.values.toSet().size, "不同目标必须使用不同来源与展示名")
    }

    @Test
    fun matrixMatchesCodeDefaultsAndComposition() {
        assertEquals(13, K65CommunityTargetMatrix.TARGET_COUNT)
        assertEquals(13, K65CommunityTargetMatrix.records.size)
        assertEquals(verifiedIds, K65CommunityTargetMatrix.defaultEnabledProviderIds())
        assertEquals(allNewIds, K65CommunityTargetMatrix.registeredProviderIds())
        val compositionIds = ProviderComposition.providerInfos().map { it.providerId }.toSet()
        assertTrue(
            compositionIds.containsAll(K65CommunityTargetMatrix.registeredProviderIds()),
            "矩阵里声明的已注册 Provider 必须真实存在于生产组合",
        )
        assertEquals(verifiedIds, PROVIDER_DEFAULTS_ADDED_IN_V2)
        assertTrue(DEFAULT_PROVIDER_ORDER_IDS.containsAll(PROVIDER_DEFAULTS_ADDED_IN_V2))
    }
}
