package org.feeluown.mobile.sourceupdate

/**
 * K6.2.1：8 份已取得脚本的**重新静态审查**。
 *
 * 与 K6.2 的区别只有一处，但足以改变全部结论：
 *
 * | | K6.2（错） | K6.2.1（改） |
 * |---|---|---|
 * | 白名单来源 | `SourceStaticPolicy.extractHosts(text)`（脚本自己） | [CommunityDomainAudit]（独立审查目录） |
 * | `undeclared-host` | 永远不可能命中 | 未审查即命中 |
 *
 * 另外补了两个 `SourceStaticPolicy` **没有**、但本阶段必须查的检测项
 * （不改正式策略，只在本层追加结论）：
 *
 * - `structured-obfuscation`：用字符串表 + 控制流扁平化的混淆，`_0x` 计数为 0，
 *   正式规则的 `obfuscated` 抓不到；
 * - `hardcoded-credential`：内嵌 API Key / Token / Secret，正式规则没有对应条目。
 *
 * 本文件只做**静态**判定：不执行脚本、不发网络请求、不写回任何策略。
 */

/** K6.2.1 结论词表（与 [CommunityAdmission] 的准入状态对齐）。 */
enum class K621Outcome {
    /** 没有可核对来源，未取得字节。 */
    SOURCE_NOT_FOUND,

    /** 取得字节，但没有上游可核对的 SHA / 原作者仓库。 */
    SOURCE_UNVERIFIED,

    /** 许可证或授权无法确认。 */
    LICENSE_UNVERIFIED,

    /** 静态命中 BLOCK 规则（含本层追加的检测项）。 */
    STATIC_BLOCKED,

    /** 只命中 WARN，需要人工判断。 */
    STATIC_NEEDS_REVIEW,

    /** 静态无命中，但仍在隔离区，不代表可信或可运行。 */
    STATIC_CLEAN_QUARANTINED,

    /** 本阶段未执行。 */
    NOT_RUN,
}

/**
 * 风险类别。
 *
 * 存在的意义：把「这个脚本做了什么坏事」和「我们还没查完」分开。
 * 尤其是体积超限（[OVERSIZED_UNAUDITED]）—— 它**不是**恶意行为的证据，
 * 只是「没逐行看过」，不能和会员绕过混为一谈。
 */
enum class RiskKind {
    /** 会员 / 付费 / 登录绕过。 */
    ACCESS_CONTROL_BYPASS,

    /** 卡密 / 共享密钥。 */
    CARD_KEY,

    /** 混淆到无法审计。 */
    OBFUSCATION,

    /** 内嵌 API Key / Token / Secret。 */
    HARDCODED_CREDENTIAL,

    /** 域名未完成独立审查（流程缺口，不等于恶意）。 */
    UNREVIEWED_DOMAIN,

    /** 体积超过扫描上限，未逐行审计（流程缺口，不等于恶意）。 */
    OVERSIZED_UNAUDITED,

    /** 没有来源。 */
    SOURCE_MISSING,
}

/** 本层追加的审计发现（不进 [SourceStaticPolicy]）。 */
data class AuditFinding(
    val ruleId: String,
    val severity: StaticSeverity,
    val message: String,
    /** 证据摘要，**必须脱敏**：不得出现完整凭据值。 */
    val evidence: String,
)

/**
 * 一次复核的完整结果。
 *
 * 刻意不带字节数与 SHA：复核器只看文本，字节级事实由 `K621StaticAuditHarness`
 * 从真实文件读出来，避免「文本重编码后的长度」和「磁盘文件长度」被混为一谈。
 */
data class K621Review(
    val candidateId: String,
    val outcome: K621Outcome,
    val policyVerdict: StaticVerdict? = null,
    val policyRules: List<String> = emptyList(),
    val auditFindings: List<AuditFinding> = emptyList(),
    val domain: DomainGateResult? = null,
    val riskKinds: Set<RiskKind> = emptySet(),
)

