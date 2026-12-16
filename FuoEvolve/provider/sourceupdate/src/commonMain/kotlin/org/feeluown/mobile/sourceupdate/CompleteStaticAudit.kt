package org.feeluown.mobile.sourceupdate

import org.feeluown.mobile.sourceupdate.crypto.Sha256

/**
 * K6.3：大文件**完整静态审计**。
 *
 * 这不是安装路径上的策略扫描，也不会放宽 [SourceStaticPolicy] 的默认 1MB 上限。
 * 它只用于离线审计：把整份文件按块读完，逐块套用规则，并给出覆盖率、偏移和脱敏证据。
 *
 * 边界：
 * - 不执行脚本；
 * - 不发网络请求；
 * - 不把脚本里提取出的域名当成白名单；
 * - `CLEAN` 只代表静态审计未命中，不代表可运行、已授权或可默认启用。
 */

/** 完整审计的分类，报告按类别分别给出覆盖情况。 */
enum class CompleteAuditCategory {
    STRING,
    CONTROL_FLOW,
    DYNAMIC_CODE,
    NETWORK,
    CREDENTIAL,
    ACCESS_CONTROL,
    EXTERNAL_DEPENDENCY,
    EMBEDDED_RESOURCE,
    INTEGRITY,
}

/** 完整审计严重级别，独立于正式策略的 [StaticSeverity]，避免污染安装门禁。 */
enum class AuditSeverity { INFO, WARN, BLOCK }

/** 一条可复核的静态命中。证据一律脱敏，不输出完整凭据。 */
data class CompleteAuditFinding(
    val ruleId: String,
    val category: CompleteAuditCategory,
    val severity: AuditSeverity,
    /** 命中起点在原始字节中的偏移。 */
    val byteOffset: Int,
    /** 已脱敏的上下文摘要。 */
    val evidence: String,
    /** 命中文本字节数，仅用于体积评估，不保存原文。 */
    val estimatedBytes: Int = 0,
)

/** 某一类别的审计覆盖情况。 */
data class CategoryCoverage(
    val category: CompleteAuditCategory,
    val ruleCount: Int,
    val matchCount: Int,
    val findingCount: Int,
    val scannedBytes: Int,
    val coveragePercent: Double,
)

/** 分块扫描覆盖率。 */
data class ScanCoverage(
    val totalBytes: Int,
    val chunkSize: Int,
    val overlapSize: Int,
    val chunkCount: Int,
    val firstByteOffset: Int,
    val lastByteOffsetExclusive: Int,
    val coveredBytes: Int,
    val coveragePercent: Double,
    val decodedByteSize: Int,
) {
    val coversWholeFile: Boolean
        get() = totalBytes > 0 &&
            firstByteOffset == 0 &&
            lastByteOffsetExclusive == totalBytes &&
            coveredBytes == totalBytes &&
            coveragePercent == 100.0 &&
            decodedByteSize == totalBytes
}

/** 完整审计结论。 */
enum class CompleteAuditVerdict { CLEAN, NEEDS_REVIEW, BLOCKED }

/** 一次完整静态审计的结果。 */
data class CompleteStaticAuditReport(
    val candidateId: String,
    val sha256: String,
    val expectedSha256: String? = null,
    val sha256Match: Boolean? = null,
    val coverage: ScanCoverage,
    val findings: List<CompleteAuditFinding>,
    val matchCounts: Map<String, Int>,
    val categoryCoverage: List<CategoryCoverage>,
    val hosts: Set<String> = emptySet(),
    val reviewedHosts: Set<String> = emptySet(),
    val unreviewedHosts: Set<String> = emptySet(),
    /** 提取出的主机是否像完整域名；字符串表切片会产生 `ap`/`mu` 之类片段，不能当域名清单。 */
    val hostInventoryReliable: Boolean = false,
    val dynamicBehaviorUnresolved: Boolean = false,
    val fileTruncationSuspected: Boolean = false,
    val verdict: CompleteAuditVerdict = CompleteAuditVerdict.NEEDS_REVIEW,
    val note: String = "",
) {
    /** 存在需要升级处理的实质阻断项。 */
    val hasBlockingFinding: Boolean
        get() = findings.any { it.severity == AuditSeverity.BLOCK }

    /** 超大外部依赖：按命中文本体积记录，不保存原文。 */
    val oversizedDependencies: List<CompleteAuditFinding>
        get() = findings.filter {
            it.category == CompleteAuditCategory.EXTERNAL_DEPENDENCY && it.estimatedBytes >= 512
        }

    /** 嵌入式资源单独列账，不与普通网络 URL 混在一起。 */
    val embeddedResources: List<CompleteAuditFinding>
        get() = findings.filter { it.category == CompleteAuditCategory.EMBEDDED_RESOURCE }
}

