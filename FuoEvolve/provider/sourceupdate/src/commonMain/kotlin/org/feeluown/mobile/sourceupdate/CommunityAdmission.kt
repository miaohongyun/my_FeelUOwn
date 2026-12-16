package org.feeluown.mobile.sourceupdate

/**
 * K6.2.1：社区音源**统一准入状态**与状态转换门禁。
 *
 * ## 为什么要单独一套状态
 *
 * 之前的台账有 [CommunityAuditStatus]，K6.2 又有一层 [K62Outcome]，两套词表混着用，
 * 很容易出现「SHA 一致」被读成「可以用」、「静态 CLEAN」被读成「安全」。
 * 这里收敛成一条**单向、不可跳跃**的准入链：
 *
 * ```
 * SOURCE_NOT_FOUND
 *   → SOURCE_UNVERIFIED → LICENSE_UNVERIFIED
 *   → STATIC_BLOCKED / STATIC_NEEDS_REVIEW / STATIC_CLEAN_QUARANTINED
 *   → RUNTIME_COMPATIBLE
 *   → REAL_SEARCH_PASSED → REAL_RESOLVE_PASSED
 *   → REAL_AUDIO_RESPONSE_PASSED → REAL_PLAYBACK_PASSED
 *   → DEFAULT_ELIGIBLE
 *   （任何一步都可以直接 → REJECTED）
 * ```
 *
 * ## 四条不许跨越的等价关系
 *
 * 1. SHA 一致 ≠ 授权（[AdmissionEvidence.LEDGER_SHA_MATCH] ≠ [AdmissionEvidence.LICENSE_EVIDENCE]）；
 * 2. 静态 CLEAN ≠ 安全（还要 [AdmissionEvidence.INDEPENDENT_DOMAIN_REVIEW]）；
 * 3. 加载成功 ≠ 搜索成功（[AdmissionEvidence.RUNTIME_LOAD_OK] ≠ [AdmissionEvidence.REAL_SEARCH_OK]）；
 * 4. 播放成功 ≠ 可以默认启用（还要 [AdmissionEvidence.KILL_SWITCH_READY] 与平台验证）。
 *
 * 本阶段没有任何候选越过 [AdmissionStatus.STATIC_CLEAN_QUARANTINED]：
 * 13 条停在 `STATIC_BLOCKED`（已发现实质风险）、`STATIC_NEEDS_REVIEW`（还没查完）
 * 与 `SOURCE_NOT_FOUND`（没有来源）三种状态。
 */

/** 统一准入状态（顺序即准入链顺序，`REJECTED` 为旁路终态）。 */
enum class AdmissionStatus {
    /** 没有可核对来源。 */
    SOURCE_NOT_FOUND,

    /** 有字节但没有可核对的来源/上游 SHA。 */
    SOURCE_UNVERIFIED,

    /** 来源可核对，但许可证或授权无法确认。 */
    LICENSE_UNVERIFIED,

    /** 已发现明确的安全或访问控制阻断项（会员绕过/卡密/混淆/凭据）。 */
    STATIC_BLOCKED,

    /**
     * 审查尚未完成，或审查流程存在未解决缺口（域名未审、超限未逐行审计）。
     *
     * 与 [STATIC_BLOCKED] 的区别：这里**没有**发现恶意行为的证据，
     * 只是「还没查完」。不得把待审查描述成已发现风险。
     */
    STATIC_NEEDS_REVIEW,

    /** 静态无命中，但仍在隔离区。 */
    STATIC_CLEAN_QUARANTINED,

    /** 隔离运行时加载/初始化通过（非真实网络）。 */
    RUNTIME_COMPATIBLE,

    /** 真实搜索通过。 */
    REAL_SEARCH_PASSED,

    /** 真实 URL 解析通过。 */
    REAL_RESOLVE_PASSED,

    /** 真实音频响应通过（HTTP 2xx + audio content-type，非解码播放）。 */
    REAL_AUDIO_RESPONSE_PASSED,

