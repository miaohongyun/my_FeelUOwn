package org.feeluown.mobile.sourceupdate

import java.io.File
import org.feeluown.mobile.sourceupdate.crypto.Sha256
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * K6.2.2 字节级复核工具（仅桌面测试）。
 *
 * 与 K6.2 版本的关键差别：**白名单不再来自脚本自身**。
 *
 * K6.2 写的是 `allowedHosts = SourceStaticPolicy.extractHosts(text)`，
 * 等于让被审查对象自己开清白证明，`undeclared-host` 永远不可能命中。
 * 现在改成 [CommunityDomainAudit.whitelistFor]，并且断言它**为空** ——
 * 本阶段没有任何候选完成独立人工审查，空集才是正确结果。
 *
 * 第三方字节仍只放在 `build/k6-2-audit/`（所有 build 目录已 gitignore），不入库。
 * manifest 每行：`candidateId|文件名|期望SHA256或NONE`
 */
class K62StaticAuditHarness {

    private val auditDir: File = File("build/k6-2-audit")
    private val reportFile: File = File("build/k6-2-2-static-report.txt")

    /**
     * 对 manifest 里的每个文件做 SHA 核对 + 独立白名单扫描，返回报告行。
     * manifest 不存在时返回 null（CI 不携带第三方字节）。
     */
    private fun runAudit(): List<String>? {
        val manifest = File(auditDir, "manifest.txt")
        if (!manifest.isFile) return null

        val lines = mutableListOf<String>()
        var checked = 0
        manifest.readLines().filter { it.isNotBlank() && !it.startsWith("#") }.forEach { raw ->
            val parts = raw.split('|')
            assertEquals(3, parts.size, "manifest 行格式应为 id|file|sha：$raw")
            val (id, fileName, expectedRaw) = parts
            val file = File(auditDir, fileName)
            assertTrue(file.isFile, "$id 的审计字节缺失：${file.path}")

            val bytes = file.readBytes()
            val text = bytes.decodeToString()
            val actual = Sha256.hex(bytes)
            val expected = expectedRaw.takeIf { it != "NONE" && it.isNotBlank() }

            if (expected != null) {
                assertTrue(
                    expected.equals(actual, ignoreCase = true),
                    "$id 的 SHA256 与台账不一致：expected=$expected actual=$actual",
                )
            }

            val review = K621StaticReviewer.review(id, text)

            // 这条断言就是核心修复：白名单必须来自独立审查目录，且现在为空。
            assertTrue(
                review.domain!!.whitelistUsed.isEmpty(),
                "$id 的白名单不为空（${review.domain.whitelistUsed}）：脚本不得自授权域名",
            )

            val rules = review.policyRules.joinToString(",").ifBlank { "none" }
            val auditRules = review.auditFindings.joinToString(",") { it.ruleId }.ifBlank { "none" }

            lines += listOf(
                "id=$id",
                "bytes=${bytes.size}",
                "sha256=$actual",
                "expected=${expected ?: "NONE"}",
                "sha_match=${if (expected == null) "NO_BASELINE" else "true"}",
                "policy=${review.policyVerdict?.name ?: "NONE"}",
                "rules=$rules",
                "audit=$auditRules",
                "domain=${review.domain!!.verdict.name}",
                "whitelist=${review.domain!!.whitelistUsed.size}",
                "outcome=${review.outcome.name}",
            ).joinToString(" ")
            checked++
        }
        assertTrue(checked > 0, "manifest 非空时必须至少复核一项")
        return lines
    }

    private fun parseReport(lines: List<String>): Map<String, Map<String, String>> =
        lines.filter { it.isNotBlank() }.associate { line ->
            val fields = line.split(' ').mapNotNull { part ->
                val idx = part.indexOf('=')
                if (idx <= 0) null else part.substring(0, idx) to part.substring(idx + 1)
            }.toMap()
            fields.getValue("id") to fields
        }

    @Test
    fun obtainedBytesAreReauditedWithIndependentWhitelist() {
        val lines = runAudit() ?: run {
            println("K6.2.2: 未找到 ${auditDir.path}/manifest.txt，跳过字节级复核（本机未放置审计字节）")
            return
        }
        reportFile.parentFile?.mkdirs()
        reportFile.writeText(lines.joinToString(System.lineSeparator()) + System.lineSeparator())
    }

    /**
     * 台账里的 K6.2.2 记录必须与真实字节的复核结果逐项一致。
     *
     * 刻意**重新跑一遍审计**而不是读报告文件：否则两个用例的执行顺序会决定结果，
     * 上一轮遗留的报告会让断言误判通过或误判失败。
     */
    @Test
    fun reauditRecordsMatchTheRealByteReport() {
        val lines = runAudit() ?: run {
            println("K6.2.2: 未找到 ${auditDir.path}/manifest.txt，跳过台账一致性复核")
            return
        }
        val parsed = parseReport(lines)

        val expectedIds = CommunityStaticReaudit.records.keys
        assertEquals(expectedIds, parsed.keys, "报告覆盖的候选必须与 K6.2.2 记录一致")

        parsed.forEach { (id, fields) ->
            val record = CommunityStaticReaudit.records.getValue(id)
            assertEquals(record.obtainedBytes.toString(), fields["bytes"], "$id 字节数不一致")
            assertEquals(record.sha256, fields["sha256"], "$id SHA 不一致")
            assertEquals(record.policyVerdict?.name, fields["policy"], "$id 策略结论不一致")
            assertEquals(record.outcome.name, fields["outcome"], "$id 最终结论不一致")
            assertEquals(record.domainVerdict.name, fields["domain"], "$id 域名结论不一致")

            val reportRules = fields["rules"].orEmpty().split(',').filter { it.isNotBlank() && it != "none" }
            assertEquals(record.policyRules.toSet(), reportRules.toSet(), "$id 策略规则命中不一致")

            val reportAudit = fields["audit"].orEmpty().split(',').filter { it.isNotBlank() && it != "none" }
            assertEquals(
                record.auditFindings.map { it.ruleId },
                reportAudit,
                "$id 审计层追加规则不一致",
            )

            assertEquals("0", fields["whitelist"], "$id 的白名单必须为空（脚本不得自授权）")
            assertTrue(record.whitelistUsed.isEmpty(), "$id 台账记录了非空白名单")
        }
    }
}
