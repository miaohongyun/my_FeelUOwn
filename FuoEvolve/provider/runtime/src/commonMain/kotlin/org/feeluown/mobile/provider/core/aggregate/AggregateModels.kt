package org.feeluown.mobile.provider.core.aggregate

import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * K6.19 统一聚合后端模型与质量证据分级。
 *
 * 设计原则：
 * - 星澜（StellarWave）与全豆要（Quandouya）各自注册独立后端，这里只提供两者共用的
 *   数据结构、调度规则与安全边界，不把两个源合成一个无法定位故障的大聚合源。
 * - 后端声明（[AggregateBackendSpec]）与运行时健康状态（[AggregateBackendHealth]）分离，
 *   避免把"配置上启用"误当成"当前可用"。
 * - 质量声明（[AggregateQualityDeclaration]）与质量证据等级（[AggregateQualityEvidenceLevel]）
 *   严格分离：接口返回的 flac/hires/master 只是 DECLARED，绝不直接等于无损。
 */

/** 平台标识：与 FuoEvolve 现有 platform:songId 身份约定一致。 */
enum class AggregatePlatform(val id: String, val displayName: String) {
    Netease("wy", "网易云音乐"),
    QQMusic("tx", "QQ 音乐"),
    Kuwo("kw", "酷我音乐"),
    Kugou("kg", "酷狗音乐"),
    Migu("mg", "咪咕音乐"),
    Qishui("qs", "汽水音乐"),
    ;

    companion object {
        fun fromId(raw: String): AggregatePlatform? =
            entries.firstOrNull { it.id == raw.trim().lowercase() }
    }
}

/** 后端能力：搜索与播放解析分开评价，避免把"能搜到"写成"能播放"。 */
enum class AggregateCapability {
    Search,
    ResolveUrl,
    Lyric,
}

/** 凭据要求：本专项禁止复制脚本内嵌第三方秘密，只允许无凭据或用户本人本地配置。 */
enum class AggregateCredentialRequirement {
    None,
    UserProvidedLocalOnly,
    EmbeddedSecretRejected,
}

/** 许可/条款状态：区分开放授权、第三方公开接口（条款未核实）与受限权益。 */
enum class AggregateLicenseStatus {
    OpenLicensed,
    ThirdPartyPublicUnverified,
    MembershipRestricted,
    Unknown,
    Rejected,
}

/** 后端在当前进程的健康状态；只影响调度，不修改用户的 Provider 启用设置。 */
enum class AggregateHealthStatus {
    Healthy,
    Degraded,
    CoolingDown,
    Unavailable,
    Unknown,
}

/** 后端被审计后的处置状态：只有 [Enabled] 会进入调度候选。 */
enum class AggregateBackendDisposition {
    Enabled,
    DisabledUnverified,
    DisabledUnreachable,
    DisabledNeedsCredential,
    RejectedEmbeddedSecret,
    RejectedPlaintextHttp,
    RejectedMembershipBypass,
    RejectedPreviewOnly,
    RejectedDuplicateUpstream,
}

/** 后端失败分类：用于冷却策略、健康状态和 UI/报告中的原因归属。 */
enum class AggregateFailureKind {
    Timeout,
    Network,
    HttpError,
    RateLimited,
    AuthRequired,
    ParseError,
    EmptyResult,
    UnsupportedPlatform,
    UnsupportedQuality,
    PreviewOnly,
    RejectedByPolicy,
    Cancelled,
    Unknown,
}

/**
 * 音质证据等级（任务 E4）。
 *
 * 从弱到强：
 * - [Declared]：仅接口字符串声明（flac / hires / master / 320k）；
 * - [MetadataVerified]：接口元数据字段自洽（如 size 与 br 推算码率误差在容差内）；
 * - [StreamVerified]：对最终 URL 做 Range 请求确认音频内容与长度；
 * - [DecodeVerified]：ffmpeg/ffprobe 完整解码并读出 codec/采样率/码率/时长；
 * - [LosslessVerified]：无损容器 + 解码通过 + 频谱无有损截止证据（流级，不等于母带授权）。
 */
enum class AggregateQualityEvidenceLevel(val rank: Int) {
    Declared(1),
    MetadataVerified(2),
    StreamVerified(3),
    DecodeVerified(4),
    LosslessVerified(5),
}

/**
 * 统一后端声明（D1）。
 *
 * [specId] 为底层 API/运营方去重键：星澜 FishAPI 与全豆要星海主 API 都指向
 * `music-api.gdstudio.xyz`，二者必须共享同一 [upstreamKey]，避免被误算成两个独立来源。
 */
