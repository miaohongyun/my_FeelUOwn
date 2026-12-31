package org.feeluown.mobile.provider.publicweb

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import org.feeluown.mobile.MusicTrack
import org.feeluown.mobile.TrackSourceType
import org.feeluown.mobile.provider.core.InMemoryProviderCredentialStore
import org.feeluown.mobile.provider.core.ProviderRuntimeDependencies
import org.feeluown.mobile.provider.core.aggregate.AggregateBackendDisposition
import org.feeluown.mobile.provider.core.aggregate.AggregateCredentialRequirement
import org.feeluown.mobile.provider.core.aggregate.AggregateFailureKind
import org.feeluown.mobile.provider.core.aggregate.AggregateHealthStatus
import org.feeluown.mobile.provider.core.aggregate.AggregatePlaybackFailure
import org.feeluown.mobile.provider.core.aggregate.AggregateQualityEvidenceLevel
import org.feeluown.mobile.provider.core.aggregate.AggregateResolutionResult
import org.feeluown.mobile.provider.core.network.ProviderHttpClient
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** K6.20 公开网络音源（xunhuisi / bileizhen / xinghai）回归测试。 */
class PublicWebProviderTest {

    private fun mockClient(
        xunhuisiBody: String = """{"code":200,"msg":"解析成功","title":"晴天","singer":"周杰伦","quality":"M4A高品质(320kbps AAC)","music_url":"https://isure6.stream.qqmusic.qq.com/C400.m4a?guid=1"}""",
        bileizhenStatus: HttpStatusCode = HttpStatusCode.Found,
        bileizhenLocation: String = "http://m701.music.126.net/2026/a.flac?vuutv=SECRET",
        xinghaiBody: String = """{"code":200,"msg":"成功","quality":"320k","format":"mp3","br":"320001","service":"unified","url":"http://m701.music.126.net/2026/a.mp3?vkey=SECRET"}""",
    ): HttpClient = HttpClient(MockEngine { request ->
        val url = request.url.toString()
        when {
            url.contains("music.163.com/api/search/get") -> respond(
                """{"result":{"songs":[{"id":28815250,"name":"平凡之路","duration":301000,"artists":[{"name":"朴树"}],"album":{"name":"猎户星座"}}]}}""",
                headers = headersOf(HttpHeaders.ContentType, "application/json"),
            )
            url.contains("c.y.qq.com/soso") -> respond(
                """{"data":{"song":{"list":[{"songmid":"000T1Ws32MWrUj","songname":"平凡之路","singer":[{"name":"朴树"}],"interval":301,"albumname":"猎户星座"}]}}}""",
                headers = headersOf(HttpHeaders.ContentType, "application/json"),
            )
            url.contains("search.kuwo.cn") -> respond(
                """{"abslist":[]}""",
                headers = headersOf(HttpHeaders.ContentType, "application/json"),
            )
            url.contains("songsearch.kugou.com") -> respond(
                """{"data":{"lists":[{"FileHash":"ABC","SongName":"平凡之路","SingerName":"朴树","Duration":301}]}}""",
                headers = headersOf(HttpHeaders.ContentType, "application/json"),
            )
            url.contains("api.xunhuisi.store") -> respond(
                xunhuisiBody,
                headers = headersOf(HttpHeaders.ContentType, "application/json"),
            )
            url.contains("api.bileizhen.top") -> respond(
                content = "",
                status = bileizhenStatus,
                headers = headersOf(HttpHeaders.Location, bileizhenLocation),
            )
            url.contains("yy.kxwa.top") -> respond(
                xinghaiBody,
                headers = headersOf(HttpHeaders.ContentType, "application/json"),
            )
            else -> respond("{}", headers = headersOf(HttpHeaders.ContentType, "application/json"))
        }
    })

    private fun provider(client: HttpClient = mockClient()): PublicWebProvider = PublicWebProvider(
        providerCredentials = InMemoryProviderCredentialStore(),
        dependencies = ProviderRuntimeDependencies(
            http = ProviderHttpClient(client),
            credentials = InMemoryProviderCredentialStore(),
        ),
    )

    private fun track(identity: String, durationMs: Long = 302_000L): MusicTrack = MusicTrack(
        id = "${PublicWebProvider.ID}:$identity",
        title = "平凡之路",
        artists = "朴树",
        album = "猎户星座",
        source = PublicWebProvider.ID,
        sourceType = TrackSourceType.Provider,
        providerId = "${PublicWebProvider.ID}:$identity",
        durationMs = durationMs,
    )

