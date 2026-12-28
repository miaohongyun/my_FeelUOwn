package org.feeluown.mobile.provider.stellarwave

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.feeluown.mobile.MusicTrack
import org.feeluown.mobile.TrackSourceType
import org.feeluown.mobile.provider.core.InMemoryProviderCredentialStore
import org.feeluown.mobile.provider.core.ProviderRuntimeDependencies
import org.feeluown.mobile.provider.core.aggregate.AggregatePlatform
import org.feeluown.mobile.provider.core.aggregate.AggregatePlatformSearch
import org.feeluown.mobile.provider.core.aggregate.AggregateSongHit
import org.feeluown.mobile.provider.core.network.ProviderHttpClient
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * K6.27-C3：原生网易/QQ 曲目快速部分收获跨平台补全单测。
 *
 * 用可控 progressiveSearchOverride 注入各平台命中与延迟，验证：
 * - 仅自带 1 个平台 ID 时也会做 ≤1s 快速补全，拿到 ≥2 后端支持平台即提前返回；
 * - 翻唱/合辑条目的 songId 绝不混入平台映射；
 * - 补全迟迟不返回时在预算上限内回退，不无限等待。
 */
class K627CrossSourceEnrichmentTest {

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
        title: String,
        artist: String,
    ) = AggregatePlatformSearch.PlatformSearchOutcome(
        platform = platform,
        hits = listOf(hit(platform, songId, title, artist)),
    )

    private fun nativeTrack(id: String) = MusicTrack(
        id = id,
        title = "晴天",
        artists = "周杰伦",
        album = "叶惠美",
        source = "netease",
        sourceType = TrackSourceType.Provider,
        providerId = id,
        durationMs = 269_000L,
    )

    private fun provider(flowFactory: (String) -> Flow<AggregatePlatformSearch.PlatformSearchOutcome>) =
        StellarWaveProvider(
            providerCredentials = InMemoryProviderCredentialStore(),
            dependencies = ProviderRuntimeDependencies(
                http = ProviderHttpClient(HttpClient(MockEngine) {
                    engine { addHandler { respond("{}", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json")) } }
                }),
                credentials = InMemoryProviderCredentialStore(),
            ),
            progressiveSearchOverride = flowFactory,
        )

    @Test
    fun `C3_原生网易曲目自带单平台ID也补全QQ与酷狗原唱ID`() = runBlocking {
        var queries = 0
        val provider = provider { _ ->
            queries += 1
            flow {
                delay(20L)
                emit(outcome(AggregatePlatform.QQMusic, "QQ_JAY_MID", "晴天", "周杰伦"))
                delay(20L)
                emit(outcome(AggregatePlatform.Kugou, "KG_JAY_HASH", "晴天", "周杰伦"))
                // 慢平台不应被等待（拿到 ≥2 后端支持平台即提前返回）
                delay(5_000L)
                emit(outcome(AggregatePlatform.Kuwo, "KW_LATE", "晴天", "周杰伦"))
            }
        }
        val track = nativeTrack("netease:347230")
        val started = org.feeluown.mobile.provider.core.network.currentTimeMillis()
        provider.resolveUsingAggregatePool(track, emptySet(), "hq<>")
        val elapsedMs = (org.feeluown.mobile.provider.core.network.currentTimeMillis() - started)
        val cached = provider.cachedPlatformIds(track)
        assertEquals("QQ_JAY_MID", cached[AggregatePlatform.QQMusic], "补全的 QQ 原唱 ID 应写入缓存")
        val covered = cached.keys.count { it in setOf(AggregatePlatform.Netease, AggregatePlatform.QQMusic, AggregatePlatform.Kugou) }
        assertTrue(covered >= 1, "补全至少拿到 1 个跨平台后端支持 ID，实际 covered=$covered")
        assertTrue(queries >= 1, "必须发起补全查询")
        assertTrue(elapsedMs < 3_000L, "自带网易 + 补全 QQ 已达 ≥2 后端支持平台应提前返回，不傻等 5s 慢平台，实际 ${elapsedMs}ms")
    }

    @Test
    fun `C3_翻唱条目songId绝不混入原生曲目平台映射`() = runBlocking {
        val provider = provider { _ ->
            flow {
                emit(outcome(AggregatePlatform.QQMusic, "COVER_MID", "晴天", "Lucky小爱"))
                emit(outcome(AggregatePlatform.Kugou, "DIRTY_HASH", "晴天", "船长—每晚8点弹唱直播,周杰伦"))
                emit(outcome(AggregatePlatform.QQMusic, "REAL_MID", "晴天", "周杰伦"))
            }
        }
        val track = nativeTrack("netease:347230")
        provider.resolveUsingAggregatePool(track, emptySet(), "hq<>")
        val cached = provider.cachedPlatformIds(track)
        assertEquals("REAL_MID", cached[AggregatePlatform.QQMusic], "只应绑定干净周杰伦原唱 QQ ID")
        assertNull(cached[AggregatePlatform.Kugou], "合辑/直播串的酷狗 ID 不得混入")
        assertFalse(cached.values.contains("COVER_MID"))
        assertFalse(cached.values.contains("DIRTY_HASH"))
        val diagnostics = provider.enrichmentDiagnosticsSnapshot()
        assertTrue(diagnostics.isNotEmpty(), "应记录脱敏补搜诊断")
        assertTrue(diagnostics.any { it.topRejectionReason != null }, "应记录翻唱/合辑拒绝原因")
    }

    @Test
    fun `C3_补全挂起时在预算上限内回退不无限等待`() = runBlocking {
        val provider = provider { _ ->
            flow {
                // 永不发出任何命中，模拟补搜 hang 住
                delay(60_000L)
            }
        }
        val track = nativeTrack("netease:347230")
        val started = org.feeluown.mobile.provider.core.network.currentTimeMillis()
        provider.resolveUsingAggregatePool(track, emptySet(), "hq<>", budgetMs = 8_000L)
        val elapsedMs = (org.feeluown.mobile.provider.core.network.currentTimeMillis() - started)
        // 补全预算 ≤1s，加上后续 scheduler 解析（本 MockEngine 无后端响应会快速失败），总耗时可控。
        assertTrue(elapsedMs < 7_000L, "补全挂起不得把 8s 预算吃满，实际 ${elapsedMs}ms")
    }
}
