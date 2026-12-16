package org.feeluown.mobile.sourceupdate

/**
 * K6.2.1：社区音源**域名独立审查目录**。
 *
 * ## 为什么要有这个文件
 *
 * K6.2 的静态扫描是这么写的：
 *
 * ```
 * allowedHosts = SourceStaticPolicy.extractHosts(text)   // ← 错在这里
 * ```
 *
 * 把「脚本自己声明的域名」直接当成白名单，等于让被审查对象自己出具清白证明：
 * `undeclared-host` 这条 BLOCK 规则**永远不可能命中**，于是三份脚本被判成 CLEAN。
 * 这不是规则太松，而是取证方法本身失效。
 *
 * ## 本文件的规则
 *
 * 1. 白名单**只能**来自这里，且只有 [DomainReviewState.REVIEWED] 加 [HostDecision.ALLOW] 才生效；
 * 2. 静态提取到的域名只是**清单**（默认 [HostDecision.PENDING]），登记 ≠ 授权；
 * 3. 拿不到域名（混淆、运行时拼接、体积超限未逐行审计）必须写进
 *    [CandidateDomainAudit.dynamicHostNote]，**不能因为「没提取到」就认为没有风险**；
 * 4. 本阶段没有任何候选完成独立人工审查，所以 [whitelistFor] 对全部候选返回**空集** ——
 *    这是正确结果，不是没做完：审查人必须是独立于脚本的人，不是脚本自己。
 */

/** 单个域名的审查处置。 */
enum class HostDecision {
    /** 人工确认可用（必须带证据）。 */
    ALLOW,

    /** 人工确认不可用。 */
    DENY,

    /** 仅登记在案，尚未人工确认 —— **不得进入白名单**。 */
    PENDING,
}

/** 一条域名审查记录。 */
data class ReviewedHost(
    /** 主机名，小写、不含 scheme 与端口。 */
    val host: String,
    /** 用途：搜索 API / 音频 CDN / 配置 / 网页。 */
    val purpose: String,
    /** 证据：脚本文本位置、上游文档或人工核对记录。 */
    val evidence: String,
    val decision: HostDecision = HostDecision.PENDING,
)

/** 单个候选的域名审查状态。 */
enum class DomainReviewState {
    /** 完全没有审查记录。 */
    NOT_REVIEWED,

    /** 已列出清单，等待独立人工确认。 */
    PENDING_REVIEW,

    /** 人工审查完成（清单里的 ALLOW/DENY 才有效）。 */
    REVIEWED,

    /** 审查后整体拒绝。 */
    REJECTED,
}

/** 一个候选的域名清单与审查结论。 */
data class CandidateDomainAudit(
    val candidateId: String,
    val state: DomainReviewState,
    val hosts: List<ReviewedHost> = emptyList(),
    /**
     * 静态无法枚举域名的原因（混淆 / 运行时拼接 / 体积超限未逐行审计）。
     * 非 null 表示「域名清单不完整」，不能据此判断域名清白。
     */
    val dynamicHostNote: String? = null,
    val reviewer: String = "未指派",
    val reviewedAt: String? = null,
) {
    /** 白名单：只有审查完成且明确 ALLOW 的域名才算。 */
    val allowedHosts: Set<String>
        get() = if (state == DomainReviewState.REVIEWED) {
            hosts.filter { it.decision == HostDecision.ALLOW }.map { it.host.lowercase() }.toSet()
        } else {
            emptySet()
        }

    /** 已登记但未确认的域名（会触发 undeclared-host）。 */
    val pendingHosts: List<String>
        get() = hosts.filter { it.decision == HostDecision.PENDING }.map { it.host }

    /** 明确拒绝的域名。 */
    val deniedHosts: List<String>
        get() = hosts.filter { it.decision == HostDecision.DENY }.map { it.host }

    /** 清单是否完整到可以作为审查依据。 */
    val hasCompleteInventory: Boolean get() = dynamicHostNote == null
}

/**
 * 13 个重点候选的域名清单（2026-12-13 从实际字节静态提取）。
 *
 * 全部为 [DomainReviewState.PENDING_REVIEW]：清单是**取证材料**，不是授权结论。
 * 待独立审查完成后，把对应条目改成 REVIEWED 并逐条标 ALLOW/DENY。
 */