/** 一个候选在本阶段的复核记录（落盘到报告与台账）。 */
data class K621AuditRecord(
    val candidateId: String,
    val outcome: K621Outcome,
    val obtainedBytes: Int? = null,
    val sha256: String? = null,
    /** K6.2 用自授权白名单得出的结论，保留作对照。 */
    val supersededVerdict: String? = null,
    val policyVerdict: StaticVerdict? = null,
    val policyRules: List<String> = emptyList(),
    val auditFindings: List<AuditFinding> = emptyList(),
    val domainVerdict: DomainGateVerdict = DomainGateVerdict.NOT_RUN,
    val unreviewedHosts: List<String> = emptyList(),
    /** 实际使用的白名单。本阶段恒为空 —— 这是「没有自授权」的直接证据。 */
    val whitelistUsed: List<String> = emptyList(),
    val riskKinds: Set<RiskKind> = emptySet(),
    val note: String,
    /** 审查完成时间（状态变更必须可追溯）。 */
    val reviewedAt: String = "2026-12-13",
    /** 产生这个结论的审查版本（状态变更必须可追溯到规则版本）。 */
    val reviewVersion: String = "K6.2.1",
) {
    /** 是否有实质风险（区别于「只是还没审完」）。 */
    val hasSubstantiveRisk: Boolean
        get() = riskKinds.any {
            it == RiskKind.ACCESS_CONTROL_BYPASS || it == RiskKind.CARD_KEY ||
                it == RiskKind.OBFUSCATION || it == RiskKind.HARDCODED_CREDENTIAL
        }
}

/**
 * 复核器：把「策略扫描」和「审计层追加检测」组合成一次结论。
 *
 * [CommunityStaticReaudit] 里的记录必须与本类对真实字节的计算结果一致，
 * `K621StaticAuditHarness` 会在有字节的机器上逐项比对。
 */
object K621StaticReviewer {

    private val STRUCTURED_OBFUSCATION_HEX = Regex("""['"]0x[0-9a-fA-F]{1,4}['"]""")
    private val CONTROL_FLOW_FLATTENING = Regex("""\(function\(\w+,\w+\)\{""")

    /** 字符串表常量达到这个量级，正常代码不可能出现。 */
    private const val HEX_STRING_TABLE_THRESHOLD = 200

    private val CREDENTIAL = Regex(
        """(api[_-]?key|access[_-]?key|secret[_-]?key|client[_-]?secret|apikey|token)\s*[:=]\s*['"][^'"]{12,}['"]""",
        RegexOption.IGNORE_CASE,
    )

    private val QUOTED_LITERAL = Regex("""['"]([^'"]+)['"]""")

    /**
     * 只说明「还没审完」的 BLOCK 规则（K6.2.2）。
     *
     * 命中它们不等于发现恶意行为：
     * - `undeclared-host`：域名清单里没有这个域名，通常是因为**还没人审过**；
     * - `oversized`：文件太大没逐行读，属于「没看过」。
     *
     * 这类命中必须落到 `STATIC_NEEDS_REVIEW`，不能和会员绕过、混淆、凭据混为一谈。
     */
    private val PROCESS_GAP_RULES = setOf("undeclared-host", "oversized")

    fun review(candidateId: String, scriptText: String?): K621Review {
        val domain = CommunityDomainGate.evaluate(candidateId, scriptText)
        if (scriptText == null) {
            return K621Review(
                candidateId = candidateId,
                outcome = K621Outcome.SOURCE_NOT_FOUND,
                domain = domain,
                riskKinds = setOf(RiskKind.SOURCE_MISSING),
            )
        }

        val scan = SourceStaticPolicy.scan(scriptText, allowedHosts = domain.whitelistUsed)
        val policyRules = scan.findings.map { it.ruleId }

        // 体积超限时策略直接返回，没有逐行读过，不能再声称「凭据检测无命中」。
        val oversized = policyRules.contains("oversized")
        val auditFindings = if (oversized) {
            emptyList()
        } else {
            detectStructuredObfuscation(scriptText) + detectHardcodedCredentials(scriptText)
        }

        val risks = riskKinds(policyRules, auditFindings, domain, oversized)
        val blockRules = scan.findings
            .filter { it.severity == StaticSeverity.BLOCK }
            .map { it.ruleId }
        val substantiveAudit = auditFindings.any { it.severity == StaticSeverity.BLOCK }

        // K6.2.2：只有「实质阻断规则」或「审计层实质发现」才判 STATIC_BLOCKED；
        // 仅仅因为域名没审 / 文件没读完而命中的 BLOCK，判 STATIC_NEEDS_REVIEW。
        val outcome = when {
            blockRules.any { it !in PROCESS_GAP_RULES } -> K621Outcome.STATIC_BLOCKED
            substantiveAudit -> K621Outcome.STATIC_BLOCKED
            blockRules.isNotEmpty() -> K621Outcome.STATIC_NEEDS_REVIEW
            scan.verdict == StaticVerdict.NEEDS_REVIEW -> K621Outcome.STATIC_NEEDS_REVIEW
            domain.verdict != DomainGateVerdict.REVIEWED_CLEAN -> K621Outcome.STATIC_NEEDS_REVIEW
            else -> K621Outcome.STATIC_CLEAN_QUARANTINED
        }

        return K621Review(
            candidateId = candidateId,
            outcome = outcome,
            policyVerdict = scan.verdict,
            policyRules = policyRules,
            auditFindings = auditFindings,
            domain = domain,
            riskKinds = risks,
        )
    }