    /** 真实解码播放通过。 */
    REAL_PLAYBACK_PASSED,

    /** 达到默认启用资格（仍需产品侧显式启用，本阶段恒为空）。 */
    DEFAULT_ELIGIBLE,

    /** 明确拒绝，不再参与任何流程。 */
    REJECTED,
    ;

    /** 静态阶段就被阻断（不得进入运行时）。 */
    val isStaticBlock: Boolean
        get() = this == STATIC_BLOCKED || this == REJECTED

    /** 已经进入运行时验证区间。 */
    val isRuntimeStage: Boolean
        get() = this == RUNTIME_COMPATIBLE || this == REAL_SEARCH_PASSED ||
            this == REAL_RESOLVE_PASSED || this == REAL_AUDIO_RESPONSE_PASSED ||
            this == REAL_PLAYBACK_PASSED || this == DEFAULT_ELIGIBLE
}

/** 准入证据。每一条都必须能指到具体记录，不能凭印象勾选。 */
enum class AdmissionEvidence {
    /** 取得了脚本字节。 */
    SOURCE_BYTES,

    /** 有可验证的原作者仓库或发布页（镜像不算）。 */
    VERIFIABLE_ORIGIN,

    /** 实际 SHA256 与台账登记值一致。 */
    LEDGER_SHA_MATCH,

    /** 有适用于本项目使用方式的许可证或书面授权。 */
    LICENSE_EVIDENCE,

    /** 静态扫描确实执行过（区别于 NOT_RUN）。 */
    STATIC_SCAN_RUN,

    /** 静态扫描无 BLOCK 命中。 */
    NO_BLOCK_RULE,

    /** 脚本实际访问的域名全部经过独立人工审查。 */
    INDEPENDENT_DOMAIN_REVIEW,

    /** 无会员/付费/登录/技术措施绕过。 */
    NO_ACCESS_CONTROL_BYPASS,

    /** 隔离运行时加载/初始化通过。 */
    RUNTIME_LOAD_OK,

    /** 真实搜索通过（有样本量）。 */
    REAL_SEARCH_OK,

    /** 真实 URL 解析通过。 */
    REAL_RESOLVE_OK,

    /** 真实音频响应通过。 */
    REAL_AUDIO_OK,

    /** 真实解码播放通过。 */
    REAL_PLAYBACK_OK,

    /** 目标平台构建与真机验证通过。 */
    PLATFORM_DEVICE_OK,

    /** 具备即时禁用与回退能力。 */
    KILL_SWITCH_READY,
}

/** 一个候选的准入记录。 */
data class AdmissionRecord(
    val candidateId: String,
    val status: AdmissionStatus,
    val evidence: Set<AdmissionEvidence>,
    val reason: String,
)

/** 状态转换被拒绝的原因。 */
sealed interface AdmissionTransition {
    data class Allowed(val target: AdmissionStatus) : AdmissionTransition
    data class Rejected(val reason: String) : AdmissionTransition
}

/**
 * 准入状态机。
 *
 * 两条独立约束，缺一不可：
 * - **结构约束**：目标状态必须在 [allowedNext] 里（禁止跳级）；
 * - **证据约束**：目标状态要求的证据必须全部具备（禁止无证升级）。
 */
object AdmissionPolicy {