object CommunityDomainAudit {

    private fun pending(candidateId: String, hosts: List<Pair<String, String>>, dynamicHostNote: String? = null) =
        CandidateDomainAudit(
            candidateId = candidateId,
            state = DomainReviewState.PENDING_REVIEW,
            hosts = hosts.map { (host, purpose) ->
                ReviewedHost(host = host, purpose = purpose, evidence = "K6.2.1 脚本静态提取", decision = HostDecision.PENDING)
            },
            dynamicHostNote = dynamicHostNote,
        )

    /** 键 = candidateId。未列出的候选由 [auditOf] 返回 NOT_REVIEWED。 */
    val audits: Map<String, CandidateDomainAudit> = listOf(
        pending("changqing", listOf("13413.kstore.vip" to "聚合接口（第三方聚合域名）")),
        pending(
            "stellarwave",
            listOf(
                "api.vkeys.cn" to "VIP 解析 API",
                "c.wwwweb.top" to "备用接口",
                "ffapi.cn" to "备用接口",
                "github.com" to "配置/更新来源",
                "music.163.com" to "网易网页",
                "music.migu.cn" to "咪咕网页",
                "musicserver.haitangw.cc" to "聚合接口",
                "qt.haitangw.net" to "聚合接口",
                "www.kugou.com" to "酷狗网页",
                "www.kuwo.cn" to "酷我网页",
                "y.qq.com" to "QQ 音乐网页",
                "yy.zddyr.top" to "备用接口",
                "103.79.184.97" to "裸 IP 接口",
                "106.55.0.102" to "裸 IP 接口",
            ),
            dynamicHostNote = "K6.4 v4.0.1 完整审计发现 URL 运行时拼接与字符串构造；" +
                "上述字面量清单不构成完整网络边界，仍为未审查",
        ),
        pending("yuanli-decompiled", emptyList(), dynamicHostNote = "反编译版本，无原始脚本字节，域名清单无法建立"),
        pending("nianxin", emptyList(), dynamicHostNote = "原地址 404，未取得字节，域名清单无法建立"),
        pending(
            "qdy",
            listOf(
                "api.huibq.com" to "聚合后端",
                "api.lingchuan.com" to "聚合后端",
                "api.vsaa.cn" to "聚合后端",
                "api.xcvts.cn" to "聚合后端",
                "music-api.gdstudio.xyz" to "聚合后端",
                "music-dl.sayqz.com" to "聚合后端",
                "music.haitangw.cc" to "聚合后端",
                "music.nxinxz.com" to "聚合后端",
                "musicapi.haitangw.net" to "聚合后端",
                "oiapi.net" to "聚合后端",
                "proxy.qishui.vsaa.cn" to "代理后端",
                "175.27.166.236" to "裸 IP 接口",
            ),
        ),
        pending(
            "yuningxi",
            emptyList(),
            dynamicHostNote = "脚本用控制流扁平化 + 字符串表混淆（1,757 个 '0x…' 常量），" +
                "请求域名与调用在运行时才还原，静态无法枚举 —— 这是「取不到」，不是「没有问题」",
        ),
        pending(
            "molan",
            emptyList(),
            dynamicHostNote = "K6.4 已取得上游 v2.3.6 字节，但 39,490 处 _0x 混淆 + 控制流扁平化；" +
                "静态仅见 github.com 注释，真实请求域名不可枚举，仍为未审查",
        ),
        pending("xinghai", emptyList(), dynamicHostNote = "原地址 404，未取得字节，域名清单无法建立"),
        pending(
            "suyin",
            listOf(
                "api.xcvts.cn" to "QQ/网易解析 API",
                "oiapi.net" to "备用解析 API",
            ),
        ),
        pending(
            "music-downloader-v6",
            emptyList(),
            dynamicHostNote = "1,822,744B 超过静态扫描 1MB 上限，未逐行审计；" +
                "文本提取只能得到碎片，无法形成可信域名清单",
        ),
        pending("yiyin", listOf("music.3e0.cn" to "第三方聚合解析接口")),
        pending("tongyi", emptyList(), dynamicHostNote = "无可验证来源，未取得字节，域名清单无法建立"),
        pending(
            "fish-music",
            listOf(
                "github.com" to "配置/更新来源",
                "m-api.ceseet.me" to "聚合接口",
                "t.me" to "电报频道（更新公告）",
            ),
        ),
    ).associateBy { it.candidateId }

