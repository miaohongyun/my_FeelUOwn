package org.feeluown.mobile.provider.stellarwave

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
import org.feeluown.mobile.provider.core.aggregate.AggregateResolutionResult
import org.feeluown.mobile.provider.core.aggregate.AggregateSchedulerConfig

/**
 * K6.19 星澜（StellarWave）聚合音源 FuoEvolve 适配器。
 *
 * 与历史 `stellarwave-independent`（ccMixter 开放曲库替代）是完全不同的 Provider ID：
 * 本适配器接入星澜聚合源中经审计、无内嵌凭据、HTTPS、可核实完整曲目的部分。
 * 搜索与播放解析分开评价：搜索走四平台公开接口，播放解析走独立后端调度器。
 * 未接入用户关闭来源的自动启用逻辑；本 Provider 不在默认启用集合中。
 */
class StellarWaveProvider(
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
    private val backendExecutor = StellarWaveBackends.Executor(dependencies.http.client)
    val scheduler = AggregateBackendScheduler(
        specs = StellarWaveBackends.ENABLED_BACKENDS,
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
                technicalMessage = "星澜搜索：${outcomes.firstOrNull { it.failureKind != null }?.reason}",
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
            ),
        )
    }

    private fun failedResult(
        track: MusicTrack,
        qualityPolicy: String,
        kind: AggregateFailureKind,
        message: String,
    ): AggregateResolutionResult = AggregateResolutionResult.Failure(
        org.feeluown.mobile.provider.core.aggregate.AggregateResolutionFailure(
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
        const val ID = StellarWaveBackends.SOURCE_ID
        const val NAME = "星澜 StellarWave（合规聚合）"
        val INFO = ProviderInfo(
            providerId = ID,
            providerName = NAME,
            supportedLoginModes = emptySet(),
        )
        val CAPABILITIES = ProviderCapabilities(providerId = ID, providerName = NAME)
    }
}

object StellarWaveProviderFactory : KotlinProviderFactory {
    override val providerId: String = StellarWaveProvider.ID
    override val info: ProviderInfo = StellarWaveProvider.INFO

    override fun create(dependencies: ProviderRuntimeDependencies): KotlinMusicProvider =
        StellarWaveProvider(dependencies.credentials, dependencies)
}
