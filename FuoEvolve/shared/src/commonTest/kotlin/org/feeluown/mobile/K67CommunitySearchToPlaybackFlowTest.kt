package org.feeluown.mobile

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import org.feeluown.mobile.provider.core.InMemoryProviderCredentialStore
import org.feeluown.mobile.provider.core.network.ProviderHttpClient
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * K6.7：四个新增默认来源的生产搜索 → 来源身份 → 播放前重取链路（Mock 验证，非真实网络）。
 *
 * 证明它们真实进入 KotlinProviderRepository / ProviderSearchResult / PlaybackPayload 接线：
 * - 搜索与解析走各自独立端点，播放前都会重新取详情/目录/搜索页；
 * - 来源身份、目标标签、许可标签与下载门禁保持一致；
 * - 单个 Provider 失败不吞掉其它来源结果；
 * - Openverse 只注册不默认启用，429 限流必须如实上报。
 */
class K67CommunitySearchToPlaybackFlowTest {

    private val iaSearchJson = """
        {"response":{"docs":[{"identifier":"chinese-instrumental-music","title":"Guzheng Chinese Instrumental Music","creator":"cl0udn0te","subject":["Chinese","Guzheng","instrumentals","music"],"licenseurl":"https://creativecommons.org/publicdomain/zero/1.0/"}]}}
    """.trimIndent()

    private fun iaMetadata(fileName: String) = """
        {"d1":"ia600909.us.archive.org","d2":"ia800909.us.archive.org","dir":"/31/items/chinese-instrumental-music",
         "metadata":{"identifier":"chinese-instrumental-music","title":"Guzheng Chinese Instrumental Music","creator":"cl0udn0te","uploader":"cl0udn0te","description":"作者本人发布","licenseurl":"https://creativecommons.org/publicdomain/zero/1.0/"},
         "files":[{"name":"$fileName","format":"VBR MP3","size":"4551168","length":"142.22","source":"original"}]}
    """.trimIndent()

    private val commonsSearchJson = """
        {"query":{"pages":{"94087451":{"pageid":94087451,"title":"File:大香山.mp3","imageinfo":[{"mime":"audio/mpeg","duration":178.95,"url":"https://upload.wikimedia.org/wikipedia/commons/d/d8/old.mp3","descriptionurl":"https://commons.wikimedia.org/wiki/File:example.mp3","extmetadata":{"LicenseShortName":{"value":"Public domain"},"LicenseUrl":{"value":""},"Artist":{"value":"Unidentified Chinese musicians"}}}]}}}}
    """.trimIndent()

    private val commonsFreshJson = """
        {"query":{"pages":{"94087451":{"pageid":94087451,"title":"File:大香山.mp3","imageinfo":[{"mime":"audio/mpeg","duration":179.5,"url":"https://upload.wikimedia.org/wikipedia/commons/d/d8/fresh.mp3","descriptionurl":"https://commons.wikimedia.org/wiki/File:example.mp3","extmetadata":{"LicenseShortName":{"value":"Public domain"},"LicenseUrl":{"value":""},"Artist":{"value":"Unidentified Chinese musicians"}}}]}}}}
    """.trimIndent()

    private val incompetechPieces = """
        [{"title":"Guzheng City","filename":"Guzheng City.mp3","length":"00:01:54","instruments":"Guzheng, Percussion (Dhol)","genre":"25","bpm":"120","description":"Hotel lobby with Chinese zither.","feel":"Bright, Calming","uploaded":"2021-01-01","isrc":"USUAN2100001"}]
    """.trimIndent()

    private val incompetechFreshPieces = """
        [{"title":"Guzheng City (Refreshed)","filename":"Guzheng City.mp3","length":"00:01:55","instruments":"Guzheng, Percussion (Dhol)","genre":"25","bpm":"120","description":"Hotel lobby with Chinese zither.","feel":"Bright, Calming","uploaded":"2021-01-01","isrc":"USUAN2100001"}]
    """.trimIndent()

    private fun omaEntry(artist: String, title: String, audio: String, duration: String) = """
        <p align="left"><span class="bodytitles">$artist</span><br><span class="bodytrackname">$title</span><br>
        Written by Someone<br>Performed by $artist<br>Recording date: 1928<br>Cat Number: Test<br>
        Duration: $duration<br>License: <a href="https://wiki.creativecommons.org/wiki/Public_domain" class="link" target="_blank">Public Domain</a><br/>
        Tags for this recording: <a href="browse_tag.php?tag=blues" class="link"><strong>blues</strong></a> /
        <a href="audio/$audio" class="link" target="_blank"><strong>Download MP3</strong></a></p>
    """.trimIndent()

