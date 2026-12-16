package org.feeluown.mobile.sourceupdate

import org.feeluown.mobile.sourceupdate.crypto.Sha256
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * K6.3 完整静态审计测试。
 *
 * 这些用例只喂合成文本，不读取、不执行任何第三方社区脚本。
 * 「正式策略不放宽」和「离线审计能看完整文件」是两条独立不变量。
 */
class CompleteStaticAuditTest {

    private fun sha(text: String): String = Sha256.hex(text.encodeToByteArray())

    @Test
    fun installationPolicyLimitIsUnchangedWhileCompleteAuditReadsTheWholeFile() {
        val marker = "\n// SVIP marker at the tail"
        val script = "//" + "a".repeat(SourceStaticPolicy.DEFAULT_MAX_SCRIPT_BYTES + 128) + marker
        assertTrue(script.encodeToByteArray().size > SourceStaticPolicy.DEFAULT_MAX_SCRIPT_BYTES)

        // 正式策略必须保持原样：超限即提前返回，不因为 K6.3 而放宽。
        val policy = SourceStaticPolicy.scan(script, emptyList())
        assertEquals(setOf("oversized"), policy.findings.map { it.ruleId }.toSet())
        assertEquals(1024 * 1024, SourceStaticPolicy.DEFAULT_MAX_SCRIPT_BYTES)

        val report = CompleteStaticAudit.audit("synthetic-v6", script, chunkSize = 64 * 1024)
        assertTrue(report.coverage.coversWholeFile, "完整审计必须覆盖全部字节：${report.coverage}")
        val finding = report.findings.singleOrNull { it.ruleId == "membership-bypass" }
        assertNotNull(finding, "超出 1MB 的尾部命中必须被发现")
        assertTrue(finding.byteOffset > SourceStaticPolicy.DEFAULT_MAX_SCRIPT_BYTES)
        assertEquals(CompleteAuditVerdict.BLOCKED, report.verdict)
    }

    @Test
    fun chunkBoundaryPatternIsDetectedExactlyOnce() {
        val secret = "SVIP"
        val script = "a".repeat(19) + secret + "b".repeat(24)
        val report = CompleteStaticAudit.audit(
            candidateId = "synthetic-boundary",
            scriptText = script,
            chunkSize = 20,
            overlapSize = 4,
        )

        val findings = report.findings.filter { it.ruleId == "membership-bypass" }
        assertEquals(1, findings.size, "重叠区不得造成重复命中：${report.findings}")
        assertEquals(19, findings.single().byteOffset)
        assertTrue(report.coverage.coversWholeFile)
    }

    @Test
    fun crossChunkCredentialIsDetectedAndRedacted() {
        val rawSecret = "abcdefghijklmnop"
        val script = "a".repeat(10) + "API_KEY = '$rawSecret'" + "b".repeat(20)
        val report = CompleteStaticAudit.audit(
            candidateId = "synthetic-credential",
            scriptText = script,
            chunkSize = 40,
            overlapSize = 32,
        )

        val finding = report.findings.singleOrNull { it.ruleId == "hardcoded-credential" }
        assertNotNull(finding, "跨块凭据必须命中")
        assertFalse(finding.evidence.contains(rawSecret), "证据不得泄露凭据原文：${finding.evidence}")
        assertTrue(finding.evidence.contains("长度 16"), "必须保留长度供复核：${finding.evidence}")
        assertEquals(CompleteAuditVerdict.BLOCKED, report.verdict)
    }

    @Test
    fun truncatedFileIsFlaggedAsNeedsReviewNotClean() {
        val report = CompleteStaticAudit.audit("synthetic-truncated", "const config = {")
        assertTrue(report.fileTruncationSuspected)
        assertTrue(report.findings.any { it.ruleId == "truncated-file" })
        assertEquals(CompleteAuditVerdict.NEEDS_REVIEW, report.verdict)
        assertFalse(report.hasBlockingFinding)
    }