private data class AuditPattern(
    val ruleId: String,
    val category: CompleteAuditCategory,
    val severity: AuditSeverity,
    val regex: Regex,
    val description: String,
)

/**
 * 离线完整审计器。
 *
 * 规则刻意与安装策略分开：这里多查控制流、动态行为、嵌入资源和依赖体积，
 * 但结果**不回写** [SourceStaticPolicy]，也不参与 `defaultExecutableIds()`。
 */
object CompleteStaticAudit {

    const val DEFAULT_CHUNK_SIZE = 64 * 1024
    const val DEFAULT_OVERLAP_SIZE = 1024

    private const val MAX_FINDINGS_PER_RULE = 20
    private const val EVIDENCE_LENGTH = 96
    private val QUOTED_VALUE = Regex("""['"]([^'"]+)['"]""")

    private fun regex(pattern: String) = Regex(pattern, RegexOption.IGNORE_CASE)

    private val PATTERNS: List<AuditPattern> = listOf(
        AuditPattern(
            "dynamic-eval", CompleteAuditCategory.DYNAMIC_CODE, AuditSeverity.BLOCK,
            regex("""\beval\s*\("""), "动态代码执行",
        ),
        AuditPattern(
            "dynamic-function", CompleteAuditCategory.DYNAMIC_CODE, AuditSeverity.BLOCK,
            regex("""\bnew\s+Function\s*\("""), "动态函数构造",
        ),
        AuditPattern(
            "dynamic-import", CompleteAuditCategory.EXTERNAL_DEPENDENCY, AuditSeverity.BLOCK,
            regex("""\bimport\s*\(\s*['"][^'"]+['"]"""), "运行时动态加载外部依赖",
        ),
        AuditPattern(
            "url-concat", CompleteAuditCategory.DYNAMIC_CODE, AuditSeverity.WARN,
            regex("""["'`]https?://["'`]\s*\+"""), "URL 运行时拼接",
        ),
        AuditPattern(
            "url-template", CompleteAuditCategory.DYNAMIC_CODE, AuditSeverity.WARN,
            regex("""https?://\$\{"""), "URL 模板变量",
        ),
        AuditPattern(
            "base64-decode", CompleteAuditCategory.DYNAMIC_CODE, AuditSeverity.WARN,
            regex("""(?:atob|decodeURIComponent)\s*\(\s*["'][A-Za-z0-9+/=]{16,}["']"""), "运行时解码字符串",
        ),
        AuditPattern(
            "charcode-build", CompleteAuditCategory.DYNAMIC_CODE, AuditSeverity.WARN,
            regex("""String\s*\.\s*fromCharCode"""), "运行时逐字符构造字符串",
        ),
        AuditPattern(
            "obfuscated-identifier", CompleteAuditCategory.CONTROL_FLOW, AuditSeverity.BLOCK,
            regex("""_0x[0-9a-f]{2,}"""), "十六进制混淆标识符",
        ),
        AuditPattern(
            "structured-hex-table", CompleteAuditCategory.CONTROL_FLOW, AuditSeverity.BLOCK,
            regex("""['"]0x[0-9a-fA-F]{1,4}['"]"""), "字符串表常量",
        ),
        AuditPattern(
            "control-flow-flattening", CompleteAuditCategory.CONTROL_FLOW, AuditSeverity.BLOCK,
            regex("""\(function\(\w+,\w+\)\{"""), "控制流扁平化 IIFE",
        ),
        AuditPattern(
            "busy-wait", CompleteAuditCategory.CONTROL_FLOW, AuditSeverity.WARN,
            regex("""while\s*\(\s*(?:true|1)\s*\)"""), "无限循环",
        ),
        AuditPattern(
            "membership-bypass", CompleteAuditCategory.ACCESS_CONTROL, AuditSeverity.BLOCK,
            regex("""(?:SVIP|破解|解锁会员|会员解锁)"""), "会员/付费权益绕过",
        ),
        AuditPattern(
            "card-key", CompleteAuditCategory.ACCESS_CONTROL, AuditSeverity.BLOCK,
            regex("""(?:CARD_KEY|cardKey|卡密|卡密共享)"""), "卡密或共享密钥",
        ),
        AuditPattern(
            "hardcoded-credential", CompleteAuditCategory.CREDENTIAL, AuditSeverity.BLOCK,
            regex("""(?:api[_-]?key|access[_-]?key|secret[_-]?key|client[_-]?secret|apikey|token)\s*[:=]\s*['"][^'"]{12,}['"]"""),
            "内嵌凭据",
        ),
        AuditPattern(
            "websocket", CompleteAuditCategory.NETWORK, AuditSeverity.BLOCK,
            regex("""\bWebSocket\b"""), "WebSocket 隧道绕过宿主网络策略",
        ),
        AuditPattern(
            "url-literal", CompleteAuditCategory.NETWORK, AuditSeverity.WARN,
            regex("""(?:https?|wss?)://[A-Za-z0-9](?:[A-Za-z0-9.-]*[A-Za-z0-9])?"""), "网络地址字面量",
        ),
        AuditPattern(
            "fetch-call", CompleteAuditCategory.NETWORK, AuditSeverity.WARN,
            regex("""\bfetch\s*\("""), "fetch 网络调用",
        ),
        AuditPattern(
            "xhr", CompleteAuditCategory.NETWORK, AuditSeverity.WARN,
            regex("""\bXMLHttpRequest\b"""), "XMLHttpRequest 网络调用",
        ),
        AuditPattern(
            "lx-request", CompleteAuditCategory.NETWORK, AuditSeverity.WARN,
            regex("""\blx\s*\.\s*request\b"""), "lx.request 网络调用",
        ),
        AuditPattern(
            "node-require", CompleteAuditCategory.EXTERNAL_DEPENDENCY, AuditSeverity.BLOCK,
            regex("""\brequire\s*\(\s*['"][^'"]+['"]"""), "Node 宿主依赖加载",
        ),
        AuditPattern(
            "node-fs", CompleteAuditCategory.EXTERNAL_DEPENDENCY, AuditSeverity.BLOCK,
            regex("""\bfs\s*\.\s*(?:readFile|writeFile|readdir|unlink)"""), "文件系统访问",
        ),
        AuditPattern(
            "node-process", CompleteAuditCategory.EXTERNAL_DEPENDENCY, AuditSeverity.BLOCK,
            regex("""\bprocess\s*\.\s*(?:env|binding|exit|mainModule)"""), "进程环境访问",
        ),
        AuditPattern(
            "node-child-process", CompleteAuditCategory.EXTERNAL_DEPENDENCY, AuditSeverity.BLOCK,
            regex("""\bchild_process\b"""), "子进程启动",
        ),
        AuditPattern(
            "data-script", CompleteAuditCategory.EMBEDDED_RESOURCE, AuditSeverity.BLOCK,
            regex("""data:text/javascript"""), "内联第二段脚本",
        ),
        AuditPattern(
            "base64-blob", CompleteAuditCategory.EMBEDDED_RESOURCE, AuditSeverity.WARN,
            regex("""['"][A-Za-z0-9+/=]{512,}['"]"""), "大体积 Base64 资源",
        ),
        AuditPattern(
            "websocket-tunnel", CompleteAuditCategory.EXTERNAL_DEPENDENCY, AuditSeverity.BLOCK,
            regex("""\bWebSocket\b\s*\("""), "WebSocket 外部通道",
        ),
    )

