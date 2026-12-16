package org.feeluown.mobile.sourceupdate

import java.io.File
import org.feeluown.mobile.sourceupdate.crypto.Sha256
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * K6.4 星澜 / 墨澜二次取证的完整静态审计（仅桌面测试）。
 *
 * 第三方字节只放在 `build/k6-4-audit/`（已 gitignore），不入库、不执行、不进入正式信任目录。
 * 无字节的机器自动跳过；本地放置字节后生成可复核报告。
 * 脚本中出现的域名不会被当成白名单，独立审查目录仍为空。
 */
class K64CommunityAuditHarness {

    /** Gradle 测试工作目录是模块目录，这里向上找到项目根，避免审计字节与报告写错位置。 */
    private val projectRoot: File = findProjectRoot()
    private val auditDir: File = File(projectRoot, "build/k6-4-audit")

    /** 审计星澜 v4.0.1 release asset，不把它冒充本地 v4.0.2 候选字节。 */
    @Test
    fun stellarwaveV401ReleaseAssetIsAuditedWithoutExecution() {
        val scriptFile = File(auditDir, "xinglan-v4.0.1.js")
        if (!scriptFile.isFile) {
            println("K6.4: 未找到 ${scriptFile.path}，跳过星澜 v4.0.1 完整审计")
            return
        }

        val report = auditFile(
            scriptFile = scriptFile,
            candidateId = "stellarwave",
            expectedSha = STELLARWAVE_V401_SHA,
            sourceLabel = "lick563/Xinglan-aggregate-sound-sources release 4.0.1 asset stellarwave-v4.0.1.js",
        )

        assertEquals(AdmissionStatus.STATIC_BLOCKED, CommunityAdmissionLedger.statusOf("stellarwave"))
        assertDefaultEligibilityUnchanged()
        writeReport(report, auditDir, reportName = "k6-4-stellarwave-v4.0.1-complete-report.txt")
        writeHosts(report, auditDir, hostName = "k6-4-stellarwave-v4.0.1-hosts.txt")
    }

    /** 审计墨澜 v2.3.6 上游 raw 字节，并核对仓库 MIT 与脚本级许可的差别。 */
    @Test
    fun molanV236UpstreamScriptIsAuditedWithoutExecution() {
        val scriptFile = File(auditDir, "molan-v2.3.6.js")
        if (!scriptFile.isFile) {
            println("K6.4: 未找到 ${scriptFile.path}，跳过墨澜 v2.3.6 完整审计")
            return
        }

        val report = auditFile(
            scriptFile = scriptFile,
            candidateId = "molan",
            expectedSha = MOLAN_V236_SHA,
            sourceLabel = "baiji6/molanyinyueyuan v2.3.6 raw script via proxy download",
        )

        assertEquals(AdmissionStatus.STATIC_BLOCKED, CommunityAdmissionLedger.statusOf("molan"))
        assertDefaultEligibilityUnchanged()
        writeReport(report, auditDir, reportName = "k6-4-molan-v2.3.6-complete-report.txt")
        writeHosts(report, auditDir, hostName = "k6-4-molan-v2.3.6-hosts.txt")
    }

    /**
     * 读取字节、核对 SHA 并执行完整静态审计。
     *
     * 这里只解码文本后交给离线审计器，不创建 JS 引擎，不发网络请求。
     */
    private fun auditFile(
        scriptFile: File,
        candidateId: String,
        expectedSha: String,
        sourceLabel: String,
    ): CompleteStaticAuditReport {
        val bytes = scriptFile.readBytes()
        val rawSha = Sha256.hex(bytes)
        assertTrue(
            expectedSha.equals(rawSha, ignoreCase = true),
            "$candidateId 原始字节 SHA256 与上游证据不一致：expected=$expectedSha actual=$rawSha",
        )

        // 只读文本并做规则匹配；绝不执行第三方脚本。
        val report = CompleteStaticAudit.audit(
            candidateId = candidateId,
            scriptText = bytes.decodeToString(),
            expectedSha256 = expectedSha,
            reviewedHosts = CommunityDomainAudit.whitelistFor(candidateId),
        )

        assertTrue(report.coverage.coversWholeFile, "$candidateId 必须完整覆盖：${report.coverage}")
        assertEquals(expectedSha, report.sha256)
        assertEquals(true, report.sha256Match)
        assertTrue(report.reviewedHosts.isEmpty(), "$candidateId 独立审查目录为空，脚本不得自授权域名")
        assertFalse(report.findings.any { it.ruleId == "oversized" }, "完整审计不得再用超限作为结论")
        println("K6.4: $candidateId source=$sourceLabel bytes=${report.coverage.totalBytes} verdict=${report.verdict}")
        return report
    }

    /** 从当前工作目录向上查找 Gradle 项目根，找不到时退回当前目录。 */
    private fun findProjectRoot(): File {
        var current = File(".").absoluteFile
        while (true) {
            if (File(current, "settings.gradle.kts").isFile) return current
            val parent = current.parentFile ?: return File(".").absoluteFile
            current = parent
        }
    }

    /** 断言审计证据没有把任何候选推进到默认可执行。 */
    private fun assertDefaultEligibilityUnchanged() {
        assertTrue(CommunityAdmissionLedger.defaultEligibleIds().isEmpty())
        assertTrue(CommunityAdmissionLedger.beyondStaticBlockIds().isEmpty())
    }

    /** 写出逐项可复核的审计报告。 */
    private fun writeReport(report: CompleteStaticAuditReport, outputDir: File, reportName: String) {
        outputDir.mkdirs()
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
            "block_findings=${report.findings.count { it.severity == AuditSeverity.BLOCK }}",
            "warn_findings=${report.findings.count { it.severity == AuditSeverity.WARN }}",
            "info_findings=${report.findings.count { it.severity == AuditSeverity.INFO }}",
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
        report.findings
            .filterNot { it.ruleId == "obfuscated-identifier" || it.ruleId == "structured-hex-table" }
            .forEach { finding ->
                lines += "signal=${finding.ruleId}|${finding.category.name}|${finding.severity.name}|offset=${finding.byteOffset}|bytes=${finding.estimatedBytes}|${finding.evidence}"
            }
        report.findings.take(MAX_REPORTED_FINDINGS).forEachIndexed { index, finding ->
            lines += "finding[$index]=${finding.ruleId}|${finding.category.name}|${finding.severity.name}|offset=${finding.byteOffset}|bytes=${finding.estimatedBytes}|${finding.evidence}"
        }
        if (report.findings.size > MAX_REPORTED_FINDINGS) {
            lines += "findings_omitted=${report.findings.size - MAX_REPORTED_FINDINGS}"
        }
        File(outputDir, reportName).writeText(lines.joinToString(System.lineSeparator()) + System.lineSeparator())
    }

    /** 写出域名清单，供独立域名审查使用；这里不把它当白名单。 */
    private fun writeHosts(report: CompleteStaticAuditReport, outputDir: File, hostName: String) {
        outputDir.mkdirs()
        File(outputDir, hostName).writeText(
            report.hosts.sorted().joinToString(System.lineSeparator()) + System.lineSeparator(),
        )
    }

    private companion object {
        const val STELLARWAVE_V401_SHA = "d44e20b6687e7bcdc9c2f0c1ef9bd9d34f1f73b2fb97a891a26b4e8b174ce369"
        const val MOLAN_V236_SHA = "b6da06bf9a1730c4e579ebc7593949d3abcff4e0c61d4b32bd140adf347286ff"
        const val MAX_REPORTED_FINDINGS = 60
    }
}