    @Test
    fun wholeFileCoverageAndSha256AreReported() {
        val script = "const answer = 42;"
        val report = CompleteStaticAudit.audit(
            candidateId = "synthetic-clean",
            scriptText = script,
            expectedSha256 = sha(script),
        )

        assertEquals(sha(script), report.sha256)
        assertEquals(true, report.sha256Match)
        assertTrue(report.coverage.coversWholeFile)
        assertTrue(report.coverage.coveragePercent == 100.0)
        assertTrue(report.categoryCoverage.all { it.coveragePercent == 100.0 && it.scannedBytes == script.encodeToByteArray().size })
        assertFalse(report.dynamicBehaviorUnresolved)
        assertEquals(CompleteAuditVerdict.CLEAN, report.verdict)
    }

    @Test
    fun sha256MismatchKeepsTheFileInNeedsReview() {
        val script = "const answer = 42;"
        val report = CompleteStaticAudit.audit(
            candidateId = "synthetic-sha-mismatch",
            scriptText = script,
            expectedSha256 = "0".repeat(64),
        )

        assertEquals(false, report.sha256Match)
        assertTrue(report.findings.any { it.ruleId == "sha256-mismatch" })
        assertEquals(CompleteAuditVerdict.NEEDS_REVIEW, report.verdict)
        assertFalse(report.hasBlockingFinding)
    }

    @Test
    fun hostsExtractedFromTheScriptAreNeverTreatedAsReviewed() {
        val script = "const u = 'https://unreviewed.example.com/x';"
        val unreviewedReport = CompleteStaticAudit.audit("synthetic-host", script)
        assertTrue("unreviewed.example.com" in unreviewedReport.hosts)
        assertTrue("unreviewed.example.com" in unreviewedReport.unreviewedHosts)
        assertTrue(unreviewedReport.reviewedHosts.isEmpty(), "脚本不能自授权域名")
        assertEquals(CompleteAuditVerdict.NEEDS_REVIEW, unreviewedReport.verdict)

        val reviewedReport = CompleteStaticAudit.audit(
            candidateId = "synthetic-host-reviewed",
            scriptText = script,
            reviewedHosts = listOf("unreviewed.example.com"),
        )
        assertTrue(reviewedReport.unreviewedHosts.isEmpty())
        assertEquals(listOf("unreviewed.example.com"), reviewedReport.reviewedHosts.toList())
        assertFalse(reviewedReport.hasBlockingFinding)
    }

    @Test
    fun oversizedDependenciesAndEmbeddedResourcesAreRecordedSeparately() {
        val script = "const dep = require('${"a-".repeat(300)}');\nconst blob = '${"A".repeat(600)}';"
        val report = CompleteStaticAudit.audit("synthetic-resources", script)

        assertEquals(1, report.oversizedDependencies.size)
        assertEquals("node-require", report.oversizedDependencies.single().ruleId)
        assertTrue(report.oversizedDependencies.single().estimatedBytes >= 512)
        assertEquals(1, report.embeddedResources.size)
        assertEquals("base64-blob", report.embeddedResources.single().ruleId)
        assertEquals(CompleteAuditVerdict.BLOCKED, report.verdict)
    }

    @Test
    fun missingBytesNeverBecomeCleanOrDefaultEligible() {
        val report = CompleteStaticAudit.notRun("music-downloader-v6", "本机未放置审计字节")
        assertEquals(CompleteAuditVerdict.NEEDS_REVIEW, report.verdict)
        assertEquals("", report.sha256)
        assertNull(report.sha256Match)
        assertEquals("本机未放置审计字节", report.note)

        assertTrue(CommunityAdmissionLedger.defaultEligibleIds().isEmpty())
        assertFalse(
            CommunityAdmissionLedger.statusOf("music-downloader-v6") == AdmissionStatus.DEFAULT_ELIGIBLE,
        )
    }
}