    private val ALLOWED_NEXT: Map<AdmissionStatus, Set<AdmissionStatus>> = mapOf(
        AdmissionStatus.SOURCE_NOT_FOUND to setOf(
            AdmissionStatus.SOURCE_UNVERIFIED, AdmissionStatus.REJECTED,
        ),
        AdmissionStatus.SOURCE_UNVERIFIED to setOf(
            AdmissionStatus.LICENSE_UNVERIFIED, AdmissionStatus.STATIC_BLOCKED,
            AdmissionStatus.STATIC_NEEDS_REVIEW, AdmissionStatus.STATIC_CLEAN_QUARANTINED,
            AdmissionStatus.REJECTED,
        ),
        AdmissionStatus.LICENSE_UNVERIFIED to setOf(
            AdmissionStatus.STATIC_BLOCKED, AdmissionStatus.STATIC_NEEDS_REVIEW,
            AdmissionStatus.STATIC_CLEAN_QUARANTINED, AdmissionStatus.REJECTED,
        ),
        // 静态阻断只能转 REJECTED：重新下载/重新扫描不构成解除理由。
        AdmissionStatus.STATIC_BLOCKED to setOf(AdmissionStatus.REJECTED),
        AdmissionStatus.STATIC_NEEDS_REVIEW to setOf(
            AdmissionStatus.STATIC_BLOCKED, AdmissionStatus.STATIC_CLEAN_QUARANTINED,
            AdmissionStatus.REJECTED,
        ),
        AdmissionStatus.STATIC_CLEAN_QUARANTINED to setOf(
            AdmissionStatus.RUNTIME_COMPATIBLE, AdmissionStatus.REJECTED,
        ),
        AdmissionStatus.RUNTIME_COMPATIBLE to setOf(
            AdmissionStatus.REAL_SEARCH_PASSED, AdmissionStatus.REJECTED,
        ),
        AdmissionStatus.REAL_SEARCH_PASSED to setOf(
            AdmissionStatus.REAL_RESOLVE_PASSED, AdmissionStatus.REJECTED,
        ),
        AdmissionStatus.REAL_RESOLVE_PASSED to setOf(
            AdmissionStatus.REAL_AUDIO_RESPONSE_PASSED, AdmissionStatus.REJECTED,
        ),
        AdmissionStatus.REAL_AUDIO_RESPONSE_PASSED to setOf(
            AdmissionStatus.REAL_PLAYBACK_PASSED, AdmissionStatus.REJECTED,
        ),
        AdmissionStatus.REAL_PLAYBACK_PASSED to setOf(
            AdmissionStatus.DEFAULT_ELIGIBLE, AdmissionStatus.REJECTED,
        ),
        AdmissionStatus.DEFAULT_ELIGIBLE to setOf(AdmissionStatus.REJECTED),
        AdmissionStatus.REJECTED to emptySet(),
    )

