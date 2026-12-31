package org.feeluown.mobile.provider.core.aggregate

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

class AggregateUrlPolicyTest {

    @Test
    fun `api 出站仅允许白名单 HTTPS 且拒绝私网与绕过写法`() {
        val allowed = setOf("api.example.com")
        assertNull(AggregateUrlPolicy.apiRejectionReason("https://api.example.com/v1?x=1", allowed))
        assertNotNull(AggregateUrlPolicy.apiRejectionReason("http://api.example.com/v1", allowed))
        assertNotNull(AggregateUrlPolicy.apiRejectionReason("https://evil.com/v1", allowed))
        assertNotNull(AggregateUrlPolicy.apiRejectionReason("https://api.example.com/v1", emptySet()))
        assertNotNull(AggregateUrlPolicy.apiRejectionReason("https://user:pass@api.example.com/v1", allowed))
        assertNotNull(AggregateUrlPolicy.apiRejectionReason("https://api.example.com:8443/v1", allowed))
        for (dangerous in listOf(
            "https://127.0.0.1/x",
            "https://127.1/x",
            "https://0x7f000001/x",
            "https://2130706433/x",
            "https://0177.0.0.1/x",
            "https://localhost/x",
            "https://[::1]/x",
            "https://192.168.1.1/x",
            "https://169.254.169.254/latest/meta-data",
            "https://10.0.0.5/x",
        )) {
            assertNotNull(AggregateUrlPolicy.apiRejectionReason(dangerous, setOf("api.example.com")), dangerous)
            assertNotNull(AggregateUrlPolicy.dangerousTargetReason(dangerous, httpsOnly = true), dangerous)
        }
    }

    @Test
    fun `明文音频地址仅在审核 CDN 白名单内升级 HTTPS 并脱敏日志`() {
        assertEquals(
            "https://m701.music.126.net/2026/a.mp3?vkey=SECRET",
            AggregateUrlPolicy.validateOrUpgradeAudioUrl("http://m701.music.126.net/2026/a.mp3?vkey=SECRET"),
        )
        assertEquals(
            "https://ws.stream.qqmusic.qq.com/M800.mp3?guid=0&vkey=SECRET",
            AggregateUrlPolicy.validateOrUpgradeAudioUrl("http://ws.stream.qqmusic.qq.com/M800.mp3?guid=0&vkey=SECRET"),
        )
        assertNull(AggregateUrlPolicy.validateOrUpgradeAudioUrl("http://106.55.0.102/baimusic/qqhoturl.php"))
        assertNull(AggregateUrlPolicy.validateOrUpgradeAudioUrl("https://127.0.0.1/a.mp3"))
        assertNull(AggregateUrlPolicy.validateOrUpgradeAudioUrl("ftp://m701.music.126.net/a.mp3"))
        assertEquals(
            "https://ws.stream.qqmusic.qq.com/M800.mp3",
            AggregateUrlPolicy.redact("https://ws.stream.qqmusic.qq.com/M800.mp3?guid=0&vkey=SECRET&uin=123"),
        )
        assertEquals("<invalid-url>", AggregateUrlPolicy.redact("not a url"))
    }
}

class AggregateSchedulerTest {

    private fun spec(
        backendId: String,
        priority: Int = 10,
        qualitySupport: Set<String> = setOf("128k", "320k"),
        timeoutMs: Long = 2_000L,
        upstreamKey: String = backendId,
    ) = AggregateBackendSpec(
        sourceId = "stellarwave-aggregate",
        backendId = backendId,
        platform = AggregatePlatform.Netease,
        priority = priority,
        qualitySupport = qualitySupport,
        timeout = timeoutMs.milliseconds,
        upstreamKey = upstreamKey,
    )

    private fun request(
        allowed: Set<String> = emptySet(),
        quality: String = "320k",
        totalBudgetMs: Long = 0L,
    ) = AggregateResolveRequest(
        sourceId = "stellarwave-aggregate",
        platform = AggregatePlatform.Netease,
        songId = "28815250",
        requestedQuality = quality,
        durationMs = 302_000L,
        allowedBackendIds = allowed,
        totalBudgetMs = totalBudgetMs,
    )

    private fun success(bitrate: Int? = 320, size: Long? = 12_087_507L, lossless: Boolean = false) =
        AggregateBackendOutcome.Success(
            url = "https://m701.music.126.net/2026/a.mp3?vkey=SECRET",
            declaredQuality = if (lossless) "flac" else "320k",
            declaredBitrateKbps = bitrate,
            declaredSizeBytes = size,
            isLosslessClaim = lossless,
        )

    @Test
    fun `有界并发不超限且首个成功即胜出`() {
        val active = AtomicInteger(0)
        val peak = AtomicInteger(0)
        val scheduler = AggregateBackendScheduler(
            specs = listOf(spec("a", 1), spec("b", 2), spec("c", 3)),
            config = AggregateSchedulerConfig(maxConcurrent = 2),
        ) { s, _, _ ->
            val now = active.incrementAndGet()
            peak.updateAndGet { maxOf(it, now) }
            delay(if (s.backendId == "a") 20 else 500)
            active.decrementAndGet()
            success()
        }
        val result = runBlocking { scheduler.resolve(request()) }
        assertTrue(result is AggregateResolutionResult.Success)
        assertEquals("a", result.audio.backendId)
        assertTrue(peak.get() <= 2, "并发峰值必须 <= 2，实际 ${peak.get()}")
        assertEquals(1, result.audio.attempts.count { it.outcome == "success" })
    }

    @Test
    fun `单后端超时拖不垮整体并回退到下一后端`() {
        val scheduler = AggregateBackendScheduler(
            specs = listOf(spec("slow", 1, timeoutMs = 60), spec("good", 2)),
            config = AggregateSchedulerConfig(maxConcurrent = 1),
        ) { s, _, _ ->
            if (s.backendId == "slow") {
                delay(500)
                success()
            } else success()
        }
        val result = runBlocking { scheduler.resolve(request()) }
        assertTrue(result is AggregateResolutionResult.Success)
        assertEquals("good", result.audio.backendId)
        assertTrue(result.audio.attempts.any { it.failureKind == AggregateFailureKind.Timeout })
    }

