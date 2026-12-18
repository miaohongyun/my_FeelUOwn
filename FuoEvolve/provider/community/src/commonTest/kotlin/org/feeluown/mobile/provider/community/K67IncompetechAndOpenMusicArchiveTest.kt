package org.feeluown.mobile.provider.community

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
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

/** K6.7：Incompetech 与 Open Music Archive 两个直连验证来源的离线测试。 */
class K67IncompetechAndOpenMusicArchiveTest {

    private val noopClient = HttpClient(MockEngine { error("解析测试不应发请求") })

    private fun credentials() = InMemoryProviderCredentialStore()

    private fun jsonClient(body: String, onRequest: (String) -> Unit = {}): HttpClient = HttpClient(
        MockEngine { request ->
            onRequest(request.url.toString())
            respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        },
    )

    private val piecesJson = """
        [
          {"title":"Guzheng City","filename":"Guzheng City.mp3","length":"00:01:54","instruments":"Guzheng, Percussion (Dhol)","genre":"25","bpm":"120","description":"Hotel lobby with Chinese zither.","feel":"Bright, Calming","uploaded":"2021-01-01","isrc":"USUAN2100001","collection":null},
          {"title":"Shenyang","filename":"Shenyang.mp3","length":"00:02:31","instruments":"Erhu, Pipa, Yangqin, Percussion","genre":"22","bpm":"90","description":"Folk traditions named after a Chinese city.","feel":"Bright, Relaxed","uploaded":"2016-01-01","isrc":"USUAN1600066","collection":"10"},
          {"title":"Nu Flute","filename":"Nu Flute.mp3","length":"00:01:23","instruments":"Flute, Strings","genre":"25","bpm":"70","description":"Eastern flute-like reed-like instrument - the Dizi.","feel":"Calming","uploaded":"2011-01-01","isrc":"USUAN1100680","collection":null},
          {"title":"The Britons","filename":"The Britons.mp3","length":"00:05:07","instruments":"Lute, Recorder","genre":"22","bpm":"180","description":"Tavern music.","feel":"Medieval","uploaded":"2026-06-29","isrc":"USUAN2600004","collection":null}
        ]
    """.trimIndent()

    private fun omaEntry(
        artist: String,
        title: String,
        audio: String,
        licenseHref: String,
        licenseText: String,
        duration: String,
    ): String = """
        <p align="left"><span class="bodytitles">$artist</span><br><span class="bodytrackname">$title</span><br>
        Written by Someone<br>Performed by $artist<br>Recording date: 1928<br>Cat Number: Test<br>
        Duration: $duration<br>License: <a href="$licenseHref" class="link" target="_blank">$licenseText</a><br/>
        Tags for this recording: <a href="browse_tag.php?tag=blues" class="link"><strong>blues</strong></a> /
        <a href="audio/$audio" class="link" target="_blank"><strong>Download MP3</strong></a></p>
    """.trimIndent()

    private val omaHtml = listOf(
        "<html><body><span class=\"bodytext\"><strong>3 recording(s) found</strong></span>",
        omaEntry(
            artist = "Pine Top Smith",
            title = "Pinetop&#039;s Blues",
            audio = "Pinetops_Blues.mp3",
            licenseHref = "https://wiki.creativecommons.org/wiki/Public_domain",
            licenseText = "Public Domain",
            duration = "02&#039;55&quot;",
        ),
        omaEntry(
            artist = "The Fishery Commission",
            title = "Brakeman&#039;s Blues",
            audio = "The_Fishery_Commission_Brakemans_Blues.mp3",
            licenseHref = "https://creativecommons.org/licenses/by-sa/4.0/",
            licenseText = "(cc) by-sa 4.0",
            duration = "5:42",
        ),
        omaEntry(
            artist = "Unknown License Act",
            title = "All Rights Reserved Blues",
            audio = "Unknown.mp3",
            licenseHref = "https://example.org/all-rights-reserved",
            licenseText = "All rights reserved",
            duration = "",
        ),
        omaEntry(
            artist = "Space File Band",
            title = "White House Blues",
            audio = "White House Blues by Charlie Poole.mp3",
            licenseHref = "https://wiki.creativecommons.org/wiki/Public_domain",
            licenseText = "Public Domain",
            duration = "",
        ),
        "</body></html>",
    ).joinToString("\n")

