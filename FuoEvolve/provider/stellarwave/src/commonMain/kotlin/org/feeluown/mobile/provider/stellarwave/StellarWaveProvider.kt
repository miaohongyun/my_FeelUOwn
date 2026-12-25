package org.feeluown.mobile.provider.stellarwave

import kotlin.concurrent.Volatile
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.feeluown.mobile.AudioQualityEvidence
import org.feeluown.mobile.BackendExcludingPlaybackProvider
import org.feeluown.mobile.AudioQualityProfile
import org.feeluown.mobile.AudioQualityTier
import org.feeluown.mobile.LibraryTrackIdentityResolver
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
import org.feeluown.mobile.provider.core.aggregate.ChineseAggregateBackendPool
import org.feeluown.mobile.provider.core.aggregate.AggregateFailureKind
import org.feeluown.mobile.provider.core.aggregate.AggregatePlatform
import org.feeluown.mobile.provider.core.aggregate.AggregatePlatformSearch
import org.feeluown.mobile.provider.core.aggregate.AggregateQualityEvidenceLevel
import org.feeluown.mobile.provider.core.aggregate.AggregateResolveRequest
import org.feeluown.mobile.provider.core.aggregate.AggregateResolutionResult
import org.feeluown.mobile.provider.core.aggregate.AggregateSchedulerConfig
import org.feeluown.mobile.provider.core.aggregate.AggregateSongHit
import org.feeluown.mobile.provider.core.aggregate.KtorStreamPreflightProbe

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
), BackendExcludingPlaybackProvider {
    private val searchClient = AggregatePlatformSearch(dependencies.http.client, schedulerConfig)
    // K6.24-C：搜索命中的逻辑曲目 → 多平台 ID 映射缓存（keyed by 稳定 track.id），
    // 解析时优先读缓存，cold start / 歌单冷启动 miss 时用 title+artists 快速补搜。
    private val platformIdsCacheMutex = Mutex()
    private val platformIdsCache = LinkedHashMap<String, Map<AggregatePlatform, String>>()
    // K6.24-A：统一中文后端池（gdstudio/vkeys/巡回寺/北雷镇/星海），由单一主源承载。
    private val backendExecutor = ChineseAggregateBackendPool.Executor(dependencies.http.client)
    // K6.24-C：流预检作为竞速胜出条件；只带清洗后的 CDN 头与 Range，不下载整曲。
    private val preflightProbe = KtorStreamPreflightProbe(dependencies.http.client.config { followRedirects = false })
    val scheduler = AggregateBackendScheduler(
        specs = ChineseAggregateBackendPool.UNIFIED_BACKEND_SPECS,
        config = schedulerConfig,
        executor = backendExecutor::execute,
        preflight = preflightProbe,
    )

    override suspend fun search(keyword: String): ProviderSearchResults {
        val outcomes = searchClient.search(keyword)
        val hits = outcomes.flatMap { it.hits }
        cachePlatformIds(hits)
        val tracks = hits.map { hit ->
            track(
                identifier = hit.identity,
                title = hit.title,
                artists = hit.artist,
                album = hit.album,
                coverUrl = hit.coverUrl,
                durationMs = hit.durationMs,
            )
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
                technicalMessage = "在线音乐搜索：${outcomes.firstOrNull { it.failureKind != null }?.reason}",
            )
        }
        return ProviderSearchResults(tracks = tracks, failure = failure)
    }

    override suspend fun resolve(track: MusicTrack, qualityPolicy: String): PlaybackPayload? =
        resolveWithExcludedBackends(track, qualityPolicy, emptySet())

    override suspend fun resolveWithExcludedBackends(
        track: MusicTrack,
        qualityPolicy: String,
        excludedBackendKeys: Set<String>,
    ): PlaybackPayload? {
        val result = resolveDetailed(
            track = track,
            qualityPolicy = qualityPolicy,
            excludedBackendIds = excludedBackendKeys,
        )
        return (result as? AggregateResolutionResult.Success)?.let { success ->
            val audio = success.audio
            val provenLevel = audio.quality.evidenceLevel.rank >= AggregateQualityEvidenceLevel.DecodeVerified.rank
            PlaybackPayload(
                url = audio.url,
                title = track.title,
                artists = track.artists,
                album = track.album,
                source = ID,
                headers = audio.cdnHeaders.ifEmpty { audio.headers },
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
                backendId = audio.backendId,
                upstreamKey = audio.upstreamKey,
                lineAttemptKey = "$ID:${audio.backendId}:${++lineAttemptSequence}",
            )
        }
    }

    @Volatile
    private var lineAttemptSequence: Long = 0L

    /**
     * K6.24-C：把同一逻辑录音在各平台搜到的 ID 汇总为 [platformIds] 映射，
     * 以稳定 track.id 为键缓存，供解析时跨平台直解（网易 ID 给 gdstudio、QQ mid 给 vkeys 等）。
     * 使用与 [LibraryTrackIdentityResolver] 一致的录音键，避免把 Live/伴奏/翻唱混并。
     */
    private suspend fun cachePlatformIds(hits: List<AggregateSongHit>) {
        if (hits.isEmpty()) return
        val byRecording = hits.groupBy {
            LibraryTrackIdentityResolver.recordingKeyFor(it.title, it.artist, it.album)
        }
        platformIdsCacheMutex.withLock {
            byRecording.values.forEach { group ->
                val mapping = group.associate { it.platform to it.songId }
                group.forEach { hit -> platformIdsCache[hit.identity] = mapping }
            }
            // 有界缓存，避免长会话无限增长。
            if (platformIdsCache.size > 2_000) {
                val excess = platformIdsCache.size - 1_000
                val iterator = platformIdsCache.keys.iterator()
                repeat(excess) {
                    if (iterator.hasNext()) {
                        iterator.next()
                        iterator.remove()
                    }
                }
            }
        }
    }

    /** 供桌面真实网络验证与诊断读取完整后端轨迹（含失败分类、健康与质量证据）。 */
    suspend fun resolveDetailed(
        track: MusicTrack,
        qualityPolicy: String,
        allowedBackendIds: Set<String> = emptySet(),
        excludedBackendIds: Set<String> = emptySet(),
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
        // K6.24-C：优先读搜索缓存的跨平台 ID；刷新 App / 歌单冷启动 cache miss 时
        // 用 title+artists 在 ≤2s 预算内快速补搜对应平台 ID，保证解析路由不锁死单一平台。
        val cachedIds = platformIdsCacheMutex.withLock { platformIdsCache[identifier] }
        val platformIds = cachedIds ?: recoverPlatformIds(track)
        return scheduler.resolve(
            AggregateResolveRequest(
                sourceId = ID,
                platform = platform,
                songId = songId,
                requestedQuality = qualityPolicy,
                title = track.title,
                artist = track.artists,
                artists = track.artists,
                durationMs = track.durationMs,
                platformIds = platformIds,
                allowedBackendIds = allowedBackendIds,
                disabledBackendIds = excludedBackendIds,
            ),
        )
    }

    /** 缓存未命中时的 ≤2s 快速补搜，返回同曲多平台 ID 映射。 */
    private suspend fun recoverPlatformIds(track: MusicTrack): Map<AggregatePlatform, String> {
        val query = listOf(track.title, track.artists).filter { it.isNotBlank() }.joinToString(" ")
        if (query.isBlank()) return emptyMap()
        val outcomes = withTimeoutOrNull(2_000L) { searchClient.search(query, limit = 10) } ?: return emptyMap()
        val hits = outcomes.flatMap { it.hits }
        cachePlatformIds(hits)
        val key = LibraryTrackIdentityResolver.recordingKeyFor(track.title, track.artists, track.album)
        return hits.filter {
            LibraryTrackIdentityResolver.recordingKeyFor(it.title, it.artist, it.album) == key
        }.associate { it.platform to it.songId }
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
        // K6.24-B：普通用户可见名称，去除「星澜 / 合规聚合」等内部术语。
        const val NAME = "在线音乐"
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