    @Test
    fun `同歌曲同后端并发请求合并为一次上游调用`() {
        val calls = AtomicInteger(0)
        val gate = CompletableDeferred<Unit>()
        val scheduler = AggregateBackendScheduler(specs = listOf(spec("single"))) { _, _, _ ->
            calls.incrementAndGet()
            gate.await()
            success()
        }
        runBlocking {
            val first = async { scheduler.resolve(request()) }
            delay(50)
            val second = async { scheduler.resolve(request()) }
            delay(50)
            gate.complete(Unit)
            val r1 = first.await()
            val r2 = second.await()
            assertTrue(r1 is AggregateResolutionResult.Success)
            assertTrue(r2 is AggregateResolutionResult.Success)
            assertEquals(1, calls.get())
            assertTrue(r2.audio.coalesced)
        }
    }

    @Test
    fun `连续失败进入冷却并在到期后允许重新探测`() {
        var now = 1_000L
        var shouldFail = true
        val calls = AtomicInteger(0)
        val scheduler = AggregateBackendScheduler(
            specs = listOf(spec("flaky")),
            nowMillis = { now },
            config = AggregateSchedulerConfig(failureCooldownThreshold = 2, cooldownBaseMillis = 30_000L),
        ) { _, _, _ ->
            calls.incrementAndGet()
            if (shouldFail) {
                AggregateBackendOutcome.Failure(AggregateFailureKind.Network, "connection reset")
            } else success()
        }
        runBlocking {
            assertTrue(scheduler.resolve(request()) is AggregateResolutionResult.Failure)
            assertTrue(scheduler.resolve(request()) is AggregateResolutionResult.Failure)
            assertEquals(AggregateHealthStatus.CoolingDown, scheduler.healthSnapshot().single().healthStatus)
            // K6.28-B2：旧断言「冷却期内 0ms 拒绝、0 次上游调用」已过时——
            // 新行为为解析路径半开兜底，每次解析最多放行 1 个半开候选，杜绝 0ms 假 Timeout 级联。
            now += 10_000L
            val halfOpen = scheduler.resolve(request())
            assertTrue(halfOpen is AggregateResolutionResult.Failure)
            assertTrue((halfOpen as AggregateResolutionResult.Failure).failure.attempts.isNotEmpty())
            assertEquals(3, calls.get())
            assertFalse(scheduler.healthSnapshot().single().halfOpenInFlight, "半开失败后需复位探针标志")
            // 冷却到期后允许重新探测并恢复健康。
            now += 30_000L
            shouldFail = false
            assertTrue(scheduler.resolve(request()) is AggregateResolutionResult.Success)
            assertEquals(AggregateHealthStatus.Healthy, scheduler.healthSnapshot().single().healthStatus)
        }
    }

    @Test
    fun `K6_20 限流立即进入 RATE_LIMITED 并尊重 Retry-After`() {
        var now = 1_000L
        val calls = AtomicInteger(0)
        val scheduler = AggregateBackendScheduler(
            specs = listOf(spec("limited")),
            nowMillis = { now },
            config = AggregateSchedulerConfig(cooldownBaseMillis = 30_000L, cooldownMaxMillis = 300_000L),
        ) { _, _, _ ->
            calls.incrementAndGet()
            AggregateBackendOutcome.Failure(AggregateFailureKind.RateLimited, "HTTP 429", retryAfterMillis = 120_000L)
        }
        runBlocking {
            val first = scheduler.resolve(request())
            assertTrue(first is AggregateResolutionResult.Failure)
            val health = scheduler.healthSnapshot().single()
            assertEquals(AggregateHealthStatus.RateLimited, health.healthStatus)
            assertEquals(120_000L, health.lastRetryAfterMillis)
            assertEquals(now + 120_000L, health.cooldownUntil)
            assertEquals(AggregatePlaybackFailure.RATE_LIMITED, first.failure.playbackFailure)
            // K6.28-B2：旧断言「Retry-After 窗口内 0 次上游调用」已过时——
            // 新行为为窗口内最多放行 1 次半开探测，且失败后仍维持 Retry-After 冷却。
            now += 60_000L
            val halfOpen = scheduler.resolve(request())
            assertTrue(halfOpen is AggregateResolutionResult.Failure)
            assertEquals(AggregatePlaybackFailure.RATE_LIMITED, halfOpen.failure.playbackFailure)
            assertEquals(2, calls.get())
            // 窗口结束后才允许常规重新尝试。
            now += 60_000L
            assertTrue(scheduler.resolve(request()) is AggregateResolutionResult.Failure)
            assertEquals(3, calls.get())
        }
    }

    @Test
    fun `K6_20 冷却到期前健康探测不触发上游且到期后可 half-open 恢复`() {
        var now = 1_000L
        var shouldFail = true
        val calls = AtomicInteger(0)
        val scheduler = AggregateBackendScheduler(
            specs = listOf(spec("probe")),
            nowMillis = { now },
            config = AggregateSchedulerConfig(failureCooldownThreshold = 1, cooldownBaseMillis = 30_000L),
        ) { _, _, _ ->
            calls.incrementAndGet()
            if (shouldFail) {
                AggregateBackendOutcome.Failure(AggregateFailureKind.RateLimited, "HTTP 429", retryAfterMillis = 30_000L)
            } else success()
        }
        runBlocking {
            assertTrue(scheduler.resolve(request()) is AggregateResolutionResult.Failure)
            assertEquals(1, calls.get())
            // 冷却期内 probeBackend 直接返回 null，不发请求。
            assertNull(scheduler.probeBackend("probe", request()))
            assertEquals(1, calls.get())
            now += 30_000L
            shouldFail = false
            val probed = scheduler.probeBackend("probe", request())
            assertTrue(probed is AggregateBackendOutcome.Success)
            assertEquals(2, calls.get())
            val health = scheduler.healthSnapshot().single()
            assertEquals(AggregateHealthStatus.Healthy, health.healthStatus)
            assertNotNull(health.lastSuccessAt)
            // 健康后不再重复探测。
            assertNull(scheduler.probeBackend("probe", request()))
        }
    }

