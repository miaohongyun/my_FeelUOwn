package org.feeluown.mobile.provider.quandouya

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import org.feeluown.mobile.AudioQualityEvidence
import org.feeluown.mobile.MusicTrack
import org.feeluown.mobile.PlaybackPayload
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

/** K6.19 全豆要聚合音源合规接入回归测试。 */
class QuandouyaProviderTest {

    private fun mockClient(): HttpClient = HttpClient(MockEngine { request ->
        val url = request.url.toString()
        when {
            url.contains("music.163.com/api/search/get") -> respond(
                """{"result":{"songs":[{"id":28815250,"name":"平凡之路","duration":302000,"artists":[{"name":"朴树"}],"album":{"name":"猎户星座"}}]}}""",
                headers = headersOf(HttpHeaders.ContentType, "application/json"),
            )
            url.contains("music-api.gdstudio.xyz") -> respond(
                """{"url":"https://m701.music.126.net/2026/a.mp3?vkey=SECRET","br":320,"size":12087507}""",
                headers = headersOf(HttpHeaders.ContentType, "application/json"),
            )
            else -> respond("{}", headers = headersOf(HttpHeaders.ContentType, "application/json"))
        }
    })

    private fun provider(): QuandouyaProvider {
        val store = InMemoryProviderCredentialStore()
        return QuandouyaProvider(
            providerCredentials = store,
            dependencies = ProviderRuntimeDependencies(http = ProviderHttpClient(mockClient()), credentials = store),
        )
    }

    private fun track(identity: String): MusicTrack = MusicTrack(
        id = "${QuandouyaProvider.ID}:$identity",
        title = "平凡之路",
        artists = "朴树",
        album = "猎户星座",
        source = QuandouyaProvider.ID,
        sourceType = TrackSourceType.Provider,
        providerId = "${QuandouyaProvider.ID}:$identity",
        durationMs = 302_000L,
    )

    @Test
    fun `来源链台账隔离会员权益硬编码凭据明文 HTTP 与试听`() {
        assertEquals(1, QuandouyaSourceChain.ENABLED_BACKENDS.size)
        assertEquals("qdy-gdstudio-wy", QuandouyaSourceChain.ENABLED_BACKENDS.single().backendId)
        assertEquals("gdstudio-api-php", QuandouyaSourceChain.ENABLED_BACKENDS.single().upstreamKey)
        assertEquals(10, QuandouyaSourceChain.UPSTREAM_CHAIN_ORDER.size)
        assertTrue(QuandouyaSourceChain.AUDITED_BACKENDS.any {
            it.disposition == AggregateBackendDisposition.RejectedMembershipBypass && it.backendId == "qsvip-qishui"
        })
        assertTrue(QuandouyaSourceChain.AUDITED_BACKENDS.any {
            it.disposition == AggregateBackendDisposition.RejectedEmbeddedSecret && it.backendId == "suyinQQ"
        })
        assertTrue(QuandouyaSourceChain.AUDITED_BACKENDS.any {
            it.disposition == AggregateBackendDisposition.RejectedPreviewOnly && it.backendId == "suyin163"
        })
        assertTrue(QuandouyaSourceChain.ENABLED_BACKENDS.all {
            it.credentialRequirement == AggregateCredentialRequirement.None && it.transport == "https"
        })
    }

    @Test
    fun `星海主 API 合规解析不伪造无损且不泄漏 vkey`() = runBlocking {
        val payload = provider().resolve(track("wy:28815250"), "320k")
        assertIs<PlaybackPayload>(payload)
        assertEquals(QuandouyaProvider.ID, payload.source)
        assertTrue(payload.url.startsWith("https://m701.music.126.net/"))
        assertTrue(payload.url.contains("vkey=SECRET"))
        assertFalse(org.feeluown.mobile.provider.core.aggregate.AggregateUrlPolicy.redact(payload.url).contains("SECRET"))
        assertEquals(AudioQualityEvidence.ProviderDeclared, payload.qualityProfile?.evidence)
        assertFalse(payload.qualityProfile?.isLossless == true)
    }

    @Test
    fun `汽水 VIP 与无合规后端平台返回失败`() = runBlocking {
        val provider = provider()
        val qs = provider.resolveDetailed(track("qs:12345"), "320k")
        assertIs<AggregateResolutionResult.Failure>(qs)
        assertEquals(AggregateFailureKind.UnsupportedPlatform, qs.failure.failureKind)
        val kg = provider.resolveDetailed(track("kg:ABC"), "320k")
        assertIs<AggregateResolutionResult.Failure>(kg)
        assertEquals(AggregateFailureKind.UnsupportedPlatform, kg.failure.failureKind)
    }

    @Test
    fun `后端级追踪包含来源标识与 upstreamKey 便于定位故障`() = runBlocking {
        val result = provider().resolveDetailed(track("wy:28815250"), "320k")
        assertIs<AggregateResolutionResult.Success>(result)
        assertEquals("qdy-gdstudio-wy", result.audio.backendId)
        assertEquals("gdstudio-api-php", result.audio.upstreamKey)
        assertEquals("quandouya-aggregate", result.audio.sourceId)
        assertTrue(result.audio.attempts.any { it.outcome == "success" })
    }
}