    private val HOST_PATTERN = Regex(
        """(?:https?|wss?)://([A-Za-z0-9](?:[A-Za-z0-9.-]*[A-Za-z0-9])?)""",
        RegexOption.IGNORE_CASE,
    )

    /** 没有字节时只登记缺口，绝不伪造 SHA、覆盖率或 CLEAN。 */
    fun notRun(candidateId: String, reason: String): CompleteStaticAuditReport =
        CompleteStaticAuditReport(
            candidateId = candidateId,
            sha256 = "",
            coverage = ScanCoverage(0, DEFAULT_CHUNK_SIZE, DEFAULT_OVERLAP_SIZE, 0, 0, 0, 0, 0.0, 0),
            findings = emptyList(),
            matchCounts = emptyMap(),
            categoryCoverage = emptyList(),
            verdict = CompleteAuditVerdict.NEEDS_REVIEW,
            note = reason,
        )

    /**
     * 对整份脚本文本做分块完整审计。
     *
     * [reviewedHosts] 只能来自独立域名审查目录；默认空集，脚本里提取出的域名不会被授权。
     */
    fun audit(
        candidateId: String,
        scriptText: String,
        expectedSha256: String? = null,
        reviewedHosts: Collection<String> = emptySet(),
        chunkSize: Int = DEFAULT_CHUNK_SIZE,
        overlapSize: Int = DEFAULT_OVERLAP_SIZE,
    ): CompleteStaticAuditReport {
        require(chunkSize > overlapSize && overlapSize >= 0) {
            "分块参数无效：chunkSize=$chunkSize, overlapSize=$overlapSize"
        }

        val bytes = scriptText.encodeToByteArray()
        val actualSha = Sha256.hex(bytes)
        val shaMatch = expectedSha256?.takeIf { it.isNotBlank() }?.let { expected ->
            expected.equals(actualSha, ignoreCase = true)
        }

        val byteOffsets = buildByteOffsets(scriptText, bytes.size)
        val chunks = chunkRanges(scriptText.length, chunkSize, overlapSize)
        val findings = mutableListOf<CompleteAuditFinding>()
        val matchCounts = mutableMapOf<String, Int>()
        val seenFindings = mutableSetOf<String>()

        chunks.forEach { (start, end) ->
            val chunk = scriptText.substring(start, end)
            PATTERNS.forEach { pattern ->
                val matches = pattern.regex.findAll(chunk).toList()
                if (matches.isEmpty()) return@forEach
                matchCounts[pattern.ruleId] = (matchCounts[pattern.ruleId] ?: 0) + matches.size
                matches.take(MAX_FINDINGS_PER_RULE).forEach inner@{ match ->
                    val absoluteChar = start + match.range.first
                    val byteOffset = byteOffsets.getOrElse(absoluteChar) { byteOffsets.last() }
                    val evidence = if (pattern.category == CompleteAuditCategory.CREDENTIAL) {
                        val value = QUOTED_VALUE.find(match.value)?.groupValues?.getOrNull(1).orEmpty()
                        K621StaticReviewer.redactSecret(value)
                    } else {
                        excerpt(chunk, match.range.first)
                    }
                    val key = listOf(pattern.ruleId, byteOffset, evidence).joinToString("|")
                    if (!seenFindings.add(key)) return@inner
                    findings += CompleteAuditFinding(
                        ruleId = pattern.ruleId,
                        category = pattern.category,
                        severity = pattern.severity,
                        byteOffset = byteOffset,
                        evidence = evidence,
                        estimatedBytes = match.value.encodeToByteArray().size,
                    )
                }
            }
        }

        val hosts = chunks.flatMap { (start, end) ->
            HOST_PATTERN.findAll(scriptText.substring(start, end)).mapNotNull { match ->
                match.groupValues.getOrNull(1)?.lowercase()?.trim('.')?.takeIf { it.isNotEmpty() }
            }
        }.toSet()
        val reviewed = normalizeReviewedHosts(reviewedHosts)
        val unreviewed = hosts.filterNot { host -> reviewed.any { it.matches(host) } }.toSet()

        val truncation = detectTruncation(scriptText)
        val dynamicUnresolved = matchCounts.keys.any { ruleId ->
            PATTERNS.first { it.ruleId == ruleId }.category == CompleteAuditCategory.DYNAMIC_CODE
        }

        if (shaMatch == false) {
            findings += CompleteAuditFinding(
                ruleId = "sha256-mismatch",
                category = CompleteAuditCategory.INTEGRITY,
                severity = AuditSeverity.WARN,
                byteOffset = 0,
                evidence = "期望 $expectedSha256，实际 $actualSha",
            )
        }
        if (byteOffsets.last() != bytes.size) {
            findings += CompleteAuditFinding(
                ruleId = "encoding-mismatch",
                category = CompleteAuditCategory.INTEGRITY,
                severity = AuditSeverity.WARN,
                byteOffset = 0,
                evidence = "解码后 ${byteOffsets.last()} 字节，原始 ${bytes.size} 字节",
            )
        }
        if (truncation) {
            findings += CompleteAuditFinding(
                ruleId = "truncated-file",
                category = CompleteAuditCategory.INTEGRITY,
                severity = AuditSeverity.WARN,
                byteOffset = maxOf(0, bytes.size - 1),
                evidence = "括号/引号配对不完整，疑似截断",
            )
        }

        val coverage = ScanCoverage(
            totalBytes = bytes.size,
            chunkSize = chunkSize,
            overlapSize = overlapSize,
            chunkCount = chunks.size,
            firstByteOffset = byteOffsets.firstOrNull() ?: 0,
            lastByteOffsetExclusive = byteOffsets.lastOrNull() ?: 0,
            coveredBytes = byteOffsets.lastOrNull() ?: 0,
            coveragePercent = if (bytes.size == 0) 100.0 else (byteOffsets.last() * 100.0 / bytes.size),
            decodedByteSize = byteOffsets.last(),
        )

        val verdict = when {
            findings.any { it.severity == AuditSeverity.BLOCK } -> CompleteAuditVerdict.BLOCKED
            shaMatch == false || truncation || dynamicUnresolved || unreviewed.isNotEmpty() ||
                findings.any { it.severity == AuditSeverity.WARN } ->
                CompleteAuditVerdict.NEEDS_REVIEW
            else -> CompleteAuditVerdict.CLEAN
        }

        return CompleteStaticAuditReport(
            candidateId = candidateId,
            sha256 = actualSha,
            expectedSha256 = expectedSha256,
            sha256Match = shaMatch,
            coverage = coverage,
            findings = findings.sortedBy { it.byteOffset },
            matchCounts = matchCounts.toMap(),
            categoryCoverage = categoryCoverage(scriptText.length, bytes.size, byteOffsets.last(), matchCounts, findings),
            hosts = hosts,
            reviewedHosts = reviewed.map { it.raw }.toSet(),
            unreviewedHosts = unreviewed,
            hostInventoryReliable = hosts.isEmpty() ||
                (hosts.all { it.contains('.') && it.length >= 4 } && !dynamicUnresolved),
            dynamicBehaviorUnresolved = dynamicUnresolved,
            fileTruncationSuspected = truncation,
            verdict = verdict,
            note = "分块完整审计，共 ${chunks.size} 块；脚本未执行，未放宽安装策略上限。",
        )
    }

