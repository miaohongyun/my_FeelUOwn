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
import org.feeluown.mobile.provider.core.InMemoryProviderCredentialStore
import org.feeluown.mobile.provider.core.ProviderRuntimeDependencies
import org.feeluown.mobile.provider.core.aggregate.AggregateBackendOutcome
import org.feeluown.mobile.provider.core.aggregate.AggregateBackendSpec
import org.feeluown.mobile.provider.core.aggregate.AggregateFailureKind
import org.feeluown.mobile.provider.core.aggregate.AggregatePlatform
import org.feeluown.mobile.provider.core.aggregate.AggregatePlatformSearch
import org.feeluown.mobile.provider.core.aggregate.AggregateResolutionResult
import org.feeluown.mobile.provider.core.aggregate.AggregateResolveRequest
import org.feeluown.mobile.provider.core.aggregate.AggregateSongHit
import org.feeluown.mobile.provider.core.network.ProviderHttpClient
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * K6.29-D-M1 / M4：resolveDetailed 缺 tx 同步补全与 Kuwo 移出补全目标的虚拟时钟单测。
 *
 * 全部通过注入 progressiveSearchOverride / schedulerExecutorOverride 驱动真实
 * [StellarWaveProvider.search] 与 [StellarWaveProvider.resolveDetailed]，不触真实网络，
 * 不读取任何 fixture 字段（标题/歌手/时长均为用例内字面量）。
 */
class K629NativeTxEnrichmentTest {

