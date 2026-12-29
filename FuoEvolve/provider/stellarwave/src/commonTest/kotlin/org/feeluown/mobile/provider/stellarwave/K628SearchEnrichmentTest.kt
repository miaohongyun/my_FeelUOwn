package org.feeluown.mobile.provider.stellarwave

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.feeluown.mobile.MusicTrack
import org.feeluown.mobile.TrackSourceType
import org.feeluown.mobile.provider.core.InMemoryProviderCredentialStore
import org.feeluown.mobile.provider.core.ProviderRuntimeDependencies
import org.feeluown.mobile.provider.core.aggregate.AggregateBackendSpec
import org.feeluown.mobile.provider.core.aggregate.AggregateFailureKind
import org.feeluown.mobile.provider.core.aggregate.AggregatePlatform
import org.feeluown.mobile.provider.core.aggregate.AggregatePlatformSearch
import org.feeluown.mobile.provider.core.aggregate.AggregateResolveRequest
import org.feeluown.mobile.provider.core.aggregate.AggregateSongHit
import org.feeluown.mobile.provider.core.network.ProviderHttpClient
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * K6.28-B5：后台迟到 QQ 补缓存与窄池同步补全虚拟时钟测试。
 *
 * 全部通过注入的 progressiveSearchOverride / schedulerExecutorOverride 驱动真实
 * [StellarWaveProvider.search] 与 [StellarWaveProvider.resolveDetailed]，不触真实网络。
 */
class K628SearchEnrichmentTest {

    private fun hit(
        platform: AggregatePlatform,
        songId: String,
        title: String,
        artist: String,
        durationMs: Long = 269_000L,
    ) = AggregateSongHit(
        platform = platform,
        songId = songId,
        title = title,
        artist = artist,
        album = "叶惠美",
        durationMs = durationMs,
    )

    private fun outcome(
        platform: AggregatePlatform,
        songId: String,
        title: String = "晴天",
        artist: String = "周杰伦",
    ) = AggregatePlatformSearch.PlatformSearchOutcome(
        platform = platform,
        hits = listOf(hit(platform, songId, title, artist)),
    )

