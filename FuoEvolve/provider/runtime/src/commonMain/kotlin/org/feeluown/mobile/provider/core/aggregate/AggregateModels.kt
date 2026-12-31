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

/**
 * 后端在当前进程的健康状态；只影响调度，不修改用户的 Provider 启用设置。
 *
 * K6.20 扩展：
 * - [RateLimited]：上游明确限流（HTTP 429 / 业务限流码），尊重 Retry-After 与冷却窗口；
 * - [Disabled]：用户显式关闭该来源，禁止健康探测重新启用。
 */
enum class AggregateHealthStatus {
    Healthy,
    Degraded,
    RateLimited,
    CoolingDown,
    Unavailable,
    Disabled,
    Unknown,
}

/**
 * K6.20 面向用户的播放失败分类（任务 E2）。
 *
 * 与 [AggregateFailureKind] 的后端技术分类分离：后端分类用于健康/冷却，本分类用于统一路由与
 * 用户可见原因（「暂时没有可用播放来源」等），不得把技术细节直接展示给普通用户。
 */
enum class AggregatePlaybackFailure {
    SONG_NOT_FOUND,
    SOURCE_UNAVAILABLE,
    RATE_LIMITED,
    AUTH_REQUIRED,
    LICENSE_RESTRICTED,
    PREVIEW_ONLY,
    INVALID_AUDIO_URL,
    STREAM_FAILED,
    DECODE_FAILED,
    QUALITY_UNVERIFIED,
    NETWORK_TIMEOUT,
    ;

    /** 普通用户可见的简洁说明，不暴露 API、域名、状态码。 */
    fun userMessage(): String = when (this) {
        SONG_NOT_FOUND -> "没有找到这首歌的可用版本"
        SOURCE_UNAVAILABLE -> "暂时没有可用播放来源"
        RATE_LIMITED -> "当前来源繁忙，请稍后再试"
        AUTH_REQUIRED -> "该歌曲需要登录对应平台后才能播放"
        LICENSE_RESTRICTED -> "该歌曲暂未获得播放授权"
        PREVIEW_ONLY -> "当前只有试听片段，不是完整歌曲"
        INVALID_AUDIO_URL -> "暂时没有可用播放来源"
        STREAM_FAILED -> "播放失败，请稍后重试"
        DECODE_FAILED -> "当前设备无法播放该音频格式"
        QUALITY_UNVERIFIED -> "无法确认该音质可用，已按普通音质处理"
        NETWORK_TIMEOUT -> "网络超时，请稍后重试"
    }
}

/**
 * 后端技术失败分类 → K6.20 统一播放失败分类。
 *
 * K6.29-C3 纠偏：[AggregateFailureKind.RejectedByPolicy] 在代码里仅用于用户关闭来源、
 * 出站 URL 安全策略拒绝（CDN/DNS/端口）或后端跳转地址校验拒绝，没有一处来自音乐平台官方的
 * “该歌曲无版权”（官方版权无源走 EmptyResult / PreviewOnly / AuthRequired），
 * 因此改映射 [AggregatePlaybackFailure.SOURCE_UNAVAILABLE]，不再误导为版权受限并卡住自动换源。
 */