    @Test
    fun `K6_20 用户关闭的后端不参与调度且健康探测不会重新启用`() {
        val calls = AtomicInteger(0)
        val scheduler = AggregateBackendScheduler(specs = listOf(spec("closed", 1), spec("open", 2))) { s, _, _ ->
            calls.incrementAndGet()
            if (s.backendId == "closed") success() else success()
        }
        runBlocking {
            scheduler.setUserDisabledBackends(setOf("closed"))
            assertEquals(
                AggregateHealthStatus.Disabled,
                scheduler.healthSnapshot().first { it.backendId == "closed" }.healthStatus,
            )
            // 即使 allowedBackendIds 未限制，也不会调度已关闭后端。
            val result = scheduler.resolve(request())
            assertTrue(result is AggregateResolutionResult.Success)
            assertEquals("open", result.audio.backendId)
            assertFalse(result.audio.attempts.any { it.backendId == "closed" })
            assertNull(scheduler.probeBackend("closed", request()))
            assertEquals(1, calls.get())
            // 请求显式关闭时同样跳过。
            val allDisabled = scheduler.resolve(request(allowed = setOf("closed")))
            assertTrue(allDisabled is AggregateResolutionResult.Failure)
            assertEquals(AggregateFailureKind.RejectedByPolicy, allDisabled.failure.failureKind)
            assertEquals(1, calls.get())
            // 用户重新开启后恢复为 Unknown，重新经过正常调度验证。
            scheduler.setUserDisabledBackends(emptySet())
            assertEquals(
                AggregateHealthStatus.Unknown,
                scheduler.healthSnapshot().first { it.backendId == "closed" }.healthStatus,
            )
        }
    }

    @Test
    fun `K6_20 同一底层上游在一次解析中只尝试一次`() {
        val calls = AtomicInteger(0)
        val scheduler = AggregateBackendScheduler(
            specs = listOf(
                spec("a", priority = 1, upstreamKey = "same-upstream"),
                spec("b", priority = 2, upstreamKey = "same-upstream"),
                spec("c", priority = 3, upstreamKey = "other-upstream"),
            ),
            config = AggregateSchedulerConfig(maxConcurrent = 1),
        ) { s, _, _ ->
            calls.incrementAndGet()
            if (s.backendId == "c") success() else AggregateBackendOutcome.Failure(AggregateFailureKind.Network, "down")
        }
        val result = runBlocking { scheduler.resolve(request()) }
        assertTrue(result is AggregateResolutionResult.Success)
        assertEquals("c", result.audio.backendId)
        val attempted = result.audio.attempts.map { it.backendId }
        assertEquals(listOf("a", "c"), attempted)
        assertFalse("b" in attempted)
        assertEquals(2, calls.get())
    }

    @Test
    fun `K6_20 十一类播放失败分类映射完整且用户文案不暴露技术细节`() {
        val expected = mapOf(
            AggregateFailureKind.EmptyResult to AggregatePlaybackFailure.SONG_NOT_FOUND,
            AggregateFailureKind.Network to AggregatePlaybackFailure.SOURCE_UNAVAILABLE,
            AggregateFailureKind.RateLimited to AggregatePlaybackFailure.RATE_LIMITED,
            AggregateFailureKind.AuthRequired to AggregatePlaybackFailure.AUTH_REQUIRED,
            // K6.29-C3：RejectedByPolicy 仅表示用户关闭/URL 策略拒绝，不再是官方版权限制。
            AggregateFailureKind.RejectedByPolicy to AggregatePlaybackFailure.SOURCE_UNAVAILABLE,
            AggregateFailureKind.PreviewOnly to AggregatePlaybackFailure.PREVIEW_ONLY,
            AggregateFailureKind.UnsupportedQuality to AggregatePlaybackFailure.QUALITY_UNVERIFIED,
            AggregateFailureKind.Timeout to AggregatePlaybackFailure.NETWORK_TIMEOUT,
        )
        expected.forEach { (kind, playback) -> assertEquals(playback, kind.toPlaybackFailure()) }
        assertEquals(11, AggregatePlaybackFailure.entries.size)
        AggregatePlaybackFailure.entries.forEach { failure ->
            val message = failure.userMessage()
            assertTrue(message.isNotBlank())
            assertFalse(message.contains("http", ignoreCase = true), message)
            assertFalse(message.contains("API", ignoreCase = true), message)
            assertFalse(message.contains("域名"), message)
            assertFalse(Regex("\\d{3}").containsMatchIn(message), message)
        }
    }

    @Test
    fun `allowedBackendIds 过滤且绝不自动启用未允许后端`() {
        val scheduler = AggregateBackendScheduler(specs = listOf(spec("a", 1), spec("b", 2))) { s, _, _ ->
            if (s.backendId == "a") {
                AggregateBackendOutcome.Failure(AggregateFailureKind.Network, "down")
            } else success()
        }
        val result = runBlocking { scheduler.resolve(request(allowed = setOf("a"))) }
        assertTrue(result is AggregateResolutionResult.Failure)
        assertFalse(result.failure.attempts.any { it.backendId == "b" })
    }

    @Test
    fun `质量降级明确标注且声明无损不升级为真实无损证据`() {
        val scheduler = AggregateBackendScheduler(
            specs = listOf(spec("lossy", 1, qualitySupport = setOf("128k"))),
        ) { _, _, _ -> success(bitrate = 128, size = 4_832_000L, lossless = false) }
        val result = runBlocking { scheduler.resolve(request(quality = "flac")) }
        assertTrue(result is AggregateResolutionResult.Success)
        assertTrue(result.audio.degradedFromRequest)
        assertEquals(AggregateQualityEvidenceLevel.MetadataVerified, result.audio.quality.evidenceLevel)
        assertTrue(result.audio.quality.note.contains("未伪造高音质"))

        val losslessScheduler = AggregateBackendScheduler(
            specs = listOf(spec("declared-flac", 1, qualitySupport = setOf("flac"))),
        ) { _, _, _ -> success(bitrate = 883, size = 33_379_113L, lossless = true) }
        val lr = runBlocking { losslessScheduler.resolve(request(quality = "flac")) }
        assertTrue(lr is AggregateResolutionResult.Success)
        assertFalse(lr.audio.quality.evidenceLevel == AggregateQualityEvidenceLevel.LosslessVerified)
        assertTrue(lr.audio.quality.note.contains("未做流与解码验证"))
    }

