package org.feeluown.mobile

import kotlinx.serialization.Serializable

@Serializable
enum class AudioQualityPolicy(
    val label: String,
    val policy: String,
) {
    Highest("最高可用", ">>>"),
    High("高音质", "hq<>"),
    Standard("标准音质", "sq<>"),
    Low("省流量", "lq<>"),
}

/**
 * K6.29-A1：跨源解析失败的粗分类，供播放层区分「歌曲本身无完整音源」与「源侧暂时不可用」。
 *
 * 不依赖 provider:runtime 具体实现，message 只放脱敏中文原因，绝不拼接完整音频 URL 或签名参数。
 */
enum class PlaybackSourceFailureKind {
    /** 明确全池无完整可用音源（空结果、试听拒绝、无该平台支持）：可快速推进队列下一首。 */
    NO_SOURCE,
    /** 网络/超时/源暂时冷却：源侧故障而非歌曲不存在，允许排除失败后端后有限同曲换线。 */
    SOURCE_TRANSIENT,
    /** 明确被上游限流：不应伪装成无源连跳烧光歌单，也不应显示假「版权受限」。 */
    RATE_LIMITED,
    /** 用户主动关闭了该来源（尊重用户选择，不自动偷偷重开）。 */
    USER_DISABLED_SOURCE,
}

/**
 * K6.29-A1：带明确来源失败类别的解析异常，避免把聚合 Timeout/Network 塌缩成裸 null 后一律归 NO_SOURCE。
 */