    /**
     * 字符串表 + 控制流扁平化混淆检测。
     *
     * 玉宁熙就是这样：`_0x` 计数为 **0**（所以正式规则判 CLEAN），
     * 但用了 1,757 个 `'0x…'` 常量做字符串表，外面套一个 `(function(n,r){…})` 还原。
     */
    fun detectStructuredObfuscation(text: String): List<AuditFinding> {
        val hexStrings = STRUCTURED_OBFUSCATION_HEX.findAll(text).count()
        val flattened = CONTROL_FLOW_FLATTENING.containsMatchIn(text)
        if (hexStrings < HEX_STRING_TABLE_THRESHOLD && !(flattened && hexStrings >= 50)) return emptyList()
        val detail = buildList {
            if (hexStrings >= HEX_STRING_TABLE_THRESHOLD) add("$hexStrings 个 '0x…' 字符串表常量")
            if (flattened) add("控制流扁平化 IIFE")
        }.joinToString(" + ")
        return listOf(
            AuditFinding(
                ruleId = "structured-obfuscation",
                severity = StaticSeverity.BLOCK,
                message = "使用字符串表/控制流扁平化混淆，无法审计其网络与凭据行为",
                evidence = detail,
            ),
        )
    }

    /**
     * 内嵌凭据检测。
     *
     * 正式策略只查卡密（`card-key`），不查 API Key / Token / Secret。
     * 这里只记录**变量名与长度**，不输出凭据值本身 —— 报告要能公开提交。
     */
    fun detectHardcodedCredentials(text: String): List<AuditFinding> =
        CREDENTIAL.findAll(text).map { match ->
            val name = match.groupValues[1]
            val value = QUOTED_LITERAL.find(match.value)?.groupValues?.getOrNull(1).orEmpty()
            AuditFinding(
                ruleId = "hardcoded-credential",
                severity = StaticSeverity.BLOCK,
                message = "脚本内嵌凭据（$name），随文件分发且无法确认归属与授权",
                evidence = "变量 $name，值已脱敏（长度 ${value.length}）",
            )
        }.toList()

    /** 对外暴露的脱敏规则，避免任何调用方把完整凭据写进日志。 */
    fun redactSecret(raw: String): String {
        val value = raw.trim().trim('\'', '"')
        return "****（长度 ${value.length}）"
    }

    private fun riskKinds(
        policyRules: List<String>,
        auditFindings: List<AuditFinding>,
        domain: DomainGateResult,
        oversized: Boolean,
    ): Set<RiskKind> = buildSet {
        if ("membership-bypass" in policyRules) add(RiskKind.ACCESS_CONTROL_BYPASS)
        if ("card-key" in policyRules) add(RiskKind.CARD_KEY)
        if ("obfuscated" in policyRules) add(RiskKind.OBFUSCATION)
        if (auditFindings.any { it.ruleId == "structured-obfuscation" }) add(RiskKind.OBFUSCATION)
        if (auditFindings.any { it.ruleId == "hardcoded-credential" }) add(RiskKind.HARDCODED_CREDENTIAL)
        if (oversized) {
            add(RiskKind.OVERSIZED_UNAUDITED)
        } else if (domain.verdict != DomainGateVerdict.REVIEWED_CLEAN) {
            add(RiskKind.UNREVIEWED_DOMAIN)
        }
    }
}