    private val REQUIRED_EVIDENCE: Map<AdmissionStatus, Set<AdmissionEvidence>> = mapOf(
        AdmissionStatus.RUNTIME_COMPATIBLE to setOf(
            AdmissionEvidence.STATIC_SCAN_RUN,
            AdmissionEvidence.NO_BLOCK_RULE,
            AdmissionEvidence.INDEPENDENT_DOMAIN_REVIEW,
            AdmissionEvidence.LICENSE_EVIDENCE,
            AdmissionEvidence.NO_ACCESS_CONTROL_BYPASS,
            AdmissionEvidence.RUNTIME_LOAD_OK,
        ),
        AdmissionStatus.REAL_SEARCH_PASSED to setOf(
            AdmissionEvidence.STATIC_SCAN_RUN,
            AdmissionEvidence.NO_BLOCK_RULE,
            AdmissionEvidence.INDEPENDENT_DOMAIN_REVIEW,
            AdmissionEvidence.LICENSE_EVIDENCE,
            AdmissionEvidence.NO_ACCESS_CONTROL_BYPASS,
            AdmissionEvidence.RUNTIME_LOAD_OK,
            AdmissionEvidence.REAL_SEARCH_OK,
        ),
        AdmissionStatus.REAL_RESOLVE_PASSED to setOf(
            AdmissionEvidence.STATIC_SCAN_RUN,
            AdmissionEvidence.NO_BLOCK_RULE,
            AdmissionEvidence.INDEPENDENT_DOMAIN_REVIEW,
            AdmissionEvidence.LICENSE_EVIDENCE,
            AdmissionEvidence.NO_ACCESS_CONTROL_BYPASS,
            AdmissionEvidence.RUNTIME_LOAD_OK,
            AdmissionEvidence.REAL_SEARCH_OK,
            AdmissionEvidence.REAL_RESOLVE_OK,
        ),
        AdmissionStatus.REAL_AUDIO_RESPONSE_PASSED to setOf(
            AdmissionEvidence.STATIC_SCAN_RUN,
            AdmissionEvidence.NO_BLOCK_RULE,
            AdmissionEvidence.INDEPENDENT_DOMAIN_REVIEW,
            AdmissionEvidence.LICENSE_EVIDENCE,
            AdmissionEvidence.NO_ACCESS_CONTROL_BYPASS,
            AdmissionEvidence.RUNTIME_LOAD_OK,
            AdmissionEvidence.REAL_SEARCH_OK,
            AdmissionEvidence.REAL_RESOLVE_OK,
            AdmissionEvidence.REAL_AUDIO_OK,
        ),
        AdmissionStatus.REAL_PLAYBACK_PASSED to setOf(
            AdmissionEvidence.STATIC_SCAN_RUN,
            AdmissionEvidence.NO_BLOCK_RULE,
            AdmissionEvidence.INDEPENDENT_DOMAIN_REVIEW,
            AdmissionEvidence.LICENSE_EVIDENCE,
            AdmissionEvidence.NO_ACCESS_CONTROL_BYPASS,
            AdmissionEvidence.RUNTIME_LOAD_OK,
            AdmissionEvidence.REAL_SEARCH_OK,
            AdmissionEvidence.REAL_RESOLVE_OK,
            AdmissionEvidence.REAL_AUDIO_OK,
            AdmissionEvidence.REAL_PLAYBACK_OK,
        ),
        AdmissionStatus.DEFAULT_ELIGIBLE to setOf(
            AdmissionEvidence.VERIFIABLE_ORIGIN,
            AdmissionEvidence.LICENSE_EVIDENCE,
            AdmissionEvidence.LEDGER_SHA_MATCH,
            AdmissionEvidence.STATIC_SCAN_RUN,
            AdmissionEvidence.NO_BLOCK_RULE,
            AdmissionEvidence.INDEPENDENT_DOMAIN_REVIEW,
            AdmissionEvidence.NO_ACCESS_CONTROL_BYPASS,
            AdmissionEvidence.RUNTIME_LOAD_OK,
            AdmissionEvidence.REAL_SEARCH_OK,
            AdmissionEvidence.REAL_RESOLVE_OK,
            AdmissionEvidence.REAL_AUDIO_OK,
            AdmissionEvidence.REAL_PLAYBACK_OK,
            AdmissionEvidence.PLATFORM_DEVICE_OK,
            AdmissionEvidence.KILL_SWITCH_READY,
        ),
    )

    fun allowedNext(from: AdmissionStatus): Set<AdmissionStatus> = ALLOWED_NEXT[from].orEmpty()

    fun requiredEvidence(target: AdmissionStatus): Set<AdmissionEvidence> =
        REQUIRED_EVIDENCE[target].orEmpty()

    /** 结构约束：这一步是否在允许的转换表里。 */
    fun transitionAllowed(from: AdmissionStatus, to: AdmissionStatus): Boolean =
        to in allowedNext(from)

    /** 结构 + 证据双重校验。 */
    fun transition(record: AdmissionRecord, target: AdmissionStatus): AdmissionTransition {
        if (!transitionAllowed(record.status, target)) {
            return AdmissionTransition.Rejected(
                "禁止状态跳跃：${record.status} 不能直接进入 $target",
            )
        }
        val missing = requiredEvidence(target).filterNot { it in record.evidence }
        if (missing.isNotEmpty()) {
            return AdmissionTransition.Rejected(
                "证据不足，不能进入 $target：缺少 ${missing.joinToString(", ")}",
            )
        }
        return AdmissionTransition.Allowed(target)
    }
}