    private fun buildByteOffsets(text: String, rawByteSize: Int): IntArray {
        val offsets = IntArray(text.length + 1)
        var total = 0
        for (i in text.indices) {
            offsets[i] = total
            total += text[i].toString().encodeToByteArray().size
        }
        offsets[text.length] = total
        // 文本来自原始字节的 UTF-8 解码；异常时仍保留真实字节偏移上限供审计器标记。
        if (total > rawByteSize) offsets[text.length] = rawByteSize
        return offsets
    }

    private fun chunkRanges(length: Int, chunkSize: Int, overlapSize: Int): List<Pair<Int, Int>> {
        if (length == 0) return emptyList()
        val ranges = mutableListOf<Pair<Int, Int>>()
        var start = 0
        while (start < length) {
            val end = minOf(start + chunkSize, length)
            ranges += start to end
            if (end == length) break
            start = end - overlapSize
        }
        return ranges
    }

    private fun excerpt(chunk: String, index: Int): String {
        val start = (index - 24).coerceAtLeast(0)
        val end = (index + EVIDENCE_LENGTH).coerceAtMost(chunk.length)
        return chunk.substring(start, end).replace('\n', ' ').replace('\r', ' ').trim()
    }

    private data class ReviewedHost(val raw: String, val wildcard: Boolean) {
        fun matches(host: String): Boolean {
            if (!wildcard) return host == raw
            val suffix = raw.removePrefix("*")
            return host == suffix.removePrefix(".") || host.endsWith(suffix)
        }
    }

