package org.feeluown.mobile.provider.lx

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * K6.1：隔离音源兼容性探测器的测试。
 *
 * 所有脚本都是**自己写的测试夹具**，不是任何真实音源；所有网络都由 MockEngine 接管，
 * 测试期间不建立任何真实互联网连接。断言只覆盖「运行时能否加载/初始化/声明能力」，
 * 不涉及真实平台的搜索结果或播放能力。
 */
class QuarantineProbeTest {

    // ===== 夹具 =====

    /** 结构完整的脚本：声明 inited、注册 request、同时实现 musicUrl 与社区 search。 */
    private val healthyScript = """
        const { EVENT_NAMES, on, send } = globalThis.lx
        on(EVENT_NAMES.request, function (payload) {
          var a = payload.action
          if (a === 'musicUrl') {
            return Promise.resolve('https://cdn.example.com/' + payload.source + '.flac')
          }
          if (a === 'search') {
            return Promise.resolve({
              songs: [{ songId: 'SID-1', title: '晴天', artist: '周杰伦', album: '叶惠美' }]
            })
          }
          return Promise.reject(new Error('unsupported action: ' + a))
        })
        send(EVENT_NAMES.inited, {
          sources: {
            tx: { name: 'QQ音乐', type: 'music', actions: ['musicUrl', 'search'], qualitys: ['320k', '128k', 'flac'] }
          }
        })
    """.trimIndent()

    /** 只注册 request，不发送 inited。官方语义里这是硬错误。 */
    private val noInitedScript = """
        const { EVENT_NAMES, on } = globalThis.lx
        on(EVENT_NAMES.request, function () { return Promise.resolve('https://cdn.example.com/a.mp3') })
    """.trimIndent()

    /** 只发送 inited，不注册 request。 */
    private val noHandlerScript = """
        const { EVENT_NAMES, send } = globalThis.lx
        send(EVENT_NAMES.inited, {
          sources: { wy: { name: '网易云', type: 'music', actions: ['musicUrl'], qualitys: ['320k'] } }
        })
    """.trimIndent()

    /** 初始化阶段直接抛错。 */
    private val failingInitScript = """
        const { EVENT_NAMES, send } = globalThis.lx
        send(EVENT_NAMES.inited, { status: false, sources: {} })
    """.trimIndent()

    /** 处理器里发起网络请求，用于验证拦截与解析。返回值刻意是 JS 侧拼出来的字符串。 */
    private val networkScript = """
        const { EVENT_NAMES, on, send } = globalThis.lx
        on(EVENT_NAMES.request, function (payload) {
          return lx.request('https://api.example.com/search?q=test', { method: 'GET' })
            .then(function (resp) {
              var body = resp.body
              if (body && body.songs && body.songs.length > 0) {
                return 'id:' + body.songs[0].id
              }
              return 'no-songs'
            })
        })
        send(EVENT_NAMES.inited, {
          sources: { tx: { name: 'QQ音乐', type: 'music', actions: ['musicUrl'], qualitys: ['320k'] } }
        })
    """.trimIndent()

    /**
     * 不含任何域名、不触发 BLOCK 规则的脚本：静态扫描会真的跑出 `CLEAN`。
     *
     * 用来区分「扫描通过」与「没扫描」——两者的区别正是 K6.1.1 修复项 A 的核心。
     */
    private val cleanScript = """
        const { EVENT_NAMES, on, send } = globalThis.lx
        on(EVENT_NAMES.request, function () { return Promise.resolve('') })
        send(EVENT_NAMES.inited, {
          sources: { tx: { name: 'QQ音乐', type: 'music', actions: ['musicUrl'], qualitys: ['320k'] } }
        })
    """.trimIndent()

    /** 记录请求的 MockEngine：既是隔离证明，也是"脚本想访问什么"的证据。 */
    private class RecordingClient(private val body: String = """{"songs":[{"id":"a1"}]}""") {
        val hosts = mutableListOf<String>()
        val paths = mutableListOf<String>()

        val client: HttpClient = HttpClient(
            MockEngine { request ->
                hosts += request.url.host
                paths += request.url.encodedPath
                respond(body, HttpStatusCode.OK)
            },
        )
    }

    private fun probeClient(): HttpClient = HttpClient(MockEngine { respond("{}", HttpStatusCode.OK) })

    private fun runner(): QuarantineProbeRunner = QuarantineProbeRunner(probeClient())