data class AggregateBackendSpec(
    val sourceId: String,
    val backendId: String,
    val platform: AggregatePlatform,
    val capabilities: Set<AggregateCapability> = setOf(AggregateCapability.ResolveUrl),
    val priority: Int = 100,
    val timeout: Duration = 8.seconds,
    val qualitySupport: Set<String> = emptySet(),
    val credentialRequirement: AggregateCredentialRequirement = AggregateCredentialRequirement.None,
    val licenseStatus: AggregateLicenseStatus = AggregateLicenseStatus.ThirdPartyPublicUnverified,
    val disposition: AggregateBackendDisposition = AggregateBackendDisposition.Enabled,
    val upstreamKey: String = backendId,
    val operatorName: String = "未知运营方",
    val endpointHost: String = "",
    val transport: String = "https",
    val supportsFullTrack: Boolean = true,
    val notes: String = "",
)

/** 后端运行时健康状态（D1 的 healthStatus / lastSuccessAt / lastFailureReason）。 */
data class AggregateBackendHealth(
    val sourceId: String,
    val backendId: String,
    val healthStatus: AggregateHealthStatus = AggregateHealthStatus.Unknown,
    val lastSuccessAt: Long? = null,
    val lastFailureAt: Long? = null,
    val consecutiveFailures: Int = 0,
    val lastFailureKind: AggregateFailureKind? = null,
    val lastFailureReason: String? = null,
    val cooldownUntil: Long? = null,
    val successCount: Long = 0L,
    val failureCount: Long = 0L,
)

/** 质量声明与证据分离：resolve 阶段最多产出 Declared / MetadataVerified。 */
data class AggregateQualityDeclaration(
    val requestedQuality: String,
    val declaredQuality: String,
    val declaredBitrateKbps: Int? = null,
    val declaredSizeBytes: Long? = null,
    val evidenceLevel: AggregateQualityEvidenceLevel = AggregateQualityEvidenceLevel.Declared,
    val isLosslessClaim: Boolean = false,
    val note: String = "",
)

/** 单次后端尝试记录，供故障定位与报告追踪。 */
data class AggregateBackendAttempt(
    val backendId: String,
    val upstreamKey: String,
    val outcome: String,
    val failureKind: AggregateFailureKind? = null,
    val reason: String? = null,
    val elapsedMs: Long = 0,
    val quality: AggregateQualityDeclaration? = null,
)

/** 统一解析结果（成功）。 */
data class AggregateResolvedAudio(
    val sourceId: String,
    val backendId: String,
    val upstreamKey: String,
    val platform: AggregatePlatform,
    val songId: String,
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val quality: AggregateQualityDeclaration,
    val attempts: List<AggregateBackendAttempt>,
    val degradedFromRequest: Boolean = false,
    val coalesced: Boolean = false,
)

/** 统一解析结果（失败），带完整尝试轨迹，不伪造播放地址。 */
data class AggregateResolutionFailure(
    val sourceId: String,
    val platform: AggregatePlatform,
    val songId: String,
    val requestedQuality: String,
    val failureKind: AggregateFailureKind,
    val message: String,
    val attempts: List<AggregateBackendAttempt>,
)

sealed interface AggregateResolutionResult {
    data class Success(val audio: AggregateResolvedAudio) : AggregateResolutionResult
    data class Failure(val failure: AggregateResolutionFailure) : AggregateResolutionResult
}

/** 单个后端执行一次解析后的结果。 */
sealed interface AggregateBackendOutcome {
    data class Success(
        val url: String,
        val headers: Map<String, String> = emptyMap(),
        val declaredQuality: String,
        val declaredBitrateKbps: Int? = null,
        val declaredSizeBytes: Long? = null,
        val isLosslessClaim: Boolean = false,
        val note: String = "",
    ) : AggregateBackendOutcome

    data class Failure(
        val kind: AggregateFailureKind,
        val reason: String,
    ) : AggregateBackendOutcome
}

/** 一次解析请求。 */
data class AggregateResolveRequest(
    val sourceId: String,
    val platform: AggregatePlatform,
    val songId: String,
    val requestedQuality: String = "320k",
    val title: String = "",
    val artist: String = "",
    val durationMs: Long? = null,
    /** 用户显式允许启用的后端集合；为空时不限制（由上层 Provider 启用状态先过滤）。 */
    val allowedBackendIds: Set<String> = emptySet(),
)

/** 平台搜索命中（统一歌曲身份 = "$platform:$songId"）。 */
data class AggregateSongHit(
    val platform: AggregatePlatform,
    val songId: String,
    val title: String,
    val artist: String,
    val album: String = "",
    val durationMs: Long? = null,
    val coverUrl: String? = null,
) {
    val identity: String get() = "${platform.id}:$songId"
}

/** 调度器可观测统计。 */
data class AggregateSchedulerConfig(
    val maxConcurrent: Int = 3,
    val failureCooldownThreshold: Int = 2,
    val cooldownBaseMillis: Long = 30_000L,
    val cooldownMaxMillis: Long = 5 * 60_000L,
    val maxResponseBytes: Int = 512 * 1024,
    val maxJsonDepth: Int = 32,
    val maxRedirects: Int = 3,
)