fun AggregateFailureKind.toPlaybackFailure(): AggregatePlaybackFailure = when (this) {
    AggregateFailureKind.Timeout -> AggregatePlaybackFailure.NETWORK_TIMEOUT
    AggregateFailureKind.Network -> AggregatePlaybackFailure.SOURCE_UNAVAILABLE
    AggregateFailureKind.HttpError -> AggregatePlaybackFailure.SOURCE_UNAVAILABLE
    AggregateFailureKind.RateLimited -> AggregatePlaybackFailure.RATE_LIMITED
    AggregateFailureKind.AuthRequired -> AggregatePlaybackFailure.AUTH_REQUIRED
    AggregateFailureKind.ParseError -> AggregatePlaybackFailure.SOURCE_UNAVAILABLE
    AggregateFailureKind.EmptyResult -> AggregatePlaybackFailure.SONG_NOT_FOUND
    AggregateFailureKind.UnsupportedPlatform -> AggregatePlaybackFailure.SONG_NOT_FOUND
    AggregateFailureKind.UnsupportedQuality -> AggregatePlaybackFailure.QUALITY_UNVERIFIED
    AggregateFailureKind.PreviewOnly -> AggregatePlaybackFailure.PREVIEW_ONLY
    AggregateFailureKind.RejectedByPolicy -> AggregatePlaybackFailure.SOURCE_UNAVAILABLE
    AggregateFailureKind.Cancelled -> AggregatePlaybackFailure.SOURCE_UNAVAILABLE
    AggregateFailureKind.Unknown -> AggregatePlaybackFailure.SOURCE_UNAVAILABLE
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
    /**
     * K6.24-A：该后端实际支持的平台集合（用于跨平台 ID 调度）。
     * 为空时回退为单元素集合 [platform]，保持既有单平台后端与旧测试向后兼容。
     */
    val supportedPlatforms: Set<AggregatePlatform> = emptySet(),
) {
    /** 参与候选匹配的有效平台集合。 */
    val effectivePlatforms: Set<AggregatePlatform> get() = supportedPlatforms.ifEmpty { setOf(platform) }
}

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
    /** K6.20：最近一次 429/限流响应声明的 Retry-After 毫秒数（未声明为 null）。 */
    val lastRetryAfterMillis: Long? = null,
    /** K6.29-C2：当前是否有一个半开探测请求正在执行（同一后端最多 1 个在飞）。 */
    val halfOpenInFlight: Boolean = false,
    /** K6.29-C2：上一次放行半开探测的时刻，用于最小探测间隔节流；失败后不清零。 */
    /** 上一次放行半开探测的时刻；-1L 表示从未半开（避免虚拟时钟 t=0 与“从未”混淆）。 */
    val lastHalfOpenAtMs: Long = -1L,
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
    /** K6.27-A2：成功尝试的软时长覆盖率（推算时长/期望时长），供证据定位偏离版本。 */
    val durationCoverage: Double? = null,
    /** K6.28-C1：成功尝试的保守下限硬拒覆盖率，供证据如实输出双口径。 */
    val hardDurationCoverage: Double? = null,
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
    /** K6.24-A：实际命中后端的平台；与请求 platform 可能不同（跨平台 ID 映射）。 */
    val resolvedPlatform: AggregatePlatform = platform,
    /** K6.24-A：该后端实际使用的平台歌曲 ID。 */
    val sourceIdUsed: String = songId,
    /** K6.24-A：仅音频 CDN 必需的 Referer/User-Agent，绝不含 Cookie/Authorization。 */
    val cdnHeaders: Map<String, String> = headers,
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
) {
    /** K6.20：映射到面向统一路由/用户的失败分类。 */
    val playbackFailure: AggregatePlaybackFailure get() = failureKind.toPlaybackFailure()
}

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
        /** K6.24-A：后端实际命中的平台与使用的 ID，供跨平台 ID 调度透出。 */
        val resolvedPlatform: AggregatePlatform? = null,
        val sourceIdUsed: String? = null,
        /** K6.25-B：响应为 chunked/无长度信息，未验证完整曲目长度；竞速中优先级低于已验证线路。 */
        val lengthUnverified: Boolean = false,
        /** K6.26-C：流预检从 Content-Range/Content-Length 读到的服务器真实总字节数，用于纠偏后端 JSON 虚报 size。 */
        val preflightTotalBytes: Long? = null,
        /** K6.27-A1：按质量档参考码率由总字节数推算的播放时长（毫秒）；残曲/试听门禁依据。 */
        val impliedDurationMs: Long? = null,
    /** K6.27-A1：按质量档参考码率推算的软覆盖率；[0.70,0.85) 或 >1.20 软降级。 */
    val durationCoverage: Double? = null,
    /** K6.28-C1：按保守 128k 下限推算的硬拒覆盖率；<0.70 硬拒为 PreviewOnly。 */
    val hardDurationCoverage: Double? = null,
    /** K6.27-A2：时长偏离（非硬拒）标志，竞速中归入 soft winner 层，优先选非 outlier 硬胜者。 */
    val durationOutlier: Boolean = false,
    ) : AggregateBackendOutcome

    data class Failure(
        val kind: AggregateFailureKind,
        val reason: String,
        /** K6.20：限流时上游声明的 Retry-After（毫秒），冷却至少尊重该时长。 */
        val retryAfterMillis: Long? = null,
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
    /** K6.20：用户显式关闭的后端集合；永不参与调度，也不允许健康探测重新启用。 */
    val disabledBackendIds: Set<String> = emptySet(),
    /**
     * K6.24-A：同一逻辑曲目在多平台的 ID 映射（如 `NETEASE to "347230"`、`QQMusic to "0039MnYb0qxYhV"`）。
     * 为空时回退为单元素 `mapOf(platform to songId)`，向后兼容旧调用与旧测试。
     */
    val platformIds: Map<AggregatePlatform, String> = emptyMap(),
    /** K6.24-A：逗号分隔的歌手列表，供后端按元数据匹配或多平台 ID 补搜。 */
    val artists: String = "",
    /** K6.25-B：单次解析总预算（毫秒）；<=0 时使用调度器配置默认值。 */
    val totalBudgetMs: Long = 0L,
) {
    /** 有效平台 ID 映射，保证至少包含请求主平台与 songId。 */
    val effectivePlatformIds: Map<AggregatePlatform, String>
        get() = platformIds.ifEmpty { mapOf(platform to songId) } +
            (if (platform !in platformIds) mapOf(platform to songId) else emptyMap())
}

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
    // K6.28-B2：连续失败满 3 次才冷却；Timeout/Network 基础冷却 12s，避免单曲慢源拖垮整盘。
    val failureCooldownThreshold: Int = 3,
    val cooldownBaseMillis: Long = 12_000L,
    val cooldownMaxMillis: Long = 5 * 60_000L,
    val maxResponseBytes: Int = 512 * 1024,
    val maxJsonDepth: Int = 32,
    val maxRedirects: Int = 3,
    /** K6.25-B：单次解析总预算（毫秒），覆盖全部阶梯竞速与预检，禁止串行尾巴超出预算。 */
    val totalBudgetMs: Long = 8_000L,
    /** K6.25-B：首批未出胜者时等待多久启动第二批并发（毫秒）。 */
    val staggerDelayMs: Long = 2_000L,
    /** K6.25-B：第二批补位的最大并发数（与首批合计受 maxTotalConcurrent 约束）。 */
    val maxTotalConcurrent: Int = 5,
    /** K6.25-B：单次预检超时（毫秒），计入总预算。 */
    val preflightTimeoutMs: Long = 2_500L,
    /** K6.29-C2：冷却未到期时两次半开探测的最小间隔（毫秒），避免故障上游被反复硬闯。 */
    val halfOpenMinIntervalMs: Long = 8_000L,
    /**
     * K6.29-D-3：同质量档「最近胜出降权」窗口（毫秒）；>0 时刚胜出的非降级后端在窗口内
     * 排到其它健康候选（含降级候选）之后，让同档多源轮换承接请求、避免单源长期独占与单点限流。
     * 0 表示关闭（默认，保持既有确定性排序与单测语义）。
     */
    val recentWinnerSpreadWindowMs: Long = 0L,
)