    /**
     * 可注入失败/取消的运行时替身。
     *
     * 只用于验证探测器的异常与取消处理：[LxScriptRuntime] 是 final class 且行为由真实 QuickJS
     * 决定，没有这个替身就无法证明「取消会向上传播」。
     */
    private class FakeProbeRuntime(
        private val loadError: Exception? = null,
        private val initializeError: Exception? = null,
    ) : ProbeRuntime {
        var closed = false
            private set

        override suspend fun load(name: String, source: String, allowedHosts: Set<String>) {
            loadError?.let { throw it }
        }

        override suspend fun initialize(): LxScriptMeta {
            initializeError?.let { throw it }
            return LxScriptMeta(
                scriptName = "fake",
                sources = mapOf(
                    "tx" to LxSourceInfo(
                        platform = "tx",
                        name = "QQ音乐",
                        actions = listOf("musicUrl"),
                        qualitys = listOf("320k"),
                    ),
                ),
            )
        }

        override suspend fun hasRequestHandler(): Boolean = true

        override suspend fun close() {
            closed = true
        }
    }

    /** load 一直挂起直到被真正取消，用于验证「job 取消」而不是「抛了个取消异常」。 */
    private class HangingProbeRuntime(
        private val started: CompletableDeferred<Unit>,
    ) : ProbeRuntime {
        var closed = false
            private set

        override suspend fun load(name: String, source: String, allowedHosts: Set<String>) {
            started.complete(Unit)
            awaitCancellation()
        }

        override suspend fun initialize(): LxScriptMeta = error("取消场景不应走到 initialize")

        override suspend fun hasRequestHandler(): Boolean = false

        override suspend fun close() {
            closed = true
        }
    }

    // ===== 兼容性探测 =====

    @Test
    fun `a well formed script is runtime compatible`() = runTest {
        val result = runner().probe(
            candidateId = "fixture",
            sourceName = "fixture.js",
            sourceText = healthyScript,
            expectedSha256 = null,
        )

        assertEquals(ProbeVerdict.RUNTIME_COMPATIBLE, result.verdict)
        assertEquals(ProbeLoadStatus.LOADED, result.loadStatus)
        assertEquals(listOf("tx"), result.declaredPlatforms)
        assertEquals(listOf("musicUrl", "search"), result.declaredActions.getValue("tx"))
        // 声明顺序乱写也要归一成官方顺序。
        assertEquals(listOf("128k", "320k", "flac"), result.declaredQualities.getValue("tx"))
        assertTrue(result.requestHandlerPresent)
        assertNull(result.runtimeError)
    }

    @Test
    fun `a script without inited fails initialization`() = runTest {
        val result = runner().probe("no-inited", "no-inited.js", noInitedScript, null)

        assertEquals(ProbeVerdict.INITIALIZE_FAILED, result.verdict)
        assertEquals(ProbeLoadStatus.LOADED, result.loadStatus)
        assertNotNull(result.runtimeError)
    }

    @Test
    fun `a script without request handler is only partial`() = runTest {
        val result = runner().probe("no-handler", "no-handler.js", noHandlerScript, null)

        assertEquals(ProbeVerdict.PARTIAL, result.verdict)
        assertFalse(result.requestHandlerPresent)
    }

    @Test
    fun `inited reporting failure is an initialize failure`() = runTest {
        val result = runner().probe("init-fail", "init-fail.js", failingInitScript, null)

        assertEquals(ProbeVerdict.INITIALIZE_FAILED, result.verdict)
    }

    // ===== 字节层面的门禁 =====

    @Test
    fun `a sha mismatch stops the probe before running`() = runTest {
        val result = runner().probe(
            candidateId = "sha",
            sourceName = "sha.js",
            sourceText = healthyScript,
            expectedSha256 = "0000000000000000000000000000000000000000000000000000000000000000",
        )

        assertEquals(ProbeLoadStatus.SHA_MISMATCH, result.loadStatus)
        assertEquals(ProbeVerdict.LOAD_FAILED, result.verdict)
        assertTrue(result.runtimeError!!.contains("SHA"))
    }

    @Test
    fun `an oversized script is rejected without executing`() = runTest {
        val oversized = "//" + "a".repeat(LxProtocol.MAX_SCRIPT_BYTES + 1)
        val result = runner().probe("big", "big.js", oversized, null)

        assertEquals(ProbeLoadStatus.OVERSIZED, result.loadStatus)
        assertEquals(ProbeVerdict.LOAD_FAILED, result.verdict)
    }

