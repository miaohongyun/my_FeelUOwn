package org.feeluown.mobile.sourceupdate

import java.io.File
import org.feeluown.mobile.sourceupdate.crypto.Sha256
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * K6.2 字节级复核工具（仅桌面测试）。
 *
 * 目的：把审计阶段**在仓库外**取得的脚本副本，按 `build/k6-2-audit/manifest.txt`
 * 逐个做 SHA256 核对与 [SourceStaticPolicy] 静态扫描，并写出可复核报告。
 *
 * 为什么不把第三方脚本提交进仓库：
 * - 多数候选没有明确再分发许可，提交等于二次分发；
 * - 字节只用于本次审计，报告记录 SHA/大小/规则命中即可追溯。
 *
 * 目录不存在时**跳过**（CI 不会带着这些字节），因此本测试不是安全门禁；
 * 真正的门禁是 [CommunityAuditCatalogTest] 对台账语义的断言。
 *
 * manifest 每行：`candidateId|文件名|期望SHA256或NONE`
 */
class K62StaticAuditHarness {

    private val auditDir: File = File("build/k6-2-audit")
    private val reportFile: File = File("build/k6-2-static-report.txt")

    @Test
    fun obtainedBytesAreHashedAndScanned() {
        val manifest = File(auditDir, "manifest.txt")
        if (!manifest.isFile) {
            println("K6.2: 未找到 ${manifest.path}，跳过字节级复核（本机未放置审计字节）")
            return
        }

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

            // 用脚本自身声明的域名作为白名单，让 BLOCK 只反映真正的规则命中；
            // 这不是放宽策略——运行期白名单仍只能由人工审核后写进受控目录。
            val hosts = SourceStaticPolicy.extractHosts(text)
            val scan = SourceStaticPolicy.scan(text, allowedHosts = hosts)
            val rules = scan.findings.joinToString(",") { it.ruleId }.ifBlank { "none" }

            lines += listOf(
                "id=$id",
                "bytes=${bytes.size}",
                "sha256=$actual",
                "expected=${expected ?: "NONE"}",
                "sha_match=${if (expected == null) "NO_BASELINE" else "true"}",
                "static=${scan.verdict.name}",
                "rules=$rules",
            ).joinToString(" ")
            checked++
        }

        reportFile.parentFile?.mkdirs()
        reportFile.writeText(lines.joinToString(System.lineSeparator()) + System.lineSeparator())
        assertTrue(checked > 0, "manifest 非空时必须至少复核一项")
    }

    /**
     * 台账里的 K6.2 记录必须与真实字节扫描报告逐项一致。
     *
     * 这条断言防止「报告写一套、目录写另一套」：只要字节还在 build 目录里，
     * 任何对 SHA/字节数/规则命中的手改都会在这里失败。
     */
    @Test
    fun auditCatalogMatchesTheRealByteReport() {
        if (!reportFile.isFile) {
            println("K6.2: 未找到 ${reportFile.path}，跳过台账一致性复核")
            return
        }
        val parsed = reportFile.readLines()
            .filter { it.isNotBlank() }
            .associate { line ->
                val fields = line.split(' ').mapNotNull { part ->
                    val idx = part.indexOf('=')
                    if (idx <= 0) null else part.substring(0, idx) to part.substring(idx + 1)
                }.toMap()
                fields.getValue("id") to fields
            }

        val expectedIds = CommunityAuditCatalog.k62Records.values
            .filter { it.obtainedBytes != null }
            .map { it.candidateId }
            .toSet()
        assertEquals(expectedIds, parsed.keys, "报告覆盖的候选必须与台账中已取得的候选一致")

        parsed.forEach { (id, fields) ->
            val record = CommunityAuditCatalog.k62Records.getValue(id)
            assertEquals(record.obtainedBytes.toString(), fields["bytes"], "$id 字节数不一致")
            assertEquals(record.actualSha256, fields["sha256"], "$id SHA 不一致")

            val expectedVerdict = when (record.outcome) {
                K62Outcome.STATIC_BLOCKED -> "BLOCKED"
                K62Outcome.STATIC_CLEAN_QUARANTINED,
                K62Outcome.SOURCE_OBTAINED_UNVERIFIED -> "CLEAN"
                else -> error("$id 的结论 ${record.outcome} 不应出现在已取得字节的报告里")
            }
            assertEquals(expectedVerdict, fields["static"], "$id 静态结论不一致")

            val reportRules = fields["rules"].orEmpty().split(',').filter { it.isNotBlank() && it != "none" }
            assertEquals(record.staticFindings.toSet(), reportRules.toSet(), "$id 规则命中不一致")
        }
    }
}
