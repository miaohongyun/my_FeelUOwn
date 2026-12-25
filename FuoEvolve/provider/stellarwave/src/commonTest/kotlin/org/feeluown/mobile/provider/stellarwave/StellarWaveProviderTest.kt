package org.feeluown.mobile.provider.stellarwave

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import org.feeluown.mobile.MusicTrack
import org.feeluown.mobile.TrackSourceType
import org.feeluown.mobile.provider.core.InMemoryProviderCredentialStore
import org.feeluown.mobile.provider.core.ProviderRuntimeDependencies
import org.feeluown.mobile.provider.core.aggregate.AggregateBackendDisposition
import org.feeluown.mobile.provider.core.aggregate.AggregateCredentialRequirement
import org.feeluown.mobile.provider.core.aggregate.AggregateFailureKind
import org.feeluown.mobile.provider.core.aggregate.AggregatePlatform
import org.feeluown.mobile.provider.core.aggregate.AggregateResolutionResult
import org.feeluown.mobile.provider.core.network.ProviderHttpClient
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** K6.19 星澜聚合源合规接入回归测试。 */
class StellarWaveProviderTest {

    private val neteaseSearchFixture = """
        {"result":{"songs":[{"id":28815250,"name":"平凡之路","duration":301000,
        "artists":[{"name":"朴树"}],"album":{"name":"猎户星座","picUrl":"https://p1.music.126.net/a.jpg"}}]}}
    """.trimIndent()

    private fun mockClient(): HttpClient = HttpClient(MockEngine { request ->
        val url = request.url.toString()
        when {
            url.contains("music.163.com/api/search/get") -> respond(
                neteaseSearchFixture, headers = headersOf(HttpHeaders.ContentType, "application/json"),
            )
            url.contains("songsearch.kugou.com") -> respond(
                """{"data":{"lists":[{"FileHash":"ABC","SongName":"平凡之路","SingerName":"朴树","Duration":301}]}}""",
                headers = headersOf(HttpHeaders.ContentType, "application/json"),
            )
            url.contains("search.kuwo.cn") -> respond(
                """{"abslist":[{"MUSICRID":"MUSIC_5960811","SONGNAME":"平凡之路","ARTIST":"朴树","DURATION":"301"}]}""",
                headers = headersOf(HttpHeaders.ContentType, "application/json"),
            )
            url.contains("c.y.qq.com/soso") -> respond(
                """{"data":{"song":{"list":[{"songmid":"000T1Ws32MWrUj","songname":"平凡之路","singer":[{"name":"朴树"}],"interval":301,"albumname":"猎户星座","albummid":"002aRnZM0ga"}]}}}""",
                headers = headersOf(HttpHeaders.ContentType, "application/json"),
            )
            url.contains("music-api.gdstudio.xyz") -> respond(
                """{"url":"https://m701.music.126.net/2026/a.mp3?vkey=SECRET","br":320,"size":12087507}""",
                headers = headersOf(HttpHeaders.ContentType, "application/json"),
            )
            url.contains("api.vkeys.cn") -> respond(
                """{"code":0,"message":"访问成功","data":{"kbps":"319kbps","url":"http://ws.stream.qqmusic.qq.com/M800.mp3?guid=0&vkey=SECRET"}}""",
                headers = headersOf(HttpHeaders.ContentType, "application/json"),
            )
            // K6.24-C：流预检需要真实音频 magic bytes；模拟 CDN 返回带 ID3 头的音频流。
            url.contains("m701.music.126.net") || url.contains("ws.stream.qqmusic.qq.com") -> respond(
                ByteArray(64 * 1024) { index -> if (index < 3) "ID3"[index].code.toByte() else 0x55 },
                headers = headersOf(HttpHeaders.ContentType, "audio/mpeg"),
            )
            else -> respond("{}", headers = headersOf(HttpHeaders.ContentType, "application/json"))
        }
    })

    private fun provider(): StellarWaveProvider {
        val client = mockClient()
        return StellarWaveProvider(
            providerCredentials = InMemoryProviderCredentialStore(),
            dependencies = ProviderRuntimeDependencies(
                http = ProviderHttpClient(client),
                credentials = InMemoryProviderCredentialStore(),
            ),
        )
    }

    private fun track(identity: String, durationMs: Long = 302_000L): MusicTrack = MusicTrack(
        id = "${StellarWaveProvider.ID}:$identity",
        title = "平凡之路",
        artists = "朴树",
        album = "猎户星座",
        source = StellarWaveProvider.ID,
        sourceType = TrackSourceType.Provider,
        providerId = "${StellarWaveProvider.ID}:$identity",
        durationMs = durationMs,
    )

    @Test
    fun `台账仅放行无凭据 HTTPS 合规后端且隔离全部高风险后端`() {
        assertEquals(2, StellarWaveBackends.ENABLED_BACKENDS.size)
        assertTrue(StellarWaveBackends.ENABLED_BACKENDS.all {
            it.credentialRequirement == AggregateCredentialRequirement.None && it.transport == "https"
        })
        assertTrue(StellarWaveBackends.AUDITED_BACKENDS.size > 20)
        assertTrue(StellarWaveBackends.AUDITED_BACKENDS.any {
            it.disposition == AggregateBackendDisposition.RejectedEmbeddedSecret
        })
        assertTrue(StellarWaveBackends.AUDITED_BACKENDS.any {
            it.disposition == AggregateBackendDisposition.RejectedPlaintextHttp
        })
        assertTrue(StellarWaveBackends.AUDITED_BACKENDS.any {
            it.disposition == AggregateBackendDisposition.RejectedPreviewOnly
        })
        // K6.24-A：统一后端池覆盖网易/QQ/酷狗，upstreamKey 唯一且无重复底层接口。
        val pool = org.feeluown.mobile.provider.core.aggregate.ChineseAggregateBackendPool.UNIFIED_BACKEND_SPECS
        assertEquals(6, pool.size)
        assertEquals(pool.size, pool.map { it.upstreamKey }.toSet().size)
        assertTrue(pool.any { AggregatePlatform.Netease in it.effectivePlatforms })
        assertTrue(pool.any { AggregatePlatform.QQMusic in it.effectivePlatforms })
        assertTrue(pool.any { AggregatePlatform.Kugou in it.effectivePlatforms })
        assertEquals("在线音乐", StellarWaveProvider.NAME)
    }

