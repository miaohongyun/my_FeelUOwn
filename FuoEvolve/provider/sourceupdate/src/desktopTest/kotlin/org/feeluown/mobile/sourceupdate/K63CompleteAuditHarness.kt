package org.feeluown.mobile.sourceupdate

import java.io.File
import org.feeluown.mobile.sourceupdate.crypto.Sha256
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * K6.3 V6 完整审计（仅桌面测试）。
 *
 * 第三方字节只放在 `build/k6-3-audit/`（已 gitignore），不入库、不执行。
 * CI 或无字节的机器上自动跳过；本地放置字节后生成可复核报告。
 */
class K63CompleteAuditHarness {

    private val auditDir: File = File("build/k6-3-audit")
    private val scriptFile: File = File(auditDir, "music-downloader-v6.js")
    private val reportFile: File = File("build/k6-3-v6-complete-report.txt")
    private val hostFile: File = File("build/k6-3-v6-hosts.txt")

    @Test
    fun v6IsScannedAcrossTheWholeFileWithoutExecutingIt() {
        if (!scriptFile.isFile) {
            println("K6.3: 未找到 ${scriptFile.path}，跳过 V6 完整审计（本机未放置第三方字节）")
            return
        }

        val bytes = scriptFile.readBytes()
        val actualSha = Sha256.hex(bytes)
        assertTrue(
            EXPECTED_SHA.equals(actualSha, ignoreCase = true),
            "V6 SHA256 与台账不一致：expected=$EXPECTED_SHA actual=$actualSha",
        )

        // 只做文本读取与静态审计，绝不 new 一个 JavaScript 引擎执行它。
        val report = CompleteStaticAudit.audit(
            candidateId = "music-downloader-v6",
            scriptText = bytes.decodeToString(),
            expectedSha256 = EXPECTED_SHA,
            reviewedHosts = CommunityDomainAudit.whitelistFor("music-downloader-v6"),
        )

        assertTrue(report.coverage.coversWholeFile, "V6 必须完整覆盖：${report.coverage}")
        assertEquals(EXPECTED_SHA, report.sha256)
        assertEquals(true, report.sha256Match)
        assertFalse(report.findings.any { it.ruleId == "oversized" }, "完整审计不得再用超限作为结论")
        assertTrue(report.reviewedHosts.isEmpty(), "独立审查目录为空，脚本不得自授权域名")

        // K6.3 只新增证据，不自动改变准入状态。
        assertEquals(AdmissionStatus.STATIC_BLOCKED, CommunityAdmissionLedger.statusOf("music-downloader-v6"))
        assertTrue(CommunityAdmissionLedger.defaultEligibleIds().isEmpty())

        writeReport(report)
        hostFile.writeText(report.hosts.sorted().joinToString(System.lineSeparator()) + System.lineSeparator())
    }

    private fun writeReport(report: CompleteStaticAuditReport) {
        val lines = mutableListOf(
            "id=${report.candidateId}",
            "bytes=${report.coverage.totalBytes}",
            "sha256=${report.sha256}",
            "expected=${report.expectedSha256}",
            "sha_match=${report.sha256Match}",
            "chunk_size=${report.coverage.chunkSize}",
            "overlap_size=${report.coverage.overlapSize}",
            "chunk_count=${report.coverage.chunkCount}",
            "first_offset=${report.coverage.firstByteOffset}",
            "last_offset_exclusive=${report.coverage.lastByteOffsetExclusive}",
            "coverage_percent=${report.coverage.coveragePercent}",
            "covers_whole_file=${report.coverage.coversWholeFile}",
            "finding_count=${report.findings.size}",
            "match_counts=${report.matchCounts.entries.sortedBy { it.key }.joinToString(",") { "${it.key}:${it.value}" }}",
            "category_coverage=${report.categoryCoverage.joinToString(",") { "${it.category.name}:rules${it.ruleCount}/matches${it.matchCount}/findings${it.findingCount}" }}",
            "host_count=${report.hosts.size}",
            "reviewed_host_count=${report.reviewedHosts.size}",
            "unreviewed_host_count=${report.unreviewedHosts.size}",
            "host_inventory_reliable=${report.hostInventoryReliable}",
            "dynamic_unresolved=${report.dynamicBehaviorUnresolved}",
            "truncation_suspected=${report.fileTruncationSuspected}",
            "oversized_dependencies=${report.oversizedDependencies.size}",
            "embedded_resources=${report.embeddedResources.size}",
            "verdict=${report.verdict.name}",
            "note=${report.note}",
        )
        // 混淆标识符数量极大，正文只留样本；其他高价值命中必须逐条列出偏移。
        report.findings
            .filterNot { it.ruleId == "obfuscated-identifier" }
            .forEach { finding ->
                lines += "signal=${finding.ruleId}|${finding.category.name}|${finding.severity.name}|offset=${finding.byteOffset}|bytes=${finding.estimatedBytes}|${finding.evidence}"
            }
        report.findings.take(MAX_REPORTED_FINDINGS).forEachIndexed { index, finding ->
            lines += "finding[$index]=${finding.ruleId}|${finding.category.name}|${finding.severity.name}|offset=${finding.byteOffset}|bytes=${finding.estimatedBytes}|${finding.evidence}"
        }
        if (report.findings.size > MAX_REPORTED_FINDINGS) {
            lines += "findings_omitted=${report.findings.size - MAX_REPORTED_FINDINGS}"
        }
        reportFile.writeText(lines.joinToString(System.lineSeparator()) + System.lineSeparator())
    }

    private companion object {
        const val EXPECTED_SHA = "4c3db594211ec21b9f7acd226eeb295752e146f3527617c85448540072b46b05"
        const val MAX_REPORTED_FINDINGS = 40
    }
}