    @Test
    fun incompetechParsesCatalogAndMatchesChineseInstrumentAliases() = runTest {
        val api = IncompetechCatalogApi(jsonClient(piecesJson))
        val pieces = api.parsePieces(piecesJson)
        assertEquals(4, pieces.size)
        val guzheng = pieces.first { it.title == "Guzheng City" }
        assertEquals(114, guzheng.durationSeconds)
        assertEquals("https://incompetech.com/music/royalty-free/mp3-royaltyfree/Guzheng%20City.mp3", guzheng.audioUrl)

        val byChinese = api.search("古筝")
        assertEquals(listOf("Guzheng City"), byChinese.tracks.map { it.title }, "古筝别名应匹配 guzheng")
        val byErhu = api.search("二胡")
        assertEquals(listOf("Shenyang"), byErhu.tracks.map { it.title })
        val byDizi = api.search("笛子")
        assertEquals(listOf("Nu Flute"), byDizi.tracks.map { it.title })
        assertTrue(api.search("tavern").tracks.single().title == "The Britons")
        assertTrue(IncompetechPiece.CATALOG_MAX_BYTES >= 881_512, "固定目录实测约 881 KiB，读取上限不能小于该值")
    }

    @Test
    fun incompetechProviderMapsCcByLicenseAndRefreshesBeforePlayback() = runTest {
        val urls = mutableListOf<String>()
        val client = jsonClient(piecesJson) { urls += it }
        val provider = YuningxiIncompetechProvider(credentials(), client)
        val track = provider.search("guzheng").tracks.single()
        assertEquals("yuningxi-incompetech:Guzheng%20City.mp3", track.id)
        assertTrue(track.providerTags.contains("target:yuningxi"))
        assertTrue(track.providerTags.contains("cc:BY"))
        assertTrue(track.providerTags.contains("coverage:chinese-instruments-instrumental"))
        assertEquals("CC BY", track.license?.licenseType)
        assertEquals("https://creativecommons.org/licenses/by/4.0/", track.license?.licenseUrl)
        assertTrue(track.license?.attribution?.contains("Kevin MacLeod") == true)
        assertEquals("incompetech:faq:cc-by-4.0", track.license?.licenseSource)
        assertTrue(track.license?.playLicense == true)
        assertFalse(canDownloadTrack(track), "CC BY 作品许可不等于项目下载授权")
        assertEquals(DownloadPermissionStatus.UNKNOWN, track.license?.downloadPermissionStatus)

        val payload = provider.resolve(track, "any")
        assertNotNull(payload)
        assertEquals("https://incompetech.com/music/royalty-free/mp3-royaltyfree/Guzheng%20City.mp3", payload.url)
        assertEquals("Kevin MacLeod", payload.artists)
        assertEquals(114_000L, payload.durationMs)
        assertEquals(YuningxiIncompetechProvider.ID, payload.source)
        assertTrue(urls.count { it.endsWith("pieces.json") } >= 2, "播放前必须重新拉取目录")
    }

    @Test
    fun incompetechClassifiesFailuresAndRejectsMissingFile() = runTest {
        val httpError = HttpClient(MockEngine { respond("boom", HttpStatusCode.InternalServerError) })
        assertEquals(
            ProviderFailureKind.UpstreamContractChanged,
            YuningxiIncompetechProvider(credentials(), httpError).search("古筝").failure?.kind,
        )
        val networkError = HttpClient(MockEngine { throw RuntimeException("offline") })
        assertEquals(
            ProviderFailureKind.Network,
            YuningxiIncompetechProvider(credentials(), networkError).search("古筝").failure?.kind,
        )
        val provider = YuningxiIncompetechProvider(credentials(), jsonClient(piecesJson))
        assertNull(provider.resolve(provider.search("guzheng").tracks.single().copy(id = "yuningxi-incompetech:missing.mp3"), "any"))
        assertNull(provider.resolve(provider.search("guzheng").tracks.single().copy(id = "wrong-prefix:Guzheng%20City.mp3"), "any"))
    }

    @Test
    fun openMusicArchiveParsesPerEntryLicenseDurationAndSkipsUnknown() {
        val tracks = OpenMusicArchiveCatalogApi(noopClient).parseSearchPage(omaHtml)
        assertEquals(3, tracks.size, "未知许可条目必须丢弃")
        val pd = tracks.first { it.title == "Pinetop's Blues" }
        assertEquals("Pine Top Smith", pd.artist)
        assertEquals(175, pd.durationSeconds)
        assertEquals("Public domain", pd.licenseName)
        assertTrue(pd.isPublicDomain)
        assertNull(pd.standardLicense)
        assertEquals("https://www.openmusicarchive.org/audio/Pinetops_Blues.mp3", pd.audioUrl)

        val bySa = tracks.first { it.title == "Brakeman's Blues" }
        assertEquals("CC BY-SA", bySa.licenseName)
        assertEquals("BY-SA", bySa.standardLicense?.code)
        assertEquals(342, bySa.durationSeconds)
        assertFalse(bySa.isPublicDomain)

        val spaced = tracks.first { it.title == "White House Blues" }
        assertEquals(
            "https://www.openmusicarchive.org/audio/White%20House%20Blues%20by%20Charlie%20Poole.mp3",
            spaced.audioUrl,
        )
    }

