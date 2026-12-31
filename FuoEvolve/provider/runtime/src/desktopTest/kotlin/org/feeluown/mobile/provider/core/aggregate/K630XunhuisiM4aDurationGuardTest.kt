package org.feeluown.mobile.provider.core.aggregate

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * K6.30-G13 xunhuisi m4a 实际时长一致性门禁测试。
 *
 * 背景：xunhuisi 按歌名二次搜索下发「同曲异条目」直链（文件名 mid 与请求 mid 不同但同一录音，
 * 12 首正常曲目实测偏差 ≤840ms），唯独岁月神偷被串成王源&金玟岐 Live 版（实际 248.3s vs 声明
 * 244.5s，偏差 3772ms，跨后端同一性 corr=0.397）。本门禁只做可判定校验：m4a 头部 mvhd 解析
 * 出实际时长且与声明偏差 >2s 时判串曲拒绝，解析不到/无声明时长一律放行（fail-open），不误伤。
 */
class K630XunhuisiM4aDurationGuardTest {

    private val spec = ChineseAggregateBackendPool.UNIFIED_BACKEND_SPECS.first { it.backendId == "xunhuisi-qq" }

    /** 请求声明时长用岁月神偷实测锚点值（QQ 候选 0038xeEm103Cy3，244478ms）。 */
    private fun request(durationMs: Long?) = AggregateResolveRequest(
        sourceId = ChineseAggregateBackendPool.SOURCE_ID,
        platform = AggregatePlatform.QQMusic,
        songId = "0038xeEm103Cy3",
        requestedQuality = "320k",
        title = "岁月神偷",
        artist = "金玟岐",
        durationMs = durationMs,
    )

    // ------------------------------------------------------------------
    // 最小 m4a 字节构造器
    // ------------------------------------------------------------------

    /** 大端 32 位。 */
    private fun be32(v: Long): ByteArray = byteArrayOf(
        ((v shr 24) and 0xFF).toByte(), ((v shr 16) and 0xFF).toByte(),
        ((v shr 8) and 0xFF).toByte(), (v and 0xFF).toByte(),
    )

    /** 构造 box：size(4) + type(4) + payload。 */
    private fun box(type: String, payload: ByteArray): ByteArray =
        be32(payload.size + 8L) + type.toByteArray(Charsets.US_ASCII) + payload

    /**
     * 构造最小 m4a 头部：ftyp + 可选 moov[mvhd]。
     * [truncateBeyondFtyp] = true 时不放 moov（模拟 faststart 关闭、moov 在尾部被 Range 截掉）。
     */
    private fun m4aHeader(timescale: Long, duration: Long, version: Int = 0, truncateBeyondFtyp: Boolean = false): ByteArray {
        val ftyp = box("ftyp", "M4A ".toByteArray(Charsets.US_ASCII) + be32(0))
        if (truncateBeyondFtyp) return ftyp
        val mvhdBody = byteArrayOf(version.toByte(), 0, 0, 0) + // version + flags
            (ByteArray(if (version == 1) 16 else 8)) + // creation + modification
            be32(timescale) +
            (if (version == 1) {
                ByteArray(4) + be32(duration) // 64 位时长：高 32 位补零
            } else {
                be32(duration)
            })
        val moov = box("moov", box("mvhd", mvhdBody))
        return ftyp + moov
    }

    // ------------------------------------------------------------------
    // 纯解析：parseM4aHeaderDuration
    // ------------------------------------------------------------------

    @Test
    fun `mvhd v0 解析出正确毫秒时长`() {
        val bytes = m4aHeader(timescale = 1_000L, duration = 248_314L)
        assertEquals(248_314L, Executor_().parse(bytes))
    }

    @Test
    fun `mvhd v1 64 位时长解析出正确毫秒`() {
        // 248314ms @ 44100Hz = 10950647.4 采样，取 10950647 → 10950647*1000/44100 = 248313ms（整除向下）。
        val bytes = m4aHeader(timescale = 44_100L, duration = 10_950_647L, version = 1)
        assertEquals(248_313L, Executor_().parse(bytes))
        // 同一 64 位路径下整除样本：248314ms @ 1000Hz。
        assertEquals(248_314L, Executor_().parse(m4aHeader(timescale = 1_000L, duration = 248_314L, version = 1)))
    }

    @Test
    fun `非整数 timescale 换算毫秒向下取整`() {
        // 2.5 秒 @ 1000Hz = 2500ms；@1001Hz 2502 采样→ 2499ms（整除向下）。
        val bytes = m4aHeader(timescale = 1_001L, duration = 2_502L)
        assertEquals(2_499L, Executor_().parse(bytes))
    }

    @Test
    fun `头部无 moov 时 fail-open 返回 null`() {
        val bytes = m4aHeader(0, 0, truncateBeyondFtyp = true)
        assertNull(Executor_().parse(bytes))
    }

    @Test
    fun `垃圾字节与零尺寸 box 返回 null`() {
        assertNull(Executor_().parse(ByteArray(64)))
        assertNull(Executor_().parse(byteArrayOf(0, 0, 0, 0) + "ftyp".toByteArray() + ByteArray(16)))
    }

    // ------------------------------------------------------------------
    // 纯判定：m4aDurationMismatchReason
    // ------------------------------------------------------------------

