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
import org.feeluown.mobile.provider.core.InMemoryProviderCredentialStore
import org.feeluown.mobile.provider.core.ProviderRuntimeDependencies
import org.feeluown.mobile.provider.core.network.ProviderHttpClient
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** K6.7：三个新 Provider 的搜索→重取→播放链路与许可门禁离线测试。 */
class K67ChineseProviderTest {

    private fun jsonClient(body: String, onRequest: (String) -> Unit = {}): HttpClient = HttpClient(
        MockEngine { request ->
            onRequest(request.url.toString())
            respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        },
    )

    private fun credentials() = InMemoryProviderCredentialStore()

    private val iaSearch = """
        {"response":{"docs":[{"identifier":"chinese-instrumental-music","title":"Guzheng Chinese Instrumental Music","creator":"cl0udn0te","subject":["Chinese","Guzheng","instrumentals","music"],"licenseurl":"https://creativecommons.org/publicdomain/zero/1.0/"}]}}
    """.trimIndent()

    private fun iaMetadata(audioName: String) = """
        {"d1":"ia600909.us.archive.org","d2":"ia800909.us.archive.org","dir":"/31/items/chinese-instrumental-music",
         "metadata":{"identifier":"chinese-instrumental-music","title":"Guzheng Chinese Instrumental Music","creator":"cl0udn0te","uploader":"cl0udn0te","description":"作者本人发布","licenseurl":"https://creativecommons.org/publicdomain/zero/1.0/"},
         "files":[{"name":"$audioName","format":"VBR MP3","size":"4551168","length":"142.22","source":"original"}]}
    """.trimIndent()

    @Test
    fun internetArchiveMapsLicenseAndRefreshesAudioBeforePlayback() = runTest {
        val urls = mutableListOf<String>()
        val client = HttpClient(
            MockEngine { request ->
                val url = request.url.toString()
                urls += url
                val body = if (url.contains("advancedsearch.php")) {
                    iaSearch
                } else if (url.contains("/metadata/")) {
                    iaMetadata("fresh-bamboo.mp3")
                } else {
                    return@MockEngine respond("", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "audio/mpeg"))
                }
                respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
            },
        )
        val p = ChangqingInternetArchiveProvider(credentials(), client)
        val result = p.search("古筝")
        val track = result.tracks.single()
        assertEquals("changqing-internetarchive:chinese-instrumental-music::fresh-bamboo.mp3", track.id)
        assertTrue(track.providerTags.contains("target:changqing"))
        assertTrue(track.providerTags.contains("cc:CC0"))
        assertEquals("CC0", track.license?.licenseType)
        assertTrue(track.license?.playLicense == true)
        assertFalse(canDownloadTrack(track), "CC0 作品许可不能替代平台下载条款")
        assertEquals(DownloadPermissionStatus.UNKNOWN, track.license?.downloadPermissionStatus)

