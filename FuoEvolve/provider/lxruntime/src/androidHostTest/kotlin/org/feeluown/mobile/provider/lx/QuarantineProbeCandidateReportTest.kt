package org.feeluown.mobile.provider.lx

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import org.feeluown.mobile.sourceupdate.CommunityAuditStatus
import org.feeluown.mobile.sourceupdate.CommunitySourceRegistry
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * K6.1：把用户点名的 13 个候选音源逐个送进隔离探测器，产出可复核的逐项结论。
 *
 * 边界与 [QuarantineProbeRunner] 完全一致：
 * - 网络全部走 MockEngine，探测期间不建立任何真实互联网连接；
 * - 不修改 [CommunitySourceRegistry] 的审查状态，不把任何候选自动置为可用；
 * - 本地没有字节的候选如实标记 `SOURCE_BYTES_NOT_AVAILABLE`，不下载、不编造。
 *
 * 结论写入 `build/k6-1-quarantine-probe.txt`，供人工复核。
 */
class QuarantineProbeCandidateReportTest {

    private val scriptDir = File("src/androidHostTest/resources/third-party")
    private val reportFile = File("build/k6-1-quarantine-probe.txt")

    /** 用户点名的 13 个候选；`candidateId` 为 null 表示台账里没有对应登记。 */
    private data class RequestedCandidate(val requestedName: String, val candidateId: String?)

    private val requested = listOf(
        RequestedCandidate("长青", "changqing"),
        RequestedCandidate("星澜", "stellarwave"),
        RequestedCandidate("元力菌", "yuanli-decompiled"),
        RequestedCandidate("念心", "nianxin"),
        RequestedCandidate("全豆要", "qdy"),
        RequestedCandidate("LX-玉宁熙", "yuningxi"),
        RequestedCandidate("墨澜音乐源", "molan"),
        RequestedCandidate("星海音乐源", "xinghai"),
        RequestedCandidate("溯音", "suyin"),
        RequestedCandidate("音乐下载器 V6", "music-downloader-v6"),
        RequestedCandidate("忆音", "yiyin"),
        RequestedCandidate("统一音乐源", "tongyi"),
        RequestedCandidate("Fish-Music", "fish-music"),
    )

    private fun probeClient(): HttpClient = HttpClient(MockEngine { respond("{}", HttpStatusCode.OK) })