/**
 * 13 个候选的准入台账（2026-12-13 K6.2.1 快照）。
 *
 * 证据逐条列出，不做「默认给点面子」的推断：
 * - 没有任何候选有 [AdmissionEvidence.VERIFIABLE_ORIGIN]（能找到的都是镜像或合集）；
 * - 没有任何候选有 [AdmissionEvidence.LICENSE_EVIDENCE]（pdone/wzh15802 无 LICENSE，
 *   guoyue2010 是仓库级 Apache-2.0、脚本作者归属未确认）；
 * - 没有任何候选有 [AdmissionEvidence.INDEPENDENT_DOMAIN_REVIEW]（本阶段无人完成独立审查）。
 */
object CommunityAdmissionLedger {

    private const val REASON_DOMAIN = "域名未完成独立审查"

    private fun record(
        candidateId: String,
        status: AdmissionStatus,
        evidence: Set<AdmissionEvidence>,
        reason: String,
    ) = AdmissionRecord(candidateId, status, evidence, reason)

    val records: List<AdmissionRecord> = listOf(
        record(
            "changqing", AdmissionStatus.STATIC_BLOCKED,
            setOf(
                AdmissionEvidence.SOURCE_BYTES, AdmissionEvidence.LEDGER_SHA_MATCH,
                AdmissionEvidence.STATIC_SCAN_RUN,
            ),
            "会员绕过 + 混淆，静态 BLOCK；$REASON_DOMAIN（13413.kstore.vip）",
        ),
        record(
            "stellarwave", AdmissionStatus.STATIC_BLOCKED,
            setOf(
                AdmissionEvidence.SOURCE_BYTES, AdmissionEvidence.LEDGER_SHA_MATCH,
                AdmissionEvidence.STATIC_SCAN_RUN,
            ),
            // K6.4：v4.0.1 release asset 完整审计同样发现实质阻断项，但字节与本地 v4.0.2 不同，
            // 不能把 release SHA 写成台账候选的 SHA；仓库 GPL v3 与脚本头 MIT 也相互冲突。
            "卡密 + 3 处内嵌凭据，静态 BLOCK；K6.4 v4.0.1 完整审计 11 处卡密、3 处凭据、" +
                "13 个未审域名，仓库 LICENSE=GPL v3 与脚本头 MIT 冲突；$REASON_DOMAIN",
        ),
        record(
            "yuanli-decompiled", AdmissionStatus.SOURCE_NOT_FOUND, emptySet(),
            "反编译版本，无原始仓库与脚本地址",
        ),
        record(
            "nianxin", AdmissionStatus.SOURCE_NOT_FOUND, emptySet(),
            "原地址 404，同名镜像版本不同，不做 SHA 对照",
        ),
        record(
            "qdy", AdmissionStatus.STATIC_BLOCKED,
            setOf(
                AdmissionEvidence.SOURCE_BYTES, AdmissionEvidence.LEDGER_SHA_MATCH,
                AdmissionEvidence.STATIC_SCAN_RUN,
            ),
            "会员绕过，静态 BLOCK；$REASON_DOMAIN（12 个后端）",
        ),
        record(
            "yuningxi", AdmissionStatus.STATIC_BLOCKED,
            setOf(
                AdmissionEvidence.SOURCE_BYTES, AdmissionEvidence.LEDGER_SHA_MATCH,
                AdmissionEvidence.STATIC_SCAN_RUN,
            ),
            "字符串表 + 控制流扁平化混淆，静态 BLOCK；域名静态不可枚举（$REASON_DOMAIN）",
        ),
        record(
            "molan", AdmissionStatus.STATIC_BLOCKED,
            setOf(
                AdmissionEvidence.SOURCE_BYTES, AdmissionEvidence.LEDGER_SHA_MATCH,
                AdmissionEvidence.STATIC_SCAN_RUN,
            ),
            // K6.4：取得上游 baiji6/molanyinyueyuan v2.3.6 raw 字节并核对 SHA；
            // 代理下载只证明取证成功，不能写成中国大陆直连成功。仓库 MIT 不等于脚本级授权。
            "K6.4 上游 v2.3.6 完整审计 100%：39,490 处 _0x 混淆、控制流扁平化、疑似截断；" +
                "仓库 MIT 不等于脚本级授权；$REASON_DOMAIN（静态仅见 github.com 注释，真实请求不可枚举）",
        ),
        record(
            "xinghai", AdmissionStatus.SOURCE_NOT_FOUND, emptySet(),
            "原地址 404，同名镜像体积不同",
        ),
        record(
            "suyin", AdmissionStatus.STATIC_BLOCKED,
            setOf(
                AdmissionEvidence.SOURCE_BYTES, AdmissionEvidence.LEDGER_SHA_MATCH,
                AdmissionEvidence.STATIC_SCAN_RUN,
                AdmissionEvidence.NO_ACCESS_CONTROL_BYPASS,
            ),
            "内嵌 API Key（值已脱敏），静态 BLOCK；无会员绕过；$REASON_DOMAIN（2 个）",
        ),
        record(
            "music-downloader-v6", AdmissionStatus.STATIC_BLOCKED,
            setOf(
                AdmissionEvidence.SOURCE_BYTES, AdmissionEvidence.LEDGER_SHA_MATCH,
                AdmissionEvidence.STATIC_SCAN_RUN,
            ),
            // K6.3：完整分块扫描覆盖 100%，原「超限未审计」流程缺口已被证据替换。
            // 新证据是实质风险：59,199 处 _0x 混淆 + 2 处会员绕过 + 8 个未审查域名。
            "K6.3 完整扫描覆盖 100%：59,199 处 _0x 混淆、2 处会员绕过、8 个未审查域名；" +
                "静态 BLOCK，不再以超限作为结论；无上游来源与 LICENSE",
        ),
        record(
            "yiyin", AdmissionStatus.STATIC_NEEDS_REVIEW,
            setOf(
                AdmissionEvidence.SOURCE_BYTES,
                AdmissionEvidence.STATIC_SCAN_RUN,
                AdmissionEvidence.NO_ACCESS_CONTROL_BYPASS,
            ),
            "无混淆、无凭据、无会员绕过，唯一缺口是 $REASON_DOMAIN（music.3e0.cn）；属待审查，不是已发现实质风险",
        ),
        record(
            "tongyi", AdmissionStatus.SOURCE_NOT_FOUND, emptySet(),
            "未找到可验证的官方仓库、原始脚本或版本记录",
        ),
        record(
            "fish-music", AdmissionStatus.STATIC_BLOCKED,
            setOf(
                AdmissionEvidence.SOURCE_BYTES, AdmissionEvidence.LEDGER_SHA_MATCH,
                AdmissionEvidence.STATIC_SCAN_RUN,
            ),
            "47,587 处 _0x 混淆，静态 BLOCK；$REASON_DOMAIN（3 个）",
        ),
    )