    private fun provider(
        flowFactory: (String) -> Flow<AggregatePlatformSearch.PlatformSearchOutcome>,
        backgroundScope: kotlinx.coroutines.CoroutineScope? = null,
        clock: () -> Long = { org.feeluown.mobile.provider.core.network.currentTimeMillis() },
        executor: (suspend (AggregateBackendSpec, AggregateResolveRequest, String) ->
            org.feeluown.mobile.provider.core.aggregate.AggregateBackendOutcome)? = null,
    ) = StellarWaveProvider(
        providerCredentials = InMemoryProviderCredentialStore(),
        dependencies = ProviderRuntimeDependencies(
            http = ProviderHttpClient(HttpClient(MockEngine) {
                engine { addHandler { respond("{}", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json")) } }
            }),
            credentials = InMemoryProviderCredentialStore(),
        ),
        progressiveSearchOverride = flowFactory,
        clock = clock,
        backgroundScopeOverride = backgroundScope,
        schedulerExecutorOverride = executor,
    )

    private fun kgTrack() = MusicTrack(
        id = "${StellarWaveProvider.ID}:kg:KG_JAY_HASH",
        title = "晴天",
        artists = "周杰伦",
        album = "叶惠美",
        source = StellarWaveProvider.ID,
        sourceType = TrackSourceType.Provider,
        providerId = "kg:KG_JAY_HASH",
        durationMs = 269_000L,
    )

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `B5_1_首屏900ms返回且后台迟到QQ在1800ms增量补进缓存`() = runTest {
        val provider = provider(
            flowFactory = {
                flow {
                    delay(100L)
                    emit(outcome(AggregatePlatform.Kugou, "KG_JAY_HASH"))
                    delay(1_700L)
                    emit(outcome(AggregatePlatform.QQMusic, "0039MnYb0qxYhV"))
                    delay(1_500L)
                }
            },
            backgroundScope = this,
            clock = { testScheduler.currentTime },
        )
        val started = testScheduler.currentTime
        val results = provider.search("晴天 周杰伦")
        val elapsed = testScheduler.currentTime - started
        assertTrue(elapsed < 1_200L, "首屏应在追赶窗口内快速返回，实际 ${elapsed}ms")
        val top1 = results.tracks.first()
        assertEquals("晴天", top1.title)
        assertTrue(top1.artists.contains("周杰伦"))
        assertEquals(setOf(AggregatePlatform.Kugou), provider.cachedPlatformIds(top1).keys)

        testScheduler.advanceTimeBy(1_100L)
        val cached = provider.cachedPlatformIds(top1)
        assertEquals("KG_JAY_HASH", cached[AggregatePlatform.Kugou], "首屏 kg 不得被迟到结果覆盖丢失")
        assertEquals("0039MnYb0qxYhV", cached[AggregatePlatform.QQMusic], "迟到 QQ 原唱 ID 应增量写入缓存")
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `B5_2_窄池kg点击前同步补全QQ并原样透传进scheduler`() = runTest {
        val recorded = mutableListOf<Map<AggregatePlatform, String>>()
        var searchCalls = 0
        val provider = provider(
            flowFactory = { _ ->
                searchCalls += 1
                if (searchCalls == 1) {
                    // 首屏只拿到 {kg, kw}，仅触达 xinghai-kg 1 个 upstreamKey。
                    flowOf(
                        outcome(AggregatePlatform.Kugou, "KG_JAY_HASH"),
                        outcome(AggregatePlatform.Kuwo, "KW_JAY_ID"),
                    )
                } else {
                    flow {
                        delay(1_200L)
                        emit(outcome(AggregatePlatform.QQMusic, "0039MnYb0qxYhV"))
                        delay(3_000L)
                    }
                }
            },
            backgroundScope = this,
            clock = { testScheduler.currentTime },
        ) { _, request, _ ->
            recorded += request.platformIds.toMap()
            org.feeluown.mobile.provider.core.aggregate.AggregateBackendOutcome.Failure(
                AggregateFailureKind.Unknown,
                "fake-executor",
            )
        }
        val seed = provider.search("晴天 周杰伦")
        val started = testScheduler.currentTime
        provider.resolveDetailed(seed.tracks.first(), "320k")
        val elapsed = testScheduler.currentTime - started
        assertTrue(elapsed <= 8_000L, "同步补全 + 竞速不得超过外层总预算，实际 ${elapsed}ms")
        assertTrue(recorded.isNotEmpty())
        val used = recorded.first()
        assertEquals("0039MnYb0qxYhV", used[AggregatePlatform.QQMusic], "窄池同步补全后 QQ ID 必须进入 scheduler")
        assertEquals("KG_JAY_HASH", used[AggregatePlatform.Kugou], "原酷狗 ID 不得丢失")
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `B5_2_已含tx与kg走快路径不触发同步补全`() = runTest {
        val recorded = mutableListOf<Map<AggregatePlatform, String>>()
        val provider = provider(
            flowFactory = {
                flowOf(
                    outcome(AggregatePlatform.Kugou, "KG_JAY_HASH"),
                    outcome(AggregatePlatform.QQMusic, "0039MnYb0qxYhV"),
                )
            },
            backgroundScope = this,
            clock = { testScheduler.currentTime },
        ) { _, request, _ ->
            recorded += request.platformIds.toMap()
            org.feeluown.mobile.provider.core.aggregate.AggregateBackendOutcome.Failure(
                AggregateFailureKind.Unknown,
                "fake-executor",
            )
        }
        val seed = provider.search("晴天 周杰伦")
        val started = testScheduler.currentTime
        provider.resolveDetailed(seed.tracks.first(), "320k")
        val elapsed = testScheduler.currentTime - started
        assertEquals(0L, elapsed, "已有 >=2 独立 upstreamKey 时必须立即起播，不做同步补全")
        assertTrue(recorded.isNotEmpty())
        assertEquals("0039MnYb0qxYhV", recorded.first()[AggregatePlatform.QQMusic])
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `B5_2_补全超时仍带着原kg调scheduler且不混入翻唱tx`() = runTest {
        val recorded = mutableListOf<Map<AggregatePlatform, String>>()
        var searchCalls = 0
        val provider = provider(
            flowFactory = { _ ->
                searchCalls += 1
                if (searchCalls == 1) {
                    flowOf(outcome(AggregatePlatform.Kugou, "KG_JAY_HASH"))
                } else {
                    flow {
                        delay(5_000L)
                        emit(outcome(AggregatePlatform.QQMusic, "COVER_MID", "晴天", "Lucky小爱"))
                    }
                }
            },
            backgroundScope = this,
            clock = { testScheduler.currentTime },
        ) { _, request, _ ->
            recorded += request.platformIds.toMap()
            org.feeluown.mobile.provider.core.aggregate.AggregateBackendOutcome.Failure(
                AggregateFailureKind.Unknown,
                "fake-executor",
            )
        }
        val seed = provider.search("晴天 周杰伦")
        provider.resolveDetailed(seed.tracks.first(), "320k")
        assertTrue(recorded.isNotEmpty())
        val used = recorded.first()
        assertEquals("KG_JAY_HASH", used[AggregatePlatform.Kugou])
        assertFalse(used.containsKey(AggregatePlatform.QQMusic), "翻唱 tx ID 不得混入")
    }
}