    @Test
    fun `all thirteen requested candidates are probed and reported honestly`() = runBlocking {
        reportFile.parentFile?.mkdirs()
        reportFile.writeText("")

        // 探测前先快照台账状态，用于证明探测没有改动任何审查结论。
        val statusBefore = CommunitySourceRegistry.candidates.associate { it.candidateId to it.status }

        val results = requested.map { candidate ->
            val record = candidate.candidateId
                ?.let { id -> CommunitySourceRegistry.candidates.firstOrNull { it.candidateId == id } }
            val localFile = candidate.candidateId?.let { File(scriptDir, "$it.js") }
            val hasBytes = localFile?.isFile == true

            val result = if (hasBytes) {
                QuarantineProbeRunner(probeClient()).probe(
                    candidateId = candidate.candidateId.orEmpty(),
                    sourceName = localFile!!.name,
                    sourceText = localFile.readText(),
                    // 台账登记的 SHA 作为期望值；登记缺失时不伪造，交由 shaMatchesExpected 判为「无法核对」。
                    expectedSha256 = record?.sha256,
                )
            } else {
                QuarantineProbeRunner(probeClient()).bytesNotAvailable(
                    candidateId = candidate.candidateId ?: candidate.requestedName,
                    sourceName = "${candidate.requestedName}.js",
                    expectedSha256 = record?.sha256,
                )
            }

            report(candidate, record?.name, record?.status, hasBytes, result)
            candidate to result
        }

        // 1) 字节缺失的候选必须如实标记，不能出现「未跑却判通过」。
        results.forEach { (candidate, result) ->
            if (File(scriptDir, "${candidate.candidateId}.js").isFile) return@forEach
            assertEquals(
                ProbeLoadStatus.SOURCE_BYTES_NOT_AVAILABLE,
                result.loadStatus,
                "${candidate.requestedName} 本地无字节时必须标记为不可用",
            )
            assertEquals(ProbeVerdict.NOT_RUN, result.verdict, "${candidate.requestedName} 不得给出运行结论")
            assertEquals("", result.sourceIdentity.actualSha256, "${candidate.requestedName} 不得编造 SHA")
            assertEquals(
                ProbeStaticStatus.NOT_RUN,
                result.staticStatus,
                "${candidate.requestedName} 没有字节就没有扫描，不得标记 CLEAN",
            )
            assertFalse(
                result.staticScanPerformed,
                "${candidate.requestedName} 静态扫描未执行，staticScanPerformed 必须为 false",
            )
        }

        // 2) 本地唯一有字节的候选：玉宁熙。SHA 必须与台账一致，且结论不能越过「运行时兼容」。
        val (_, yuningxi) = results.first { it.first.candidateId == "yuningxi" }
        assertNotNull(yuningxi.sourceIdentity.expectedSha256, "台账应登记玉宁熙的 SHA")
        assertTrue(yuningxi.sourceIdentity.shaMatchesExpected, "本地字节必须与台账 SHA 一致")
        assertTrue(
            yuningxi.verdict == ProbeVerdict.RUNTIME_COMPATIBLE || yuningxi.verdict == ProbeVerdict.PARTIAL,
            "玉宁熙应能加载并初始化，实际 verdict=${yuningxi.verdict}",
        )
        assertTrue(yuningxi.declaredPlatforms.isNotEmpty(), "玉宁熙应声明至少一个平台")

        // 3) 隔离边界未被本轮探测解除：探测前后台账状态必须逐项一致，
        //    且不得有候选被推进到「可进入受控测试」。
        val statusAfter = CommunitySourceRegistry.candidates.associate { it.candidateId to it.status }
        assertEquals(statusBefore, statusAfter, "探测不得修改任何候选的审查状态")
        results.mapNotNull { it.first.candidateId }.forEach { id ->
            assertFalse(
                statusAfter[id] == CommunityAuditStatus.ELIGIBLE_FOR_CONTROLLED_TEST,
                "$id 不得因探测被推进为可进入受控测试",
            )
        }

        // 4) 报告必须覆盖全部 13 项，一行一个候选；缺字节的行不得出现 static=CLEAN。
        val lines = reportFile.readLines().filter { it.startsWith("candidate=") }
        assertEquals(requested.size, lines.size, "报告应逐项覆盖 13 个候选")

        val missingCount = results.count { !File(scriptDir, "${it.first.candidateId}.js").isFile }
        val missingLines = lines.filter { it.contains("bytes=NOT_AVAILABLE") }
        assertEquals(missingCount, missingLines.size, "字节缺失的候选数量必须与报告一致")
        missingLines.forEach { line ->
            assertTrue(line.contains("static=NOT_RUN"), "缺字节候选必须显示 static=NOT_RUN：$line")
            assertFalse(line.contains("static=CLEAN"), "缺字节候选绝不能显示 static=CLEAN：$line")
            assertTrue(line.contains("static_scan_performed=false"), "缺字节候选的扫描状态必须是未执行")
        }

        val scannedLines = lines.filter { it.contains("static_scan_performed=true") }
        assertTrue(scannedLines.isNotEmpty(), "有字节的候选必须真的扫描过")
        scannedLines.forEach { line ->
            assertFalse(line.contains("static=NOT_RUN"), "扫过的候选不应显示 static=NOT_RUN：$line")
        }
    }

    /** 写一行可复核结论。字段固定，便于 grep 与人工比对。 */
    private fun report(
        candidate: RequestedCandidate,
        registryName: String?,
        registryStatus: CommunityAuditStatus?,
        hasBytes: Boolean,
        result: ProbeRuntimeResult,
    ) {
        val line = buildString {
            append("candidate=").append(candidate.candidateId ?: "UNREGISTERED")
            append(" requested=").append(candidate.requestedName)
            append(" registry=").append(registryName ?: "NOT_IN_REGISTRY")
            append(" audit=").append(registryStatus?.name ?: "UNKNOWN")
            append(" bytes=").append(if (hasBytes) result.sourceIdentity.fileSize.toString() else "NOT_AVAILABLE")
            append(" sha_expected=").append(result.sourceIdentity.expectedSha256 ?: "NONE")
            append(" sha_actual=").append(result.sourceIdentity.actualSha256.ifEmpty { "NONE" })
            append(" load=").append(result.loadStatus.name)
            append(" init=").append(result.initializeStatus.name)
            append(" verdict=").append(result.verdict.name)
            append(" platforms=").append(result.declaredPlatforms.joinToString("/"))
            append(" static=").append(result.staticStatus.name)
            append(" static_scan_performed=").append(result.staticScanPerformed)
            append(" intrinsic_blocks=").append(result.intrinsicBlockReasons.size)
            append(" elapsed_ms=").append(result.elapsedMillis)
            result.runtimeError?.let { append(" error=").append(it.replace('\n', ' ')) }
        }
        reportFile.appendText(line + System.lineSeparator())
    }
}
