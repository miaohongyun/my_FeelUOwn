package org.feeluown.mobile.provider.changqing

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import org.feeluown.mobile.DownloadPermissionStatus
import org.feeluown.mobile.ProviderFailureKind
import org.feeluown.mobile.provider.core.InMemoryProviderCredentialStore
import org.feeluown.mobile.provider.core.ProviderRuntimeDependencies
import org.feeluown.mobile.provider.core.network.ProviderHttpClient
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val SEARCH_FIXTURE = """
{
  "headers": { "status": "success", "results_count": 2 },
  "results": [
    {
      "id": "2268631",
      "name": "Open Road",
      "artist_name": "The Phillip Traum Group",
      "album_name": "Road Songs",
      "duration": 214,
      "audio": "https://prod-1.storage.jamendo.com/?trackid=2268631&format=mp32",
      "image": "https://usercontent.jamendo.com/?type=album&id=1&width=400",
      "shareurl": "https://www.jamendo.com/track/2268631",
      "license_ccurl": "http://creativecommons.org/licenses/by-nc-nd/3.0/"
    },
    {
      "id": 42,
      "name": "Broken Entry",
      "audio": ""
    }
  ]
}
"""

private const val DETAIL_FIXTURE = """
{
  "headers": { "results_count": 1 },
  "results": [
    {
      "id": "2268631",
      "name": "Open Road (refreshed)",
      "artist_name": "The Phillip Traum Group",
      "album_name": "Road Songs",
      "duration": 214,
      "audio": "https://prod-1.storage.jamendo.com/?trackid=2268631&format=mp32&fresh=1",
      "license_ccurl": "http://creativecommons.org/licenses/by-nc-nd/3.0/"
    }
  ]
}
"""

/**
 * 长青独立 Provider 的本地单元测试。
 *
 * 只用 MockEngine，不访问真实网络，也不读取长青历史脚本。
 */
class ChangqingIndependentProviderTest {

    private fun mockClient(body: String, onRequest: (String) -> Unit = {}): HttpClient =
        HttpClient(
            MockEngine { request ->
                onRequest(request.url.toString())
                respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
            },
        )

    private fun provider(client: HttpClient, clientId: String? = "test-client") =
        ChangqingIndependentProvider(
            providerCredentials = InMemoryProviderCredentialStore(),
            clientIdProvider = { clientId },
            httpClient = client,
        )

    @Test
    fun searchMapsRealOpenCatalogFieldsAndKeepsLicenseEvidence() = runTest {
        var requested = ""
        val result = provider(mockClient(SEARCH_FIXTURE) { requested = it }).search("open road")

        assertEquals(1, result.tracks.size)
        assertNull(result.failure)
        val track = result.tracks.single()
        assertEquals("changqing-independent:2268631", track.id)
        assertEquals("Open Road", track.title)
        assertEquals("The Phillip Traum Group", track.artists)
        assertEquals(214_000L, track.durationMs)
        assertTrue(track.providerTags.contains("changqing-independent"))
        assertTrue(track.providerTags.contains("open-catalog"))
        assertTrue(track.providerTags.contains("cc:BY-NC-ND"))
        assertTrue(track.providerTags.any { it.startsWith("license-url:http://creativecommons.org/") })
        assertTrue(track.providerTags.contains("coverage:open-catalog-alternative"))
        assertNotNull(track.license)
        assertEquals("CC BY-NC-ND", track.license?.licenseType)
        assertEquals(false, track.license?.commercialUseAllowed)
        assertEquals(false, track.license?.derivativesAllowed)
        assertEquals(DownloadPermissionStatus.UNKNOWN, track.license?.downloadPermissionStatus)
        assertTrue(requested.contains("client_id=test-client"))
        assertTrue(requested.contains("search=open%20road"))
    }

    @Test
    fun missingClientIdReportsFailureAndNeverCallsNetwork() = runTest {
        val client = HttpClient(MockEngine { error("没有 client_id 时不得发请求") })
        val result = provider(client, clientId = null).search("anything")

        assertTrue(result.tracks.isEmpty())
        assertEquals(ProviderFailureKind.ContentUnavailable, result.failure?.kind)
        assertEquals(ChangqingIndependentProvider.ID, result.failure?.providerId)
    }

    @Test
    fun httpAndNetworkFailuresAreNotReportedAsEmptySearch() = runTest {
        val httpError = HttpClient(
            MockEngine { respond("""{"error":"boom"}""", HttpStatusCode.InternalServerError) },
        )
        assertEquals(
            ProviderFailureKind.UpstreamContractChanged,
            provider(httpError).search("x").failure?.kind,
        )

        val networkError = HttpClient(MockEngine { throw RuntimeException("network down") })
        assertEquals(ProviderFailureKind.Network, provider(networkError).search("x").failure?.kind)

        val empty = provider(mockClient("""{"headers":{"results_count":0},"results":[]}"""))
        assertNull(empty.search("nomatch").failure)
    }

    @Test
    fun resolveRefreshesPlaybackUrlInsteadOfReusingSearchLink() = runTest {
        var detailRequested = false
        val client = HttpClient(
            MockEngine { request ->
                if (request.url.toString().contains("id=2268631")) {
                    detailRequested = true
                    respond(
                        DETAIL_FIXTURE,
                        HttpStatusCode.OK,
                        headersOf(HttpHeaders.ContentType, "application/json"),
                    )
                } else {
                    respond(
                        SEARCH_FIXTURE,
                        HttpStatusCode.OK,
                        headersOf(HttpHeaders.ContentType, "application/json"),
                    )
                }
            },
        )
        val p = provider(client)
        val track = p.search("open road").tracks.single()
        val payload = p.resolve(track, qualityPolicy = "any")

        assertNotNull(payload)
        assertTrue(detailRequested)
        assertTrue(payload.url.contains("fresh=1"), "播放前必须重新取地址")
        assertEquals(ChangqingIndependentProvider.ID, payload.source)
        assertEquals(ChangqingIndependentProvider.QUALITY_LABEL, payload.audioQuality)
        assertEquals(ChangqingIndependentProvider.NAME, payload.providerName)
        assertFalse(payload.url.contains("trackid=2268631&format=mp32&from=") && !payload.url.contains("fresh"))
    }

    @Test
    fun factoryUsesInjectedNetworkAndIndependentIdentity() = runTest {
        val http = ProviderHttpClient(mockClient(SEARCH_FIXTURE))
        val dependencies = ProviderRuntimeDependencies(
            http = http,
            credentials = InMemoryProviderCredentialStore(),
        )
        val created = ChangqingIndependentProviderFactory { "test-client" }.create(dependencies)

        assertEquals(ChangqingIndependentProvider.ID, created.id)
        assertEquals("长青替代", created.name.substringBefore(" · "))
        assertTrue(created.features.isEmpty(), "不暴露未实现的登录/下载等能力")
    }
}
