package org.feeluown.mobile.sourceupdate

/**
 * K6.2.1：**默认启用资格**模型（只建模，不启用）。
 *
 * ## 背景
 *
 * 目标是「家人装上 App 就能用」，所以社区音源最终要能自动出现在搜索里。
 * 但「自动可用」和「自动装一堆来路不明的脚本」之间只差一条线，
 * 这条线就是本文件的 13 项资格要求 —— 任何一项不满足，候选都不能进默认执行列表。
 *
 * ## 本阶段的边界
 *
 * - 只建模型、只写测试，**不把任何候选设成 DEFAULT_ELIGIBLE**；
 * - 不接线到 Provider 装配，不改启动行为；
 * - 因此 [DefaultEligibilityEvaluator.defaultExecutableIds] 现在必然返回空列表，
 *   这是**正确结果**，不是没做完。
 */

/** 默认启用资格要求（顺序与报告一致）。 */
enum class DefaultRequirement {
    /** 1. 有可验证的原作者来源。 */
    VERIFIABLE_ORIGIN,

    /** 2. 有适用于本项目使用方式的许可证或授权证据。 */
    LICENSE_FOR_APP_USE,

    /** 3. SHA256 与已审核文件一致。 */
    SHA_MATCHES_REVIEWED_FILE,

    /** 4. 静态审查通过。 */
    STATIC_REVIEW_PASSED,

    /** 5. 所有实际访问域名经过独立审核。 */
    ALL_HOSTS_INDEPENDENTLY_REVIEWED,

    /** 6. 无会员/付费/登录/技术措施绕过。 */
    NO_ACCESS_CONTROL_BYPASS,

    /** 7. 隔离 Runtime 测试通过。 */
    RUNTIME_TEST_PASSED,

    /** 8a. 搜索通过。 */
    REAL_SEARCH_PASSED,

    /** 8b. 解析通过。 */
    REAL_RESOLVE_PASSED,

    /** 8c. 音频响应通过。 */
    REAL_AUDIO_RESPONSE_PASSED,

    /** 8d. 真实播放通过。 */
    REAL_PLAYBACK_PASSED,

    /** 9. 目标平台构建与设备验证通过。 */
    PLATFORM_DEVICE_VERIFIED,

    /** 10. 出现异常时可以立即禁用并回退。 */
    KILL_SWITCH_READY,
}

/** 一个候选的资格评估结果。 */
data class DefaultEligibility(
    val candidateId: String,
    val satisfied: Set<DefaultRequirement>,
    /** 未满足项，按 [DefaultRequirement] 声明顺序排列。 */
    val missing: List<DefaultRequirement>,
    val note: String,
) {
    val eligible: Boolean get() = missing.isEmpty()
}

/**
 * 资格评估器：把准入证据翻译成 13 项要求。
 *
 * 刻意做「一对一映射」而不是「打分」：打分会让「差一点」变成「差不多」，
 * 而默认启用必须是全有或全无。
 */
object DefaultEligibilityEvaluator {

    private val EVIDENCE_TO_REQUIREMENT: List<Pair<AdmissionEvidence, DefaultRequirement>> = listOf(
        AdmissionEvidence.VERIFIABLE_ORIGIN to DefaultRequirement.VERIFIABLE_ORIGIN,
        AdmissionEvidence.LICENSE_EVIDENCE to DefaultRequirement.LICENSE_FOR_APP_USE,
        AdmissionEvidence.LEDGER_SHA_MATCH to DefaultRequirement.SHA_MATCHES_REVIEWED_FILE,
        AdmissionEvidence.INDEPENDENT_DOMAIN_REVIEW to DefaultRequirement.ALL_HOSTS_INDEPENDENTLY_REVIEWED,
        AdmissionEvidence.NO_ACCESS_CONTROL_BYPASS to DefaultRequirement.NO_ACCESS_CONTROL_BYPASS,
        AdmissionEvidence.RUNTIME_LOAD_OK to DefaultRequirement.RUNTIME_TEST_PASSED,
        AdmissionEvidence.REAL_SEARCH_OK to DefaultRequirement.REAL_SEARCH_PASSED,
        AdmissionEvidence.REAL_RESOLVE_OK to DefaultRequirement.REAL_RESOLVE_PASSED,
        AdmissionEvidence.REAL_AUDIO_OK to DefaultRequirement.REAL_AUDIO_RESPONSE_PASSED,
        AdmissionEvidence.REAL_PLAYBACK_OK to DefaultRequirement.REAL_PLAYBACK_PASSED,
        AdmissionEvidence.PLATFORM_DEVICE_OK to DefaultRequirement.PLATFORM_DEVICE_VERIFIED,
        AdmissionEvidence.KILL_SWITCH_READY to DefaultRequirement.KILL_SWITCH_READY,
    )