    private val omaSearchHtml = """
        <html><body><span class="bodytext"><strong>1 recording(s) found</strong></span>
        ${omaEntry("Pine Top Smith", "Pinetop&#039;s Blues", "Pinetops_Blues.mp3", "02&#039;55&quot;")}
        </body></html>
    """.trimIndent()

    private val omaFreshHtml = """
        <html><body><span class="bodytext"><strong>1 recording(s) found</strong></span>
        ${omaEntry("Pine Top Smith", "Pinetop&#039;s Blues", "Pinetops_Blues.mp3", "3:01")}
        </body></html>
    """.trimIndent()

    private fun MockRequestHandleScope.json(body: String) =
        respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))

    private fun MockRequestHandleScope.html(body: String) =
        respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/html"))

    private class FixtureState {
        var iaResolve = false
        var incompetechResolve = false
        var omaPostCount = 0
    }

    private fun repository(
        requests: MutableList<String>,
        state: FixtureState = FixtureState(),
        failInternetArchive: Boolean = false,
    ): Pair<KotlinProviderRepository, HttpClient> {
        val raw = HttpClient(
            MockEngine { request ->
                val url = request.url.toString()
                requests += url
                when {
                    url.startsWith("https://archive.org/advancedsearch.php") ->
                        if (failInternetArchive) respond("boom", HttpStatusCode.InternalServerError)
                        else json(iaSearchJson)
                    url.startsWith("https://archive.org/metadata/chinese-instrumental-music") -> json(
                        if (state.iaResolve) iaMetadata("fresh-guzheng.mp3") else iaMetadata("old-guzheng.mp3"),
                    )
                    url.startsWith("https://archive.org/download/chinese-instrumental-music/") -> respond(
                        "",
                        HttpStatusCode.Found,
                        headersOf(
                            HttpHeaders.Location,
                            "https://ia600909.us.archive.org/31/items/chinese-instrumental-music/${url.substringAfterLast('/')}",
                        ),
                    )
                    url.startsWith("https://ia600909.us.archive.org/31/items/chinese-instrumental-music/") -> respond(
                        "",
                        HttpStatusCode.OK,
                        headersOf(HttpHeaders.ContentType, "audio/mpeg"),
                    )
                    url.startsWith("https://commons.wikimedia.org/w/api.php") &&
                        url.contains("pageids=94087451") -> json(commonsFreshJson)
                    url.startsWith("https://commons.wikimedia.org/w/api.php") -> json(commonsSearchJson)
                    url.startsWith("https://incompetech.com/music/royalty-free/pieces.json") -> json(
                        if (state.incompetechResolve) incompetechFreshPieces else incompetechPieces,
                    )
                    url.startsWith("https://www.openmusicarchive.org/search.php") -> {
                        state.omaPostCount += 1
                        html(if (state.omaPostCount > 2) omaFreshHtml else omaSearchHtml)
                    }
                    url.startsWith("https://api.openverse.org/v1/audio/") ->
                        respond("throttled", HttpStatusCode.TooManyRequests)
                    else -> respond("unexpected: $url", HttpStatusCode.NotFound)
                }
            },
        )
        val repo = createKotlinProviderRepository(
            http = ProviderHttpClient(raw),
            credentials = InMemoryProviderCredentialStore(),
            dynamicProviders = DynamicProviderDependencies(jamendoClientId = { "test-client" }),
            searchTimeoutMillis = 0L, // runTest 虚拟时钟 + MockEngine：禁用单源超时避免误触发
        )
        return repo to raw
    }

    @Test
    fun internetArchiveSearchResolveFlowsThroughProductionRepository() = runTest {
        val requests = mutableListOf<String>()
        val state = FixtureState()
        val (repo, client) = repository(requests, state)
        try {
            repo.updateEnabledProviders(setOf("changqing-internetarchive"))
            val track = repo.searchAll("古筝", null).tracks.single()
            assertEquals("changqing-internetarchive:chinese-instrumental-music::old-guzheng.mp3", track.id)
            assertEquals("changqing-internetarchive", track.source)
            assertTrue(track.providerTags.contains("target:changqing"))
            assertTrue(track.providerTags.contains("source-identity:internet-archive:chinese-instrumental-music::old-guzheng.mp3"))
            assertTrue(track.providerTags.contains("cc:CC0"))
            assertEquals("CC0", track.license?.licenseType)
            assertFalse(canDownloadTrack(track), "CC0 作品许可不能替代平台下载条款")

            state.iaResolve = true
            val payload = repo.resolveTrack(track)
            assertNotNull(payload)
            assertTrue(
                payload.url.endsWith("/31/items/chinese-instrumental-music/fresh-guzheng.mp3"),
                "播放前必须重取条目元数据并使用新地址：${payload.url}",
            )
            assertEquals("fresh guzheng", payload.title)
            assertEquals(142_000L, payload.durationMs)
            assertEquals("changqing-internetarchive", payload.source)
            assertEquals("FeelUOwn-K6.7-Chinese-Catalog/1.0", payload.headers["User-Agent"])
            assertTrue(payload.urlResolvedByControlledNetwork, "IA 播放地址必须在受控网络层逐跳校验并固定最终地址")
            assertTrue(
                requests.any { it.startsWith("https://archive.org/download/chinese-instrumental-music/") },
                "实际播放解析必须经过受控 GET 重定向校验",
            )
        } finally {
            client.close()
        }
    }

    @Test
    fun internetArchivePlaybackRejectsMaliciousRedirectAtRepositoryBoundary() = runTest {
        val requests = mutableListOf<String>()
        val raw = HttpClient(
            MockEngine { request ->
                val url = request.url.toString()
                requests += url
                when {
                    url.startsWith("https://archive.org/advancedsearch.php") -> json(iaSearchJson)
                    url.startsWith("https://archive.org/metadata/chinese-instrumental-music") -> json(
                        iaMetadata("fresh-guzheng.mp3"),
                    )
                    url.startsWith("https://archive.org/download/chinese-instrumental-music/") -> respond(
                        "",
                        HttpStatusCode.Found,
                        headersOf(HttpHeaders.Location, "https://evil.example/steal.mp3"),
                    )
                    else -> respond("unexpected: $url", HttpStatusCode.NotFound)
                }
            },
        )
        val repo = createKotlinProviderRepository(
            http = ProviderHttpClient(raw),
            credentials = InMemoryProviderCredentialStore(),
            dynamicProviders = DynamicProviderDependencies(jamendoClientId = { "test-client" }),
            searchTimeoutMillis = 0L, // runTest 虚拟时钟 + MockEngine：禁用单源超时避免误触发
        )
        try {
            repo.updateEnabledProviders(setOf("changqing-internetarchive"))
            val track = repo.searchAll("古筝", null).tracks.single()
            val payload = repo.resolveTrack(track)
            assertEquals(null, payload, "恶意重定向不得返回可播放地址")
            assertTrue(requests.none { it.contains("evil.example") }, "恶意 Location 不得被实际请求")
        } finally {
            raw.close()
        }
    }

    @Test
    fun wikimediaSearchResolveFlowsThroughProductionRepository() = runTest {
        val requests = mutableListOf<String>()
        val (repo, client) = repository(requests)
        try {
            repo.updateEnabledProviders(setOf("tongyi-wikimedia"))
            val track = repo.searchAll("中文", null).tracks.single()
            assertEquals("tongyi-wikimedia:94087451", track.id)
            assertEquals("tongyi-wikimedia", track.source)
            assertTrue(track.providerTags.contains("target:tongyi"))
            assertTrue(track.providerTags.contains("source-identity:commons:94087451"))
            assertEquals("Public domain", track.license?.licenseType)
            assertFalse(canDownloadTrack(track))

            val before = requests.size
            val payload = repo.resolveTrack(track)
            assertNotNull(payload)
            assertTrue(
                requests.drop(before).any { it.contains("pageids=94087451") },
                "播放前必须按 pageid 重取 imageinfo",
            )
            assertEquals("https://upload.wikimedia.org/wikipedia/commons/d/d8/fresh.mp3", payload.url)
            assertEquals(179_000L, payload.durationMs)
            assertEquals("tongyi-wikimedia", payload.source)
            assertEquals("FeelUOwn-K6.7-Commons-Catalog/1.0", payload.headers["User-Agent"])
        } finally {
            client.close()
        }
    }

    @Test
    fun incompetechSearchResolveFlowsThroughProductionRepository() = runTest {
        val requests = mutableListOf<String>()
        val state = FixtureState()
        val (repo, client) = repository(requests, state)
        try {
            repo.updateEnabledProviders(setOf("yuningxi-incompetech"))
            val track = repo.searchAll("古筝", null).tracks.single()
            assertEquals("yuningxi-incompetech:Guzheng%20City.mp3", track.id)
            assertEquals("yuningxi-incompetech", track.source)
            assertTrue(track.providerTags.contains("target:yuningxi"))
            assertTrue(track.providerTags.contains("coverage:chinese-instruments-instrumental"))
            assertTrue(track.providerTags.contains("source-identity:incompetech:USUAN2100001"))
            assertEquals("CC BY", track.license?.licenseType)
            assertFalse(canDownloadTrack(track))

            state.incompetechResolve = true
            val payload = repo.resolveTrack(track)
            assertNotNull(payload)
            assertEquals(
                "https://incompetech.com/music/royalty-free/mp3-royaltyfree/Guzheng%20City.mp3",
                payload.url,
            )
            assertEquals("Guzheng City (Refreshed)", payload.title)
            assertEquals(115_000L, payload.durationMs)
            assertEquals("Kevin MacLeod", payload.artists)
            assertEquals("yuningxi-incompetech", payload.source)
            assertTrue(requests.count { it.contains("pieces.json") } >= 2, "播放前必须重新拉取目录")
        } finally {
            client.close()
        }
    }

    @Test
    fun openMusicArchiveSearchResolveFlowsThroughProductionRepository() = runTest {
        val requests = mutableListOf<String>()
        val state = FixtureState()
        val (repo, client) = repository(requests, state)
        try {
            repo.updateEnabledProviders(setOf("fish-music-openmusicarchive"))
            val track = repo.searchAll("blues", null).tracks.single()
            assertEquals("fish-music-openmusicarchive", track.source)
            assertTrue(track.providerTags.contains("target:fish-music"))
            assertTrue(track.providerTags.contains("source-identity:openmusicarchive:audio/Pinetops_Blues.mp3"))
            assertEquals("Public domain", track.license?.licenseType)
            assertFalse(canDownloadTrack(track))

            val before = requests.size
            val payload = repo.resolveTrack(track)
            assertNotNull(payload)
            assertTrue(requests.size > before, "播放前必须重新搜索匹配音频路径")
            assertEquals("https://www.openmusicarchive.org/audio/Pinetops_Blues.mp3", payload.url)
            assertEquals(181_000L, payload.durationMs)
            assertEquals("fish-music-openmusicarchive", payload.source)
            assertEquals("FeelUOwn-K6.7-OpenMusicArchive/1.0", payload.headers["User-Agent"])
        } finally {
            client.close()
        }
    }

    @Test
    fun openverseIsRegisteredButThrottlingIsReportedInsteadOfFakeSuccess() = runTest {
        val requests = mutableListOf<String>()
        val (repo, client) = repository(requests)
        try {
            assertFalse("fish-music-openverse" in DEFAULT_ENABLED_PROVIDER_IDS)
            repo.updateEnabledProviders(setOf("fish-music-openverse"))
            val result = repo.searchAll("中文音乐", null)
            assertTrue(result.tracks.isEmpty(), "429 限流不得伪造搜索结果")
            assertEquals("fish-music-openverse", result.failure?.providerId)
            assertEquals(ProviderFailureKind.RateLimited, result.failure?.kind)
            assertTrue(requests.any { it.startsWith("https://api.openverse.org/v1/audio/") })
        } finally {
            client.close()
        }
    }

    @Test
    fun singleProviderFailureDoesNotHideOtherK67ProviderResults() = runTest {
        val requests = mutableListOf<String>()
        val (repo, client) = repository(requests, failInternetArchive = true)
        try {
            repo.updateEnabledProviders(setOf("changqing-internetarchive", "yuningxi-incompetech"))
            val result = repo.searchAll("古筝", null)
            assertEquals(1, result.tracks.size, "单个来源 500 不得吞掉其它来源结果")
            assertEquals("yuningxi-incompetech:Guzheng%20City.mp3", result.tracks.single().id)
            assertNotNull(result.failure)
            assertEquals("changqing-internetarchive", result.failure?.providerId)
            assertEquals(ProviderFailureKind.UpstreamContractChanged, result.failure?.kind)
        } finally {
            client.close()
        }
    }
}
