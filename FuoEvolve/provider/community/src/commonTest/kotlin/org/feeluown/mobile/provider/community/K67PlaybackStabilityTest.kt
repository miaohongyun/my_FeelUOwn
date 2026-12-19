package org.feeluown.mobile.provider.community

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.feeluown.mobile.MusicTrack
import org.feeluown.mobile.ProviderFailureKind
import org.feeluown.mobile.TrackSourceType
import org.feeluown.mobile.provider.core.InMemoryProviderCredentialStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * K6.7：新增来源播放链路稳定性离线测试（禁止真机/模拟器播放）。
 *
 * 覆盖 P3 要求：HTTP 403/404/429/5xx 与超时/DNS 失败分类、播放前重取与有限重试、
 * 取消传播、非法曲目键不发请求、来源身份一致与失败隔离。Range 206/Content-Type 与
 * 10 秒本机解码由真实网络验收脚本 `scripts/k6-7-acceptance.sh` 记录，不在本测试伪造。
 */
class K67PlaybackStabilityTest {

    private val credentials = InMemoryProviderCredentialStore()

    private val iaSearchJson = """
        {"response":{"docs":[{"identifier":"chinese-instrumental-music","title":"Guzheng Chinese Instrumental Music","creator":"cl0udn0te","subject":["Chinese","Guzheng","instrumentals","music"],"licenseurl":"https://creativecommons.org/publicdomain/zero/1.0/"}]}}
    """.trimIndent()

    private fun iaMetadata(fileName: String) = """
        {"d1":"ia600909.us.archive.org","dir":"/31/items/chinese-instrumental-music",
         "metadata":{"identifier":"chinese-instrumental-music","title":"Guzheng Chinese Instrumental Music","creator":"cl0udn0te","uploader":"cl0udn0te","description":"作者本人发布","licenseurl":"https://creativecommons.org/publicdomain/zero/1.0/"},
         "files":[{"name":"$fileName","format":"VBR MP3","size":"4551168","length":"142.22","source":"original"}]}
    """.trimIndent()

    private val commonsJson = """
        {"query":{"pages":{"94087451":{"pageid":94087451,"title":"File:大香山.mp3","imageinfo":[{"mime":"audio/mpeg","duration":178.95,"url":"https://upload.wikimedia.org/wikipedia/commons/d/d8/example.mp3","descriptionurl":"https://commons.wikimedia.org/wiki/File:example.mp3","extmetadata":{"LicenseShortName":{"value":"Public domain"},"LicenseUrl":{"value":""},"Artist":{"value":"Unidentified Chinese musicians"}}}]}}}}
    """.trimIndent()

    private val piecesJson = """
        [{"title":"Guzheng City","filename":"Guzheng City.mp3","length":"00:01:54","instruments":"Guzheng, Percussion (Dhol)","genre":"25","bpm":"120","description":"Hotel lobby with Chinese zither.","feel":"Bright, Calming","uploaded":"2021-01-01","isrc":"USUAN2100001"}]
    """.trimIndent()

    private fun omaEntry(artist: String, title: String, audio: String, duration: String) = """
        <p align="left"><span class="bodytitles">$artist</span><br><span class="bodytrackname">$title</span><br>
        Written by Someone<br>Performed by $artist<br>Recording date: 1928<br>Cat Number: Test<br>
        Duration: $duration<br>License: <a href="https://wiki.creativecommons.org/wiki/Public_domain" class="link" target="_blank">Public Domain</a><br/>
        Tags for this recording: <a href="browse_tag.php?tag=blues" class="link"><strong>blues</strong></a> /
        <a href="audio/$audio" class="link" target="_blank"><strong>Download MP3</strong></a></p>
    """.trimIndent()

    private val omaHtml = """
        <html><body><span class="bodytext"><strong>1 recording(s) found</strong></span>
        ${omaEntry("Pine Top Smith", "Pinetop&#039;s Blues", "Pinetops_Blues.mp3", "02&#039;55&quot;")}
        </body></html>
    """.trimIndent()