    fun evaluate(candidateId: String): DefaultEligibility {
        val record = CommunityAdmissionLedger.recordOf(candidateId)
        val evidence = record?.evidence.orEmpty()

        val satisfied = buildSet {
            EVIDENCE_TO_REQUIREMENT.forEach { (proof, requirement) ->
                if (proof in evidence) add(requirement)
            }
            // 静态审查通过 = 真的扫过 + 没有 BLOCK 命中，两个条件缺一不可。
            if (AdmissionEvidence.STATIC_SCAN_RUN in evidence &&
                AdmissionEvidence.NO_BLOCK_RULE in evidence
            ) {
                add(DefaultRequirement.STATIC_REVIEW_PASSED)
            }
        }

        val missing = DefaultRequirement.entries.filterNot { it in satisfied }
        val note = when {
            record == null -> "无准入记录，按未满足处理"
            missing.isEmpty() -> "13 项全部满足"
            else -> "未满足 ${missing.size} 项：" + missing.take(4).joinToString(", ") { it.name } +
                if (missing.size > 4) " 等" else ""
        }
        return DefaultEligibility(candidateId, satisfied, missing, note)
    }

    fun evaluateAll(): List<DefaultEligibility> =
        CommunityAuditCatalog.FOCUS_CANDIDATE_IDS.map(::evaluate)

    /**
     * 默认执行列表：只收 13 项全过的候选。
     *
     * 本阶段必然为空 —— 没有任何候选有可验证来源、授权证据与独立域名审查。
     */
    fun defaultExecutableIds(): List<String> =
        evaluateAll().filter { it.eligible }.map { it.candidateId }

    /** 距离「合格」还差最少项数的候选（给下一阶段排优先级用）。 */
    fun closestCandidates(limit: Int = 3): List<DefaultEligibility> =
        evaluateAll().sortedBy { it.missing.size }.take(limit)
}

/**
 * 默认 Provider 选择输入。
 *
 * [remoteCatalogProviderIds] 单列出来是为了让「远端清单不能改默认执行列表」这条规则可测。
 */
data class ProviderSelectionInput(
    val eligibleProviderIds: Set<String>,
    val userDisabledProviderIds: Set<String>,
    val remoteCatalogProviderIds: Set<String> = emptySet(),
    val previouslyEnabledProviderIds: Set<String> = emptySet(),
)

/** 选择结果：可执行列表 + 每个被排除项的原因。 */
data class ProviderSelection(
    val executableIds: List<String>,
    val rejected: Map<String, String>,
)

/**
 * 默认 Provider 选择策略（纯逻辑，不改任何启动行为）。
 *
 * 三条硬规则：
 * 1. 只有 DEFAULT_ELIGIBLE 映射出来的 provider 能进可执行列表；
 * 2. 用户显式关闭的永远不进，**不因为「默认应该开着」而恢复**；
 * 3. 远端清单与历史启用状态都不能扩大可执行列表，只能被拒绝。
 */
object DefaultProviderSelectionPolicy {

    fun select(input: ProviderSelectionInput): ProviderSelection {
        val executable = input.eligibleProviderIds
            .filterNot { it in input.userDisabledProviderIds }
            .sorted()

        val rejected = linkedMapOf<String, String>()
        input.userDisabledProviderIds.forEach { id ->
            rejected[id] = "用户显式关闭，重启后不得自动恢复"
        }
        input.remoteCatalogProviderIds.forEach { id ->
            if (id !in input.eligibleProviderIds) {
                rejected[id] = "远端清单不能改变默认执行列表（未达到默认启用资格）"
            }
        }
        input.previouslyEnabledProviderIds.forEach { id ->
            if (id !in input.eligibleProviderIds) {
                rejected[id] = "未达到默认启用资格，不继承历史启用状态"
            }
        }
        return ProviderSelection(executableIds = executable, rejected = rejected)
    }

    /** 便捷入口：把当前 13 个候选的资格结果当作唯一来源。 */
    fun selectFromCurrentEligibility(
        userDisabledProviderIds: Set<String>,
        remoteCatalogProviderIds: Set<String> = emptySet(),
        previouslyEnabledProviderIds: Set<String> = emptySet(),
    ): ProviderSelection = select(
        ProviderSelectionInput(
            eligibleProviderIds = DefaultEligibilityEvaluator.defaultExecutableIds().toSet(),
            userDisabledProviderIds = userDisabledProviderIds,
            remoteCatalogProviderIds = remoteCatalogProviderIds,
            previouslyEnabledProviderIds = previouslyEnabledProviderIds,
        ),
    )
}