    @Test
    fun `an obfuscated script is statically blocked`() = runTest {
        val obfuscated = "var a = '" + "_0x1a".repeat(30) + "'"
        val result = runner().probe("obf", "obf.js", obfuscated, null)

        assertEquals(ProbeVerdict.STATIC_BLOCKED, result.verdict)
        assertEquals(ProbeLoadStatus.STATIC_BLOCKED, result.loadStatus)
        assertTrue(result.intrinsicBlockReasons.any { it.startsWith("obfuscated") })
    }

    @Test
    fun `a membership bypass script is statically blocked`() = runTest {
        val bypass = healthyScript.replace("QQ音乐", "SVIP解锁")
        val result = runner().probe("bypass", "bypass.js", bypass, null)

        assertEquals(ProbeVerdict.STATIC_BLOCKED, result.verdict)
        assertTrue(result.intrinsicBlockReasons.any { it.startsWith("membership-bypass") })
    }

    @Test
    fun `an undeclared host is recorded but does not stop the probe`() = runTest {
        // healthyScript 里出现了 cdn.example.com，空白名单必然判未声明。
        // 这属于「需要登记」而不是「不能执行」，探测本身发不出真实请求。
        val result = runner().probe("host", "host.js", healthyScript, null)

        assertEquals(ProbeStaticStatus.BLOCKED, result.staticStatus)
        assertTrue(result.staticFindings.any { it.ruleId == ProbeRuntimeResult.UNDECLARED_HOST_RULE })
        assertTrue(result.intrinsicBlockReasons.isEmpty())
        assertEquals(ProbeVerdict.RUNTIME_COMPATIBLE, result.verdict)
    }

    // ===== 能力探测（社区 search 扩展 / 标准 musicUrl） =====