    private fun hit(
        platform: AggregatePlatform,
        songId: String,
        title: String = "晴天",
        artist: String = "周杰伦",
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
        backgroundScope: kotlinx.coroutines.CoroutineScope,
        clock: () -> Long,
        executor: suspend (AggregateBackendSpec, AggregateResolveRequest, String) -> AggregateBackendOutcome,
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

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `M1_已有wy与kg但缺tx时同步补全tx并早退`() = runTest {
        val recorded = mutableListOf<Pair<Long, AggregateResolveRequest>>()
        var searchCalls = 0
        val provider = provider(
            flowFactory = { _ ->
                searchCalls += 1
                if (searchCalls == 1) {
                    // 首屏搜索：只有 wy + kg（已能让独立 upstream ≥2），没有 tx。
                    flowOf(
                        outcome(AggregatePlatform.Netease, "WY_JAY_ID"),
                        outcome(AggregatePlatform.Kugou, "KG_JAY_HASH"),
                    )
                } else {
                    // 同步补全：tx 在 120ms 到达，拿到后应立即早退进入竞速。
                    flow {
                        delay(120L)
                        emit(outcome(AggregatePlatform.QQMusic, "TX_JAY_MID"))
                        delay(3_000L)
                    }
                }
            },
            backgroundScope = this,
            clock = { testScheduler.currentTime },
        ) { _, request, _ ->
            recorded += testScheduler.currentTime to request
            AggregateBackendOutcome.Failure(AggregateFailureKind.Unknown, "fake-executor")
        }
        val seed = provider.search("晴天 周杰伦")
        val track = seed.tracks.first()
        assertEquals(
            setOf(AggregatePlatform.Netease, AggregatePlatform.Kugou),
            provider.cachedPlatformIds(track).keys,
            "首屏缓存应只有 wy + kg",
        )
        val started = testScheduler.currentTime
        provider.resolveDetailed(track, "320k")
        val firstCallAt = recorded.first().first
        val used = recorded.first().second
        assertEquals("TX_JAY_MID", used.platformIds[AggregatePlatform.QQMusic], "缺 tx 时必须同步补全 tx 并送入调度器")
        assertEquals("WY_JAY_ID", used.platformIds[AggregatePlatform.Netease], "原 wy ID 不得丢失")
        assertEquals("KG_JAY_HASH", used.platformIds[AggregatePlatform.Kugou], "原 kg ID 不得丢失")
        val enrichElapsed = firstCallAt - started
        assertTrue(enrichElapsed < 2_000L, "拿到 tx 后应早退，不应耗满补全预算，实际 ${enrichElapsed}ms")
        assertTrue(firstCallAt - started >= 120L, "确实等待到了补全返回，实际 ${enrichElapsed}ms")
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `M1_补全拿不到tx时不超预算且为竞速保留至少2_5秒`() = runTest {
        val recorded = mutableListOf<Pair<Long, AggregateResolveRequest>>()
        var searchCalls = 0
        val provider = provider(
            flowFactory = { _ ->
                searchCalls += 1
                if (searchCalls == 1) {
                    flowOf(
                        outcome(AggregatePlatform.Netease, "WY_JAY_ID"),
                        outcome(AggregatePlatform.Kugou, "KG_JAY_HASH"),
                    )
                } else {
                    // 补全查询一直拿不到可绑定结果。
                    flow {
                        delay(10_000L)
                        emit(outcome(AggregatePlatform.QQMusic, "COVER_MID", "晴天", "翻唱歌手"))
                    }
                }
            },
            backgroundScope = this,
            clock = { testScheduler.currentTime },
        ) { _, request, _ ->
            recorded += testScheduler.currentTime to request
            AggregateBackendOutcome.Failure(AggregateFailureKind.Unknown, "fake-executor")
        }
        val track = provider.search("晴天 周杰伦").tracks.first()
        val started = testScheduler.currentTime
        provider.resolveDetailed(track, "320k")
        assertTrue(recorded.isNotEmpty(), "补全超时后仍必须带原 wy/kg 进入竞速")
        val firstCallAt = recorded.first().first
        val request = recorded.first().second
        val enrichElapsed = firstCallAt - started
        // 注：resolveDetailed 的 deadline/预算用真实时钟（currentTimeMillis），且单测的
        // withTimeoutOrNull 用虚拟时钟；这里以送入调度器的真实剩余预算为主判据，
        // 只额外约束整体不超外层 8s 预算（不放宽 2.5s 竞速保留门槛）。
        assertTrue(enrichElapsed < 8_000L, "同步补全 + 竞速不得超过外层总预算，实际 ${enrichElapsed}ms")
        assertTrue(request.totalBudgetMs >= 2_500L, "竞速剩余预算必须 ≥2.5s，实际 ${request.totalBudgetMs}ms")
        assertFalse(request.platformIds.containsKey(AggregatePlatform.QQMusic), "翻唱 tx 不得混入")
        assertEquals("KG_JAY_HASH", request.platformIds[AggregatePlatform.Kugou])
        val diag = provider.enrichmentDiagnosticsSnapshot()
        assertTrue(diag.any { it.timedOut }, "被补全预算截断的查询词必须标记 timedOut=true：$diag")
        assertTrue(diag.all { it.elapsedMs >= 0L }, "诊断耗时不得为负：$diag")
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `M4_kw命中不进入补全目标且不阻断tx补全`() = runTest {
        val recorded = mutableListOf<Pair<Long, AggregateResolveRequest>>()
        var searchCalls = 0
        val provider = provider(
            flowFactory = { _ ->
                searchCalls += 1
                if (searchCalls == 1) {
                    flowOf(outcome(AggregatePlatform.Kugou, "KG_JAY_HASH"))
                } else {
                    flow {
                        // 补全先到酷我命中（后端池零消费），再到 QQ 原唱。
                        emit(outcome(AggregatePlatform.Kuwo, "KW_JAY_ID"))
                        delay(200L)
                        emit(outcome(AggregatePlatform.QQMusic, "TX_JAY_MID"))
                        delay(3_000L)
                    }
                }
            },
            backgroundScope = this,
            clock = { testScheduler.currentTime },
        ) { _, request, _ ->
            recorded += testScheduler.currentTime to request
            AggregateBackendOutcome.Failure(AggregateFailureKind.Unknown, "fake-executor")
        }
        val track = provider.search("晴天 周杰伦").tracks.first()
        val started = testScheduler.currentTime
        provider.resolveDetailed(track, "320k")
        val used = recorded.first().second
        assertFalse(used.platformIds.containsKey(AggregatePlatform.Kuwo), "kw 无后端消费，不得进入补全结果")
        assertEquals("TX_JAY_MID", used.platformIds[AggregatePlatform.QQMusic], "kw 命中不得阻断后续 tx 补全")
        val enrichElapsed = recorded.first().first - started
        assertTrue(enrichElapsed < 2_000L, "拿到 tx 后应早退，实际 ${enrichElapsed}ms")
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `D2_主查询词拿足预算不被第二词预留截断`() = runTest {
        val recorded = mutableListOf<Pair<Long, AggregateResolveRequest>>()
        var searchCalls = 0
        val provider = provider(
            flowFactory = { _ ->
                searchCalls += 1
                if (searchCalls == 1) {
                    flowOf(outcome(AggregatePlatform.Kugou, "KG_JAY_HASH"))
                } else {
                    // 1.7s 才返回 tx：旧逻辑把主词压在 600–800ms 必然截断，新逻辑主词拿足 ≤3s 预算可等到。
                    flow {
                        delay(1_700L)
                        emit(outcome(AggregatePlatform.QQMusic, "TX_JAY_MID"))
                        delay(3_000L)
                    }
                }
            },
            backgroundScope = this,
            clock = { testScheduler.currentTime },
        ) { _, request, _ ->
            recorded += testScheduler.currentTime to request
            AggregateBackendOutcome.Failure(AggregateFailureKind.Unknown, "fake-executor")
        }
        val track = provider.search("晴天 周杰伦").tracks.first()
        assertEquals(
            mapOf(AggregatePlatform.Kugou to "KG_JAY_HASH"),
            provider.cachedPlatformIds(track),
            "首屏缓存应只有 kg",
        )
        val started = testScheduler.currentTime
        provider.resolveDetailed(track, "320k")
        assertTrue(recorded.isNotEmpty(), "等到 tx 后必须送入竞速")
        val used = recorded.first().second
        assertEquals("TX_JAY_MID", used.platformIds[AggregatePlatform.QQMusic], "主查询词拿足预算应等到 1.7s 到达的 tx")
        val enrichElapsed = recorded.first().first - started
        assertTrue(enrichElapsed >= 1_700L, "应真实等到 1.7s 的 tx，实际 ${enrichElapsed}ms")
        assertTrue(enrichElapsed < 3_000L, "拿到 tx 即早退，不得耗满 3s 预算，实际 ${enrichElapsed}ms")
        val diag = provider.enrichmentDiagnosticsSnapshot()
        assertTrue(diag.isNotEmpty(), "必须记录补全诊断")
        assertTrue(diag.last().timedOut.not(), "正常早退返回的查询词不得标 timedOut=true：${diag.last()}")
        assertTrue(diag.last().elapsedMs >= 0L)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `D2_等待后台inFlightJob最多400ms超时后立即同步补全`() = runTest {
        val recorded = mutableListOf<Pair<Long, AggregateResolveRequest>>()
        var searchCalls = 0
        val provider = provider(
            flowFactory = { _ ->
                searchCalls += 1
                if (searchCalls == 1) {
                    flow {
                        emit(outcome(AggregatePlatform.Kugou, "KG_JAY_HASH"))
                        // 后台收集 job 长期不结束：模拟 QQ 搜索迟到但首屏已回 kg 的场景。
                        delay(10_000L)
                        emit(outcome(AggregatePlatform.Netease, "WY_JAY_ID"))
                    }
                } else {
                    flow {
                        delay(80L)
                        emit(outcome(AggregatePlatform.QQMusic, "TX_JAY_MID"))
                        delay(3_000L)
                    }
                }
            },
            backgroundScope = this,
            clock = { testScheduler.currentTime },
        ) { _, request, _ ->
            recorded += testScheduler.currentTime to request
            AggregateBackendOutcome.Failure(AggregateFailureKind.Unknown, "fake-executor")
        }
        val track = provider.search("晴天 周杰伦").tracks.first()
        val started = testScheduler.currentTime
        provider.resolveDetailed(track, "320k")
        assertEquals(2, searchCalls, "等待 inFlight 超时（≤400ms）后必须自己发起同步补全")
        assertTrue(recorded.isNotEmpty(), "同步补全后必须进入竞速")
        assertEquals("TX_JAY_MID", recorded.first().second.platformIds[AggregatePlatform.QQMusic])
        val elapsed = recorded.first().first - started
        assertTrue(elapsed >= 480L, "至少等满 400ms 上限 + 80ms 补全返回，实际 ${elapsed}ms")
        assertTrue(elapsed <= 800L, "不得傻等后台 job 到 10s，实际 ${elapsed}ms")
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `D2_预算不足时返回Timeout且不静默抬高预算启动竞速`() = runTest {
        var executorCalls = 0
        var searchCalls = 0
        val provider = provider(
            flowFactory = { _ ->
                searchCalls += 1
                if (searchCalls == 1) {
                    flowOf(outcome(AggregatePlatform.Kugou, "KG_JAY_HASH"))
                } else {
                    flow { delay(10_000L) }
                }
            },
            backgroundScope = this,
            clock = { testScheduler.currentTime },
        ) { _, _, _ ->
            executorCalls += 1
            AggregateBackendOutcome.Failure(AggregateFailureKind.Unknown, "fake-executor")
        }
        val track = provider.search("晴天 周杰伦").tracks.first()
        // 100ms 总预算：同步补全预算被压到 50ms（< MIN_ENRICH_QUERY_BUDGET，不发起补全），
        // 调度器余量 = 剩余 − 300ms 余量补偿 ≤ 0 → 必须按 Timeout 退出，不得 maxOf(500L, ...) 抬高后开赛。
        val result = provider.resolveDetailed(track, "320k", totalBudgetMs = 100L)
        val failure = assertIs<AggregateResolutionResult.Failure>(result, "预算耗尽必须返回 Failure 而不是启动竞速")
        assertEquals(AggregateFailureKind.Timeout, failure.failure.failureKind)
        assertTrue(
            failure.failure.message.contains("raceReserveViolated=true"),
            "失败原因必须标记 raceReserveViolated=true：${failure.failure.message}",
        )
        assertEquals(0, executorCalls, "raceReserve 耗尽后不得调用任何后端执行器")
    }
}
