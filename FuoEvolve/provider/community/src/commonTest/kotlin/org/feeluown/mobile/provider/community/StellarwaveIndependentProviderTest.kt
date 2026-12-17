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

private const val CCMIXTER_SEARCH_FIXTURE = """
[
  {
    "upload_id": 71581,
    "upload_name": "Valley Breeze",
    "user_name": "Javolenus",
    "upload_tags": ",jazz,piano,instrumental,",
    "file_page_url": "https://ccmixter.org/files/Javolenus/71581",
    "license_url": "https://creativecommons.org/licenses/by-nc/4.0/",
    "license_name": "Attribution Noncommercial (4.0)",
    "files": [
      {
        "file_nicname": "mp3",
        "file_format_info": { "mime_type": "audio/mpeg", "ps": "3:01" },
        "download_url": "https://ccmixter.org/content/Javolenus/Javolenus_-_Valley_Breeze.mp3"
      },
      {
        "file_nicname": "flac",
        "file_format_info": { "mime_type": "audio/x-flac", "ps": "3:07" },
        "download_url": "https://ccmixter.org/content/Javolenus/Javolenus_-_Valley_Breeze.flac"
      }
    ]
  },
  {
    "upload_id": 999,
    "upload_name": "No Audio",
    "user_name": "Nobody",
    "files": []
  }
]
"""

private const val CCMIXTER_DETAIL_FIXTURE = """
[
  {
    "upload_id": 71581,
    "upload_name": "Valley Breeze (fresh)",
    "user_name": "Javolenus",
    "file_page_url": "https://ccmixter.org/files/Javolenus/71581",
    "license_url": "https://creativecommons.org/licenses/by-nc/4.0/",
    "license_name": "Attribution Noncommercial (4.0)",
    "files": [
      {
        "file_nicname": "mp3",
        "file_format_info": { "mime_type": "audio/mpeg", "ps": "3:01" },
        "download_url": "https://ccmixter.org/content/Javolenus/Javolenus_-_Valley_Breeze.mp3?fresh=1"
      }
    ]
  }
]
"""

/** 星澜替代 Provider（ccMixter）本地单元测试，仅使用 MockEngine。 */
class StellarwaveIndependentProviderTest {

    private fun mockClient(body: String, onRequest: (String) -> Unit = {}): HttpClient =
        HttpClient(
            MockEngine { request ->
                onRequest(request.url.toString())
                respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
            },
        )

    private fun provider(client: HttpClient) = StellarwaveIndependentProvider(
        providerCredentials = InMemoryProviderCredentialStore(),
        httpClient = client,
    )

    @Test
    fun searchMapsCcMixterFieldsAndLicense() = runTest {
        var requested = ""
        val result = provider(mockClient(CCMIXTER_SEARCH_FIXTURE) { requested = it }).search("jazz")

        assertEquals(1, result.tracks.size, "没有音频文件的条目必须被过滤")
        assertNull(result.failure)
        val track = result.tracks.single()
        assertEquals("stellarwave-independent:71581", track.id)
        assertEquals("Valley Breeze", track.title)
        assertEquals("Javolenus", track.artists)
        assertEquals(181_000L, track.durationMs)
        assertTrue(track.providerTags.contains("stellarwave-independent"))
        assertTrue(track.providerTags.contains("ccmixter"))
        assertTrue(track.providerTags.contains("open-catalog"))
        assertTrue(track.providerTags.contains("cc:BY-NC"))
        assertTrue(track.providerTags.contains("coverage:open-catalog-alternative"))
        assertNotNull(track.license)
        assertEquals("CC BY-NC", track.license?.licenseType)
        assertEquals(false, track.license?.commercialUseAllowed)
        assertEquals(true, track.license?.derivativesAllowed)
        assertEquals(false, track.license?.downloadLicense)
        assertEquals(DownloadPermissionStatus.UNKNOWN, track.license?.downloadPermissionStatus)
        assertTrue(requested.contains("ccmixter.org/api/query"))
        assertTrue(requested.contains("search=jazz"))
        assertTrue(requested.contains("ids=").not(), "搜索不得误用详情参数")
    }

    @Test
    fun emptyKeywordNeverCallsNetwork() = runTest {
        val client = HttpClient(MockEngine { error("空关键词不得发请求") })
        val result = provider(client).search("  ")
        assertTrue(result.tracks.isEmpty())
        assertNull(result.failure)
    }

    @Test
    fun failuresAreClassifiedAndEmptyResultIsNotFailure() = runTest {
        val httpError = HttpClient(
            MockEngine { respond("boom", HttpStatusCode.InternalServerError) },
        )
        assertEquals(
            ProviderFailureKind.UpstreamContractChanged,
            provider(httpError).search("jazz").failure?.kind,
        )
        val networkError = HttpClient(MockEngine { throw RuntimeException("network down") })
        assertEquals(ProviderFailureKind.Network, provider(networkError).search("jazz").failure?.kind)
        assertNull(provider(mockClient("[]")).search("nomatch").failure)
    }

    @Test
    fun resolveRefreshesUrlAndPassesRefererHeaderForAudio() = runTest {
        var detailRequested = false
        val client = HttpClient(
            MockEngine { request ->
                val url = request.url.toString()
                if (url.contains("ids=71581")) {
                    detailRequested = true
                    respond(
                        CCMIXTER_DETAIL_FIXTURE,
                        HttpStatusCode.OK,
                        headersOf(HttpHeaders.ContentType, "application/json"),
                    )
                } else {
                    respond(
                        CCMIXTER_SEARCH_FIXTURE,
                        HttpStatusCode.OK,
                        headersOf(HttpHeaders.ContentType, "application/json"),
                    )
                }
            },
        )
        val p = provider(client)
        val track = p.search("jazz").tracks.single()
        val payload = p.resolve(track, "any")

        assertNotNull(payload)
        assertTrue(detailRequested, "播放前必须重新取详情")
        assertEquals("https://ccmixter.org/content/Javolenus/Javolenus_-_Valley_Breeze.mp3?fresh=1", payload.url)
        assertEquals("https://ccmixter.org/", payload.headers["Referer"], "ccMixter 音频必须带站内 Referer")
        assertEquals(StellarwaveIndependentProvider.ID, payload.source)
        assertEquals(StellarwaveIndependentProvider.QUALITY_LABEL, payload.audioQuality)
        assertEquals(StellarwaveIndependentProvider.NAME, payload.providerName)
    }

    @Test
    fun factoryCreatesIndependentProviderIdentity() = runTest {
        val http = ProviderHttpClient(mockClient(CCMIXTER_SEARCH_FIXTURE))
        val dependencies = ProviderRuntimeDependencies(
            http = http,
            credentials = InMemoryProviderCredentialStore(),
        )
        val created = StellarwaveIndependentProviderFactory().create(dependencies)
        assertEquals(StellarwaveIndependentProvider.ID, created.id)
        assertTrue(created.name.contains("星澜替代"))
        assertTrue(created.name.contains("ccMixter"))
        assertTrue(created.features.isEmpty())
    }
}