    @Test
    fun `community search action can be dispatched and parsed`() = runTest {
        val runtime = LxScriptRuntime(probeClient())
        try {
            runtime.load("fixture.js", healthyScript)
            runtime.initialize()
            val raw = runtime.dispatchForAudit(
                buildJsonObject {
                    put("action", "search")
                    put("source", "tx")
                    put("info", buildJsonObject { put("keyword", "晴天") })
                },
            )
            assertNotNull(raw)
            val songs = Json.parseToJsonElement(raw).jsonObject["songs"]?.jsonArray
            assertNotNull(songs)
            assertEquals("晴天", songs[0].jsonObject["title"]?.jsonPrimitive?.content)
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `standard musicUrl action resolves through the product api`() = runTest {
        val runtime = LxScriptRuntime(probeClient())
        try {
            runtime.load("fixture.js", healthyScript)
            runtime.initialize()
            val url = runtime.requestMusicUrl("tx", buildJsonObject { put("songmid", "228908") }, "flac")
            assertEquals("https://cdn.example.com/tx.flac", url)
        } finally {
            runtime.close()
        }
    }

    // ===== 网络隔离 =====

    @Test
    fun `an empty allowlist denies a real host without reaching the engine`() = runTest {
        val recording = RecordingClient()
        val runtime = LxScriptRuntime(recording.client)
        try {
            runtime.load("net.js", networkScript, allowedHosts = emptySet())
            runtime.initialize()
            runCatching {
                runtime.dispatchForAudit(
                    buildJsonObject {
                        put("action", "musicUrl")
                        put("source", "tx")
                        put("info", buildJsonObject { put("songmid", "1") })
                    },
                )
            }
            assertTrue(recording.hosts.isEmpty(), "空白名单下不应有任何请求到达引擎")
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `a declared host is intercepted by the mock engine`() = runTest {
        val recording = RecordingClient()
        val runtime = LxScriptRuntime(recording.client)
        try {
            runtime.load("net.js", networkScript, allowedHosts = setOf("api.example.com"))
            runtime.initialize()
            runCatching {
                runtime.dispatchForAudit(
                    buildJsonObject {
                        put("action", "musicUrl")
                        put("source", "tx")
                        put("info", buildJsonObject { put("songmid", "1") })
                    },
                )
            }
            // 请求确实到达了 MockEngine，主机与路径都是脚本自己写的那一个。
            assertEquals(listOf("api.example.com"), recording.hosts)
            assertEquals(listOf("/search"), recording.paths)
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `audit dispatch does not surface an asynchronous response`() = runTest {
        // 已知限制（固化下来避免误读）：dispatchForAudit 的模块虽然用了 top-level await，
        // 但 QuickJS 的 evaluate 在宿主网络回调完成前就返回，读到的结果仍是 null。
        // 因此「派发成功」只能证明请求被发起，不能证明拿到了响应；
        // 同步 Promise 的处理器不受影响（见 community search 那个用例）。
        val recording = RecordingClient()
        val runtime = LxScriptRuntime(recording.client)
        try {
            runtime.load("net.js", networkScript, allowedHosts = setOf("api.example.com"))
            runtime.initialize()
            val raw = runCatching {
                runtime.dispatchForAudit(
                    buildJsonObject {
                        put("action", "musicUrl")
                        put("source", "tx")
                        put("info", buildJsonObject { put("songmid", "1") })
                    },
                )
            }.getOrNull()

            assertTrue(recording.hosts.isNotEmpty(), "请求应已发出")
            assertNull(raw, "涉及真实 I/O 的处理器拿不到返回值，这是审计派发的已知限制")
        } finally {
            runtime.close()
        }
    }

    // ===== 隔离与生命周期 =====

    @Test
    fun `two candidates never share globals`() = runTest {
        val writer = """
            globalThis.__probeLeak = 'from-first'
            const { EVENT_NAMES, on, send } = globalThis.lx
            on(EVENT_NAMES.request, function () { return Promise.resolve('https://a.example.com/x.mp3') })
            send(EVENT_NAMES.inited, { sources: { tx: { name: 'A', type: 'music', actions: ['musicUrl'], qualitys: ['320k'] } } })
        """.trimIndent()
        val reader = """
            const { EVENT_NAMES, on, send } = globalThis.lx
            on(EVENT_NAMES.request, function () { return Promise.resolve('https://b.example.com/x.mp3') })
            send(EVENT_NAMES.inited, { sources: { tx: { name: String(typeof globalThis.__probeLeak), type: 'music', actions: ['musicUrl'], qualitys: ['320k'] } } })
        """.trimIndent()

        val first = LxScriptRuntime(probeClient())
        first.load("first.js", writer)
        first.initialize()
        first.close()

        val second = LxScriptRuntime(probeClient())
        try {
            second.load("second.js", reader)
            val meta = second.initialize()
            assertEquals("undefined", meta.sources.getValue("tx").name)
        } finally {
            second.close()
        }
    }

    @Test
    fun `the runtime is closed even when initialization fails`() = runTest {
        val runtime = LxScriptRuntime(probeClient())
        runtime.load("no-inited.js", noInitedScript)
        runCatching { runtime.initialize() }
        runtime.close()

        assertFalse(runtime.isLoaded)
        val snapshots = runtime.sessionSnapshots()
        assertTrue(snapshots.isNotEmpty())
        assertTrue(snapshots.all { it.closed }, "所有历史 session 都应已关闭")
    }

    @Test
    fun `a new version reports its own sha instead of reusing the old one`() = runTest {
        val first = runner().probe("same-id", "v1.js", healthyScript, null)
        val second = runner().probe("same-id", "v1.js", healthyScript + "\n// v2", null)

        assertTrue(first.sourceIdentity.actualSha256.isNotEmpty())
        assertTrue(second.sourceIdentity.actualSha256.isNotEmpty())
        assertFalse(
            first.sourceIdentity.actualSha256 == second.sourceIdentity.actualSha256,
            "内容不同必须得到不同 SHA，不能沿用旧版本",
        )
        assertEquals("same-id", second.sourceIdentity.candidateId)
    }

    @Test
    fun `script content never leaks into the error text`() = runTest {
        val secretScript = """
            var cookie = "MUSIC_U=SECRET_TOKEN_ABC"
            var filler = "${"x".repeat(600)}"
            const { EVENT_NAMES, on } = globalThis.lx
            on(EVENT_NAMES.request, function () { return Promise.resolve(cookie) })
        """.trimIndent()

        val result = runner().probe("secret", "secret.js", secretScript, null)

        val error = result.runtimeError.orEmpty()
        assertFalse(error.contains("SECRET_TOKEN_ABC"), "错误信息不得带出脚本内的凭据")
        assertTrue(error.length <= 240, "错误信息必须截断，不能把整段脚本带出来")
    }

    @Test
    fun `missing bytes are reported instead of faked`() = runTest {
        val result = runner().bytesNotAvailable("changqing", "changqing.js", "48d5fed8b46344e9")

        assertEquals(ProbeLoadStatus.SOURCE_BYTES_NOT_AVAILABLE, result.loadStatus)
        assertEquals(ProbeVerdict.NOT_RUN, result.verdict)
        assertEquals(0, result.sourceIdentity.fileSize)
        assertEquals("", result.sourceIdentity.actualSha256)
    }

    // ===== K6.1.1 A：未执行静态扫描不得标成 CLEAN =====

    @Test
    fun `a candidate without bytes reports static scan as not run`() = runTest {
        val result = runner().bytesNotAvailable("changqing", "changqing.js", null)

        assertEquals(ProbeStaticStatus.NOT_RUN, result.staticStatus, "没扫描就不能声称扫描通过")
        assertFalse(result.staticScanPerformed, "staticScanPerformed 必须为 false")
        assertEquals(ProbeLoadStatus.SOURCE_BYTES_NOT_AVAILABLE, result.loadStatus)
        assertEquals(ProbeInitializeStatus.NOT_RUN, result.initializeStatus)
        assertEquals(ProbeVerdict.NOT_RUN, result.verdict)
        assertTrue(result.staticFindings.isEmpty(), "没有字节就没有扫描发现")
    }

    @Test
    fun `a candidate with bytes reports static scan as performed`() = runTest {
        val result = runner().probe("scanned", "scanned.js", cleanScript, null)

        assertTrue(result.staticScanPerformed, "有字节并真的扫描过，才允许标记为已执行")
        assertEquals(ProbeStaticStatus.CLEAN, result.staticStatus, "干净脚本应真的扫出 CLEAN")
        assertEquals(ProbeVerdict.RUNTIME_COMPATIBLE, result.verdict)
    }

    @Test
    fun `not run and clean are never conflated`() = runTest {
        val notScanned = runner().bytesNotAvailable("absent", "absent.js", null)
        val scanned = runner().probe("scanned", "scanned.js", cleanScript, null)

        assertEquals(ProbeStaticStatus.NOT_RUN, notScanned.staticStatus)
        assertEquals(ProbeStaticStatus.CLEAN, scanned.staticStatus)
        assertFalse(notScanned.staticScanPerformed)
        assertTrue(scanned.staticScanPerformed)
        assertFalse(
            notScanned.staticStatus == scanned.staticStatus,
            "「没查」和「查过没问题」必须是两个不同的值",
        )
    }

    // ===== K6.1.1 B：异常摘要必须脱敏 =====

    @Test
    fun `a cookie header in the error message is redacted`() {
        val summary = ProbeErrorSummary.describe(Exception("Cookie: MUSIC_U=SECRET_COOKIE_123"))

        assertFalse(summary.contains("SECRET_COOKIE_123"), "Cookie 值不得外泄")
        assertTrue(summary.contains("Cookie=[REDACTED]"), "应替换成占位符，而不是整条丢弃")
        assertTrue(summary.startsWith("Exception:"), "异常类型必须保留")
    }

    @Test
    fun `an authorization header in the error message is redacted`() {
        val summary = ProbeErrorSummary.describe(Exception("Authorization: Bearer SECRET_TOKEN_123"))

        assertFalse(summary.contains("SECRET_TOKEN_123"))
        assertTrue(summary.contains("Authorization=[REDACTED]"))
    }

    @Test
    fun `a card key in the error message is redacted`() {
        val summary = ProbeErrorSummary.describe(Exception("cardKey=SECRET_CARD_123"))

        assertFalse(summary.contains("SECRET_CARD_123"))
        assertTrue(summary.contains("cardKey=[REDACTED]"))
    }

    @Test
    fun `a token query parameter in the error message is redacted`() {
        val summary = ProbeErrorSummary.describe(
            Exception("GET https://api.example.com/search?token=SECRET_URL_TOKEN_123&keyword=test failed"),
        )

        assertFalse(summary.contains("SECRET_URL_TOKEN_123"))
        assertTrue(summary.contains("token=[REDACTED]"), "查询参数里的 token 必须抹掉")
        assertTrue(summary.contains("keyword=test"), "非敏感参数应保留，脱敏不能把整条消息吃掉")
    }

    @Test
    fun `url userinfo is redacted`() {
        val summary = ProbeErrorSummary.describe(Exception("https://user:SECRET_PASS_123@api.example.com/x"))

        assertFalse(summary.contains("SECRET_PASS_123"))
        assertFalse(summary.contains("user:"), "用户名也不原样输出")
        assertTrue(summary.contains("https://[REDACTED]@api.example.com/x"))
    }

    @Test
    fun `a long script fragment is truncated instead of echoed`() {
        val filler = "x".repeat(800)
        val summary = ProbeErrorSummary.describe(Exception("evaluate failed: var a = '$filler'"))

        assertTrue(summary.length <= ProbeErrorSummary.MAX_LENGTH, "摘要必须限长")
        assertFalse(summary.contains("x".repeat(300)), "不得带出整段脚本")
    }

    @Test
    fun `the summary keeps the error category distinguishable`() {
        val network = ProbeErrorSummary.describe(IllegalStateException("connection refused"))
        val protocol = ProbeErrorSummary.describe(IllegalArgumentException("inited missing"))

        assertTrue(network.startsWith("IllegalStateException"))
        assertTrue(protocol.startsWith("IllegalArgumentException"))
        assertFalse(network == protocol, "不同错误不能伪装成同一个")
    }

    @Test
    fun `a script that throws a cookie never leaks it into the probe result`() = runTest {
        // 秘密写在脚本里并**真的被抛出来**，走完整的 load → 异常 → describe → runtimeError 路径。
        val leaky = "throw new Error('Cookie: MUSIC_U=SECRET_COOKIE_E2E_123');"
        val result = runner().probe("leaky", "leaky.js", leaky, null)

        assertEquals(ProbeVerdict.LOAD_FAILED, result.verdict)
        val error = result.runtimeError.orEmpty()
        assertTrue(error.contains("[REDACTED]"), "脱敏必须真的在异常路径上生效，而不是秘密根本没进来")
        assertFalse(error.contains("SECRET_COOKIE_E2E_123"), "凭据不得进入 runtimeError")
    }

    // ===== K6.1.1 C：协程取消必须向上传播 =====

    @Test
    fun `cancellation during load propagates and still closes the runtime`() = runTest {
        val fake = FakeProbeRuntime(loadError = CancellationException("cancelled at load"))
        val probe = QuarantineProbeRunner(probeClient()) { fake }

        assertFailsWith<CancellationException> {
            probe.probe("cancel-load", "cancel.js", cleanScript, null)
        }
        assertTrue(fake.closed, "取消后 runtime 仍必须关闭")
    }

    @Test
    fun `cancellation during initialize propagates and still closes the runtime`() = runTest {
        val fake = FakeProbeRuntime(initializeError = CancellationException("cancelled at initialize"))
        val probe = QuarantineProbeRunner(probeClient()) { fake }

        assertFailsWith<CancellationException> {
            probe.probe("cancel-init", "cancel.js", cleanScript, null)
        }
        assertTrue(fake.closed, "取消后 runtime 仍必须关闭")
    }

    @Test
    fun `a real job cancellation still closes the runtime`() = runTest {
        val started = CompletableDeferred<Unit>()
        val fake = HangingProbeRuntime(started)
        val probe = QuarantineProbeRunner(probeClient()) { fake }

        val job = launch { probe.probe("cancel-job", "cancel.js", cleanScript, null) }
        started.await()
        job.cancelAndJoin()

        assertTrue(job.isCancelled, "job 应处于已取消状态")
        assertTrue(fake.closed, "真实取消后 runtime 必须已关闭")
    }

    @Test
    fun `a plain load failure is still reported as a load failure`() = runTest {
        val fake = FakeProbeRuntime(loadError = IllegalStateException("boom"))
        val probe = QuarantineProbeRunner(probeClient()) { fake }

        val result = probe.probe("plain", "plain.js", cleanScript, null)

        assertEquals(ProbeVerdict.LOAD_FAILED, result.verdict)
        assertEquals(ProbeLoadStatus.LOAD_FAILED, result.loadStatus)
        assertTrue(result.runtimeError.orEmpty().startsWith("IllegalStateException"))
        assertTrue(fake.closed, "普通失败同样要关闭 runtime")
    }

    @Test
    fun `a plain initialize failure is still reported as an initialize failure`() = runTest {
        val fake = FakeProbeRuntime(initializeError = IllegalArgumentException("inited missing"))
        val probe = QuarantineProbeRunner(probeClient()) { fake }

        val result = probe.probe("plain-init", "plain.js", cleanScript, null)

        assertEquals(ProbeVerdict.INITIALIZE_FAILED, result.verdict)
        assertEquals(ProbeInitializeStatus.FAILED, result.initializeStatus)
        assertTrue(fake.closed, "普通失败同样要关闭 runtime")
    }
}
