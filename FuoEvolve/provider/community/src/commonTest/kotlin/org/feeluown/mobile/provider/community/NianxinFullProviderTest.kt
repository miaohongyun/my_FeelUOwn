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

private const val SCOTT_SEARCH_JSON = """
[
  {
    "id": 6057,
    "link": "https://www.scottbuckley.com.au/library/in-this-moment/",
    "title": { "rendered": "In This Moment" },
    "content": { "rendered": "<p>A bittersweet meditation for intimate solo piano.</p>\n<p><a href=\"https://www.scottbuckley.com.au/library/wp-content/uploads/2026/08/InThisMoment.mp3\">MP3 (Full Mix)</a></p>\n<p><a href=\"http://creativecommons.org/licenses/by/4.0/\" rel=\"license\">CC BY 4.0</a></p>" }
  },
  {
    "id": 6058,
    "link": "https://www.scottbuckley.com.au/library/no-license/",
    "title": { "rendered": "No License Track" },
    "content": { "rendered": "<p><a href=\"https://www.scottbuckley.com.au/library/wp-content/uploads/no-license.mp3\">MP3</a></p>" }
  }
]
"""

private const val SCOTT_POST_JSON = """
{
  "id": 6057,
  "link": "https://www.scottbuckley.com.au/library/in-this-moment/",
  "title": { "rendered": "In This Moment (fresh)" },
  "content": { "rendered": "<p>Refreshed.</p><p><a href=\"https://www.scottbuckley.com.au/library/wp-content/uploads/2026/08/InThisMoment-fresh.mp3\">MP3</a></p><p><a href=\"https://creativecommons.org/licenses/by/4.0/\">CC BY 4.0</a></p>" }
}
"""

/** 念心完整曲目替代 Provider（Scott Buckley）本地单元测试，仅使用 MockEngine。 */
class NianxinFullProviderTest {

    private fun mockClient(body: String, onRequest: (String) -> Unit = {}): HttpClient =
        HttpClient(
            MockEngine { request ->
                onRequest(request.url.toString())
                respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
            },
        )

    private fun provider(client: HttpClient) = NianxinFullProvider(
        providerCredentials = InMemoryProviderCredentialStore(),
        httpClient = client,
    )

    @Test
    fun searchMapsScottBuckleyFieldsAndCcByLicense() = runTest {
        var requested = ""
        val result = provider(mockClient(SCOTT_SEARCH_JSON) { requested = it }).search("piano")

        assertEquals(2, result.tracks.size)
        assertNull(result.failure)
        val track = result.tracks.first()
        assertEquals("nianxin-scottbuckley:6057", track.id)
        assertEquals("In This Moment", track.title)
        assertEquals("Scott Buckley", track.artists)
        assertEquals("", track.album)
        assertEquals("https://www.scottbuckley.com.au/library/in-this-moment/", track.providerUrl)
        assertTrue(track.providerTags.contains("nianxin-scottbuckley"))
        assertTrue(track.providerTags.contains("scottbuckley"))
        assertTrue(track.providerTags.contains("open-catalog"))
        assertTrue(track.providerTags.contains("target:nianxin"))
        assertTrue(track.providerTags.contains("coverage:open-catalog-alternative"))
        assertTrue(track.providerTags.contains("source-identity:scottbuckley"))
        assertTrue(track.providerTags.contains("full-track"), "完整曲目必须与 30 秒试听区分")
        assertTrue(track.providerTags.contains("cc:BY"))
        assertTrue(track.providerTags.any { it.startsWith("license-url:https://creativecommons.org/licenses/by/4.0") })
        assertFalse(track.providerTags.contains("preview-only"), "完整曲目不得带试听标签")

        val license = assertNotNull(track.license)
        assertEquals("CC BY", license.licenseType)
        assertTrue(license.playLicense)
        assertFalse(license.downloadLicense, "即使 CC BY 也未经项目下载方式验收，不得视为可下载")
        assertTrue(license.commercialUseAllowed)
        assertTrue(license.derivativesAllowed)
        assertTrue(license.redistributionAllowed)
        assertEquals("scottbuckley-wp:content-license-link", license.licenseSource)
        assertEquals(DownloadPermissionStatus.UNKNOWN, license.downloadPermissionStatus)
        assertFalse(canDownloadTrack(track))
        assertEquals(DownloadPermissionStatus.UNKNOWN, evaluateDownloadPermission(track).status)

        assertTrue(requested.startsWith("https://www.scottbuckley.com.au/library/wp-json/wp/v2/posts?search=piano"))
        assertTrue(requested.contains("per_page=10"))
    }