    fun statusOf(candidateId: String): AdmissionStatus =
        records.firstOrNull { it.candidateId == candidateId }?.status ?: AdmissionStatus.SOURCE_NOT_FOUND

    fun recordOf(candidateId: String): AdmissionRecord? = records.firstOrNull { it.candidateId == candidateId }

    /** 达到 DEFAULT_ELIGIBLE 的候选。本阶段必须为空。 */
    fun defaultEligibleIds(): List<String> =
        records.filter { it.status == AdmissionStatus.DEFAULT_ELIGIBLE }.map { it.candidateId }

    fun countByStatus(): Map<AdmissionStatus, Int> =
        records.groupingBy { it.status }.eachCount()

    /** 13 条必须与重点审计目录一一对应，不能多也不能少。 */
    fun missingIds(): List<String> {
        val known = records.map { it.candidateId }.toSet()
        return CommunityAuditCatalog.FOCUS_CANDIDATE_IDS.filterNot { it in known }
    }

    /** 走完静态阶段、进入隔离区及以上的候选（本阶段应为 0）。 */
    fun beyondStaticBlockIds(): List<String> = records
        .filter { it.status == AdmissionStatus.STATIC_CLEAN_QUARANTINED || it.status.isRuntimeStage }
        .map { it.candidateId }
}
