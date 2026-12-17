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
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val SEARCH_FIXTURE = """
{
  "data": [
    {
      "id": "937qObw",
      "title": "Open Wide",
      "duration": 166,
      "is_streamable": true,
      "is_available": true,
      "permalink": "/iLLPeTiLL/open-wide",
      "license": null,
      "user": { "name": "@iLLPeTiLL", "handle": "iLLPeTiLL" },
      "artwork": {
        "480x480": "https://v.monophonic.digital/content/cover/480x480.jpg",
        "150x150": "https://v.monophonic.digital/content/cover/150x150.jpg"
      }
    },
    {
      "id": "not-streamable",
      "title": "Broken Entry",
      "duration": 10,
      "is_streamable": false,
      "is_available": true
    }
  ]
}
"""

private const val DETAIL_FIXTURE = """
{
  "data": {
    "id": "937qObw",
    "title": "Open Wide (refreshed)",
    "duration": 166,
    "is_streamable": true,
    "is_available": true,
    "permalink": "/iLLPeTiLL/open-wide",
    "license": null,
    "user": { "name": "@iLLPeTiLL", "handle": "iLLPeTiLL" },
    "artwork": {
      "480x480": "https://v.monophonic.digital/content/cover/480x480.jpg"
    }
  }
}
"""

/**
 * 长青独立 Provider 的本地单元测试（K6.5，Audius 公开 API）。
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

    private fun provider(client: HttpClient) =
        ChangqingIndependentProvider(
            providerCredentials = InMemoryProviderCredentialStore(),
            httpClient = client,
        )

    @Test
    fun searchMapsAudiusFieldsAndKeepsConservativeLicense() = runTest {
        var requested = ""
        val result = provider(mockClient(SEARCH_FIXTURE) { requested = it }).search("open wide")

        assertEquals(1, result.tracks.size, "不可播放的曲目必须被过滤")
        assertNull(result.failure)
        val track = result.tracks.single()
        assertEquals("changqing-independent:937qObw", track.id)
        assertEquals("Open Wide", track.title)
        assertEquals("@iLLPeTiLL", track.artists)
        assertEquals(166_000L, track.durationMs)
        assertEquals("https://v.monophonic.digital/content/cover/480x480.jpg", track.coverUrl)
        assertTrue(track.providerTags.contains("changqing-independent"))
        assertTrue(track.providerTags.contains("audius"))
        assertTrue(track.providerTags.contains("open-catalog"))
        assertTrue(track.providerTags.contains("coverage:open-catalog-alternative"))
        assertNotNull(track.license)
        assertEquals("UNKNOWN", track.license?.licenseType)
        assertTrue(track.license?.playLicense == true, "is_streamable=true 只代表可播放")
        assertEquals(DownloadPermissionStatus.UNKNOWN, track.license?.downloadPermissionStatus)
        assertEquals(false, track.license?.downloadLicense)
        assertTrue(requested.contains("/tracks/search"))
        assertTrue(requested.contains("query=open%20wide"))
        assertTrue(requested.contains("app_name=feeluown"))
    }

    @Test
    fun emptyKeywordNeverCallsNetwork() = runTest {
        val client = HttpClient(MockEngine { error("空关键词不得发请求") })
        val result = provider(client).search("   ")
        assertTrue(result.tracks.isEmpty())
        assertNull(result.failure)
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

        val empty = provider(mockClient("""{"data":[]}"""))
        assertNull(empty.search("nomatch").failure)
    }

    @Test
    fun resolveRefreshesStreamUrlInsteadOfReusingSearchLink() = runTest {
        var detailRequested = false
        val client = HttpClient(
            MockEngine { request ->
                val url = request.url.toString()
                if (url.contains("/tracks/937qObw?")) {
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
        val track = p.search("open wide").tracks.single()
        val payload = p.resolve(track, qualityPolicy = "any")

        assertNotNull(payload)
        assertTrue(detailRequested, "播放前必须重新调用详情接口")
        assertEquals(
            "https://api.audius.co/v1/tracks/937qObw/stream?app_name=feeluown",
            payload.url,
        )
        assertEquals("Open Wide (refreshed)", payload.title)
        assertEquals(ChangqingIndependentProvider.ID, payload.source)
        assertEquals(ChangqingIndependentProvider.QUALITY_LABEL, payload.audioQuality)
        assertEquals(ChangqingIndependentProvider.NAME, payload.providerName)
    }

    @Test
    fun nonStreamableDetailReturnsNullInsteadOfFakeUrl() = runTest {
        val client = HttpClient(
            MockEngine {
                respond(
                    """{"data":{"id":"x1","title":"No Stream","is_streamable":false}}""",
                    HttpStatusCode.OK,
                    headersOf(HttpHeaders.ContentType, "application/json"),
                )
            },
        )
        val p = provider(client)
        val track = p.search("x").tracks.firstOrNull() ?: run {
            // 搜索夹具里没有 x1，直接构造统一 Track 验证 resolve 门禁。
            org.feeluown.mobile.MusicTrack(
                id = "changqing-independent:x1",
                title = "No Stream",
                artists = "",
                album = "",
                source = ChangqingIndependentProvider.ID,
                sourceType = org.feeluown.mobile.TrackSourceType.Provider,
                providerId = "changqing-independent:x1",
            )
        }
        assertNull(p.resolve(track, "any"))
    }

    @Test
    fun factoryUsesInjectedNetworkAndIndependentIdentity() = runTest {
        val http = ProviderHttpClient(mockClient(SEARCH_FIXTURE))
        val dependencies = ProviderRuntimeDependencies(
            http = http,
            credentials = InMemoryProviderCredentialStore(),
        )
        val created = ChangqingIndependentProviderFactory().create(dependencies)

        assertEquals(ChangqingIndependentProvider.ID, created.id)
        assertEquals("长青替代", created.name.substringBefore(" · "))
        assertTrue(created.name.contains("Audius"), "必须明示实际来源是 Audius 开放曲库")
        assertTrue(created.features.isEmpty(), "不暴露未实现的登录/下载等能力")
    }
}