/**
 * 13 个候选在 K6.2.1 的复核记录。
 *
 * 数据来自 2026-12-13 对真实字节的重新扫描（白名单改为独立审查目录 → 空集）。
 * 5 个没有字节的候选只记录 `SOURCE_NOT_FOUND`，不伪造任何字段。
 */
object CommunityStaticReaudit {

    private fun blocked(
        candidateId: String,
        bytes: Int,
        sha: String,
        superseded: String,
        policyRules: List<String>,
        domainVerdict: DomainGateVerdict,
        unreviewedHosts: List<String>,
        auditFindings: List<AuditFinding>,
        risks: Set<RiskKind>,
        note: String,
        policyVerdict: StaticVerdict = StaticVerdict.BLOCKED,
        outcome: K621Outcome = K621Outcome.STATIC_BLOCKED,
    ) = K621AuditRecord(
        candidateId = candidateId,
        outcome = outcome,
        obtainedBytes = bytes,
        sha256 = sha,
        supersededVerdict = superseded,
        policyVerdict = policyVerdict,
        policyRules = policyRules,
        auditFindings = auditFindings,
        domainVerdict = domainVerdict,
        unreviewedHosts = unreviewedHosts,
        whitelistUsed = emptyList(),
        riskKinds = risks,
        note = note,
    )

    private fun credential(name: String, length: Int) = AuditFinding(
        ruleId = "hardcoded-credential",
        severity = StaticSeverity.BLOCK,
        message = "脚本内嵌凭据（$name），随文件分发且无法确认归属与授权",
        evidence = "变量 $name，值已脱敏（长度 $length）",
    )

