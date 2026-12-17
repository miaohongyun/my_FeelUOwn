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

private const val ITUNES_SEARCH_FIXTURE = """
{
  "resultCount": 2,
  "results": [
    {
      "wrapperType": "track",
      "kind": "song",
      "trackId": 1441626752,
      "trackName": "屋頂",
      "artistName": "Landy Wen & Jay Chou",
      "collectionName": "有點野",
      "trackTimeMillis": 225000,
      "previewUrl": "https://audio-ssl.itunes.apple.com/itunes-assets/preview.m4a",
      "trackViewUrl": "https://music.apple.com/us/album/1441626579?i=1441626752",
      "artworkUrl100": "https://is1.mzstatic.com/image/thumb/100x100bb.jpg"
    },
    {
      "wrapperType": "track",
      "kind": "music-video",
      "trackId": 1,
      "trackName": "Video",
      "previewUrl": "https://audio-ssl.itunes.apple.com/video.m4v"
    }
  ]
}
"""

private const val ITUNES_LOOKUP_FIXTURE = """
{
  "resultCount": 1,
  "results": [
    {
      "wrapperType": "track",
      "kind": "song",
      "trackId": 1441626752,
      "trackName": "屋頂",
      "artistName": "Landy Wen & Jay Chou",
      "collectionName": "有點野",
      "trackTimeMillis": 225000,
      "previewUrl": "https://audio-ssl.itunes.apple.com/itunes-assets/preview.m4a?fresh=1",
      "trackViewUrl": "https://music.apple.com/us/album/1441626579?i=1441626752",
      "artworkUrl100": "https://is1.mzstatic.com/image/thumb/100x100bb.jpg"
    }
  ]
}
"""

/** 念心部分替代 Provider（Apple 30 秒试听）本地单元测试，仅使用 MockEngine。 */
class NianxinPreviewProviderTest {

    private fun mockClient(body: String, onRequest: (String) -> Unit = {}): HttpClient =
        HttpClient(
            MockEngine { request ->
                onRequest(request.url.toString())
                respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
            },
        )

    private fun provider(client: HttpClient) = NianxinPreviewProvider(
        providerCredentials = InMemoryProviderCredentialStore(),
        httpClient = client,
    )

    @Test
    fun searchMapsOnlySongsAndMarksPreviewOnly() = runTest {
        var requested = ""
        val result = provider(mockClient(ITUNES_SEARCH_FIXTURE) { requested = it }).search("屋顶")

        assertEquals(1, result.tracks.size, "非歌曲类型必须被过滤")
        assertNull(result.failure)
        val track = result.tracks.single()
        assertEquals("nianxin-preview:1441626752", track.id)
        assertEquals("屋頂", track.title)
        assertEquals("Landy Wen & Jay Chou", track.artists)
        assertEquals("有點野", track.album)
        assertEquals(30_000L, track.durationMs, "只播放 30 秒试听，时长不得显示完整曲目长度")
        assertTrue(track.providerTags.contains("nianxin-preview"))
        assertTrue(track.providerTags.contains("itunes-preview"))
        assertTrue(track.providerTags.contains("preview-only"))
        assertTrue(track.providerTags.contains("coverage:preview-30s"))
        assertNotNull(track.license)
        assertEquals("PREVIEW-ONLY", track.license?.licenseType)
        assertEquals(true, track.license?.playLicense)
        assertEquals(false, track.license?.downloadLicense)
        assertEquals(DownloadPermissionStatus.DENIED, track.license?.downloadPermissionStatus)
        assertTrue(requested.contains("itunes.apple.com/search"))
        assertTrue(requested.contains("media=music"))
        assertTrue(requested.contains("entity=song"))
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
            MockEngine { respond("boom", HttpStatusCode.InternalServerError) },
        )
        assertEquals(
            ProviderFailureKind.UpstreamContractChanged,
            provider(httpError).search("x").failure?.kind,
        )
        val networkError = HttpClient(MockEngine { throw RuntimeException("network down") })
        assertEquals(ProviderFailureKind.Network, provider(networkError).search("x").failure?.kind)
        assertNull(provider(mockClient("""{"results":[]}""")).search("nomatch").failure)
    }

    @Test
    fun resolveUsesLookupAndRefreshesPreviewUrl() = runTest {
        var lookupRequested = false
        val client = HttpClient(
            MockEngine { request ->
                val url = request.url.toString()
                if (url.contains("/lookup?id=1441626752")) {
                    lookupRequested = true
                    respond(
                        ITUNES_LOOKUP_FIXTURE,
                        HttpStatusCode.OK,
                        headersOf(HttpHeaders.ContentType, "application/json"),
                    )
                } else {
                    respond(
                        ITUNES_SEARCH_FIXTURE,
                        HttpStatusCode.OK,
                        headersOf(HttpHeaders.ContentType, "application/json"),
                    )
                }
            },
        )
        val p = provider(client)
        val track = p.search("屋顶").tracks.single()
        val payload = p.resolve(track, "any")

        assertNotNull(payload)
        assertTrue(lookupRequested, "播放前必须通过 lookup 重新取地址")
        assertEquals("https://audio-ssl.itunes.apple.com/itunes-assets/preview.m4a?fresh=1", payload.url)
        assertEquals(30_000L, payload.durationMs)
        assertEquals(NianxinPreviewProvider.ID, payload.source)
        assertEquals(NianxinPreviewProvider.QUALITY_LABEL, payload.audioQuality)
        assertEquals(NianxinPreviewProvider.NAME, payload.providerName)
    }

    @Test
    fun factoryCreatesPreviewProviderIdentity() = runTest {
        val http = ProviderHttpClient(mockClient(ITUNES_SEARCH_FIXTURE))
        val dependencies = ProviderRuntimeDependencies(
            http = http,
            credentials = InMemoryProviderCredentialStore(),
        )
        val created = NianxinPreviewProviderFactory().create(dependencies)
        assertEquals(NianxinPreviewProvider.ID, created.id)
        assertTrue(created.name.contains("念心替代"))
        assertTrue(created.name.contains("30 秒试听"))
        assertTrue(created.features.isEmpty())
    }
}