    @Test
    fun `搜索与播放分开评价且生成平台歌曲身份`() = runBlocking {
        val result = provider().search("平凡之路 朴树")
        assertTrue(result.tracks.isNotEmpty())
        assertTrue(result.tracks.any { it.id == "${StellarWaveProvider.ID}:wy:28815250" })
        assertTrue(result.tracks.any { it.id == "${StellarWaveProvider.ID}:tx:000T1Ws32MWrUj" })
    }

    @Test
    fun `gdstudio 解析不把声明当成真实无损证据`() = runBlocking {
        // K6.24-A：限定单一后端，避免 6 后端并发竞速导致胜出线路不确定。
        val detailed = provider().resolveDetailed(
            track("wy:28815250"), "320k", allowedBackendIds = setOf("gdstudio-wy"),
        )
        assertIs<AggregateResolutionResult.Success>(detailed)
        val audio = detailed.audio
        assertEquals("gdstudio-wy", audio.backendId)
        assertTrue(audio.url.startsWith("https://m701.music.126.net/"))
        assertTrue(audio.url.contains("vkey=SECRET"))
        assertFalse(org.feeluown.mobile.provider.core.aggregate.AggregateUrlPolicy.redact(audio.url).contains("SECRET"))
        // 元数据自洽时可升为 MetadataVerified，但绝不达到 Stream/Decode/Lossless 证据等级。
        assertTrue(audio.quality.evidenceLevel.rank <
            org.feeluown.mobile.provider.core.aggregate.AggregateQualityEvidenceLevel.StreamVerified.rank)
        assertFalse(audio.quality.isLosslessClaim)
    }

    @Test
    fun `vkeys 明文音频地址在审核 CDN 白名单内升级 HTTPS`() = runBlocking {
        val detailed = provider().resolveDetailed(
            track("tx:000T1Ws32MWrUj"), "320k", allowedBackendIds = setOf("vkeys-v3-tx"),
        )
        assertIs<AggregateResolutionResult.Success>(detailed)
        val audio = detailed.audio
        assertEquals("vkeys-v3-tx", audio.backendId)
        assertTrue(audio.url.startsWith("https://ws.stream.qqmusic.qq.com/"))
        assertTrue(audio.url.contains("vkey=SECRET"))
        assertFalse(org.feeluown.mobile.provider.core.aggregate.AggregateUrlPolicy.redact(audio.url).contains("SECRET"))
    }

    @Test
    fun `无合规后端的平台明确失败而不伪造播放结果`() = runBlocking {
        // K6.24-C：纯酷狗 ID 且没有任何跨平台 ID 映射时，调度器不会把它派给网易/QQ 后端，明确失败。
        val result = provider().scheduler.resolve(
            org.feeluown.mobile.provider.core.aggregate.AggregateResolveRequest(
                sourceId = StellarWaveProvider.ID,
                platform = AggregatePlatform.Kuwo,
                songId = "5960811",
            ),
        )
        assertIs<AggregateResolutionResult.Failure>(result)
        assertEquals(AggregateFailureKind.UnsupportedPlatform, result.failure.failureKind)
    }

    @Test
    fun `跨平台 ID 直解不锁死请求来源平台`() = runBlocking {
        val p = provider()
        // 模拟歌单里的酷狗曲目，已缓存网易 ID：平台请求仍为 Kuwo，但实际用 Netease ID 直解成功。
        p.resolveDetailed(
            MusicTrack(
                id = "${StellarWaveProvider.ID}:wy:28815250",
                title = "平凡之路",
                artists = "朴树",
                album = "猎户星座",
                source = StellarWaveProvider.ID,
                sourceType = TrackSourceType.Provider,
            ),
            "320k",
        )
        val result = p.scheduler.resolve(
            org.feeluown.mobile.provider.core.aggregate.AggregateResolveRequest(
                sourceId = StellarWaveProvider.ID,
                platform = AggregatePlatform.Kuwo,
                songId = "5960811",
                platformIds = mapOf(
                    AggregatePlatform.Kuwo to "5960811",
                    AggregatePlatform.Netease to "28815250",
                ),
            ),
        )
        assertIs<AggregateResolutionResult.Success>(result)
        assertEquals("28815250", result.audio.sourceIdUsed)
        assertEquals(AggregatePlatform.Netease, result.audio.resolvedPlatform)
    }

    @Test
    fun `allowedBackendIds 过滤不自动启用用户关闭的后端`() = runBlocking {
        val provider = provider()
        val result = provider.resolveDetailed(
            track("wy:28815250"), "320k", allowedBackendIds = setOf("nonexistent-backend"),
        )
        assertIs<AggregateResolutionResult.Failure>(result)
        assertTrue(result.failure.attempts.isEmpty())
    }
}
