package org.feeluown.mobile.provider.stellarwave

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import org.feeluown.mobile.AudioQualityEvidence
import org.feeluown.mobile.MusicTrack
import org.feeluown.mobile.TrackSourceType
import org.feeluown.mobile.provider.core.InMemoryProviderCredentialStore
import org.feeluown.mobile.provider.core.ProviderRuntimeDependencies
import org.feeluown.mobile.provider.core.aggregate.AggregateBackendDisposition
import org.feeluown.mobile.provider.core.aggregate.AggregateCredentialRequirement
import org.feeluown.mobile.provider.core.aggregate.AggregateFailureKind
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
        val p = provider()
        val detailed = p.resolveDetailed(track("wy:28815250"), "320k")
        assertIs<AggregateResolutionResult.Success>(detailed)
        val payload = p.resolve(track("wy:28815250"), "320k")
        assertIs<org.feeluown.mobile.PlaybackPayload>(payload)
        assertEquals(StellarWaveProvider.ID, payload.source)
        assertTrue(payload.url.startsWith("https://m701.music.126.net/"))
        assertTrue(payload.url.contains("vkey=SECRET"))
        assertFalse(org.feeluown.mobile.provider.core.aggregate.AggregateUrlPolicy.redact(payload.url).contains("SECRET"))
        assertEquals(AudioQualityEvidence.ProviderDeclared, payload.qualityProfile?.evidence)
        assertFalse(payload.qualityProfile?.isLossless == true)
    }

    @Test
    fun `vkeys 明文音频地址在审核 CDN 白名单内升级 HTTPS`() = runBlocking {
        val payload = provider().resolve(track("tx:000T1Ws32MWrUj"), "320k")
        assertIs<org.feeluown.mobile.PlaybackPayload>(payload)
        assertTrue(payload.url.startsWith("https://ws.stream.qqmusic.qq.com/"))
        assertTrue(payload.url.contains("vkey=SECRET"))
        assertFalse(org.feeluown.mobile.provider.core.aggregate.AggregateUrlPolicy.redact(payload.url).contains("SECRET"))
    }

    @Test
    fun `无合规后端的平台明确失败而不伪造播放结果`() = runBlocking {
        val result = provider().resolveDetailed(track("kw:5960811"), "320k")
        assertIs<AggregateResolutionResult.Failure>(result)
        assertEquals(AggregateFailureKind.UnsupportedPlatform, result.failure.failureKind)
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