    val records: Map<String, K621AuditRecord> = listOf(
        blocked(
            candidateId = "changqing",
            bytes = 44876,
            sha = "48d5fed8b46344e9298d55427382ce573485a264a2ae287ed829e2f2548223e8",
            superseded = "STATIC_BLOCKED",
            policyRules = listOf("membership-bypass", "obfuscated", "undeclared-host"),
            domainVerdict = DomainGateVerdict.NO_INDEPENDENT_REVIEW,
            unreviewedHosts = listOf("13413.kstore.vip"),
            auditFindings = listOf(
                AuditFinding(
                    ruleId = "structured-obfuscation",
                    severity = StaticSeverity.BLOCK,
                    message = "使用字符串表/控制流扁平化混淆，无法审计其网络与凭据行为",
                    evidence = "219 个 '0x…' 字符串表常量 + 控制流扁平化 IIFE",
                ),
            ),
            risks = setOf(RiskKind.ACCESS_CONTROL_BYPASS, RiskKind.OBFUSCATION, RiskKind.UNREVIEWED_DOMAIN),
            note = "K6.2 结论未变（会员绕过 + 混淆），本次多出 undeclared-host：" +
                "13413.kstore.vip 从未经过独立审查。",
        ),
        blocked(
            candidateId = "stellarwave",
            bytes = 74386,
            sha = "d186346cec8f813dc447bebcc4d5a29a5ad41f62c90102edb196d67cc870eaf2",
            superseded = "STATIC_BLOCKED",
            policyRules = listOf("card-key", "xhr", "undeclared-host"),
            domainVerdict = DomainGateVerdict.NO_INDEPENDENT_REVIEW,
            unreviewedHosts = listOf(
                "103.79.184.97", "106.55.0.102", "api.vkeys.cn", "c.wwwweb.top", "ffapi.cn",
                "github.com", "music.163.com", "music.migu.cn", "musicserver.haitangw.cc",
                "qt.haitangw.net", "www.kugou.com", "www.kuwo.cn", "y.qq.com", "yy.zddyr.top",
            ),
            auditFindings = listOf(
                credential("apiKey", 16),
                credential("SECRET_KEY", 23),
                credential("token", 19),
            ),
            risks = setOf(
                RiskKind.CARD_KEY, RiskKind.HARDCODED_CREDENTIAL,
                RiskKind.UNREVIEWED_DOMAIN,
            ),
            note = "除卡密外，本层新查出 3 处内嵌凭据（apiKey / SECRET_KEY / token）；" +
                "另有 2 个裸 IP 接口与 14 个未审查域名。",
        ),
        blocked(
            candidateId = "qdy",
            bytes = 31090,
            sha = "213f73232562b528826dd97601e74212b517014e06fd614b28d8d8aa0dda400c",
            superseded = "STATIC_BLOCKED",
            policyRules = listOf("membership-bypass", "undeclared-host"),
            domainVerdict = DomainGateVerdict.NO_INDEPENDENT_REVIEW,
            unreviewedHosts = listOf(
                "175.27.166.236", "api.huibq.com", "api.lingchuan.com", "api.vsaa.cn",
                "api.xcvts.cn", "music-api.gdstudio.xyz", "music-dl.sayqz.com",
                "music.haitangw.cc", "music.nxinxz.com", "musicapi.haitangw.net",
                "oiapi.net", "proxy.qishui.vsaa.cn",
            ),
            auditFindings = emptyList(),
            risks = setOf(RiskKind.ACCESS_CONTROL_BYPASS, RiskKind.UNREVIEWED_DOMAIN),
            note = "会员绕过结论不变；12 个后端域名全部未经独立审查，其中 1 个是裸 IP。",
        ),
        blocked(
            candidateId = "yuningxi",
            bytes = 144621,
            sha = "5dd4752c16c17f7bab45dccf87dcd3f3c2a6e251e62bad68bde9554bfd275f79",
            superseded = "STATIC_CLEAN_QUARANTINED",
            policyRules = emptyList(),
            domainVerdict = DomainGateVerdict.NO_INDEPENDENT_REVIEW,
            unreviewedHosts = emptyList(),
            auditFindings = listOf(
                AuditFinding(
                    ruleId = "structured-obfuscation",
                    severity = StaticSeverity.BLOCK,
                    message = "使用字符串表/控制流扁平化混淆，无法审计其网络与凭据行为",
                    evidence = "1757 个 '0x…' 字符串表常量 + 控制流扁平化 IIFE",
                ),
            ),
            risks = setOf(RiskKind.OBFUSCATION, RiskKind.UNREVIEWED_DOMAIN),
            note = "**K6.2 判 CLEAN 是错的**：`_0x` 计数为 0，正式规则抓不到，" +
                "实际是 1,757 个十六进制字符串表 + 控制流扁平化；且脚本里 0 个字面量域名、" +
                "域名运行时才还原，静态无法枚举 —— 所以连 undeclared-host 都不会命中，" +
                "只靠正式策略永远判不出来。",
            policyVerdict = StaticVerdict.CLEAN,
        ),
        blocked(
            candidateId = "suyin",
            bytes = 17656,
            sha = "d10c9c28823b5c2ce4e3fef3b25b8ff16d2d165bd0883e2b866900ef7c0dc0ee",
            superseded = "STATIC_CLEAN_QUARANTINED",
            policyRules = listOf("undeclared-host"),
            domainVerdict = DomainGateVerdict.NO_INDEPENDENT_REVIEW,
            unreviewedHosts = listOf("api.xcvts.cn", "oiapi.net"),
            auditFindings = listOf(credential("API_KEY", 42)),
            risks = setOf(RiskKind.HARDCODED_CREDENTIAL, RiskKind.UNREVIEWED_DOMAIN),
            note = "**K6.2 判 CLEAN 是错的**：脚本把 `oiapi-…` 开头的 API Key 直接写在常量里" +
                "（本报告不输出完整值）；另有 2 个未审查域名。",
        ),
        blocked(
            candidateId = "music-downloader-v6",
            bytes = 1822744,
            sha = "4c3db594211ec21b9f7acd226eeb295752e146f3527617c85448540072b46b05",
            superseded = "STATIC_BLOCKED",
            policyRules = listOf("oversized"),
            domainVerdict = DomainGateVerdict.DYNAMIC_HOST_UNRESOLVED,
            unreviewedHosts = emptyList(),
            auditFindings = emptyList(),
            risks = setOf(RiskKind.OVERSIZED_UNAUDITED),
            outcome = K621Outcome.STATIC_NEEDS_REVIEW,
            note = "体积 1,822,744B 超过 1MB 扫描上限，**未逐行审计**。" +
                "这是「没看过」，不是「发现恶意行为」：本阶段既不能判它危险，也不能判它清白；" +
                "未放宽体积限制来强行扫描。",
        ),
        blocked(
            candidateId = "yiyin",
            bytes = 1498,
            sha = "84de7276c0180d8ad8dd778f521a37bbed6a6fd9ccd7287cb476bda04a760812",
            superseded = "SOURCE_OBTAINED_UNVERIFIED",
            policyRules = listOf("undeclared-host"),
            domainVerdict = DomainGateVerdict.NO_INDEPENDENT_REVIEW,
            unreviewedHosts = listOf("music.3e0.cn"),
            auditFindings = emptyList(),
            risks = setOf(RiskKind.UNREVIEWED_DOMAIN),
            outcome = K621Outcome.STATIC_NEEDS_REVIEW,
            note = "全文 1,498B、无混淆、无凭据、无会员绕过，**唯一问题是域名" +
                "music.3e0.cn 未经独立审查** —— 属流程缺口；且只实现 musicUrl、没有 search。",
        ),
        blocked(
            candidateId = "fish-music",
            bytes = 639619,
            sha = "a711e152c4f28c32fd46b38839a70f476e0b669905773a90e2ce63246136af47",
            superseded = "STATIC_BLOCKED",
            policyRules = listOf("obfuscated", "undeclared-host"),
            domainVerdict = DomainGateVerdict.NO_INDEPENDENT_REVIEW,
            unreviewedHosts = listOf("github.com", "m-api.ceseet.me", "t.me"),
            auditFindings = emptyList(),
            risks = setOf(RiskKind.OBFUSCATION, RiskKind.UNREVIEWED_DOMAIN),
            note = "47,587 处 `_0x` 混淆，结论不变；另有 3 个未审查域名。",
        ),
    ).associateBy { it.candidateId }