    @Test
    fun `后端返回不安全地址被策略拒绝且不产生播放结果`() {
        val scheduler = AggregateBackendScheduler(specs = listOf(spec("bad"))) { _, _, _ ->
            AggregateBackendOutcome.Success(
                url = "http://106.55.0.102/baimusic/qqhoturl.php",
                declaredQuality = "320k",
            )
        }
        val result = runBlocking { scheduler.resolve(request()) }
        assertTrue(result is AggregateResolutionResult.Failure)
        assertEquals(AggregateFailureKind.RejectedByPolicy, result.failure.failureKind)
    }

    @Test
    fun `K6_24 跨平台 platformIds 按后端支持平台直解并透出线路标识`() {
        val seen = mutableListOf<Pair<String, String>>()
        val wySpec = spec("gdstudio-wy", 1, upstreamKey = "gdstudio-api-php").copy(
            platform = AggregatePlatform.Netease,
            supportedPlatforms = setOf(AggregatePlatform.Netease),
        )
        val txSpec = spec("vkeys-v3-tx", 2, upstreamKey = "vkeys-api").copy(
            platform = AggregatePlatform.QQMusic,
            supportedPlatforms = setOf(AggregatePlatform.QQMusic),
        )
        val scheduler = AggregateBackendScheduler(specs = listOf(wySpec, txSpec)) { s, req, _ ->
            seen += s.backendId to req.songId
            AggregateBackendOutcome.Failure(AggregateFailureKind.Network, "down")
        }
        val req = AggregateResolveRequest(
            sourceId = "stellarwave-aggregate",
            platform = AggregatePlatform.Kugou,
            songId = "KG-HASH",
            durationMs = 302_000L,
            platformIds = mapOf(
                AggregatePlatform.Netease to "347230",
                AggregatePlatform.QQMusic to "0039MnYb0qxYhV",
            ),
        )
        val result = runBlocking { scheduler.resolve(req) }
        assertTrue(result is AggregateResolutionResult.Failure)
        assertEquals(
            setOf("gdstudio-wy" to "347230", "vkeys-v3-tx" to "0039MnYb0qxYhV"),
            seen.toSet(),
        )
        // 只支持酷狗的后端不会被误调度，也不会把酷狗 hash 当网易 ID 发给 gdstudio。
        assertFalse(seen.any { it.second == "KG-HASH" })
    }

    @Test
    fun `K6_24 跨平台命中时透出 resolvedPlatform sourceIdUsed 并清洗 CDN 凭据头`() {
        val spec = spec("gdstudio-wy", 1, upstreamKey = "gdstudio-api-php").copy(
            platform = AggregatePlatform.Netease,
            supportedPlatforms = setOf(AggregatePlatform.Netease),
        )
        val scheduler = AggregateBackendScheduler(specs = listOf(spec)) { _, req, _ ->
            assertEquals("347230", req.songId)
            AggregateBackendOutcome.Success(
                url = "https://m701.music.126.net/2026/a.mp3?vkey=SECRET",
                headers = mapOf(
                    "Referer" to "https://music.163.com/",
                    "User-Agent" to "TestAgent",
                    "Cookie" to "MUSIC_U=TOP_SECRET",
                    "Authorization" to "Bearer TOP_SECRET",
                ),
                declaredQuality = "320k",
                declaredBitrateKbps = 320,
                declaredSizeBytes = 12_087_507L,
            )
        }
        val req = AggregateResolveRequest(
            sourceId = "stellarwave-aggregate",
            platform = AggregatePlatform.Kugou,
            songId = "KG-HASH",
            durationMs = 302_000L,
            platformIds = mapOf(AggregatePlatform.Netease to "347230"),
        )
        val result = runBlocking { scheduler.resolve(req) }
        assertTrue(result is AggregateResolutionResult.Success)
        assertEquals(AggregatePlatform.Netease, result.audio.resolvedPlatform)
        assertEquals("347230", result.audio.sourceIdUsed)
        assertEquals(setOf("referer", "user-agent"), result.audio.cdnHeaders.keys.map { it.lowercase() }.toSet())
        assertFalse(result.audio.cdnHeaders.values.any { it.contains("TOP_SECRET") })
    }

    @Test
    fun `K6_24 DNS 解析到私网 IP 被拒绝且重定向链逐跳校验`() {
        val previous = AggregateUrlPolicy.currentDnsPolicy()
        try {
            AggregateUrlPolicy.installDnsResolver({ listOf("10.0.0.5") }, 1_500L)
            assertNotNull(
                runBlocking {
                    AggregateUrlPolicy.dangerousTargetReasonWithDns("https://cdn.example.com/a.mp3", httpsOnly = true)
                },
            )
            assertNull(runBlocking { AggregateUrlPolicy.validateOrUpgradeAudioUrlWithDns("https://cdn.example.com/a.mp3") })
            AggregateUrlPolicy.installDnsResolver({ listOf("52.1.2.3") }, 1_500L)
            assertNull(
                runBlocking {
                    AggregateUrlPolicy.dangerousTargetReasonWithDns("https://cdn.example.com/a.mp3", httpsOnly = true)
                },
            )
        } finally {
            AggregateUrlPolicy.restoreDnsPolicy(previous)
        }
        assertEquals(
            "https://m701.music.126.net/2026/a.mp3",
            AggregateUrlPolicy.validateRedirectChain(
                "https://api.example.com/resolve",
                listOf("https://m701.music.126.net/2026/a.mp3"),
            ),
        )
        assertNull(
            AggregateUrlPolicy.validateRedirectChain(
                "https://api.example.com/resolve",
                listOf("http://106.55.0.102/baimusic/qqhoturl.php"),
            ),
        )
        assertNull(
            AggregateUrlPolicy.validateRedirectChain(
                "https://api.example.com/resolve",
                List(6) { "https://m701.music.126.net/$it.mp3" },
            ),
        )
    }

