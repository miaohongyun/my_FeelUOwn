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
import org.feeluown.mobile.provider.core.InMemoryProviderCredentialStore
import org.feeluown.mobile.provider.core.ProviderRuntimeDependencies
import org.feeluown.mobile.provider.core.network.ProviderHttpClient
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val OPENAUDIO_SEARCH_FIXTURE = """
{
  "count": 2,
  "results": [
    {
      "id": 522745,
      "title": "Piano theme (Extended)",
      "content_category": "music",
      "is_playable": true,
      "license": "cc-by-4.0",
      "listen_url": "/api/v2/listen/c56eabe5-18e3-46a7-bdbf-03cf3b5209ac/",
      "uploads": [
        {
          "uuid": "9fd428a7",
          "duration": 342,
          "mimetype": "audio/opus",
          "listen_url": "/api/v2/listen/c56eabe5-18e3-46a7-bdbf-03cf3b5209ac/?upload=9fd428a7"
        }
      ],
      "artist_credit": [
        { "credit": "Tcarisland" },
        { "artist": { "name": "Alexandr Zhelanov" } }
      ],
      "album": { "title": "Piano" },
      "cover": null
    },
    {
      "id": 535553,
      "title": "Podcast Episode",
      "content_category": "podcast",
      "is_playable": true,
      "license": null,
      "listen_url": "/api/v2/listen/aaaaaaaa/",
      "uploads": [{ "duration": 11111, "listen_url": "/api/v2/listen/aaaaaaaa/" }]
    }
  ]
}
"""

private const val OPENAUDIO_DETAIL_FIXTURE = """
{
  "id": 522745,
  "title": "Piano theme (refreshed)",
  "content_category": "music",
  "is_playable": true,
  "license": "cc-by-4.0",
  "listen_url": "/api/v2/listen/c56eabe5-18e3-46a7-bdbf-03cf3b5209ac/",
  "uploads": [
    {
      "duration": 342,
      "mimetype": "audio/opus",
      "listen_url": "/api/v2/listen/c56eabe5-18e3-46a7-bdbf-03cf3b5209ac/?upload=9fd428a7"
    }
  ],
  "artist_credit": [{ "credit": "Tcarisland" }],
  "album": { "title": "Piano" }
}
"""

/** 元力菌替代 Provider（open.audio）本地单元测试，仅使用 MockEngine。 */
class YuanliIndependentProviderTest {

    private fun mockClient(body: String, onRequest: (String) -> Unit = {}): HttpClient =
        HttpClient(
            MockEngine { request ->
                onRequest(request.url.toString())
                respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
            },
        )

    private fun provider(client: HttpClient) = YuanliIndependentProvider(
        providerCredentials = InMemoryProviderCredentialStore(),
        httpClient = client,
    )

    @Test
    fun searchFiltersPodcastsAndMapsCcLicense() = runTest {
        var requested = ""
        val result = provider(mockClient(OPENAUDIO_SEARCH_FIXTURE) { requested = it }).search("piano")

        assertEquals(1, result.tracks.size, "播客与不可播放内容必须被过滤")
        assertNull(result.failure)
        val track = result.tracks.single()
        assertEquals("yuanli-independent:522745", track.id)
        assertEquals("Piano theme (Extended)", track.title)
        assertEquals("Tcarisland, Alexandr Zhelanov", track.artists)
        assertEquals("Piano", track.album)
        assertEquals(342_000L, track.durationMs)
        assertTrue(track.providerTags.contains("yuanli-independent"))
        assertTrue(track.providerTags.contains("open-audio"))
        assertTrue(track.providerTags.contains("open-catalog"))
        assertTrue(track.providerTags.contains("cc:BY"))
        assertTrue(track.providerTags.contains("coverage:open-catalog-alternative"))
        assertNotNull(track.license)
        assertEquals("CC BY", track.license?.licenseType)
        assertEquals(true, track.license?.commercialUseAllowed)
        assertEquals(false, track.license?.downloadLicense)
        assertEquals(DownloadPermissionStatus.UNKNOWN, track.license?.downloadPermissionStatus)
        assertTrue(requested.contains("open.audio/api/v2/tracks/"))
        assertTrue(requested.contains("q=piano"))
        assertTrue(requested.contains("page_size=20"))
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
        val httpError = HttpClient(
            MockEngine { respond("boom", HttpStatusCode.BadGateway) },
        )
        assertEquals(
            ProviderFailureKind.UpstreamContractChanged,
            provider(httpError).search("piano").failure?.kind,
        )
        val networkError = HttpClient(MockEngine { throw RuntimeException("network down") })
        assertEquals(ProviderFailureKind.Network, provider(networkError).search("piano").failure?.kind)
        assertNull(provider(mockClient("""{"results":[]}""")).search("nomatch").failure)
    }

    @Test
    fun resolveRefreshesListenUrlFromDetailEndpoint() = runTest {
        var detailRequested = false
        val client = HttpClient(
            MockEngine { request ->
                val url = request.url.toString()
                if (url.contains("/tracks/522745/")) {
                    detailRequested = true
                    respond(
                        OPENAUDIO_DETAIL_FIXTURE,
                        HttpStatusCode.OK,
                        headersOf(HttpHeaders.ContentType, "application/json"),
                    )
                } else {
                    respond(
                        OPENAUDIO_SEARCH_FIXTURE,
                        HttpStatusCode.OK,
                        headersOf(HttpHeaders.ContentType, "application/json"),
                    )
                }
            },
        )
        val p = provider(client)
        val track = p.search("piano").tracks.single()
        val payload = p.resolve(track, "any")

        assertNotNull(payload)
        assertTrue(detailRequested, "播放前必须重新取详情")
        assertEquals(
            "https://open.audio/api/v2/listen/c56eabe5-18e3-46a7-bdbf-03cf3b5209ac/",
            payload.url,
            "必须使用曲目级 listen_url；upload 级 ?upload= 地址实测会返回 500",
        )
        assertTrue(payload.headers.isEmpty())
        assertEquals("Piano theme (refreshed)", payload.title)
        assertEquals(YuanliIndependentProvider.ID, payload.source)
        assertEquals(YuanliIndependentProvider.QUALITY_LABEL, payload.audioQuality)
        assertEquals(YuanliIndependentProvider.NAME, payload.providerName)
    }

    @Test
    fun factoryCreatesIndependentProviderIdentity() = runTest {
        val http = ProviderHttpClient(mockClient(OPENAUDIO_SEARCH_FIXTURE))
        val dependencies = ProviderRuntimeDependencies(
            http = http,
            credentials = InMemoryProviderCredentialStore(),
        )
        val created = YuanliIndependentProviderFactory().create(dependencies)
        assertEquals(YuanliIndependentProvider.ID, created.id)
        assertTrue(created.name.contains("元力菌替代"))
        assertTrue(created.name.contains("open.audio"))
        assertTrue(created.features.isEmpty())
    }
}