    @Test
    fun openMusicArchiveSearchPostsFormAndProviderRefreshesBeforePlayback() = runTest {
        val requests = mutableListOf<Pair<HttpMethod, String>>()
        val bodies = mutableListOf<String>()
        val client = HttpClient(
            MockEngine { request ->
                requests += request.method to request.url.toString()
                bodies += (request.body as? TextContent)?.text.orEmpty()
                respond(omaHtml, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/html"))
            },
        )
        val api = OpenMusicArchiveCatalogApi(client)
        val result = api.search("blues")
        assertTrue(result.tracks.isNotEmpty())
        assertEquals(2, requests.size, "曲名与艺人各发一次 POST 搜索")
        assertTrue(requests.all { it.first == HttpMethod.Post && it.second.endsWith("/search.php") })
        assertTrue(bodies.any { it.contains("keyword=blues") && it.contains("searchterm=SongTitle") })
        assertTrue(bodies.any { it.contains("keyword=blues") && it.contains("searchterm=Artist") })
        assertTrue(bodies.all { it.contains("Submit=Search") })

        val provider = FishMusicOpenMusicArchiveProvider(credentials(), client)
        val track = provider.search("blues").tracks.first { it.title == "Pinetop's Blues" }
        assertTrue(track.id.startsWith("fish-music-openmusicarchive:"))
        assertTrue(track.providerTags.contains("target:fish-music"))
        assertTrue(track.providerTags.contains("source-identity:openmusicarchive:audio/Pinetops_Blues.mp3"))
        assertEquals("Public domain", track.license?.licenseType)
        assertTrue(track.license?.playLicense == true)
        assertFalse(canDownloadTrack(track))
        assertEquals(DownloadPermissionStatus.UNKNOWN, track.license?.downloadPermissionStatus)

        val beforeResolve = requests.size
        val payload = provider.resolve(track, "any")
        assertNotNull(payload)
        assertEquals("https://www.openmusicarchive.org/audio/Pinetops_Blues.mp3", payload.url)
        assertEquals(175_000L, payload.durationMs)
        assertEquals(FishMusicOpenMusicArchiveProvider.ID, payload.source)
        assertTrue(requests.size > beforeResolve, "播放前必须重新搜索匹配音频路径")
        assertTrue(requests.drop(beforeResolve).all { it.first == HttpMethod.Post })
    }

    @Test
    fun openMusicArchiveClassifiesFailuresAndRejectsUnknownKey() = runTest {
        val httpError = HttpClient(MockEngine { respond("boom", HttpStatusCode.InternalServerError) })
        assertEquals(
            ProviderFailureKind.UpstreamContractChanged,
            FishMusicOpenMusicArchiveProvider(credentials(), httpError).search("blues").failure?.kind,
        )
        val networkError = HttpClient(MockEngine { throw RuntimeException("offline") })
        assertEquals(
            ProviderFailureKind.Network,
            FishMusicOpenMusicArchiveProvider(credentials(), networkError).search("blues").failure?.kind,
        )
        val htmlClient = HttpClient(
            MockEngine { respond(omaHtml, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/html")) },
        )
        val real = FishMusicOpenMusicArchiveProvider(credentials(), htmlClient)
        val track = real.search("blues").tracks.first()
        assertNull(real.resolve(track.copy(id = "fish-music-openmusicarchive:bad-key"), "any"))
        assertNull(real.resolve(track.copy(id = "other-prefix:${track.id}"), "any"))
        assertNull(real.resolve(track.copy(id = track.id.removePrefix("fish-music-openmusicarchive:")), "any"))
    }

    @Test
    fun factoriesCreateDistinctProvidersWithDistinctDisplayNames() {
        val dependencies = ProviderRuntimeDependencies(
            http = ProviderHttpClient(jsonClient("{}")),
            credentials = credentials(),
        )
        val created = listOf(
            YuningxiIncompetechProviderFactory.create(dependencies),
            FishMusicOpenMusicArchiveProviderFactory.create(dependencies),
        )
        assertEquals(setOf("yuningxi-incompetech", "fish-music-openmusicarchive"), created.map { it.id }.toSet())
        assertEquals(2, created.map { it.name }.toSet().size)
        assertTrue(created.all { it.features.isEmpty() })
    }
}
