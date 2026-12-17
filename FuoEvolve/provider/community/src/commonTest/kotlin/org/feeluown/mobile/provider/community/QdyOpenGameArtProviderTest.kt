package org.feeluown.mobile.provider.community

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import org.feeluown.mobile.DownloadPermissionStatus
import org.feeluown.mobile.ProviderFailureKind
import org.feeluown.mobile.canDownloadTrack
import org.feeluown.mobile.evaluateDownloadPermission
import org.feeluown.mobile.provider.core.InMemoryProviderCredentialStore
import org.feeluown.mobile.provider.core.ProviderRuntimeDependencies
import org.feeluown.mobile.provider.core.network.ProviderHttpClient
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val OGA_SEARCH_HTML = """
<div class="views-row"><a href="/content/faq">FAQ</a></div>
<div class="views-row"><a href="/content/emotional-piano-loop">Emotional piano loop</a></div>
<div class="views-row"><a href="/content/jrpg2-piano">JRPG2 Piano</a></div>
"""

private const val OGA_DETAIL_HTML = """
<html>
  <head>
    <meta name="dcterms.title" content="Emotional piano loop (fresh)">
    <meta name="dcterms.creator" content="extenz">
  </head>
  <body>
    <div class="field-name-field-art-licenses">
      <a href="http://creativecommons.org/publicdomain/zero/1.0/">CC0</a>
      <span class='license-name'>CC0</span>
    </div>
    <audio><source src="https://opengameart.org/sites/default/files/styles/audio_with_background/public/audio_preview/untitled.mp3"></audio>
    <audio><source src="https://opengameart.org/sites/default/files/audio_preview/untitled.mp3.ogg"></audio>
    <a href="https://opengameart.org/sites/default/files/untitled.mp3?fresh=1">Download</a>
  </body>
</html>
"""

/** 全豆要独立替代 Provider（OpenGameArt）本地单元测试，仅使用 MockEngine。 */
class QdyOpenGameArtProviderTest {

    private fun mockClient(body: String, onRequest: (String) -> Unit = {}): HttpClient =
        HttpClient(
            MockEngine { request ->
                onRequest(request.url.toString())
                respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/html"))
            },
        )

    private fun provider(client: HttpClient) = QdyOpenGameArtProvider(
        providerCredentials = InMemoryProviderCredentialStore(),
        httpClient = client,
    )

    @Test
    fun searchMapsItemsAndMarksUnknownLicenseConservatively() = runTest {
        var requested = ""
        val result = provider(mockClient(OGA_SEARCH_HTML) { requested = it }).search("piano")

        assertEquals(2, result.tracks.size, "FAQ 等非作品链接必须被过滤")
        assertNull(result.failure)
        val track = result.tracks.first()
        assertEquals("qdy-opengameart:emotional-piano-loop", track.id)
        assertEquals("Emotional piano loop", track.title)
        assertEquals("OpenGameArt 社区", track.artists)
        assertEquals("https://opengameart.org/content/emotional-piano-loop", track.providerUrl)
        assertTrue(track.providerTags.contains("qdy-opengameart"))
        assertTrue(track.providerTags.contains("opengameart"))
        assertTrue(track.providerTags.contains("open-catalog"))
        assertTrue(track.providerTags.contains("target:qdy"))
        assertTrue(track.providerTags.contains("coverage:open-catalog-alternative"))
        assertTrue(track.providerTags.contains("source-identity:opengameart"))
        assertTrue(track.providerTags.contains("license:see-item-page"))

        val license = assertNotNull(track.license)
        assertEquals("UNKNOWN", license.licenseType, "搜索页不提供逐作品许可，必须保守标记 UNKNOWN")
        assertTrue(license.playLicense)
        assertFalse(license.downloadLicense)
        assertFalse(license.commercialUseAllowed)
        assertFalse(license.derivativesAllowed)
        assertFalse(license.redistributionAllowed)
        assertEquals(DownloadPermissionStatus.UNKNOWN, license.downloadPermissionStatus)
        assertEquals("opengameart-search:license-not-fetched", license.licenseSource)
        assertEquals(track.providerUrl, license.downloadPermissionEvidence)
        assertFalse(canDownloadTrack(track), "未知下载许可必须被下载门禁拒绝")
        assertEquals(DownloadPermissionStatus.UNKNOWN, evaluateDownloadPermission(track).status)

        assertTrue(requested.startsWith("https://opengameart.org/art-search?keys=piano"))
    }