    @Test
    fun `偏差超 2s 判串曲并给出理由`() {
        val reason = Executor_().mismatch(248_314L, 244_478L)
        assertTrue(reason != null && reason.contains("疑似上游串曲"), "应判串曲：$reason")
    }

    @Test
    fun `偏差不超 2s 放行`() {
        assertNull(Executor_().mismatch(244_500L, 244_478L)) // +22ms（同录音转码差异）
        assertNull(Executor_().mismatch(245_318L, 244_478L)) // +840ms（12 首正常曲目实测最大偏差）
        assertNull(Executor_().mismatch(246_478L, 244_478L)) // 恰好 2000ms 边界（不大于阈值）
    }

    @Test
    fun `负向大偏差同样判串曲`() {
        val reason = Executor_().mismatch(241_000L, 244_478L)
        assertTrue(reason != null && reason.contains("-3478ms"), "负偏差也要拦截：$reason")
    }

    // ------------------------------------------------------------------
    // 请求级：MockEngine 模拟 API JSON + Range 音频两种响应
    // ------------------------------------------------------------------

    /** API 固定返回岁月神偷 mid 的 JSON（music_url 为 m4a 直链）。 */
    private val apiJson = """{"code":200,"music_url":"https://isure6.stream.qqmusic.qq.com/C600002I4cnT4cR1hL.m4a?guid=1002212345678","size":3900000}"""

    /** 构造 Executor：Song.php 返回 JSON，其它（Range 音频）返回给定头部字节。 */
    private fun executorWith(m4aHeaderBytes: ByteArray, audioStatus: HttpStatusCode = HttpStatusCode.PartialContent) =
        ChineseAggregateBackendPool.Executor(
            HttpClient(
                MockEngine { req ->
                    val u = req.url.toString()
                    if (u.contains("Song.php")) {
                        respond(apiJson, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                    } else {
                        respond(m4aHeaderBytes, audioStatus, headersOf(HttpHeaders.ContentType, "audio/mp4"))
                    }
                },
            ),
        )

    /** xunhuisi 走 AggregateUrlPolicy DNS 白名单校验，离线测试注入假解析器。 */
    private fun <T> withTestDns(block: suspend () -> T): T = kotlinx.coroutines.runBlocking {
        val previous = AggregateUrlPolicy.currentDnsPolicy()
        AggregateUrlPolicy.installDnsResolver({ listOf("223.5.5.5") }, 1_500L)
        try {
            block()
        } finally {
            AggregateUrlPolicy.restoreDnsPolicy(previous)
        }
    }

    @Test
    fun `下发文件实际时长偏差超 2s 时判串曲拒绝交由调度换源`() = withTestDns {
        val outcome = executorWith(m4aHeader(1_000L, 248_314L))
            .execute(spec, request(244_478L), "320k")
        assertTrue(outcome is AggregateBackendOutcome.Failure, "串曲必须拒绝：$outcome")
        assertEquals(AggregateFailureKind.ParseError, outcome.kind, "按 ParseError 归类（SOURCE_TRANSIENT，允许换源）")
        assertTrue(outcome.reason.contains("疑似上游串曲"), "拒绝理由应写明串曲：${outcome.reason}")
        Unit
    }

    @Test
    fun `同录音异条目小偏差照常成功不误伤`() = withTestDns {
        val outcome = executorWith(m4aHeader(1_000L, 244_500L))
            .execute(spec, request(244_478L), "320k")
        assertTrue(outcome is AggregateBackendOutcome.Success, "+22ms 同录音转码差异不得拒绝：$outcome")
        assertEquals("0038xeEm103Cy3", outcome.sourceIdUsed)
        Unit
    }

    @Test
    fun `moov 不在头部时 fail-open 放行`() = withTestDns {
        val outcome = executorWith(m4aHeader(0, 0, truncateBeyondFtyp = true))
            .execute(spec, request(244_478L), "320k")
        assertTrue(outcome is AggregateBackendOutcome.Success, "解析不到时长必须放行：$outcome")
        Unit
    }

    @Test
    fun `无声明时长时 fail-open 放行`() = withTestDns {
        val outcome = executorWith(m4aHeader(1_000L, 248_314L))
            .execute(spec, request(null), "320k")
        assertTrue(outcome is AggregateBackendOutcome.Success, "无声明时长无法判定，必须放行：$outcome")
        Unit
    }

    @Test
    fun `纯解析与判定函数对齐生产常量阈值`() {
        // 阈值常量必须仍是 2s：串曲样本实测偏差 3772ms，正常曲目最大 840ms，2s 居中精准拦截。
        val justOver = Executor_().mismatch(244_478L + 2_001L, 244_478L)
        val justUnder = Executor_().mismatch(244_478L + 2_000L, 244_478L)
        assertTrue(justOver != null, ">2000ms 必须拒绝")
        assertNull(justUnder, "恰好 2000ms 不大于阈值，放行")
    }

    /** 访问 Executor 内部 internal 函数的轻量壳（纯函数不触网，client 用空 MockEngine 占位）。 */
    private class Executor_ {
        private val shell = ChineseAggregateBackendPool.Executor(
            HttpClient(MockEngine { respond("", HttpStatusCode.OK, headersOf()) }),
        )
        fun parse(bytes: ByteArray): Long? = shell.parseM4aHeaderDuration(bytes)
        fun mismatch(actualMs: Long, declaredMs: Long): String? = shell.m4aDurationMismatchReason(actualMs, declaredMs)
    }
}
