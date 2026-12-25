package org.feeluown.mobile.provider.core.aggregate

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * K6.24-G 跨平台 platformIds 生产后端池匹配测试。
 *
 * 直接使用生产统一后端池 [ChineseAggregateBackendPool.UNIFIED_BACKEND_SPECS]，
 * 验证网易 ID 只给网易系后端、QQ mid 只给 QQ 系后端、酷狗 hash 只给酷狗后端。
 */
class AggregateCrossPlatformResolveTest {

    private fun schedulerWith(seen: MutableList<Pair<String, String>>) = AggregateBackendScheduler(
        specs = ChineseAggregateBackendPool.UNIFIED_BACKEND_SPECS,
        config = AggregateSchedulerConfig(maxConcurrent = 6),
        nowMillis = { 1_000_000L }, // 假时钟，不依赖系统时间
    ) { spec, req, _ ->
        seen += spec.backendId to req.songId
        AggregateBackendOutcome.Success(
            url = "https://m701.music.126.net/test.mp3",
            declaredQuality = "320k",
        )
    }

    @Test
    fun eachBackendReceivesOnlyMatchingPlatformIds() = runBlocking {
        val seen = mutableListOf<Pair<String, String>>()
        val result = schedulerWith(seen).resolve(
            AggregateResolveRequest(
                sourceId = ChineseAggregateBackendPool.SOURCE_ID,
                platform = AggregatePlatform.Netease,
                songId = "347230",
                platformIds = mapOf(
                    AggregatePlatform.Netease to "347230",
                    AggregatePlatform.QQMusic to "0039MnYb0qxYhV",
                    AggregatePlatform.Kugou to "KG-HASH",
                ),
            ),
        )
        // 竞速返回后其它后端会被取消；为验证每个候选拿到的 ID 正确，单独逐个后端探测或直接断言 invoke 参数。
        assertTrue(result is AggregateResolutionResult.Success)
        // 已执行的任何请求都不允许把酷狗 hash 发给非酷狗后端、或把网易数字 ID 发给 QQ 后端。
        for ((backendId, id) in seen) {
            when (backendId) {
                "gdstudio-wy", "bileizhen-wy", "xinghai-wy" -> assertEquals("347230", id, "$backendId 必须用网易 ID")
                "vkeys-v3-tx", "xunhuisi-qq" -> assertEquals("0039MnYb0qxYhV", id, "$backendId 必须用 QQ mid")
                "xinghai-kg" -> assertEquals("KG-HASH", id, "$backendId 必须用酷狗 hash")
            }
        }
        assertFalse(seen.isEmpty())
    }

    @Test
    fun kugouOnlyIdOnlyRoutesToKugouBackendsAndNeverGdstudio() = runBlocking {
        val called = mutableListOf<String>()
        val scheduler = AggregateBackendScheduler(
            specs = ChineseAggregateBackendPool.UNIFIED_BACKEND_SPECS,
            config = AggregateSchedulerConfig(maxConcurrent = 3),
            nowMillis = { 2_000_000L },
        ) { spec, req, _ ->
            called += "${spec.backendId}:${req.songId}"
            AggregateBackendOutcome.Failure(AggregateFailureKind.EmptyResult, "no")
        }
        val result = scheduler.resolve(
            AggregateResolveRequest(
                sourceId = ChineseAggregateBackendPool.SOURCE_ID,
                platform = AggregatePlatform.Kugou,
                songId = "KG-HASH",
            ),
        )
        assertTrue(result is AggregateResolutionResult.Failure)
        assertEquals(listOf("xinghai-kg:KG-HASH"), called.distinct(),
            "仅有酷狗 ID 时只能调度支持酷狗的后端，绝不把酷狗 hash 发给 gdstudio 网易接口")
    }

    @Test
    fun tailFallbackSucceedsWhenHeadBackendsAllFail() = runBlocking {
        val specs = ChineseAggregateBackendPool.UNIFIED_BACKEND_SPECS.take(3)
        val scheduler = AggregateBackendScheduler(
            specs = specs,
            config = AggregateSchedulerConfig(maxConcurrent = 1), // head 只有 1 个，其余走 tail 顺序回退
            nowMillis = { 3_000_000L },
        ) { spec, _, _ ->
            if (spec.priority == specs.first().priority) {
                AggregateBackendOutcome.Failure(AggregateFailureKind.RateLimited, "429")
            } else {
                AggregateBackendOutcome.Success("https://m701.music.126.net/ok.mp3", declaredQuality = "320k")
            }
        }
        val result = scheduler.resolve(
            AggregateResolveRequest(
                sourceId = ChineseAggregateBackendPool.SOURCE_ID,
                platform = AggregatePlatform.Netease,
                songId = "347230",
                // K6.24-A：跨平台 ID 映射让 take(3) 中的 QQ 后端也能参与 tail 顺序回退。
                platformIds = mapOf(
                    AggregatePlatform.Netease to "347230",
                    AggregatePlatform.QQMusic to "000T1Ws32MWrUj",
                ),
            ),
        )
        assertTrue(result is AggregateResolutionResult.Success, "head 失败后 tail 顺序回退必须能成功")
    }
}