    @Test
    fun emptyKeywordNeverCallsNetwork() = runTest {
        val client = HttpClient(MockEngine { error("空关键词不得发请求") })
        val result = provider(client).search("   ")
        assertTrue(result.tracks.isEmpty())
        assertNull(result.failure)
    }

    @Test
    fun failuresAreClassifiedAndEmptyResultIsNotFailure() = runTest {
        val httpError = HttpClient(MockEngine { respond("boom", HttpStatusCode.InternalServerError) })
        assertEquals(
            ProviderFailureKind.UpstreamContractChanged,
            provider(httpError).search("piano").failure?.kind,
        )
        val networkError = HttpClient(MockEngine { throw RuntimeException("network down") })
        assertEquals(ProviderFailureKind.Network, provider(networkError).search("piano").failure?.kind)
        assertNull(provider(mockClient("<html></html>")).search("nomatch").failure)
    }

    @Test
    fun resolveFetchesItemPageAndReturnsFullAudioNotPreview() = runTest {
        var detailRequests = 0
        val client = HttpClient(
            MockEngine { request ->
                val url = request.url.toString()
                if (url.startsWith("https://opengameart.org/art-search")) {
                    respond(OGA_SEARCH_HTML, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/html"))
                } else {
                    detailRequests += 1
                    respond(OGA_DETAIL_HTML, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/html"))
                }
            },
        )
        val p = provider(client)
        val track = p.search("piano").tracks.first()
        val payload = p.resolve(track, "any")

        assertNotNull(payload)
        assertTrue(detailRequests >= 1, "播放前必须重新取作品页")
        assertEquals("https://opengameart.org/sites/default/files/untitled.mp3?fresh=1", payload.url)
        assertFalse(payload.url.contains("audio_preview"), "不得把试听预览地址当完整音频")
        assertFalse(payload.url.contains("/styles/"), "不得把缩略样式地址当完整音频")
        assertEquals("Emotional piano loop (fresh)", payload.title)
        assertEquals("extenz", payload.artists)
        assertEquals(QdyOpenGameArtProvider.ID, payload.source)
        assertEquals(QdyOpenGameArtProvider.QUALITY_LABEL, payload.audioQuality)
        assertEquals(QdyOpenGameArtProvider.NAME, payload.providerName)
        assertTrue(payload.headers.isEmpty())

        val detail = OpenGameArtCatalogApi(client).trackBySlug("emotional-piano-loop")
        assertNotNull(detail)
        assertEquals("CC0", detail.standardLicense?.code)
    }

    @Test
    fun resolveRetriesAndReturnsNullWhenDetailUnavailable() = runTest {
        var detailRequests = 0
        val flaky = HttpClient(
            MockEngine { request ->
                val url = request.url.toString()
                if (url.startsWith("https://opengameart.org/art-search")) {
                    respond(OGA_SEARCH_HTML, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/html"))
                } else {
                    detailRequests += 1
                    if (detailRequests < 2) {
                        respond("<html>no audio</html>", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/html"))
                    } else {
                        respond(OGA_DETAIL_HTML, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/html"))
                    }
                }
            },
        )
        val p = provider(flaky)
        val track = p.search("piano").tracks.first()
        val payload = p.resolve(track, "any")
        assertNotNull(payload)
        assertEquals(2, detailRequests, "第一次详情无音频应重试")

        val broken = provider(
            HttpClient(
                MockEngine { request ->
                    if (request.url.toString().contains("/content/")) {
                        respond("boom", HttpStatusCode.InternalServerError)
                    } else {
                        respond(OGA_SEARCH_HTML, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/html"))
                    }
                },
            ),
        )
        val brokenTrack = broken.search("piano").tracks.first()
        assertNull(broken.resolve(brokenTrack, "any"))
        assertNull(broken.resolve(brokenTrack.copy(providerId = "qdy-opengameart:../bad"), "any"), "非法 slug 不得发请求")
    }

    @Test
    fun factoryCreatesIndependentProviderIdentity() = runTest {
        val http = ProviderHttpClient(mockClient(OGA_SEARCH_HTML))
        val dependencies = ProviderRuntimeDependencies(
            http = http,
            credentials = InMemoryProviderCredentialStore(),
        )
        val created = QdyOpenGameArtProviderFactory().create(dependencies)
        assertEquals(QdyOpenGameArtProvider.ID, created.id)
        assertTrue(created.name.contains("全豆要替代"))
        assertTrue(created.name.contains("OpenGameArt"))
        assertTrue(created.features.isEmpty())
    }
}