    private fun normalizeReviewedHosts(hosts: Collection<String>): List<ReviewedHost> = hosts
        .mapNotNull { raw ->
            val value = raw.trim().lowercase()
            when {
                value.isEmpty() -> null
                value.startsWith("*.") -> ReviewedHost(value, wildcard = true)
                else -> ReviewedHost(value, wildcard = false)
            }
        }

    /**
     * 轻量截断识别：忽略字符串与注释里的括号，统计括号/引号是否闭合。
     * 这是「疑似」信号，只把结论压回 NEEDS_REVIEW，不据此直接判恶意。
     */
    private fun detectTruncation(text: String): Boolean {
        var round = 0
        var square = 0
        var curly = 0
        var quote: Char? = null
        var escaped = false
        var lineComment = false
        var blockComment = false
        var index = 0
        while (index < text.length) {
            val char = text[index]
            val next = text.getOrNull(index + 1)
            when {
                lineComment -> {
                    if (char == '\n') lineComment = false
                }
                blockComment -> {
                    if (char == '*' && next == '/') {
                        blockComment = false
                        index++
                    }
                }
                quote != null -> when {
                    escaped -> escaped = false
                    char == '\\' -> escaped = true
                    char == quote -> quote = null
                    char == '\n' && quote != '`' -> {
                        // 非模板字符串跨行通常意味着截断了引号。
                        return true
                    }
                }
                char == '/' && next == '/' -> {
                    lineComment = true
                    index++
                }
                char == '/' && next == '*' -> {
                    blockComment = true
                    index++
                }
                char == '\'' || char == '"' || char == '`' -> quote = char
                char == '(' -> round++
                char == ')' -> round--
                char == '[' -> square++
                char == ']' -> square--
                char == '{' -> curly++
                char == '}' -> curly--
            }
            index++
        }
        return round != 0 || square != 0 || curly != 0 || quote != null || blockComment
    }

    private fun categoryCoverage(
        charLength: Int,
        totalBytes: Int,
        scannedBytes: Int,
        matchCounts: Map<String, Int>,
        findings: List<CompleteAuditFinding>,
    ): List<CategoryCoverage> {
        val percent = if (charLength == 0) 100.0 else scannedBytes * 100.0 / totalBytes
        return CompleteAuditCategory.entries.map { category ->
            val rules = PATTERNS.filter { it.category == category }
            CategoryCoverage(
                category = category,
                ruleCount = rules.size + if (category == CompleteAuditCategory.INTEGRITY) 3 else 0,
                matchCount = matchCounts.filterKeys { key -> rules.any { it.ruleId == key } }.values.sum(),
                findingCount = findings.count { it.category == category },
                scannedBytes = scannedBytes,
                coveragePercent = percent,
            )
        }
    }
}