    private fun okJson(body: String) =
        HttpClient(MockEngine { respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json")) })

    private fun okHtml(body: String) =
        HttpClient(MockEngine { respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/html")) })

    private fun providerFor(client: HttpClient, id: String): org.feeluown.mobile.provider.core.KotlinMusicProvider = when (id) {
        ChangqingInternetArchiveProvider.ID -> ChangqingInternetArchiveProvider(credentials, client)
        TongyiWikimediaProvider.ID -> TongyiWikimediaProvider(credentials, client)
        YuningxiIncompetechProvider.ID -> YuningxiIncompetechProvider(credentials, client)
        FishMusicOpenMusicArchiveProvider.ID -> FishMusicOpenMusicArchiveProvider(credentials, client)
        FishMusicOpenverseProvider.ID -> FishMusicOpenverseProvider(credentials, client)
        else -> error("unknown provider $id")
    }

    private fun searchFixture(id: String): String = when (id) {
        ChangqingInternetArchiveProvider.ID -> iaSearchJson
        TongyiWikimediaProvider.ID -> commonsJson
        YuningxiIncompetechProvider.ID -> piecesJson
        else -> omaHtml
    }

    @Test
    fun httpStatusesAreClassifiedAsUpstreamForAllK67Providers() = runTest {
        val providerIds = listOf(
            ChangqingInternetArchiveProvider.ID,
            TongyiWikimediaProvider.ID,
            YuningxiIncompetechProvider.ID,
            FishMusicOpenMusicArchiveProvider.ID,
            FishMusicOpenverseProvider.ID,
        )
        val statuses = listOf(
            HttpStatusCode.Forbidden,
            HttpStatusCode.NotFound,
            HttpStatusCode.TooManyRequests,
            HttpStatusCode.InternalServerError,
        )
        for (status in statuses) {
            val expectedKind = if (status == HttpStatusCode.TooManyRequests) {
                ProviderFailureKind.RateLimited
            } else {
                ProviderFailureKind.UpstreamContractChanged
            }
            for (id in providerIds) {
                val client = HttpClient(MockEngine { respond("status=$status", status) })
                val result = providerFor(client, id).search("古筝")
                assertEquals(
                    expectedKind,
                    result.failure?.kind,
                    "$id 在 HTTP ${status.value} 时应归类为 ${expectedKind.name}",
                )
                assertEquals(id, result.failure?.providerId, "失败必须保留自身 Provider 身份")
                assertTrue(result.tracks.isEmpty(), "失败时不得伪造曲目")
                client.close()
            }
        }
    }

    @Test
    fun networkAndDnsFailuresAreClassifiedAsNetwork() = runTest {
        val providerIds = listOf(
            ChangqingInternetArchiveProvider.ID,
            TongyiWikimediaProvider.ID,
            YuningxiIncompetechProvider.ID,
            FishMusicOpenMusicArchiveProvider.ID,
            FishMusicOpenverseProvider.ID,
        )
        providerIds.forEach { id ->
            val client = HttpClient(MockEngine { throw RuntimeException("Unable to resolve host example.org") })
            val result = providerFor(client, id).search("古筝")
            assertEquals(ProviderFailureKind.Network, result.failure?.kind, "$id DNS/网络异常应归类为 Network")
            assertEquals(id, result.failure?.providerId)
            client.close()
        }
    }

    @Test
    fun requestTimeoutIsClassifiedAsNetworkWithoutHanging() = runTest {
        val hanging = HttpClient(MockEngine { delay(500); respond("late", HttpStatusCode.OK) })
        try {
            assertEquals(
                CommunityFailure.Network,
                InternetArchiveCatalogApi(hanging, timeoutMillis = 50).search("古筝").failure,
            )
            assertEquals(
                CommunityFailure.Network,
                WikimediaCommonsCatalogApi(hanging, timeoutMillis = 50).search("中文").failure,
            )
            assertEquals(
                CommunityFailure.Network,
                IncompetechCatalogApi(hanging, timeoutMillis = 50).search("古筝").failure,
            )
            assertEquals(
                CommunityFailure.Network,
                OpenMusicArchiveCatalogApi(hanging, timeoutMillis = 50).search("blues").failure,
            )
        } finally {
            hanging.close()
        }
    }

    @Test
    fun internetArchiveResolveRetriesMetadataBoundedAndReturnsFreshUrl() = runTest {
        var searchMode = true
        var metadataCalls = 0
        val client = HttpClient(
            MockEngine { request ->
                val url = request.url.toString()
                when {
                    url.contains("advancedsearch.php") -> respond(
                        iaSearchJson, HttpStatusCode.OK,
                        headersOf(HttpHeaders.ContentType, "application/json"),
                    )
                    url.contains("/metadata/") -> {
                        metadataCalls += 1
                        if (searchMode) {
                            respond(iaMetadata("old-guzheng.mp3"), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                        } else if (metadataCalls == 2) {
                            respond("temporary", HttpStatusCode.ServiceUnavailable)
                        } else {
                            respond(iaMetadata("fresh-guzheng.mp3"), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                        }
                    }
                    else -> respond("", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "audio/mpeg"))
                }
            },
        )
        val provider = ChangqingInternetArchiveProvider(credentials, client)
        val track = provider.search("古筝").tracks.single()
        assertEquals(1, metadataCalls)
        searchMode = false
        val payload = provider.resolve(track, "any")
        assertNotNull(payload)
        assertEquals(3, metadataCalls, "播放前重取遇到 503 只允许有限重试一次")
        assertTrue(payload.url.endsWith("fresh-guzheng.mp3"))
        assertEquals(ChangqingInternetArchiveProvider.ID, payload.source)
        assertEquals(ChangqingInternetArchiveProvider.USER_AGENT, payload.headers["User-Agent"])
        client.close()
    }

    @Test
    fun incompetechResolveStopsAfterBoundedRetryAndNeverLoopsForever() = runTest {
        var calls = 0
        val client = HttpClient(
            MockEngine {
                calls += 1
                if (calls == 1) {
                    respond(piecesJson, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                } else {
                    respond("down", HttpStatusCode.InternalServerError)
                }
            },
        )
        val provider = YuningxiIncompetechProvider(credentials, client)
        val track = provider.search("古筝").tracks.single()
        val payload = provider.resolve(track, "any")
        assertNull(payload, "目录持续失败时不得返回旧地址或伪造地址")
        assertEquals(3, calls, "搜索 1 次 + 播放前最多重试 2 次，不得无限循环")
        client.close()
    }

    @Test
    fun openMusicArchiveResolveRetriesBoundedThenSucceedsWithUserAgent() = runTest {
        var phase = 0
        var failures = 0
        val client = HttpClient(
            MockEngine {
                when {
                    phase == 0 -> respond(omaHtml, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/html"))
                    phase == 1 && failures < 2 -> {
                        failures += 1
                        respond("busy", HttpStatusCode.TooManyRequests)
                    }
                    else -> {
                        phase = 2
                        respond(omaHtml, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/html"))
                    }
                }
            },
        )
        val provider = FishMusicOpenMusicArchiveProvider(credentials, client)
        val track = provider.search("blues").tracks.single()
        phase = 1
        val payload = provider.resolve(track, "any")
        assertNotNull(payload)
        assertEquals(2, failures, "第一次重取曲名/艺人两条请求都 429，才进入一次有限重试")
        assertEquals("https://www.openmusicarchive.org/audio/Pinetops_Blues.mp3", payload.url)
        assertEquals(FishMusicOpenMusicArchiveProvider.ID, payload.source)
        assertEquals(OpenMusicArchiveCatalogApi.USER_AGENT, payload.headers["User-Agent"])
        client.close()
    }

    @Test
    fun wikimediaResolveReturnsNullOnFailureWithoutRetryStorm() = runTest {
        var calls = 0
        val client = HttpClient(
            MockEngine { request ->
                calls += 1
                if (calls <= 2) {
                    respond(commonsJson, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                } else {
                    respond("down", HttpStatusCode.InternalServerError)
                }
            },
        )
        val provider = TongyiWikimediaProvider(credentials, client)
        val track = provider.search("中文").tracks.single()
        val before = calls
        assertNull(provider.resolve(track, "any"))
        assertEquals(1, calls - before, "Commons 重取失败直接返回 null，不做无界重试")
        client.close()
    }

    @Test
    fun searchAndResolveRequestsCarryExplicitUserAgent() = runTest {
        val iaAgents = mutableListOf<String?>()
        val iaClient = HttpClient(
            MockEngine { request ->
                iaAgents += request.headers[HttpHeaders.UserAgent]
                val body = if (request.url.toString().contains("advancedsearch.php")) {
                    iaSearchJson
                } else if (request.url.toString().contains("/metadata/")) {
                    iaMetadata("guzheng.mp3")
                } else {
                    return@MockEngine respond("", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "audio/mpeg"))
                }
                respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
            },
        )
        val ia = ChangqingInternetArchiveProvider(credentials, iaClient)
        val iaTrack = ia.search("古筝").tracks.single()
        assertNotNull(ia.resolve(iaTrack, "any"))
        assertTrue(iaAgents.isNotEmpty())
        assertTrue(
            iaAgents.all { it == ChangqingInternetArchiveProvider.USER_AGENT },
            "Internet Archive 搜索与重取都必须携带明确 User-Agent：$iaAgents",
        )
        iaClient.close()

        val commonsAgents = mutableListOf<String?>()
        val commonsClient = HttpClient(
            MockEngine { request ->
                commonsAgents += request.headers[HttpHeaders.UserAgent]
                respond(commonsJson, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
            },
        )
        val commons = TongyiWikimediaProvider(credentials, commonsClient)
        val commonsTrack = commons.search("中文").tracks.single()
        assertNotNull(commons.resolve(commonsTrack, "any"))
        assertTrue(commonsAgents.isNotEmpty())
        assertTrue(
            commonsAgents.all { it == TongyiWikimediaProvider.USER_AGENT },
            "Commons 搜索与按 pageid 重取都必须携带明确 User-Agent，否则会被 403：$commonsAgents",
        )
        commonsClient.close()
    }

    @Test
    fun invalidTrackKeysReturnNullWithoutAnyNetworkRequest() = runTest {
        val never = HttpClient(MockEngine { error("非法曲目键不应发请求") })
        val ia = ChangqingInternetArchiveProvider(credentials, never)
        val commons = TongyiWikimediaProvider(credentials, never)
        val emptyTrack = MusicTrack(
            id = "invalid",
            title = "x",
            artists = "y",
            album = "z",
            source = "invalid",
            sourceType = TrackSourceType.Provider,
        )
        listOf(
            ia.resolve(emptyTrack, "any"),
            ia.resolve(emptyTrack.copy(id = "changqing-internetarchive:"), "any"),
            commons.resolve(emptyTrack, "any"),
            commons.resolve(emptyTrack.copy(id = "wrong:94087451"), "any"),
            commons.resolve(emptyTrack.copy(id = "tongyi-wikimedia:"), "any"),
        ).forEach { assertNull(it) }
        never.close()
    }

    @Test
    fun cancellationPropagatesThroughProviderSearchInsteadOfBeingSwallowed() = runTest {
        val started = CompletableDeferred<Unit>()
        val hanging = HttpClient(
            MockEngine {
                started.complete(Unit)
                awaitCancellation()
            },
        )
        val provider = ChangqingInternetArchiveProvider(credentials, hanging)
        val job = launch { provider.search("古筝") }
        started.await()
        job.cancelAndJoin()
        assertTrue(job.isCancelled, "用户取消必须原样传播，不能被 Provider 吞成普通失败")
        hanging.close()
    }

    @Test
    fun resolvedPayloadsKeepHttpsSourceIdentityAndExpectedAudioExtension() = runTest {
        val ia = ChangqingInternetArchiveProvider(
            credentials,
            HttpClient(
                MockEngine { request ->
                    val body = if (request.url.toString().contains("advancedsearch.php")) {
                        iaSearchJson
                    } else if (request.url.toString().contains("/metadata/")) {
                        iaMetadata("guzheng.mp3")
                    } else {
                        return@MockEngine respond("", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "audio/mpeg"))
                    }
                    respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                },
            ),
        )
        val iaTrack = ia.search("古筝").tracks.single()
        val iaPayload = assertNotNull(ia.resolve(iaTrack, "any"))
        assertTrue(iaPayload.url.startsWith("https://"))
        assertTrue(iaPayload.url.endsWith(".mp3"))
        assertEquals(ia.id, iaPayload.source)
        assertTrue(iaTrack.providerTags.any { it.startsWith("source-identity:internet-archive:") })

        val incompetech = YuningxiIncompetechProvider(credentials, okJson(piecesJson))
        val incTrack = incompetech.search("古筝").tracks.single()
        val incPayload = assertNotNull(incompetech.resolve(incTrack, "any"))
        assertTrue(incPayload.url.startsWith("https://"))
        assertTrue(incPayload.url.endsWith(".mp3"))
        assertEquals(incompetech.id, incPayload.source)
        assertTrue(incTrack.providerTags.any { it.startsWith("source-identity:incompetech:") })

        val oma = FishMusicOpenMusicArchiveProvider(credentials, okHtml(omaHtml))
        val omaTrack = oma.search("blues").tracks.single()
        val omaPayload = assertNotNull(oma.resolve(omaTrack, "any"))
        assertTrue(omaPayload.url.startsWith("https://"))
        assertTrue(omaPayload.url.endsWith(".mp3"))
        assertEquals(oma.id, omaPayload.source)
        assertTrue(omaTrack.providerTags.any { it.startsWith("source-identity:openmusicarchive:") })
        assertFalse(omaTrack.providerTags.contains("target:changqing"))
    }
}
