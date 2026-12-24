package org.feeluown.mobile.feature.providercatalog

/** 单条目录来源的准入评估结果。 */
data class AdmissionDecision(
    val allowedForProductionCandidate: Boolean,
    val defaultEnabledAllowed: Boolean,
    val rejected: Boolean,
    val reasons: List<String>,
    /** true 表示仅允许在隔离测试与证据研究环境使用（典型为 B 类），不得进入正式目录。 */
    val isolatedTestingOnly: Boolean,
    /** defaultEnabledAllowed 已通过但尚需额外审计确认时为 true。 */
    val defaultEnableRequiresAudit: Boolean,
    /** 已满足额外审计确认、当下即可默认开启。 */
    val defaultEnabledNowAllowed: Boolean,
)

/** 目录准入汇总（K6.22-H 10.3 / 10.7）。 */
data class CatalogAdmissionSummary(
    val totalCount: Int,
    val classACount: Int,
    val classBCount: Int,
    val classCCount: Int,
    /** 按 upstreamKey / 同一聚合转发去重后的独立上游数量。 */
    val independentUpstreamCount: Int,
    /** 允许作为默认开启候选的 A 类条目数（仍需审计确认后才真正生效）。 */
    val defaultEnabledAClassCount: Int,
    /** 其中已完成额外默认开启审计的 A 类条目数。 */
    val auditedDefaultEnabledAClassCount: Int,
    /** A 类生产候选中、已核实现代中文流行覆盖的独立上游数量。 */
    val modernChinesePopAClassCount: Int,
    /** 目录 GO：只要 A 类现代中文流行可用数仍为 0 就恒为 false。 */
    val catalogGo: Boolean,
    /** 整体产品 GO：同样受 A 类现代中文流行可用数硬性约束。 */
    val overallProductGo: Boolean,
)

/**
 * K6.22-H 版权准入策略与独立上游去重校验器（10.2 / 10.3 / 10.7）。
 *
 * 纪律：
 * - 不放宽合规标准：不绕过会员/登录/DRM/卡密，不因接口稳定或播放成功把 B 升级为 A；
 * - 聚合接口多个下游转发线路只计 1 个独立上游；
 * - A 类现代中文流行可用数为 0 时，catalogGo 与 overallProductGo 恒为 false。
 */
object LicensedCatalogAdmissionPolicy {
    private val cRiskKeywords = listOf(
        "绕过会员",
        "会员绕过",
        "绕过付费",
        "付费绕过",
        "绕过登录",
        "破解",
        "卡密",
        "来源不明",
        "盗用凭据",
        "盗号",
        "解锁会员",
        "解锁vip",
        "vip破解",
        "破解vip",
        "共享账号池",
        "共享会员账号",
        "绕过drm",
        "drm绕过",
        "去除drm",
        "移除drm",
        "bypass membership",
        "bypass login",
        "bypass paywall",
        "drm bypass",
        "cracked",
        "crack ",
        "leaked cookie",
        "stolen cookie",
        "shared account pool",
    )

    fun hasCRiskSignals(entry: LicensedCatalogEntry): Boolean {
        if (entry.hasBypassOrUnclearCredentialRisk) return true
        val haystack = listOf(entry.termsSummary, entry.credentialRequirement)
            .joinToString("\n")
            .lowercase()
        return cRiskKeywords.any { keyword -> haystack.contains(keyword.lowercase()) }
    }

    fun isHttpsEvidenceUrl(url: String): Boolean {
        val trimmed = url.trim()
        if (!trimmed.startsWith("https://", ignoreCase = true)) return false
        return trimmed.substring("https://".length).isNotBlank()
    }

    fun evaluate(entry: LicensedCatalogEntry): AdmissionDecision {
        val reasons = mutableListOf<String>()
        val riskSignals = hasCRiskSignals(entry)
        val rejected = entry.admissionClass == CatalogAdmissionClass.C || riskSignals

        if (entry.admissionClass == CatalogAdmissionClass.C) {
            reasons.add("C 类来源：拒绝接入")
        }
        if (riskSignals) {
            reasons.add("检出 C 类风险信号（绕过会员/付费/DRM、破解、卡密或凭据来源不明）：拒绝接入")
        }

        val httpsEvidenceUrls = entry.evidenceUrls.filter(::isHttpsEvidenceUrl)
        if (entry.evidenceUrls.size != httpsEvidenceUrls.size) {
            reasons.add("部分证据链接不是 https，已剔除不计入有效许可证据")
        }
        val hasLicenseEvidence = httpsEvidenceUrls.isNotEmpty()
        val onlinePlayAllowed = entry.onlinePlayPermission == CatalogPermissionStatus.ALLOWED

        if (entry.admissionClass == CatalogAdmissionClass.B && !rejected) {
            reasons.add("B 类来源：授权条款不清晰或未确认，默认关闭，仅限隔离测试与证据研究")
            if (entry.defaultEnabledCandidate) {
                reasons.add("已纠偏：B 类即使声明 defaultEnabledCandidate=true 也禁止默认启用")
            }
            return AdmissionDecision(
                allowedForProductionCandidate = false,
                defaultEnabledAllowed = false,
                rejected = false,
                reasons = reasons,
                isolatedTestingOnly = true,
                defaultEnableRequiresAudit = false,
                defaultEnabledNowAllowed = false,
            )
        }

        val productionCandidate = !rejected &&
            entry.admissionClass == CatalogAdmissionClass.A &&
            hasLicenseEvidence &&
            onlinePlayAllowed

        if (entry.admissionClass == CatalogAdmissionClass.A && !rejected) {
            if (!hasLicenseEvidence) reasons.add("A 类候选缺少有效 https 许可/条款证据链接")
            if (!onlinePlayAllowed) reasons.add("条款未明确允许在线播放（onlinePlayPermission 非 ALLOWED）")
        }

        val defaultEnabledAllowed = productionCandidate && entry.defaultEnabledCandidate
        if (productionCandidate && entry.defaultEnabledCandidate && !entry.defaultEnableAuditApproved) {
            reasons.add("默认开启尚需额外审计确认（defaultEnableAuditApproved=false）")
        }

        return AdmissionDecision(
            allowedForProductionCandidate = productionCandidate,
            defaultEnabledAllowed = defaultEnabledAllowed,
            rejected = rejected,
            reasons = reasons,
            isolatedTestingOnly = false,
            defaultEnableRequiresAudit = defaultEnabledAllowed && !entry.defaultEnableAuditApproved,
            defaultEnabledNowAllowed = defaultEnabledAllowed && entry.defaultEnableAuditApproved,
        )
    }

