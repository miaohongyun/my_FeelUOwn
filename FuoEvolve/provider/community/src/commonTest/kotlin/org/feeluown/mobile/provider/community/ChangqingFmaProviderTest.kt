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

private const val FMA_SEARCH_HTML = """
<div class="views-row">
  <div data-track-info='{"id":"114849","handle":"Auto_Ran_Star_Tropic","url":"https:\/\/freemusicarchive.org\/music\/Piano__Elektron\/2015021275957958\/Auto_Ran_Star_Tropic\/","title":"Auto Ran Star Tropic","artistName":"Piano \u0026 Elektron","albumTitle":"microSong Entries","playbackUrl":"https:\/\/freemusicarchive.org\/track\/Auto_Ran_Star_Tropic\/stream\/"}'></div>
  <span class="inline-flex items-center">00:15</span>
</div>
"""

private const val FMA_TRACK_HTML = """
<html>
  <body>
    <div data-track-info='{"id":"114849","handle":"Auto_Ran_Star_Tropic","url":"https:\/\/freemusicarchive.org\/music\/Piano__Elektron\/2015021275957958\/Auto_Ran_Star_Tropic\/","title":"Auto Ran Star Tropic (fresh)","artistName":"Piano \u0026 Elektron","albumTitle":"microSong Entries","playbackUrl":"https:\/\/freemusicarchive.org\/track\/Auto_Ran_Star_Tropic\/stream\/?fresh=1"}'></div>
    <span class="duration">00:15</span>
    <a rel="license" href="https://creativecommons.org/publicdomain/zero/1.0/">CC0</a>
  </body>
</html>
"""

/** 长青第二独立来源 Provider（Free Music Archive）本地单元测试，仅使用 MockEngine。 */
class ChangqingFmaProviderTest {