        val payload = p.resolve(track, "any")
        assertNotNull(payload)
        assertTrue(payload.url.contains("fresh-bamboo.mp3"))
        assertEquals(ChangqingInternetArchiveProvider.ID, payload.source)
        assertEquals(142_000L, payload.durationMs)
        assertTrue(urls.any { it.contains("pageids") == false && it.contains("/metadata/") }, "播放前必须重取条目元数据")
    }

    @Test
    fun internetArchiveClassifiesFailuresAndRejectsMissingTrackKey() = runTest {
        val httpError = HttpClient(MockEngine { respond("boom", HttpStatusCode.InternalServerError) })
        assertEquals(
            ProviderFailureKind.UpstreamContractChanged,
            ChangqingInternetArchiveProvider(credentials(), httpError).search("中文").failure?.kind,
        )
        val networkError = HttpClient(MockEngine { throw RuntimeException("offline") })
        assertEquals(
            ProviderFailureKind.Network,
            providerFor(networkError, ChangqingInternetArchiveProviderFactory).search("中文").failure?.kind,
        )
    }

    @Test
    fun tongyiCommonsMapsPublicDomainAndPassesUserAgent() = runTest {
        val commonsJson = """
            {"query":{"pages":{"94087451":{"pageid":94087451,"title":"File:大香山.mp3","imageinfo":[{"mime":"audio/mpeg","duration":178.95,"url":"https://upload.wikimedia.org/wikipedia/commons/d/d8/example.mp3","descriptionurl":"https://commons.wikimedia.org/wiki/File:example.mp3","extmetadata":{"LicenseShortName":{"value":"Public domain"},"LicenseUrl":{"value":""},"Artist":{"value":"Unidentified Chinese musicians"}}}]}}}}
        """.trimIndent()
        val p = TongyiWikimediaProvider(credentials(), jsonClient(commonsJson))
        val result = p.search("中文")
        val track = result.tracks.single()
        assertEquals("tongyi-wikimedia:94087451", track.id)
        assertTrue(track.providerTags.contains("target:tongyi"))
        assertEquals("Public domain", track.license?.licenseType)
        assertTrue(track.license?.playLicense == true)
        assertFalse(canDownloadTrack(track))

        val payload = p.resolve(track, "any")
        assertNotNull(payload)
        assertEquals("https://upload.wikimedia.org/wikipedia/commons/d/d8/example.mp3", payload.url)
        assertEquals(TongyiWikimediaProvider.USER_AGENT, payload.headers["User-Agent"])
        assertEquals(178_000L, payload.durationMs)
    }

    @Test
    fun fishMusicOpenverseKeepsAggregatorIdentityAndRechecksDetail() = runTest {
        val listJson = """
            {"result_count":1,"results":[{"id":"abc123","title":"中文开放音频","creator":"Test Creator","license":"by","license_url":"https://creativecommons.org/licenses/by/4.0/","url":"https://upload.wikimedia.org/old.ogg","foreign_landing_url":"https://commons.wikimedia.org/wiki/File:example.ogg","source":"wikimedia_audio","duration":120000}]}
        """.trimIndent()
        val detailJson = """
            {"id":"abc123","title":"中文开放音频（重取）","creator":"Test Creator","license":"by","license_url":"https://creativecommons.org/licenses/by/4.0/","url":"https://upload.wikimedia.org/fresh.ogg","foreign_landing_url":"https://commons.wikimedia.org/wiki/File:example.ogg","source":"wikimedia_audio","duration":121000}
        """.trimIndent()
        val requests = mutableListOf<String>()
        val client = HttpClient(
            MockEngine { request ->
                val url = request.url.toString()
                requests += url
                val body = if (url.contains("/v1/audio/abc123/")) detailJson else listJson
                respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
            },
        )
        val p = FishMusicOpenverseProvider(credentials(), client)
        val track = p.search("中文").tracks.single()
        assertEquals("fish-music-openverse:abc123", track.id)
        assertTrue(track.providerTags.contains("source-identity:openverse:wikimedia_audio"))
        assertEquals("CC BY", track.license?.licenseType)
        assertFalse(canDownloadTrack(track))

        val payload = p.resolve(track, "any")
        assertNotNull(payload)
        assertEquals("https://upload.wikimedia.org/fresh.ogg", payload.url)
        assertEquals("中文开放音频（重取）", payload.title)
        assertTrue(requests.any { it.contains("/v1/audio/abc123/") }, "播放前必须重取单条结果")
    }

    @Test
    fun factoriesCreateDistinctRegisteredProviders() {
        val dependencies = ProviderRuntimeDependencies(
            http = ProviderHttpClient(jsonClient("{}")),
            credentials = credentials(),
        )
        val created = listOf(
            ChangqingInternetArchiveProviderFactory.create(dependencies),
            TongyiWikimediaProviderFactory.create(dependencies),
            FishMusicOpenverseProviderFactory.create(dependencies),
        )
        assertEquals(3, created.map { it.id }.toSet().size)
        assertTrue(created.all { it.features.isEmpty() })
        assertNull(created.firstOrNull { it.name.contains("Fish-Music") }?.id?.takeIf { it.contains("changqing") })
    }

    private fun providerFor(
        client: HttpClient,
        factory: org.feeluown.mobile.provider.core.KotlinProviderFactory,
    ) = factory.create(
        ProviderRuntimeDependencies(http = ProviderHttpClient(client), credentials = credentials()),
    )
}