    // ===== K6.25-B 包 B 必写单测：预算化阶梯并发、排除后端、in-flight follower、并发安全 =====

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `K6_25 首批全挂起时按 staggerDelay 启动第二批并在预算内胜出`() = runTest {
        val firstBatchCalls = AtomicInteger(0)
        val secondBatchCalls = AtomicInteger(0)
        val specs = listOf(
            spec("first-1", priority = 1, timeoutMs = 30_000L, upstreamKey = "u1"),
            spec("first-2", priority = 2, timeoutMs = 30_000L, upstreamKey = "u2"),
            spec("first-3", priority = 3, timeoutMs = 30_000L, upstreamKey = "u3"),
            spec("second-1", priority = 4, timeoutMs = 30_000L, upstreamKey = "u4"),
            spec("second-2", priority = 5, timeoutMs = 30_000L, upstreamKey = "u5"),
        )
        val scheduler = AggregateBackendScheduler(
            specs = specs,
            config = AggregateSchedulerConfig(
                maxConcurrent = 3, staggerDelayMs = 300L, totalBudgetMs = 4_000L, maxTotalConcurrent = 5,
            ),
            nowMillis = { testScheduler.currentTime },
        ) { s, _, _ ->
            if (s.backendId.startsWith("first")) {
                firstBatchCalls.incrementAndGet()
                delay(3_000L)
                success()
            } else {
                secondBatchCalls.incrementAndGet()
                delay(120L)
                success()
            }
        }
        val result = scheduler.resolve(request(totalBudgetMs = 4_000L))
        val elapsed = testScheduler.currentTime
        assertTrue(result is AggregateResolutionResult.Success)
        assertTrue(result.audio.backendId.startsWith("second"), "首批挂起时第二批必须能胜出")
        assertEquals(3, firstBatchCalls.get())
        assertTrue(secondBatchCalls.get() >= 1, "第二批必须启动")
        assertTrue(elapsed < 2_500L, "虚拟时钟耗时 ${elapsed}ms，绝不能等 32s 串行尾巴")
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `K6_25 所有后端挂起时在 totalBudgetMs 整返回超时绝不超预算`() = runTest {
        val specs = listOf(
            spec("a", 1, timeoutMs = 30_000L, upstreamKey = "u1"),
            spec("b", 2, timeoutMs = 30_000L, upstreamKey = "u2"),
        )
        val scheduler = AggregateBackendScheduler(
            specs = specs,
            config = AggregateSchedulerConfig(totalBudgetMs = 600L, staggerDelayMs = 200L),
            nowMillis = { testScheduler.currentTime },
        ) { _, _, _ ->
            delay(30_000L)
            success()
        }
        val result = scheduler.resolve(request(totalBudgetMs = 600L))
        val elapsed = testScheduler.currentTime
        assertTrue(result is AggregateResolutionResult.Failure)
        assertEquals(AggregateFailureKind.Timeout, result.failure.failureKind)
        assertTrue(elapsed < 2_000L, "总预算 600ms 超时不应拖延到秒级，虚拟时钟 ${elapsed}ms")
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `K6_25 excludedBackendKeys 中的后端不被调用`() = runTest {
        val called = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val scheduler = AggregateBackendScheduler(
            specs = listOf(spec("blocked", 1), spec("open", 2)),
            nowMillis = { testScheduler.currentTime },
        ) { s, _, _ ->
            called += s.backendId
            success()
        }
        val result = scheduler.resolve(request().copy(disabledBackendIds = setOf("blocked")))
        assertTrue(result is AggregateResolutionResult.Success)
        assertEquals("open", result.audio.backendId)
        assertFalse("blocked" in called)
    }

    /**
     * K6.25 5.4.1：生产 AggregateBackendScheduler + 真实 KtorStreamPreflightProbe + MockEngine。
     * 首后端返回 403（预检拒绝）与另一后端挂起时，竞速自动切到可用后端，胜出的 backendId 不是挂掉的那个且耗时符合预算。
     */
    @Test
    fun `K6_25 首后端403经真实预检拒绝后竞速切换且耗时符合预算`() = runBlocking {
        // 注：Ktor HttpClient(MockEngine) 的内部引擎通道交接在 Dispatchers.IO 真实线程上，
        // runTest 虚拟时钟会在 IO 线程交接前快进 withTimeoutOrNull 造成假超时；本用例不使用 Thread.sleep，
        // MockEngine 内存即时返回，墙钟实测 ~几十 ms 完成，断言 <2000ms 稳定且严格受预算约束。
        val previousDns = AggregateUrlPolicy.currentDnsPolicy()
        AggregateUrlPolicy.installDnsResolver({ listOf("223.5.5.5") }, 1_500L)
        try {
            val mp3Body = ByteArray(16 * 1024) { index ->
                if (index < 4) byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0x90.toByte(), 0x00)[index] else 0x55.toByte()
            }
            val preflightUrls = java.util.concurrent.CopyOnWriteArrayList<String>()
            val probe = KtorStreamPreflightProbe(
                HttpClient(MockEngine { httpRequest ->
                    val url = httpRequest.url.toString()
                    preflightUrls += url
                    if ("forbidden" in url) {
                        respond("Forbidden", HttpStatusCode.Forbidden)
                    } else {
                        respond(
                            mp3Body,
                            HttpStatusCode.PartialContent,
                            headers {
                                append(HttpHeaders.ContentType, "audio/mpeg")
                                // K6.27-A1：302s @ 320k 自洽总长 12_087_507（coverage=1.0），避免踩中时长偏离 outlier。
                                append(HttpHeaders.ContentRange, "bytes 0-${mp3Body.size - 1}/12087507")
                            },
                        )
                    }
                }),
            )
            val specs = listOf(
                spec("first-403", priority = 1, timeoutMs = 5_000L, upstreamKey = "u403"),
                spec("second-hung", priority = 2, timeoutMs = 5_000L, upstreamKey = "uhung"),
                spec("third-good", priority = 3, timeoutMs = 5_000L, upstreamKey = "ugood"),
            )
            val scheduler = AggregateBackendScheduler(
                specs = specs,
                config = AggregateSchedulerConfig(
                    maxConcurrent = 1, staggerDelayMs = 2_000L, totalBudgetMs = 4_000L, maxTotalConcurrent = 3,
                ),
                preflight = probe,
            ) { s, _, _ ->
                when (s.backendId) {
                    "first-403" -> success().copy(url = "https://m701.music.126.net/2026/forbidden.mp3")
                    "second-hung" -> {
                        delay(60_000L)
                        success()
                    }
                    else -> success().copy(url = "https://m701.music.126.net/2026/good.mp3")
                }
            }
            val startedWallMs = System.nanoTime()
            val result = scheduler.resolve(request(totalBudgetMs = 4_000L))
            val elapsed = (System.nanoTime() - startedWallMs) / 1_000_000L
            assertTrue(result is AggregateResolutionResult.Success, "预期竞速成功：$result")
            assertEquals("third-good", result.audio.backendId, "胜出的 backendId 不能是 403 或挂起的后端")
            assertTrue(preflightUrls.any { "forbidden" in it }, "首后端必须真实走过 Ktor 预检")
            assertTrue(result.audio.attempts.any { it.backendId == "first-403" && it.failureKind != null },
                "首后端 403 必须记为一次失败尝试")
            assertTrue(elapsed < 2_000L, "首后端失败后应立即推进下一批而非苦等 stagger，实际虚拟耗时 ${elapsed}ms")
        } finally {
            AggregateUrlPolicy.restoreDnsPolicy(previousDns)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `K6_25 in-flight follower 不被竞速胜者的取消波及`() = runTest {
        val slowGate = CompletableDeferred<Unit>()
        val slowCalls = AtomicInteger(0)
        val specs = listOf(
            spec("fast", 1, timeoutMs = 3_000L),
            spec("shared-slow", 2, timeoutMs = 3_000L),
            spec("other-fast", 3, timeoutMs = 3_000L),
        )
        val scheduler = AggregateBackendScheduler(
            specs = specs,
            config = AggregateSchedulerConfig(maxConcurrent = 3, staggerDelayMs = 500L, totalBudgetMs = 4_000L),
            nowMillis = { testScheduler.currentTime },
        ) { s, _, _ ->
            when (s.backendId) {
                "shared-slow" -> {
                    slowCalls.incrementAndGet()
                    slowGate.await()
                    success()
                }
                "fast" -> {
                    delay(30L)
                    success()
                }
                else -> {
                    delay(60L)
                    success()
                }
            }
        }
        // 两个请求合并到同一 in-flight 的 shared-slow 后端，随后 fast 胜出触发竞速取消
        val followerA = async { scheduler.resolve(request(allowed = setOf("shared-slow"))) }
        delay(20L)
        val followerB = async { scheduler.resolve(request(allowed = setOf("shared-slow"))) }
        delay(20L)
        val winner = scheduler.resolve(request())
        assertTrue(winner is AggregateResolutionResult.Success)
        slowGate.complete(Unit)
        // follower A/B 必须正常拿到结果，不得因 winner 的竞速取消而抛出 CancellationException
        val a = followerA.await()
        val b = followerB.await()
        assertTrue(a is AggregateResolutionResult.Success, "follower A 不得被竞速取消波及：$a")
        assertTrue(b is AggregateResolutionResult.Success, "follower B 不得被竞速取消波及：$b")
        assertEquals(1, slowCalls.get(), "合并的 in-flight 只应调用上游一次")
    }

    @Test
    fun `K6_25 50 并发 resolve 与健康写入无 ConcurrentModificationException`() {
        val specs = (0 until 8).map { spec("b$it", it, upstreamKey = "u$it") }
        val scheduler = AggregateBackendScheduler(
            specs = specs,
            config = AggregateSchedulerConfig(totalBudgetMs = 2_000L, staggerDelayMs = 100L),
        ) { s, _, _ ->
            delay(10L)
            if (s.backendId == "b0") {
                AggregateBackendOutcome.Failure(AggregateFailureKind.Network, "down")
            } else success()
        }
        runBlocking {
            val jobs = (0 until 50).map { index ->
                async(Dispatchers.Default) {
                    if (index % 5 == 0) scheduler.setUserDisabledBackends(setOf("b${index % 8}"))
                    scheduler.resolve(request(totalBudgetMs = 2_000L))
                }
            }
            jobs.awaitAll()
            assertTrue(scheduler.healthSnapshot().size == 8)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `K6_25 声称无损但预检容器非 flac 时降级为 320k 且不给无损标签`() = runTest {
        val fakeProbe = object : StreamPreflightProbe {
            override suspend fun probe(url: String, headers: Map<String, String>): StreamPreflightResult =
                StreamPreflightResult(ok = true, container = "mp3", httpStatus = 206, contentLength = 9_600_000L)
        }
        val scheduler = AggregateBackendScheduler(
            specs = listOf(spec("declared-flac", 1, qualitySupport = setOf("flac", "320k"))),
            nowMillis = { testScheduler.currentTime },
            preflight = fakeProbe,
        ) { _, _, _ ->
            success(bitrate = 883, size = 33_379_113L, lossless = true)
        }
        val result = scheduler.resolve(request(quality = "flac"))
        assertTrue(result is AggregateResolutionResult.Success)
        assertEquals("320k", result.audio.quality.declaredQuality)
        assertFalse(result.audio.quality.isLosslessClaim)
        assertFalse(result.audio.quality.evidenceLevel == AggregateQualityEvidenceLevel.LosslessVerified)
    }

    // ===== K6.26-C 包 C 必写单测：单线墙钟预算统一、follower 对齐、预检总长纠偏、PreviewOnly 不冷却 =====

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `K6_26 executor4s加预检1_2s在6s总预算下不被提前取消且成为胜者`() = runTest {
        var seenPreflightBudgetMs = 0L
        val preflightCalls = AtomicInteger(0)
        val fakeProbe = object : StreamPreflightProbe {
            override suspend fun probe(url: String, headers: Map<String, String>): StreamPreflightResult =
                StreamPreflightResult(ok = true, container = "mp3", httpStatus = 206, contentLength = 9_600_000L)

            override suspend fun probe(
                url: String,
                headers: Map<String, String>,
                expectedDurationMs: Long?,
                timeoutMs: Long,
            ): StreamPreflightResult {
                seenPreflightBudgetMs = timeoutMs
                delay(1_200L)
                preflightCalls.incrementAndGet()
                return StreamPreflightResult(
                    ok = true,
                    container = "mp3",
                    httpStatus = 206,
                    contentLength = 9_600_000L,
                    contentRangeTotalBytes = 9_600_000L,
                )
            }
        }
        val scheduler = AggregateBackendScheduler(
            specs = listOf(spec("slow-ok", priority = 1, timeoutMs = 6_000L, upstreamKey = "u-slow-ok")),
            config = AggregateSchedulerConfig(
                maxConcurrent = 1,
                totalBudgetMs = 6_000L,
                staggerDelayMs = 500L,
                preflightTimeoutMs = 2_500L,
            ),
            nowMillis = { testScheduler.currentTime },
            preflight = fakeProbe,
        ) { _, _, _ ->
            delay(4_000L)
            success()
        }
        val result = scheduler.resolve(request(totalBudgetMs = 6_000L))
        val elapsed = testScheduler.currentTime
        assertTrue(result is AggregateResolutionResult.Success, "4s executor + 1.2s 预检在 6s 预算下应成功：$result")
        assertEquals("slow-ok", result.audio.backendId)
        assertEquals(5_200L, elapsed, "总耗时应为 4s + 1.2s = 5.2s，不得被 5.25s 固定等待提前误杀")
        assertEquals(1, preflightCalls.get())
        // 预检拿到的是 deadline 剩余预算（6000 - 4000 = 2000），而不是另起满额 2500ms。
        assertEquals(2_000L, seenPreflightBudgetMs)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `K6_27_C2 executor4_4s加预检1_2s借用单线deadline overtime后在请求总预算内成功`() = runTest {
        var seenPreflightBudgetMs = 0L
        val fakeProbe = object : StreamPreflightProbe {
            override suspend fun probe(url: String, headers: Map<String, String>): StreamPreflightResult =
                StreamPreflightResult(ok = true, container = "mp3", httpStatus = 206, contentLength = 9_600_000L)

            override suspend fun probe(
                url: String,
                headers: Map<String, String>,
                expectedDurationMs: Long?,
                timeoutMs: Long,
            ): StreamPreflightResult {
                seenPreflightBudgetMs = timeoutMs
                // 预检耗时 1.2s：旧 400ms 预留逻辑下 executor 4.4s 后只剩 1.1s 会被误杀；
                // C2 允许预检借用单线 deadline 之外至多 1.5s（且不超过请求总预算 6s），应成功。
                delay(1_200L)
                return StreamPreflightResult(
                    ok = true,
                    container = "mp3",
                    httpStatus = 206,
                    contentLength = 9_600_000L,
                    contentRangeTotalBytes = 9_600_000L,
                )
            }
        }
        val scheduler = AggregateBackendScheduler(
            specs = listOf(spec("slow-over", priority = 1, timeoutMs = 5_500L, upstreamKey = "u-slow-over")),
            config = AggregateSchedulerConfig(
                maxConcurrent = 1,
                totalBudgetMs = 6_000L,
                staggerDelayMs = 500L,
                preflightTimeoutMs = 2_500L,
            ),
            nowMillis = { testScheduler.currentTime },
            preflight = fakeProbe,
        ) { _, _, _ ->
            delay(4_400L)
            success()
        }
        val result = scheduler.resolve(request(totalBudgetMs = 6_000L))
        val elapsed = testScheduler.currentTime
        assertTrue(result is AggregateResolutionResult.Success, "C2 下 4.4s + 1.2s 应借用 overtime 成功：$result")
        assertEquals("slow-over", result.audio.backendId)
        assertEquals(5_600L, elapsed, "总耗时应为 4.4s + 1.2s = 5.6s，不被 400ms 预留误杀")
        assertTrue(seenPreflightBudgetMs >= 1_000L, "预检必须拿到真实可用预算（>=1000ms），实际 ${seenPreflightBudgetMs}ms")
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `K6_27_C2 预检overtime绝不超过请求总预算`() = runTest {
        val fakeProbe = object : StreamPreflightProbe {
            override suspend fun probe(url: String, headers: Map<String, String>): StreamPreflightResult =
                StreamPreflightResult(ok = true, container = "mp3", httpStatus = 206, contentLength = 9_600_000L)

            override suspend fun probe(
                url: String,
                headers: Map<String, String>,
                expectedDurationMs: Long?,
                timeoutMs: Long,
            ): StreamPreflightResult {
                delay(1_800L)
                return StreamPreflightResult(ok = true, container = "mp3", httpStatus = 206, contentLength = 9_600_000L)
            }
        }
        val scheduler = AggregateBackendScheduler(
            specs = listOf(spec("slow-over-budget", priority = 1, timeoutMs = 5_500L, upstreamKey = "u-slow-over-budget")),
            config = AggregateSchedulerConfig(
                maxConcurrent = 1,
                totalBudgetMs = 6_000L,
                staggerDelayMs = 500L,
                preflightTimeoutMs = 2_500L,
            ),
            nowMillis = { testScheduler.currentTime },
            preflight = fakeProbe,
        ) { _, _, _ ->
            delay(4_400L)
            success()
        }
        val result = scheduler.resolve(request(totalBudgetMs = 6_000L))
        val elapsed = testScheduler.currentTime
        assertTrue(result is AggregateResolutionResult.Failure, "4.4s + 1.8s 超出请求总预算 6s 必须超时：$result")
        assertEquals(AggregateFailureKind.Timeout, result.failure.failureKind)
        assertTrue(elapsed <= 6_300L, "绝不超过请求总预算 + 300ms 收尾，实际 ${elapsed}ms")
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `K6_26 follower等待与leader单线deadline对齐且不被竞速取消波及`() = runTest {
        val calls = AtomicInteger(0)
        val fakeProbe = object : StreamPreflightProbe {
            override suspend fun probe(url: String, headers: Map<String, String>): StreamPreflightResult =
                StreamPreflightResult(ok = true, container = "mp3", httpStatus = 206, contentLength = 9_600_000L)

            override suspend fun probe(
                url: String,
                headers: Map<String, String>,
                expectedDurationMs: Long?,
                timeoutMs: Long,
            ): StreamPreflightResult {
                delay(1_200L)
                return StreamPreflightResult(
                    ok = true,
                    container = "mp3",
                    httpStatus = 206,
                    contentLength = 9_600_000L,
                    contentRangeTotalBytes = 9_600_000L,
                )
            }
        }
        val scheduler = AggregateBackendScheduler(
            specs = listOf(spec("shared", priority = 1, timeoutMs = 6_000L, upstreamKey = "u-shared")),
            config = AggregateSchedulerConfig(maxConcurrent = 1, totalBudgetMs = 6_000L, staggerDelayMs = 500L),
            nowMillis = { testScheduler.currentTime },
            preflight = fakeProbe,
        ) { _, _, _ ->
            calls.incrementAndGet()
            delay(4_000L)
            success()
        }
        val leader = async { scheduler.resolve(request(totalBudgetMs = 6_000L)) }
        delay(100L)
        val follower = async { scheduler.resolve(request(totalBudgetMs = 6_000L)) }
        val leaderResult = leader.await()
        val followerResult = follower.await()
        assertTrue(leaderResult is AggregateResolutionResult.Success, "leader 应成功：$leaderResult")
        assertTrue(followerResult is AggregateResolutionResult.Success, "follower 必须等 leader 完成而不是提前超时：$followerResult")
        assertEquals("shared", followerResult.audio.backendId)
        assertTrue(followerResult.audio.coalesced, "follower 应复用共享 in-flight 结果")
        assertEquals(1, calls.get(), "共享 in-flight 只应调用上游一次")
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `K6_26 预检总长优先于后端虚报size参与质量自洽校验`() = runTest {
        // 场景 1：后端 JSON 虚报 size=12_087_507（对 302s 约 320kbps 自洽），
        // 但预检真实总长 10_634_400（约 282kbps、coverage=0.88 属完整曲区间，不被 A1 残曲门禁硬拒）
        // → 与 320k 声明误差 >10%，只能降为 Declared。
        val lyingProbe = object : StreamPreflightProbe {
            override suspend fun probe(url: String, headers: Map<String, String>): StreamPreflightResult =
                StreamPreflightResult(
                    ok = true,
                    container = "mp3",
                    httpStatus = 206,
                    contentLength = 10_634_400L,
                    contentRangeTotalBytes = 10_634_400L,
                )
        }
        val liarScheduler = AggregateBackendScheduler(
            specs = listOf(spec("liar", priority = 1, timeoutMs = 5_000L, upstreamKey = "u-liar")),
            config = AggregateSchedulerConfig(totalBudgetMs = 5_000L),
            nowMillis = { testScheduler.currentTime },
            preflight = lyingProbe,
        ) { _, _, _ ->
            success(bitrate = 320, size = 12_087_507L)
        }
        val liarResult = liarScheduler.resolve(request(totalBudgetMs = 5_000L))
        assertTrue(liarResult is AggregateResolutionResult.Success)
        assertEquals(
            AggregateQualityEvidenceLevel.Declared,
            liarResult.audio.quality.evidenceLevel,
            "预检真实总长 10.63MB 与 320k 声明不自洽，不得给出 METADATA_VERIFIED",
        )

        // 场景 2：后端 JSON 虚报 size=1_000_000（看似不自洽），但预检真实总长 12_087_507（约 320kbps）
        // → 应以预检总长为准判为 METADATA_VERIFIED。
        val truthfulProbe = object : StreamPreflightProbe {
            override suspend fun probe(url: String, headers: Map<String, String>): StreamPreflightResult =
                StreamPreflightResult(
                    ok = true,
                    container = "mp3",
                    httpStatus = 206,
                    contentLength = 12_087_507L,
                    contentRangeTotalBytes = 12_087_507L,
                )
        }
        val honestScheduler = AggregateBackendScheduler(
            specs = listOf(spec("honest", priority = 1, timeoutMs = 5_000L, upstreamKey = "u-honest")),
            config = AggregateSchedulerConfig(totalBudgetMs = 5_000L),
            nowMillis = { testScheduler.currentTime },
            preflight = truthfulProbe,
        ) { _, _, _ ->
            success(bitrate = 320, size = 1_000_000L)
        }
        val honestResult = honestScheduler.resolve(request(totalBudgetMs = 5_000L))
        assertTrue(honestResult is AggregateResolutionResult.Success)
        assertEquals(
            AggregateQualityEvidenceLevel.MetadataVerified,
            honestResult.audio.quality.evidenceLevel,
            "预检总长 12_087_507 对 302s 约 320kbps，与声明自洽应升级为 METADATA_VERIFIED",
        )
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `K6_26 预检疑似试听映射PreviewOnly且不冷却整个后端`() = runTest {
        var now = 1_000L
        val calls = AtomicInteger(0)
        val fakeProbe = object : StreamPreflightProbe {
            override suspend fun probe(url: String, headers: Map<String, String>): StreamPreflightResult =
                StreamPreflightResult(
                    ok = false,
                    reason = "总长度 1200000 对应约 40kbps，低于 64kbps，疑似试听片段",
                    failureCategory = StreamPreflightFailureKind.PreviewBitrate,
                )
        }
        val scheduler = AggregateBackendScheduler(
            specs = listOf(spec("preview", priority = 1, timeoutMs = 5_000L, upstreamKey = "u-preview")),
            config = AggregateSchedulerConfig(
                failureCooldownThreshold = 1,
                cooldownBaseMillis = 30_000L,
                totalBudgetMs = 5_000L,
            ),
            nowMillis = { now },
            preflight = fakeProbe,
        ) { _, _, _ ->
            calls.incrementAndGet()
            success()
        }
        val first = scheduler.resolve(request(totalBudgetMs = 5_000L))
        assertTrue(first is AggregateResolutionResult.Failure)
        // K6.29-C3：竞速全败若全部为内容缺失类（含 PreviewOnly），汇总统一为 EmptyResult，
        // 避免最后一跳碰巧是 PreviewOnly 被上层当成 RIGHTS_OR_PREVIEW HOLD 卡住不跳下一首；
        // 原始 PreviewOnly 明细仍完整保留在 attempts 中。
        assertEquals(AggregateFailureKind.EmptyResult, first.failure.failureKind)
        assertEquals(AggregatePlaybackFailure.SONG_NOT_FOUND, first.failure.playbackFailure)
        assertTrue(first.failure.attempts.any { it.failureKind == AggregateFailureKind.PreviewOnly })
        val health = scheduler.healthSnapshot().single()
        assertNull(health.cooldownUntil, "疑似试听不得冷却整个后端")
        assertEquals(0, health.consecutiveFailures, "疑似试听不得累计后端连续失败次数")
        // 不冷却 → 立即再解析仍会尝试该后端（即使冷却阈值=1）。
        val second = scheduler.resolve(request(totalBudgetMs = 5_000L))
        assertTrue(second is AggregateResolutionResult.Failure)
        assertEquals(2, calls.get(), "疑似试听不冷却后端，下一次解析仍应尝试该后端")
        now += 1_000L
        val third = scheduler.resolve(request(totalBudgetMs = 5_000L))
        assertTrue(third is AggregateResolutionResult.Failure)
        assertEquals(3, calls.get())
    }
}