    private fun mockClient(body: String, contentType: String = "text/html", onRequest: (String) -> Unit = {}): HttpClient =
        HttpClient(
            MockEngine { request ->
                onRequest(request.url.toString())
                respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, contentType))
            },
        )

    private fun provider(client: HttpClient) = ChangqingFmaProvider(
        providerCredentials = InMemoryProviderCredentialStore(),
        httpClient = client,
    )

    @Test
    fun searchMapsFmaFieldsAndKeepsConservativeLicense() = runTest {
        var requested = ""
        val result = provider(mockClient(FMA_SEARCH_HTML) { requested = it }).search("piano")

        assertEquals(1, result.tracks.size)
        assertNull(result.failure)
        val track = result.tracks.single()
        assertEquals("changqing-fma:114849", track.id)
        assertEquals("Auto Ran Star Tropic", track.title)
        assertEquals("Piano & Elektron", track.artists)
        assertEquals("microSong Entries", track.album)
        assertEquals(15_000L, track.durationMs)
        assertEquals("https://freemusicarchive.org/music/Piano__Elektron/2015021275957958/Auto_Ran_Star_Tropic/", track.providerUrl)
        assertTrue(track.providerTags.contains("changqing-fma"))
        assertTrue(track.providerTags.contains("fma"))
        assertTrue(track.providerTags.contains("open-catalog"))
        assertTrue(track.providerTags.contains("target:changqing"))
        assertTrue(track.providerTags.contains("coverage:open-catalog-alternative"))
        assertTrue(track.providerTags.contains("source-identity:fma"))
        assertTrue(track.providerTags.contains("license:see-track-page"))
        assertFalse(track.providerTags.any { it.startsWith("cc:") }, "搜索页未取到许可时不得伪造 CC 标签")

        val license = assertNotNull(track.license)
        assertEquals("UNKNOWN", license.licenseType, "搜索页不提供逐曲许可，必须保守标记 UNKNOWN")
        assertTrue(license.playLicense, "在线播放可用")
        assertFalse(license.downloadLicense, "未知下载许可不得视为可下载")
        assertEquals(DownloadPermissionStatus.UNKNOWN, license.downloadPermissionStatus)
        assertEquals("fma-search:license-not-fetched", license.licenseSource)
        assertEquals(track.providerUrl, license.downloadPermissionEvidence)
        assertFalse(canDownloadTrack(track), "未知下载许可必须被下载门禁拒绝")
        assertEquals(DownloadPermissionStatus.UNKNOWN, evaluateDownloadPermission(track).status)

        assertTrue(requested.startsWith("https://freemusicarchive.org/search?quicksearch=piano"))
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
    fun resolveRefreshesTrackPageAndMapsLicenseFromDetail() = runTest {
        var detailRequests = 0
        val client = HttpClient(
            MockEngine { request ->
                val url = request.url.toString()
                if (url.startsWith("https://freemusicarchive.org/search")) {
                    respond(FMA_SEARCH_HTML, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/html"))
                } else {
                    detailRequests += 1
                    respond(FMA_TRACK_HTML, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/html"))
                }
            },
        )
        val p = provider(client)
        val track = p.search("piano").tracks.single()
        val payload = p.resolve(track, "any")

        assertNotNull(payload)
        assertTrue(detailRequests >= 1, "播放前必须重新取曲目页")
        assertEquals("https://freemusicarchive.org/track/Auto_Ran_Star_Tropic/stream/?fresh=1", payload.url)
        assertEquals("Auto Ran Star Tropic (fresh)", payload.title)
        assertEquals("Piano & Elektron", payload.artists)
        assertEquals(15_000L, payload.durationMs)
        assertEquals(ChangqingFmaProvider.ID, payload.source)
        assertEquals(ChangqingFmaProvider.QUALITY_LABEL, payload.audioQuality)
        assertEquals(ChangqingFmaProvider.NAME, payload.providerName)
        assertTrue(payload.headers.isEmpty(), "FMA 音频不需要额外请求头")

        // 曲目页解析出的 CC0 许可可被解析器识别（搜索结果本身仍保守为 UNKNOWN）。
        val detail = FmaCatalogApi(client).trackByPageUrl(track.providerUrl!!)
        assertNotNull(detail)
        assertEquals("CC0", detail.standardLicense?.code)
        assertEquals("CC0", detail.licenseName)
    }

    @Test
    fun resolveRetriesWhenFirstDetailFetchHasNoAudio() = runTest {
        var detailRequests = 0
        val client = HttpClient(
            MockEngine { request ->
                val url = request.url.toString()
                if (url.startsWith("https://freemusicarchive.org/search")) {
                    respond(FMA_SEARCH_HTML, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/html"))
                } else {
                    detailRequests += 1
                    if (detailRequests < 2) {
                        respond("<html>temporary</html>", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/html"))
                    } else {
                        respond(FMA_TRACK_HTML, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/html"))
                    }
                }
            },
        )
        val p = provider(client)
        val track = p.search("piano").tracks.single()
        val payload = p.resolve(track, "any")
        assertNotNull(payload)
        assertEquals(2, detailRequests, "第一次详情无音频应重试")
        assertEquals("https://freemusicarchive.org/track/Auto_Ran_Star_Tropic/stream/?fresh=1", payload.url)
    }

    @Test
    fun resolveReturnsNullWhenDetailNeverHasAudioOrPageUrlMissing() = runTest {
        val noAudio = HttpClient(
            MockEngine { respond("<html></html>", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/html")) },
        )
        val p = provider(noAudio)
        val searchTrack = provider(mockClient(FMA_SEARCH_HTML)).search("piano").tracks.single()
        assertNull(p.resolve(searchTrack, "any"))
        assertNull(p.resolve(searchTrack.copy(providerUrl = null), "any"), "缺少曲目页地址时不得猜测播放地址")
    }

    @Test
    fun factoryCreatesIndependentProviderIdentity() = runTest {
        val http = ProviderHttpClient(mockClient(FMA_SEARCH_HTML))
        val dependencies = ProviderRuntimeDependencies(
            http = http,
            credentials = InMemoryProviderCredentialStore(),
        )
        val created = ChangqingFmaProviderFactory().create(dependencies)
        assertEquals(ChangqingFmaProvider.ID, created.id)
        assertTrue(created.name.contains("长青替代"))
        assertTrue(created.name.contains("Free Music Archive"))
        assertTrue(created.features.isEmpty())
        assertTrue(created.id != "changqing-independent", "FMA 必须是独立 Provider，不得复用 Audius 的 ID")
    }
}