    @Test
    fun `台账仅放行无凭据 HTTPS 且底层上游与既有来源不同的后端`() {
        assertEquals(4, PublicWebBackends.ENABLED_BACKENDS.size)
        assertTrue(PublicWebBackends.ENABLED_BACKENDS.all {
            it.credentialRequirement == AggregateCredentialRequirement.None && it.transport == "https"
        })
        // 同属 xinghai 的两个平台共享 upstreamKey，不能算作两个独立上游。
        val upstreams = PublicWebBackends.ENABLED_BACKENDS.map { it.upstreamKey }.toSet()
        assertEquals(setOf("xunhuisi-store", "bileizhen-top", "xinghai-kxwa"), upstreams)
        assertFalse("gdstudio-api-php" in upstreams)
        assertFalse("vkeys-api" in upstreams)
        assertTrue(PublicWebBackends.AUDITED_BACKENDS.any { it.disposition == AggregateBackendDisposition.DisabledNeedsCredential })
        assertTrue(PublicWebBackends.AUDITED_BACKENDS.any { it.disposition == AggregateBackendDisposition.RejectedEmbeddedSecret })
        assertTrue(PublicWebBackends.AUDITED_BACKENDS.any { it.disposition == AggregateBackendDisposition.DisabledUnverified })
        // 台账不得出现任何脚本内嵌凭据字面值（只允许脱敏描述）。
        val secretAssignment = Regex("""(api[_-]?key|token|secret|password)\s*[=:]\s*\S+""", RegexOption.IGNORE_CASE)
        assertTrue(PublicWebBackends.AUDITED_BACKENDS.none { secretAssignment.containsMatchIn(it.notes) })
    }

    @Test
    fun `搜索与播放分开评价且生成平台歌曲身份`() = runBlocking {
        val result = provider().search("平凡之路 朴树")
        assertTrue(result.tracks.any { it.id == "${PublicWebProvider.ID}:wy:28815250" })
        assertTrue(result.tracks.any { it.id == "${PublicWebProvider.ID}:tx:000T1Ws32MWrUj" })
        assertTrue(result.tracks.any { it.id == "${PublicWebProvider.ID}:kg:ABC" })
    }

    @Test
    fun `xunhuisi 返回 QQ 192k AAC 直链（按实测保守声明）并拒绝试听片段`() = runBlocking {
        val ok = provider().resolveDetailed(track("tx:000T1Ws32MWrUj"), "320k")
        assertIs<AggregateResolutionResult.Success>(ok)
        assertEquals("xunhuisi-qq", ok.audio.backendId)
        assertEquals("xunhuisi-store", ok.audio.upstreamKey)
        assertTrue(ok.audio.url.startsWith("https://isure6.stream.qqmusic.qq.com/"))
        // 上游标签 320kbps AAC，ffprobe 实测约 192kbps：不重复夸大标签
        assertEquals("192k", ok.audio.quality.declaredQuality)
        assertEquals(192, ok.audio.quality.declaredBitrateKbps)
        assertFalse(ok.audio.quality.isLosslessClaim)
        assertEquals(AggregateQualityEvidenceLevel.Declared, ok.audio.quality.evidenceLevel)

        val trial = provider(
            mockClient(
                xunhuisiBody = """{"code":200,"msg":"ok","quality":"128kbps","music_url":"https://isure6.stream.qqmusic.qq.com/RS0200.mp3?guid=1"}""",
            ),
        ).resolveDetailed(track("tx:000T1Ws32MWrUj"), "320k")
        assertIs<AggregateResolutionResult.Failure>(trial)
        assertTrue(trial.failure.attempts.any { it.failureKind == AggregateFailureKind.PreviewOnly })
        // K6.29-C3：全部线路仅剩试听片段时，聚合失败统一归 EmptyResult（单条尝试的 PreviewOnly 明细仍完整保留在
        // attempts 中），映射 SONG_NOT_FOUND → 包 A NO_SOURCE，避免被当成 RIGHTS_OR_PREVIEW 卡住自动推进。
        assertEquals(AggregateFailureKind.EmptyResult, trial.failure.failureKind)
        assertEquals(AggregatePlaybackFailure.SONG_NOT_FOUND, trial.failure.playbackFailure)

        // K6.24-A：上游显式声明 192kbps 但为完整曲目时不因码率 < 256 判成试听。
        val lowBitrateFull = provider(
            mockClient(
                xunhuisiBody = """{"code":200,"msg":"ok","quality":"192kbps","music_url":"https://isure6.stream.qqmusic.qq.com/C400.m4a?guid=1"}""",
            ),
        ).resolveDetailed(track("tx:000T1Ws32MWrUj"), "320k")
        assertIs<AggregateResolutionResult.Success>(lowBitrateFull)
        assertEquals("192k", lowBitrateFull.audio.quality.declaredQuality)
    }

