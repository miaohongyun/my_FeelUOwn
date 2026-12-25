package org.feeluown.mobile

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * K6.24-B 启动期搜索源可用性测试。
 *
 * 三端组合根改用同步的已注册 Provider ID 集合（availableProviderIds）替代异步 authStates.keys，
 * 因此即便 session 初始化尚未完成、authStates 为空 Map，搜索源列表也非空且包含主中文聚合源。
 */
class ProviderSessionStartupSearchTest {

    @Test
    fun registeredIdsAreSynchronouslyAvailableForSearch() {
        val repository = KotlinProviderRepository()
        val registered = repository.availableProviderIds()
        // 模拟启动期 authStates 为空：不依赖任何 session 状态，仅用同步注册集合。
        val enabledForSearch = AppSettings().searchProviderIdsForFeature().filter(registered::contains)
        assertEquals(DEFAULT_ENABLED_PROVIDER_IDS, enabledForSearch.toSet())
        assertTrue(PRIMARY_CHINESE_AGGREGATE_PROVIDER_ID in enabledForSearch)
        assertTrue(PRIMARY_CHINESE_AGGREGATE_PROVIDER_ID in registered)
    }

    @Test
    fun providerExistsUsesRegisteredIdsNotAuthStates() {
        val registered = KotlinProviderRepository().availableProviderIds()
        listOf("netease", "qqmusic", "bilibili", "stellarwave-aggregate", "jamendo").forEach { id ->
            assertTrue(id in registered, "已注册 Provider $id 应在组合根 providerExists 中返回 true")
        }
    }
}
