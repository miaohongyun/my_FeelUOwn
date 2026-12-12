package org.feeluown.mobile.provider.lx

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.feeluown.mobile.sourceupdate.ProbeLoadStatus
import org.feeluown.mobile.sourceupdate.ProbeRuntimeResult
import org.feeluown.mobile.sourceupdate.ProbeVerdict
import org.feeluown.mobile.sourceupdate.StaticVerdict
import kotlin.test.Test
import kotlin.test.assertEquals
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

        assertEquals(StaticVerdict.BLOCKED, result.staticVerdict)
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
}