    /** 5 个没有字节的候选：只登记缺失，不伪造字段。 */
    val missingRecords: Map<String, K621AuditRecord> = listOf(
        "yuanli-decompiled" to "反编译版本，无原始仓库与脚本 URL，只有第三方聚合域名引用",
        "nianxin" to "原地址 404；找到的 v1.0.0 与台账 v1.0.2 版本不同，不做 SHA 对照",
        "molan" to "原地址 404；找到的 v2.3.4 与台账 v2.3.6 版本不同，不做 SHA 对照",
        "xinghai" to "原地址 404；pdone/guoyue 的同名文件体积与台账 22,466B 不同",
        "tongyi" to "Web 检索未找到可验证的官方仓库、原始脚本或版本记录",
    ).associate { (id, reason) ->
        id to K621AuditRecord(
            candidateId = id,
            outcome = K621Outcome.SOURCE_NOT_FOUND,
            domainVerdict = DomainGateVerdict.NOT_RUN,
            riskKinds = setOf(RiskKind.SOURCE_MISSING),
            note = reason,
        )
    }

    fun recordOf(candidateId: String): K621AuditRecord =
        records[candidateId] ?: missingRecords[candidateId] ?: K621AuditRecord(
            candidateId = candidateId,
            outcome = K621Outcome.NOT_RUN,
            note = "本阶段未复核",
        )

    /** 8 条取得字节的记录。 */
    fun obtainedRecords(): List<K621AuditRecord> =
        CommunityAuditCatalog.FOCUS_CANDIDATE_IDS.mapNotNull { records[it] }

    /** 有实质风险（会员绕过/卡密/混淆/内嵌凭据）的候选。 */
    fun substantiveRiskIds(): List<String> = records.values.filter { it.hasSubstantiveRisk }.map { it.candidateId }

    /**
     * 只有流程缺口（域名未独立审查 / 超限未逐行审计）、没有实质风险的候选。
     *
     * K6.2.2 起这些候选的结论是 `STATIC_NEEDS_REVIEW`，不再是 `STATIC_BLOCKED`。
     */
    fun processGapOnlyIds(): List<String> = records.values
        .filter { !it.hasSubstantiveRisk && it.outcome == K621Outcome.STATIC_NEEDS_REVIEW }
        .map { it.candidateId }

    /** 有实质风险、维持 STATIC_BLOCKED 的候选。 */
    fun blockedIds(): List<String> = records.values
        .filter { it.outcome == K621Outcome.STATIC_BLOCKED }
        .map { it.candidateId }
}