    /** 未登记的候选一律 NOT_REVIEWED，绝不默认放行。 */
    fun auditOf(candidateId: String): CandidateDomainAudit = audits[candidateId]
        ?: CandidateDomainAudit(
            candidateId = candidateId,
            state = DomainReviewState.NOT_REVIEWED,
            dynamicHostNote = "没有独立审查记录",
        )

    /**
     * 传给 [SourceStaticPolicy] 的白名单。
     *
     * **本阶段对全部候选返回空集**：没有任何候选完成独立人工审查。
     * 因此所有脚本都会命中 `undeclared-host` —— 这正是修复后的正确行为。
     */
    fun whitelistFor(candidateId: String): Set<String> = auditOf(candidateId).allowedHosts

    /** 仍未完成独立审查的候选（本阶段 = 全部 13 条）。 */
    fun pendingReviewIds(): List<String> = CommunityAuditCatalog.FOCUS_CANDIDATE_IDS
        .filter { auditOf(it).state != DomainReviewState.REVIEWED }

    /** 已完成独立审查的候选（本阶段 = 0 条）。 */
    fun reviewedIds(): List<String> = CommunityAuditCatalog.FOCUS_CANDIDATE_IDS
        .filter { auditOf(it).state == DomainReviewState.REVIEWED }
}

/** 域名门禁结论。 */
enum class DomainGateVerdict {
    /** 没有字节，无法评估。 */
    NOT_RUN,

    /** 有字节，但没有任何独立审查记录 —— 白名单为空，必然 undeclared-host。 */
    NO_INDEPENDENT_REVIEW,

    /** 已审查，但脚本里还有未审查的域名。 */
    UNREVIEWED_HOSTS,

    /** 域名在运行时才确定（拼接 / 混淆 / 未逐行审计），静态无法枚举。 */
    DYNAMIC_HOST_UNRESOLVED,

    /** 清单完整且全部域名已审查放行。 */
    REVIEWED_CLEAN,
}

/** 域名门禁结果（可直接写进报告）。 */
data class DomainGateResult(
    val candidateId: String,
    val verdict: DomainGateVerdict,
    /** 实际传给扫描器的白名单（只有 REVIEWED 才可能非空）。 */
    val whitelistUsed: Set<String>,
    /** 脚本里出现但没被独立审查的域名。 */
    val unreviewedHosts: Set<String>,
    /** 动态/不可枚举信号。 */
    val dynamicSignals: List<String>,
    val reason: String,
)

/**
 * 域名门禁：把「独立审查目录」和「被扫描脚本」隔离开。
 *
 * 关键约束：本类**只读** [CommunityDomainAudit]，绝不把 [SourceStaticPolicy.extractHosts]
 * 的结果回写白名单。提取出来的域名只用于**比对**（找出未审查的），不用于**授权**。
 */
object CommunityDomainGate {

    private val DYNAMIC_PATTERNS: List<Pair<String, Regex>> = listOf(
        "url-concat" to Regex("""["'`]https?://["'`]\s*\+"""),
        "url-template" to Regex("""https?://\$\{"""),
        "path-concat" to Regex("""["'`]\s*\+\s*["'`]/"""),
        "base64-decode" to Regex("""(?:atob|decodeURIComponent)\s*\(\s*["'][A-Za-z0-9+/=]{16,}["']"""),
        "charcode-build" to Regex("""String\.fromCharCode"""),
    )

    private val NETWORK_CALL = Regex("""(?:lx\s*\.\s*request|fetch\s*\(|XMLHttpRequest|\.request\s*\()""")