class PlaybackSourceResolveException(
    val reasonKind: PlaybackSourceFailureKind,
    val retryAfterMs: Long? = null,
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

@Serializable
enum class UnavailablePlaybackPolicy(
    val label: String,
) {
    SmartReplace("智能替换"),
    Skip("跳过"),
}

@Serializable
enum class RepeatMode(
    val label: String,
) {
    OFF("不循环"),
    QUEUE("全部循环"),
    SINGLE("单曲循环"),
}

@Serializable
data class SmartReplacementSelection(
    val replacementId: String,
    val replacementTitle: String,
    val replacementArtists: String,
    val replacementAlbum: String = "",
    val replacementSource: String,
    val replacementProviderName: String? = null,
    val replacementCoverUrl: String? = null,
    val replacementDurationMs: Long? = null,
    val replacementScore: Double = 0.0,
)

/**
 * K6.25-B 新装零配置 Wi-Fi 默认音质策略：高音质（320k 优先）而非「最高可用（FLAC）」。
 *
 * 统一后端池对 flac 档存在虚报与假魔数风险，而 320k 覆盖更稳定、起播更快；
 * 已由用户持久化显式选过音质的老用户不受默认值变更影响。
 */
val DEFAULT_WIFI_AUDIO_QUALITY_POLICY = AudioQualityPolicy.High
/**
 * K6.22-J（12.2）移动网络默认音质：使用高音质（约 320k 上限）而非「最高可用」，
 * 避免新安装用户在移动数据下默认拉取无损 FLAC 造成不可预期的大流量消耗。
 * 已由用户持久化选择的移动网络音质不会被重置覆盖。
 */
val DEFAULT_CELLULAR_AUDIO_QUALITY_POLICY = AudioQualityPolicy.High
val DEFAULT_UNAVAILABLE_PLAYBACK_POLICY = UnavailablePlaybackPolicy.SmartReplace
const val DEFAULT_SMART_REPLACEMENT_MIN_SCORE = 0.55
const val DEFAULT_PAUSE_ON_OTHER_APP_PLAYBACK = true
const val SLEEP_TIMER_MIN_MINUTES = 1
const val SLEEP_TIMER_MAX_MINUTES = 1_440
val SLEEP_TIMER_PRESET_MINUTES = listOf(15, 30, 45, 60, 90, 120)

data class PlaybackPart(
    val id: String,
    val title: String,
    val durationMs: Long? = null,
)

data class PlaybackPayload(
    val url: String,
    val title: String,
    val artists: String,
    val album: String,
    val source: String,
    /** K6.10：URL 已由受控网络层逐跳校验重定向并固定最终地址，播放器不得再自行跟随未校验重定向。 */
    val urlResolvedByControlledNetwork: Boolean = false,
    val headers: Map<String, String> = emptyMap(),
    val coverUrl: String? = null,
    val durationMs: Long? = null,
    val lyrics: String? = null,
    val audioQuality: String? = null,
    /**
     * Structured quality information for the resolved stream.
     *
     * [audioQuality] stays as the provider's raw label for backward compatibility; this field is
     * what Android and Windows both use to render the same tier/technical summary.
     */
    val qualityProfile: AudioQualityProfile? = null,
    val providerName: String? = null,
    val isSmartReplacement: Boolean = false,
    val originalId: String? = null,
    val originalTitle: String? = null,
    val originalArtists: String? = null,
    val originalAlbum: String? = null,
    val originalSource: String? = null,
    val originalProviderName: String? = null,
    val originalCoverUrl: String? = null,
    val replacementId: String? = null,
    val replacementTitle: String? = null,
    val replacementArtists: String? = null,
    val replacementAlbum: String? = null,
    val replacementSource: String? = null,
    val replacementProviderName: String? = null,
    val replacementCoverUrl: String? = null,
    val replacementStrategy: String? = null,
    val replacementScore: Double? = null,
    val parts: List<PlaybackPart> = emptyList(),
    val currentPartIndex: Int = -1,
    /** K6.24-E：具体聚合后端 ID（非聚合源可为 null），用于线路级冷却与换线排除。 */
    val backendId: String? = null,
    /** K6.24-E：底层上游标识，便于按 upstream 冷却而非误伤整个 Provider。 */
    val upstreamKey: String? = null,
    /** K6.24-E：本次线路实例唯一键，用于匹配过期错误回调与隔离播放器缓存。 */
    val lineAttemptKey: String? = null,
    /** K6.24-E：断点续播起播位置（毫秒）；null 或 <=0 表示从头播放。 */
    val startPositionMs: Long? = null,
)

/**
 * K6.24-E：支持按聚合 backendId 排除失败线路的 Provider 能力接口。
 * 由主中文聚合 Provider 实现；组合根通过能力类型判断调用，不耦合具体 Provider 模块。
 */
interface BackendExcludingPlaybackProvider {
    suspend fun resolveWithExcludedBackends(
        track: MusicTrack,
        qualityPolicy: String,
        excludedBackendKeys: Set<String>,
    ): PlaybackPayload?
}

/**
 * K6.25-B：原生中文平台曲目解析失败时，直接用其已知平台 ID 走主聚合后端池的兜底能力。
 *
 * 与 [BackendExcludingPlaybackProvider] 一样定义在公开契约层，由主聚合 Provider 实现，
 * 避免 `:feature:playback` 直接依赖具体 Provider 模块；不重搜关键词、不虚构平台 ID。
 */
interface ChineseBackendFallbackResolver {
    suspend fun resolveUsingAggregatePool(
        track: MusicTrack,
        excludedBackendKeys: Set<String>,
        qualityPolicy: String,
        startPositionMs: Long = 0L,
        budgetMs: Long = 0L,
    ): PlaybackPayload?
}

enum class PlayerStatus {
    Idle,
    Loading,
    Playing,
    Paused,
    Error,
    Ended,
}

enum class SleepTimerMode {
    Off,
    Duration,
    EndOfTrack,
}

data class SleepTimerState(
    val mode: SleepTimerMode = SleepTimerMode.Off,
    val deadlineMs: Long? = null,
    val targetTrackId: String? = null,
    val remainingMs: Long? = null,
)

enum class TrackChangeDirection {
    Next,
    Previous,
}

enum class PlayMode {
    ListLoop,
    SingleLoop,
}

enum class AudioDecoderType {
    Hardware,
    Software,
}

data class AudioDecoderInfo(
    val type: AudioDecoderType,
    val name: String,
)

data class AudioFormatInfo(
    val format: String? = null,
    val codec: String? = null,
    val averageBitrate: Long? = null,
    val peakBitrate: Long? = null,
    /** 解码后的采样率，来自平台解码器或容器头。 */
    val sampleRateHz: Int? = null,
    /** 声道数。 */
    val channelCount: Int? = null,
    /** 位深；只有容器/解码器明确给出时才填写，不猜测。 */
    val bitsPerSample: Int? = null,
) {
    /** 把播放器回报的格式参数转成统一音质模型。 */
    fun toQualityProfile(
        tier: AudioQualityTier? = null,
        isLossless: Boolean = false,
        evidence: AudioQualityEvidence = AudioQualityEvidence.PlaybackEngine,
    ): AudioQualityProfile = AudioQualityProfile.of(
        tier = tier ?: AudioQualityTier.fromBitrateKbps(
            (averageBitrate ?: peakBitrate)?.let { (it / 1_000).toInt() },
        ),
        codec = codec,
        container = format,
        bitrateKbps = (averageBitrate ?: peakBitrate)?.let { (it / 1_000).toInt() },
        sampleRateHz = sampleRateHz,
        bitsPerSample = bitsPerSample,
        channels = channelCount,
        isLossless = isLossless,
        evidence = evidence,
    )
}
