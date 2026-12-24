package org.feeluown.mobile.feature.providercatalog

/**
 * K6.22-H 版权准入等级（10.2 / 10.3）。
 *
 * 注意：本枚举的 A/B/C 语义**不同于** K6.20 的来源能力 A–E 分级，严禁混用：
 * - [A]：有清晰公开许可或可核验授权，且使用方式覆盖 App 的实际用途；
 * - [B]：公开接口可访问，但授权条款不清晰或未确认（默认关闭，仅用于隔离测试和证据研究）；
 * - [C]：存在会员绕过、凭据来源不明、明显违反访问限制或其他不合规风险（拒绝接入）。
 */
enum class CatalogAdmissionClass {
    A,
    B,
    C,
}

/** 某项使用方式（在线播放、下载、缓存、商用等）的许可状态。 */
enum class CatalogPermissionStatus {
    ALLOWED,
    CONDITIONAL,
    DENIED,
    UNKNOWN,
}

/**
 * 版权准入目录条目（K6.22-H 10.2）。
 *
 * 纯 Kotlin 数据模型，不依赖 core:model 或 kotlinx-serialization。
 *
 * @property name 来源名称
 * @property apiDomain 实际 API 域名
 * @property operatorName 实际运营方（未知为 null）
 * @property isAggregatorRelay 是否为聚合转发服务
 * @property actualAudioProvider 实际音频提供方（有证据才填，否则为 null）
 * @property upstreamKey 独立底层上游标识，用于跨来源/跨线路去重
 * @property termsSummary 使用条款摘要
 * @property allowedUsages 条款明确允许的使用方式集合
 * @property evidenceUrls 证据链接（仅接受 https 官方/条款页）
 * @property lastVerifiedAt 最后核查时间（ISO-8601 字符串）
 * @property defaultEnabledCandidate 调用方希望作为默认开启候选（B/C 会被强制纠偏为不启用）
 * @property hasBypassOrUnclearCredentialRisk 调用方明确标记的绕过会员/凭据来源不明风险
 * @property defaultEnableAuditApproved 默认开启是否已经过额外人工审计确认
 */
data class LicensedCatalogEntry(
    val name: String,
    val apiDomain: String,
    val upstreamKey: String,
    val admissionClass: CatalogAdmissionClass,
    val operatorName: String? = null,
    val isAggregatorRelay: Boolean = false,
    val actualAudioProvider: String? = null,
    val termsSummary: String = "",
    val allowedUsages: Set<String> = emptySet(),
    val onlinePlayPermission: CatalogPermissionStatus = CatalogPermissionStatus.UNKNOWN,
    val downloadPermission: CatalogPermissionStatus = CatalogPermissionStatus.UNKNOWN,
    val cachePermission: CatalogPermissionStatus = CatalogPermissionStatus.UNKNOWN,
    val attributionRequired: Boolean? = null,
    val commercialUsePermission: CatalogPermissionStatus = CatalogPermissionStatus.UNKNOWN,
    val credentialRequirement: String = "",
    val regionRestriction: String? = null,
    val evidenceUrls: List<String> = emptyList(),
    val lastVerifiedAt: String = "",
    val modernChinesePopCoverageVerified: Boolean = false,
    val defaultEnabledCandidate: Boolean = false,
    val hasBypassOrUnclearCredentialRisk: Boolean = false,
    val defaultEnableAuditApproved: Boolean = false,
)
