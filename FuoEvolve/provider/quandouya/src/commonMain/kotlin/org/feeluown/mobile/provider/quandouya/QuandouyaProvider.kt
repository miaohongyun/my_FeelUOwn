package org.feeluown.mobile.provider.quandouya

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
 * K6.19 全豆要（Quandouya）聚合音源 FuoEvolve 适配器。
 *
 * 与历史 `qdy-opengameart`（OpenGameArt 开放曲库替代）是完全不同的 Provider ID。
 * 本适配器接入全豆要来源链中经审计、无内嵌凭据、HTTPS、可核实完整曲目的部分；
 * SVIP/汽水 VIP、硬编码凭据、明文 HTTP 与 30 秒试听路径全部隔离。
 * 独立于星澜适配器实现，二者共用底层统一调度器与安全策略，但不共享后端清单，
 * 便于单独定位故障；不加入默认启用集合。
 */
class QuandouyaProvider(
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
    private val backendExecutor = QuandouyaSourceChain.Executor(dependencies.http.client)
    val scheduler = AggregateBackendScheduler(
        specs = QuandouyaSourceChain.ENABLED_BACKENDS,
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
        val failure = outcomes.firstNotNullOfOrNull { it.failureKind }?.let {
            ProviderFailure(
                kind = ProviderFailureKind.Network,
                providerId = ID,
                technicalMessage = "全豆要搜索：${outcomes.firstOrNull { o -> o.failureKind != null }?.reason}",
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

    /** 供桌面真实网络验证与诊断读取完整来源链轨迹。 */
    suspend fun resolveDetailed(
        track: MusicTrack,
        qualityPolicy: String,
        allowedBackendIds: Set<String> = emptySet(),
    ): AggregateResolutionResult {
        val identifier = (track.providerId ?: track.id).removePrefix("$ID:")
        val parts = identifier.split(':', limit = 2)
        val platform = AggregatePlatform.fromId(parts.getOrNull(0).orEmpty()) ?: return AggregateResolutionResult.Failure(
            AggregateResolutionFailure(
                sourceId = ID,
                platform = AggregatePlatform.Netease,
                songId = track.id,
                requestedQuality = qualityPolicy,
                failureKind = AggregateFailureKind.UnsupportedPlatform,
                message = "无法识别平台身份：$identifier",
                attempts = emptyList(),
            ),
        )
        val songId = parts.getOrNull(1).orEmpty()
        if (songId.isBlank()) return AggregateResolutionResult.Failure(
            AggregateResolutionFailure(
                sourceId = ID,
                platform = platform,
                songId = track.id,
                requestedQuality = qualityPolicy,
                failureKind = AggregateFailureKind.EmptyResult,
                message = "缺少平台歌曲 ID",
                attempts = emptyList(),
            ),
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

    companion object {
        const val ID = QuandouyaSourceChain.SOURCE_ID
        const val NAME = "全豆要 Quandouya（合规聚合）"
        val INFO = ProviderInfo(
            providerId = ID,
            providerName = NAME,
            supportedLoginModes = emptySet(),
        )
        val CAPABILITIES = ProviderCapabilities(providerId = ID, providerName = NAME)
    }
}

object QuandouyaProviderFactory : KotlinProviderFactory {
    override val providerId: String = QuandouyaProvider.ID
    override val info: ProviderInfo = QuandouyaProvider.INFO

    override fun create(dependencies: ProviderRuntimeDependencies): KotlinMusicProvider =
        QuandouyaProvider(dependencies.credentials, dependencies)
}