    /**
     * 计算独立上游分组键。
     * 优先使用非空 upstreamKey（忽略大小写与首尾空白）；
     * upstreamKey 为空时回退到聚合方/站点的可注册主机名，避免把同站多条线路拆成多个上游。
     */
    fun independentUpstreamKeyOf(entry: LicensedCatalogEntry): String {
        val normalizedKey = entry.upstreamKey.trim().lowercase()
        if (normalizedKey.isNotEmpty()) return "upstream:$normalizedKey"
        val host = registrableHost(entry.apiDomain)
        return "host:$host"
    }

    /**
     * 独立上游去重：同一 upstreamKey 的条目（含聚合接口不同转发 URL 的线路）只保留首条；
     * 对未提供 upstreamKey 的聚合转发条目，同一聚合站点域名的不同线路也只计 1 个。
     */
    fun deduplicateIndependentUpstreams(entries: List<LicensedCatalogEntry>): List<LicensedCatalogEntry> {
        val result = mutableListOf<LicensedCatalogEntry>()
        val seenKeys = mutableSetOf<String>()
        val seenAnonymousAggregatorHosts = mutableSetOf<String>()
        for (entry in entries) {
            val hasExplicitKey = entry.upstreamKey.trim().isNotEmpty()
            val dedupKey = independentUpstreamKeyOf(entry)
            if (!seenKeys.add(dedupKey)) continue
            if (!hasExplicitKey && entry.isAggregatorRelay) {
                val hostKey = "agg-host:${registrableHost(entry.apiDomain)}"
                if (!seenAnonymousAggregatorHosts.add(hostKey)) continue
            }
            result.add(entry)
        }
        return result
    }

    fun summarize(entries: List<LicensedCatalogEntry>): CatalogAdmissionSummary {
        val decisions = entries.map(::evaluate)
        val deduplicatedAll = deduplicateIndependentUpstreams(entries)

        val defaultEnabledAClassCount = decisions.count { it.defaultEnabledAllowed }
        val auditedDefaultEnabledAClassCount = decisions.count { it.defaultEnabledNowAllowed }

        val modernChineseUpstreamKeys = entries
            .filterIndexed { index, entry ->
                entry.admissionClass == CatalogAdmissionClass.A &&
                    decisions[index].allowedForProductionCandidate &&
                    entry.modernChinesePopCoverageVerified
            }
            .map(::independentUpstreamKeyOf)
            .toSet()
        val modernChinesePopAClassCount = modernChineseUpstreamKeys.size

        // 10.7 硬性规则：A 类现代中文流行可用为 0 时，目录 GO 与整体产品 GO 必须均为 false。
        val catalogGo = modernChinesePopAClassCount > 0
        val overallProductGo = catalogGo

        return CatalogAdmissionSummary(
            totalCount = entries.size,
            classACount = entries.count { it.admissionClass == CatalogAdmissionClass.A },
            classBCount = entries.count { it.admissionClass == CatalogAdmissionClass.B },
            classCCount = entries.count { it.admissionClass == CatalogAdmissionClass.C },
            independentUpstreamCount = deduplicatedAll.size,
            defaultEnabledAClassCount = defaultEnabledAClassCount,
            auditedDefaultEnabledAClassCount = auditedDefaultEnabledAClassCount,
            modernChinesePopAClassCount = modernChinesePopAClassCount,
            catalogGo = catalogGo,
            overallProductGo = overallProductGo,
        )
    }

    private fun normalizeHost(rawDomain: String): String {
        var host = rawDomain.trim().lowercase()
        val schemeIndex = host.indexOf("://")
        if (schemeIndex >= 0) host = host.substring(schemeIndex + 3)
        val slashIndex = host.indexOf('/')
        if (slashIndex >= 0) host = host.substring(0, slashIndex)
        val atIndex = host.lastIndexOf('@')
        if (atIndex >= 0) host = host.substring(atIndex + 1)
        val colonIndex = host.indexOf(':')
        if (colonIndex >= 0) host = host.substring(0, colonIndex)
        return host.trimEnd('.')
    }

    private fun registrableHost(rawDomain: String): String {
        val host = normalizeHost(rawDomain)
        val parts = host.split('.').filter { it.isNotEmpty() }
        if (parts.size <= 2) return parts.joinToString(".")
        val lastTwo = parts.takeLast(2).joinToString(".")
        val cnStyleSuffixes = setOf("com.cn", "net.cn", "org.cn", "gov.cn", "edu.cn", "co.uk", "co.jp")
        return if (lastTwo in cnStyleSuffixes && parts.size >= 3) {
            parts.takeLast(3).joinToString(".")
        } else {
            lastTwo
        }
    }
}