    @Test
    fun `bileizhen 302 跳转升级 HTTPS 且无损仅停留在声明级`() = runBlocking {
        val result = provider().resolveDetailed(track("wy:28815250"), "flac", allowedBackendIds = setOf("bileizhen-wy"))
        assertIs<AggregateResolutionResult.Success>(result)
        assertEquals("bileizhen-wy", result.audio.backendId)
        assertTrue(result.audio.url.startsWith("https://m701.music.126.net/"))
        assertFalse(result.audio.url.startsWith("http://"))
        assertTrue(result.audio.quality.isLosslessClaim)
        assertTrue(result.audio.quality.evidenceLevel != AggregateQualityEvidenceLevel.LosslessVerified)
        assertTrue(result.audio.quality.note.contains("未做流与解码验证"))
    }

    @Test
    fun `bileizhen 拒绝跳转到非白名单或不安全目标`() = runBlocking {
        val unsafe = provider(mockClient(bileizhenLocation = "http://evil.example/a.flac")).resolveDetailed(
            track("wy:28815250"), "320k", allowedBackendIds = setOf("bileizhen-wy"),
        )
        assertIs<AggregateResolutionResult.Failure>(unsafe)
        assertEquals(AggregateFailureKind.RejectedByPolicy, unsafe.failure.failureKind)

        val missing = provider(mockClient(bileizhenStatus = HttpStatusCode.NotFound, bileizhenLocation = "")).resolveDetailed(
            track("wy:28815250"), "320k", allowedBackendIds = setOf("bileizhen-wy"),
        )
        assertIs<AggregateResolutionResult.Failure>(missing)
        assertTrue(missing.failure.attempts.any { it.failureKind == AggregateFailureKind.EmptyResult })
        assertEquals(AggregatePlaybackFailure.SONG_NOT_FOUND, missing.failure.playbackFailure)
    }

    @Test
    fun `xinghai 网易云 320k 升级 HTTPS 且 403 认证限制归为 AUTH_REQUIRED`() = runBlocking {
        val ok = provider().resolveDetailed(track("wy:28815250"), "320k", allowedBackendIds = setOf("xinghai-wy"))
        assertIs<AggregateResolutionResult.Success>(ok)
        assertEquals("xinghai-wy", ok.audio.backendId)
        assertTrue(ok.audio.url.startsWith("https://m701.music.126.net/"))
        assertEquals(320, ok.audio.quality.declaredBitrateKbps)

        val auth = provider(
            mockClient(xinghaiBody = """{"code":403,"msg":"该音源仅对认证用户开放"}"""),
        ).resolveDetailed(track("wy:28815250"), "320k", allowedBackendIds = setOf("xinghai-wy"))
        assertIs<AggregateResolutionResult.Failure>(auth)
        assertEquals(AggregateFailureKind.AuthRequired, auth.failure.failureKind)
        assertEquals(AggregatePlaybackFailure.AUTH_REQUIRED, auth.failure.playbackFailure)
    }

    @Test
    fun `同一 upstreamKey 的星海后端在一次解析中只尝试一次`() = runBlocking {
        val p = provider(
            mockClient(xinghaiBody = """{"code":502,"msg":"统一上游请求失败"}"""),
        )
        // 星海同时有 wy 与 kg 两个后端，但一次解析只应命中该平台；这里验证 kg 平台不会回退到 wy。
        val result = p.resolveDetailed(track("kg:ABC"), "320k")
        assertIs<AggregateResolutionResult.Failure>(result)
        assertTrue(result.failure.attempts.all { it.upstreamKey == "xinghai-kxwa" })
        assertEquals(1, result.failure.attempts.size)
    }

    @Test
    fun `用户关闭来源后调度器不调用且健康状态为 DISABLED`() = runBlocking {
        val p = provider()
        p.scheduler.setUserDisabledBackends(setOf("xunhuisi-qq"))
        assertTrue(
            p.scheduler.healthSnapshot().any {
                it.backendId == "xunhuisi-qq" && it.healthStatus == AggregateHealthStatus.Disabled
            },
        )
        val disabled = p.resolveDetailed(track("tx:000T1Ws32MWrUj"), "320k", disabledBackendIds = setOf("xunhuisi-qq"))
        assertIs<AggregateResolutionResult.Failure>(disabled)
        assertTrue(disabled.failure.attempts.isEmpty())
        // 关闭状态下健康探测也不得触碰该后端。
        assertNull(p.scheduler.probeBackend("xunhuisi-qq", org.feeluown.mobile.provider.core.aggregate.AggregateResolveRequest(
            sourceId = PublicWebProvider.ID,
            platform = org.feeluown.mobile.provider.core.aggregate.AggregatePlatform.QQMusic,
            songId = "000T1Ws32MWrUj",
        )))
    }
}
