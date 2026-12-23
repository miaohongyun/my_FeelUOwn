package org.feeluown.mobile.provider.publicweb

import org.feeluown.mobile.AudioQualityEvidence
import org.feeluown.mobile.AudioQualityProfile
import org.feeluown.mobile.AudioQualityTier
import org.feeluown.mobile.MusicTrack
import org.feeluown.mobile.PlaybackPayload
import org.feeluown.mobile.ProviderCapabilities
import org.feeluown.mobile.ProviderFailure
import org.feeluown.mobile.ProviderFailureKind
import org.feeluown.mobile.ProviderInfo
import org.feeluown.mobile.ProviderSearchResults
import org.feeluown.mobile.provider.core.BaseKotlinProvider
import org.feeluown.mobile.provider.core.KotlinMusicProvider
import org.feeluown.mobile.provider.core.KotlinProviderFactory
import org.feeluown.mobile.provider.core.ProviderCredentialStore
import org.feeluown.mobile.provider.core.ProviderRuntimeDependencies
import org.feeluown.mobile.provider.core.aggregate.AggregateBackendScheduler
import org.feeluown.mobile.provider.core.aggregate.AggregateFailureKind
import org.feeluown.mobile.provider.core.aggregate.AggregatePlatform
import org.feeluown.mobile.provider.core.aggregate.AggregatePlatformSearch
import org.feeluown.mobile.provider.core.aggregate.AggregateQualityEvidenceLevel
import org.feeluown.mobile.provider.core.aggregate.AggregateResolveRequest
import org.feeluown.mobile.provider.core.aggregate.AggregateResolutionFailure
import org.feeluown.mobile.provider.core.aggregate.AggregateResolutionResult
import org.feeluown.mobile.provider.core.aggregate.AggregateSchedulerConfig

/**
 * K6.20 公开网络音源（PublicWeb）合规聚合适配器。
 *
 * 与 K6.19 的 `stellarwave-aggregate` / `quandouya-aggregate` 是不同 Provider ID：
 * 本适配器只接入 K6.20 新审计出的、底层上游与二者不同的后端（xunhuisi / bileizhen / xinghai），
 * 与既有来源共享 `AggregatePlatformSearch` 四平台公开搜索接口。
 *
 * 边界：
 * - 公开使用条款均未核实，属于 B 类来源：只注册、不默认启用，不进入 DEFAULT_ENABLED_PROVIDER_IDS；
 * - 搜索与播放解析分开评价，搜索成功不代表可播放；
 * - 质量仅按接口声明记录，不把 flac 声明写成真实无损证据。
 */
