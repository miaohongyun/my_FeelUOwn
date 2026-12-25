package org.feeluown.mobile.provider.core.aggregate

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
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

    private fun request(allowed: Set<String> = emptySet(), quality: String = "320k") = AggregateResolveRequest(
        sourceId = "stellarwave-aggregate",
        platform = AggregatePlatform.Netease,
        songId = "28815250",
        requestedQuality = quality,
        durationMs = 302_000L,
        allowedBackendIds = allowed,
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
            // 冷却期内直接跳过，不触发上游调用。
            now += 10_000L
            assertTrue(scheduler.resolve(request()) is AggregateResolutionResult.Failure)
            assertEquals(2, calls.get())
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
            // Retry-After 窗口内绝不再次请求上游。
            now += 60_000L
            assertTrue(scheduler.resolve(request()) is AggregateResolutionResult.Failure)
            assertEquals(1, calls.get())
            // 窗口结束后才允许再次尝试。
            now += 60_000L
            assertTrue(scheduler.resolve(request()) is AggregateResolutionResult.Failure)
            assertEquals(2, calls.get())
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
            AggregateFailureKind.RejectedByPolicy to AggregatePlaybackFailure.LICENSE_RESTRICTED,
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
        val previous = AggregateUrlPolicy.dnsResolver
        try {
            AggregateUrlPolicy.dnsResolver = { listOf("10.0.0.5") }
            assertNotNull(AggregateUrlPolicy.dangerousTargetReason("https://cdn.example.com/a.mp3", httpsOnly = true))
            assertNull(AggregateUrlPolicy.validateOrUpgradeAudioUrl("https://cdn.example.com/a.mp3"))
            AggregateUrlPolicy.dnsResolver = { listOf("52.1.2.3") }
            assertNull(AggregateUrlPolicy.dangerousTargetReason("https://cdn.example.com/a.mp3", httpsOnly = true))
        } finally {
            AggregateUrlPolicy.dnsResolver = previous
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
}