    @Test
    fun missingLicenseLinkIsTreatedConservativelyAsUnknown() = runTest {
        val result = provider(mockClient(SCOTT_SEARCH_JSON)).search("piano")
        val track = result.tracks.first { it.id.endsWith(":6058") }
        assertFalse(track.providerTags.any { it.startsWith("cc:") })
        val license = assertNotNull(track.license)
        assertEquals("UNKNOWN", license.licenseType)
        assertTrue(license.playLicense)
        assertFalse(license.downloadLicense)
        assertFalse(license.commercialUseAllowed)
        assertFalse(license.derivativesAllowed)
        assertFalse(license.redistributionAllowed)
        assertEquals("scottbuckley-wp:missing-license-link", license.licenseSource)
        assertEquals(DownloadPermissionStatus.UNKNOWN, license.downloadPermissionStatus)
        assertFalse(canDownloadTrack(track))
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
        assertNull(provider(mockClient("[]")).search("nomatch").failure)
    }

    @Test
    fun resolveRefreshesPostByIdAndReturnsFreshAudio() = runTest {
        var detailRequests = 0
        val client = HttpClient(
            MockEngine { request ->
                val url = request.url.toString()
                if (url.contains("/posts/6057")) {
                    detailRequests += 1
                    respond(SCOTT_POST_JSON, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                } else {
                    respond(SCOTT_SEARCH_JSON, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                }
            },
        )
        val p = provider(client)
        val track = p.search("piano").tracks.first()
        val payload = p.resolve(track, "any")

        assertNotNull(payload)
        assertEquals(1, detailRequests, "播放前必须按文章 id 重新取详情")
        assertEquals(
            "https://www.scottbuckley.com.au/library/wp-content/uploads/2026/08/InThisMoment-fresh.mp3",
            payload.url,
        )
        assertEquals("In This Moment (fresh)", payload.title)
        assertEquals("Scott Buckley", payload.artists)
        assertEquals(NianxinFullProvider.ID, payload.source)
        assertEquals(NianxinFullProvider.QUALITY_LABEL, payload.audioQuality)
        assertEquals(NianxinFullProvider.NAME, payload.providerName)
        assertTrue(payload.headers.isEmpty())
    }

    @Test
    fun resolveRetriesAndReturnsNullWhenNeverAvailable() = runTest {
        var detailRequests = 0
        val flaky = HttpClient(
            MockEngine { request ->
                val url = request.url.toString()
                if (url.contains("/posts/6057")) {
                    detailRequests += 1
                    if (detailRequests < 3) {
                        respond("not json", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                    } else {
                        respond(SCOTT_POST_JSON, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                    }
                } else {
                    respond(SCOTT_SEARCH_JSON, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                }
            },
        )
        val p = provider(flaky)
        val track = p.search("piano").tracks.first()
        val payload = p.resolve(track, "any")
        assertNotNull(payload)
        assertEquals(3, detailRequests, "详情失败应按上限重试")

        val broken = provider(
            HttpClient(
                MockEngine { request ->
                    if (request.url.toString().contains("/posts/")) {
                        respond("boom", HttpStatusCode.InternalServerError)
                    } else {
                        respond(SCOTT_SEARCH_JSON, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                    }
                },
            ),
        )
        val brokenTrack = broken.search("piano").tracks.first()
        assertNull(broken.resolve(brokenTrack, "any"))
    }

    @Test
    fun factoryCreatesFullTrackProviderDistinctFromPreview() = runTest {
        val http = ProviderHttpClient(mockClient(SCOTT_SEARCH_JSON))
        val dependencies = ProviderRuntimeDependencies(
            http = http,
            credentials = InMemoryProviderCredentialStore(),
        )
        val created = NianxinFullProviderFactory().create(dependencies)
        assertEquals(NianxinFullProvider.ID, created.id)
        assertTrue(created.name.contains("念心替代"))
        assertTrue(created.name.contains("Scott Buckley"))
        assertTrue(created.name != NianxinPreviewProvider.NAME, "完整曲目与 30 秒试听必须是不同展示名")
        assertTrue(created.id != NianxinPreviewProvider.ID, "完整曲目 Provider 不得复用试听 Provider 的 ID")
        assertTrue(created.features.isEmpty())
    }
}