class PublicWebProvider(
    providerCredentials: ProviderCredentialStore,
    dependencies: ProviderRuntimeDependencies,
    private val schedulerConfig: AggregateSchedulerConfig = AggregateSchedulerConfig(),
) : BaseKotlinProvider(
    http = dependencies.http,
    credentials = providerCredentials,
    id = ID,
    name = NAME,
    info = INFO,
    capabilities = CAPABILITIES,
    features = emptyList(),
) {
    private val searchClient = AggregatePlatformSearch(dependencies.http.client, schedulerConfig)
    private val backendExecutor = PublicWebBackends.Executor(dependencies.http.client)
    val scheduler = AggregateBackendScheduler(
        specs = PublicWebBackends.ENABLED_BACKENDS,
        config = schedulerConfig,
        executor = backendExecutor::execute,
    )

    override suspend fun search(keyword: String): ProviderSearchResults {
        val outcomes = searchClient.search(keyword)
        val tracks = outcomes.flatMap { outcome ->
            outcome.hits.map { hit ->
                track(
                    identifier = hit.identity,
                    title = hit.title,
                    artists = hit.artist,
                    album = hit.album,
                    coverUrl = hit.coverUrl,
                    durationMs = hit.durationMs,
                )
            }
        }
        val failure = outcomes.firstNotNullOfOrNull { it.failureKind }?.let { kind ->
            ProviderFailure(
                kind = when (kind) {
                    AggregateFailureKind.RejectedByPolicy -> ProviderFailureKind.Network
                    AggregateFailureKind.ParseError -> ProviderFailureKind.UpstreamContractChanged
                    AggregateFailureKind.RateLimited -> ProviderFailureKind.RateLimited
                    else -> ProviderFailureKind.Network
                },
                providerId = ID,
                technicalMessage = "公开网络音源搜索：${outcomes.firstOrNull { it.failureKind != null }?.reason}",
            )
        }
        return ProviderSearchResults(tracks = tracks, failure = failure)
    }

    override suspend fun resolve(track: MusicTrack, qualityPolicy: String): PlaybackPayload? {
        val result = resolveDetailed(track, qualityPolicy)
        return (result as? AggregateResolutionResult.Success)?.let { success ->
            val audio = success.audio
            val provenLevel = audio.quality.evidenceLevel.rank >= AggregateQualityEvidenceLevel.DecodeVerified.rank
            PlaybackPayload(
                url = audio.url,
                title = track.title,
                artists = track.artists,
                album = track.album,
                source = ID,
                headers = audio.headers,
                coverUrl = track.coverUrl,
                durationMs = track.durationMs,
                audioQuality = audio.quality.declaredQuality,
                qualityProfile = AudioQualityProfile.of(
                    tier = if (provenLevel) AudioQualityTier.fromBitrateKbps(audio.quality.declaredBitrateKbps) else null,
                    bitrateKbps = audio.quality.declaredBitrateKbps,
                    isLossless = false,
                    evidence = AudioQualityEvidence.ProviderDeclared,
                    rawLabel = audio.quality.declaredQuality,
                ),
                providerName = NAME,
            )
        }
    }

    /** 供桌面真实网络验证与诊断读取完整后端轨迹（含失败分类、健康与质量证据）。 */
    suspend fun resolveDetailed(
        track: MusicTrack,
        qualityPolicy: String,
        allowedBackendIds: Set<String> = emptySet(),
        disabledBackendIds: Set<String> = emptySet(),
    ): AggregateResolutionResult {
        val identifier = (track.providerId ?: track.id).removePrefix("$ID:")
        val parts = identifier.split(':', limit = 2)
        val platform = AggregatePlatform.fromId(parts.getOrNull(0).orEmpty()) ?: return failedResult(
            track, qualityPolicy, AggregateFailureKind.UnsupportedPlatform, "无法识别平台身份：$identifier",
        )
        val songId = parts.getOrNull(1).orEmpty()
        if (songId.isBlank()) return failedResult(
            track, qualityPolicy, AggregateFailureKind.EmptyResult, "缺少平台歌曲 ID",
        )
        return scheduler.resolve(
            AggregateResolveRequest(
                sourceId = ID,
                platform = platform,
                songId = songId,
                requestedQuality = qualityPolicy,
                title = track.title,
                artist = track.artists,
                durationMs = track.durationMs,
                allowedBackendIds = allowedBackendIds,
                disabledBackendIds = disabledBackendIds,
            ),
        )
    }

    private fun failedResult(
        track: MusicTrack,
        qualityPolicy: String,
        kind: AggregateFailureKind,
        message: String,
    ): AggregateResolutionResult = AggregateResolutionResult.Failure(
        AggregateResolutionFailure(
            sourceId = ID,
            platform = AggregatePlatform.Netease,
            songId = track.id,
            requestedQuality = qualityPolicy,
            failureKind = kind,
            message = message,
            attempts = emptyList(),
        ),
    )

    companion object {
        const val ID = PublicWebBackends.SOURCE_ID
        const val NAME = "公开网络音源（合规聚合）"
        val INFO = ProviderInfo(
            providerId = ID,
            providerName = NAME,
            supportedLoginModes = emptySet(),
        )
        val CAPABILITIES = ProviderCapabilities(providerId = ID, providerName = NAME)
    }
}

object PublicWebProviderFactory : KotlinProviderFactory {
    override val providerId: String = PublicWebProvider.ID
    override val info: ProviderInfo = PublicWebProvider.INFO

    override fun create(dependencies: ProviderRuntimeDependencies): KotlinMusicProvider =
        PublicWebProvider(dependencies.credentials, dependencies)
}