    /**
     * 评估一个候选的域名风险。
     *
     * [scriptText] 为 null 表示没有字节（[DomainGateVerdict.NOT_RUN]）。
     */
    fun evaluate(candidateId: String, scriptText: String?): DomainGateResult {
        val audit = CommunityDomainAudit.auditOf(candidateId)
        val whitelist = audit.allowedHosts

        if (scriptText == null) {
            return DomainGateResult(
                candidateId = candidateId,
                verdict = DomainGateVerdict.NOT_RUN,
                whitelistUsed = whitelist,
                unreviewedHosts = emptySet(),
                dynamicSignals = emptyList(),
                reason = audit.dynamicHostNote ?: "未取得脚本字节，域名无法评估",
            )
        }

        val declared = SourceStaticPolicy.extractHosts(scriptText)
        val oversized = scriptText.encodeToByteArray().size > SourceStaticPolicy.DEFAULT_MAX_SCRIPT_BYTES

        // 体积超限时策略会直接返回，我们没逐行读过：域名清单**不可信**，
        // 既不能说它干净，也不能拿碎片拼出来的字符串当域名清单。
        if (oversized) {
            return DomainGateResult(
                candidateId = candidateId,
                verdict = DomainGateVerdict.DYNAMIC_HOST_UNRESOLVED,
                whitelistUsed = whitelist,
                unreviewedHosts = emptySet(),
                dynamicSignals = listOf("oversized-unscanned"),
                reason = "体积超过 ${SourceStaticPolicy.DEFAULT_MAX_SCRIPT_BYTES} 字节，未逐行审计，" +
                    "域名清单无法建立",
            )
        }

        val signals = dynamicSignals(scriptText, declared)
        val unreviewed = declared.filterNot { whitelist.contains(it) }.toSet()

        // 顺序很重要：动态不可枚举 > 未审查域名 > 审查完成。
        val verdict = when {
            audit.state != DomainReviewState.REVIEWED -> DomainGateVerdict.NO_INDEPENDENT_REVIEW
            signals.isNotEmpty() -> DomainGateVerdict.DYNAMIC_HOST_UNRESOLVED
            unreviewed.isNotEmpty() -> DomainGateVerdict.UNREVIEWED_HOSTS
            else -> DomainGateVerdict.REVIEWED_CLEAN
        }

        val reason = when (verdict) {
            DomainGateVerdict.NO_INDEPENDENT_REVIEW ->
                "候选域名状态为 ${audit.state}，白名单为空：脚本自带的 ${declared.size} 个域名" +
                    "一律视为未声明（不得自授权）" +
                    (audit.dynamicHostNote?.let { "；$it" } ?: "")
            DomainGateVerdict.DYNAMIC_HOST_UNRESOLVED ->
                "域名在运行时才确定：${signals.joinToString(", ")}" +
                    (audit.dynamicHostNote?.let { "；$it" } ?: "")
            DomainGateVerdict.UNREVIEWED_HOSTS ->
                "已审查清单之外仍有 ${unreviewed.size} 个域名：${unreviewed.joinToString(", ")}"
            DomainGateVerdict.REVIEWED_CLEAN -> "清单内 ${declared.size} 个域名均已独立审查放行"
            DomainGateVerdict.NOT_RUN -> audit.dynamicHostNote ?: "未取得脚本字节"
        }

        return DomainGateResult(
            candidateId = candidateId,
            verdict = verdict,
            whitelistUsed = whitelist,
            unreviewedHosts = unreviewed,
            dynamicSignals = signals,
            reason = reason,
        )
    }

    /**
     * 动态域名信号。
     *
     * 除了字符串拼接这类显式写法，还包含一种更隐蔽的情况：
     * **脚本完全没有字面量域名，却在发起网络请求** —— 说明域名是运行时算出来的。
     * 这种情况不能因为「提取不到域名」就判安全。
     */
    fun dynamicSignals(scriptText: String, literalHosts: Set<String>): List<String> {
        val signals = DYNAMIC_PATTERNS
            .filter { (_, pattern) -> pattern.containsMatchIn(scriptText) }
            .map { (id, _) -> id }
            .toMutableList()
        if (literalHosts.isEmpty() && NETWORK_CALL.containsMatchIn(scriptText)) {
            signals += "no-literal-host-with-network-calls"
        }
        return signals.distinct()
    }
}
