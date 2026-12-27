package org.feeluown.mobile.provider.stellarwave

import kotlin.concurrent.Volatile
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.feeluown.mobile.AudioQualityEvidence
import org.feeluown.mobile.BackendExcludingPlaybackProvider
import org.feeluown.mobile.ChineseBackendFallbackResolver
import org.feeluown.mobile.AudioQualityProfile
import org.feeluown.mobile.AudioQualityTier
import org.feeluown.mobile.CatalogTextNormalizer
import org.feeluown.mobile.LibraryTrackIdentityResolver
import org.feeluown.mobile.MusicTrack
import org.feeluown.mobile.PlaybackPayload
import org.feeluown.mobile.ProviderCapabilities
import org.feeluown.mobile.ProviderFailure
import org.feeluown.mobile.ProviderFailureKind
import org.feeluown.mobile.ProviderInfo
import org.feeluown.mobile.ProviderSearchResults
import org.feeluown.mobile.SongVersionKind
import org.feeluown.mobile.SongVersionMatcher
import org.feeluown.mobile.TrackIdentityAnchor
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
import org.feeluown.mobile.provider.core.aggregate.AggregateSongHit
import org.feeluown.mobile.provider.core.aggregate.ChineseAggregateBackendPool
import org.feeluown.mobile.provider.core.aggregate.KtorStreamPreflightProbe
import org.feeluown.mobile.provider.core.network.ProviderCachePolicies

/**
 * K6.19 / K6.24 / K6.25 星澜（StellarWave）聚合音源 FuoEvolve 适配器。
 *
 * 与历史 `stellarwave-independent`（ccMixter 开放曲库替代）是完全不同的 Provider ID：
 * 本适配器接入星澜聚合源中经审计、无内嵌凭据、HTTPS、可核实完整曲目的部分。
 * 搜索与播放解析分开评价：搜索走四平台公开接口，播放解析走独立后端调度器。
 * K6.25-A：搜索按身份锚点评分排序、跨平台 ID 经绑定门禁入库，翻唱不占用原唱平台 ID。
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
), BackendExcludingPlaybackProvider, ChineseBackendFallbackResolver {
    private val searchClient = AggregatePlatformSearch(dependencies.http.client, schedulerConfig)
    // K6.24-C：搜索命中的逻辑曲目 → 多平台 ID 映射缓存（keyed by 稳定 track.id），
    // 解析时优先读缓存，cold start / 歌单冷启动 miss 时用 title+artists 快速补搜。
    private val platformIdsCacheMutex = Mutex()
    private val platformIdsCache = LinkedHashMap<String, Map<AggregatePlatform, String>>()
    // K6.24-A：统一中文后端池（gdstudio/vkeys/巡回寺/北雷镇/星海），由单一主源承载。
    private val backendExecutor = ChineseAggregateBackendPool.Executor(dependencies.http.client)
    // K6.24-C：流预检作为竞速胜出条件；只带清洗后的 CDN 头与 Range，不下载整曲。
    private val preflightProbe = KtorStreamPreflightProbe(dependencies.http.client.config { followRedirects = false })
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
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
        val anchor = TrackIdentityAnchor.fromQuery(keyword)
        val rankedHits = rankSearchHits(hits, anchor)
        val tracks = rankedHits.map { hit ->
            val cleanTitle = SongVersionMatcher.stripOriginalArtistAnnotation(hit.title).trim()
                .ifBlank { hit.title }
            val versionTag = versionTagOf(hit.title, hit.artist, hit.album)
            val mapped = track(
                identifier = hit.identity,
                title = cleanTitle,
                artists = hit.artist,
                album = hit.album,
                coverUrl = hit.coverUrl,
                durationMs = hit.durationMs,
            )
            if (versionTag != null) mapped.copy(providerTags = mapped.providerTags + versionTag) else mapped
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
    ): PlaybackPayload? = toPlaybackPayload(
        track = track,
        result = resolveDetailed(
            track = track,
            qualityPolicy = qualityPolicy,
            excludedBackendIds = excludedBackendKeys,
        ),
    )

    /**
     * K6.25-B：原生网易/QQ 曲目解析失败时，直接用已知平台 ID 走主聚合后端池（不重搜关键词）。
     * 只把该曲目自身平台的 ID 交给后端池，绝不拿其他平台 ID 冒充。
     */
    suspend fun resolveFromKnownPlatformIds(
        track: MusicTrack,
        platform: AggregatePlatform,
        songId: String,
        qualityPolicy: String,
        excludedBackendKeys: Set<String> = emptySet(),
        totalBudgetMs: Long = 0L,
    ): PlaybackPayload? {
        if (songId.isBlank()) return null
        val result = scheduler.resolve(
            AggregateResolveRequest(
                sourceId = ID,
                platform = platform,
                songId = songId,
                requestedQuality = qualityPolicy,
                title = track.originalTitle ?: track.title,
                artist = track.originalArtists ?: track.artists,
                artists = track.originalArtists ?: track.artists,
                durationMs = track.durationMs,
                platformIds = mapOf(platform to songId),
                disabledBackendIds = excludedBackendKeys,
                totalBudgetMs = totalBudgetMs,
            ),
        )
        return toPlaybackPayload(track, result)
    }

    /**
     * K6.25-B：实现 [ChineseBackendFallbackResolver]。
     *
     * 从原生网易 `netease:<songId>` / QQ `qqmusic:<songmid>` 或聚合自身
     * `<platform.id>:<songId>` 中提取已知平台 ID，直接交给统一后端池解析；
     * 只有确实拿不到任何平台 ID 时才做带歌手词的轻量补搜（绝不重跑关键词公开搜索）。
     */
    override suspend fun resolveUsingAggregatePool(
        track: MusicTrack,
        excludedBackendKeys: Set<String>,
        qualityPolicy: String,
        startPositionMs: Long,
        budgetMs: Long,
    ): PlaybackPayload? {
        val rawIdentifier = (track.providerId ?: track.id).removePrefix("$ID:")
        val known = knownPlatformId(track)
        val cached = platformIdsCacheMutex.withLock { platformIdsCache[rawIdentifier] }.orEmpty()
        val platformIds = LinkedHashMap<AggregatePlatform, String>()
        if (known != null) platformIds[known.first] = known.second
        cached.forEach { (platform, songId) ->
            if (platform !in platformIds) platformIds[platform] = songId
        }
        if (platformIds.isEmpty()) {
            recoverPlatformIds(track).forEach { (platform, songId) ->
                if (platform !in platformIds) platformIds[platform] = songId
            }
        }
        val primary = known ?: platformIds.entries.firstOrNull()?.let { it.key to it.value } ?: return null
        val result = scheduler.resolve(
            AggregateResolveRequest(
                sourceId = ID,
                platform = primary.first,
                songId = primary.second,
                requestedQuality = qualityPolicy,
                title = track.originalTitle ?: track.title,
                artist = track.originalArtists ?: track.artists,
                artists = track.originalArtists ?: track.artists,
                durationMs = track.durationMs,
                platformIds = platformIds,
                disabledBackendIds = excludedBackendKeys,
                totalBudgetMs = budgetMs,
            ),
        )
        return toPlaybackPayload(track, result)?.copy(
            startPositionMs = startPositionMs.takeIf { it > 0L },
        )
    }

    /** 从原生中文平台曲目 ID 提取确定的平台与歌曲 ID；不猜测、不伪造。 */
    private fun knownPlatformId(track: MusicTrack): Pair<AggregatePlatform, String>? {
        val identifier = (track.providerId ?: track.id)
        val (provider, songId) = when {
            identifier.startsWith("netease:") -> AggregatePlatform.Netease to identifier.removePrefix("netease:")
            identifier.startsWith("qqmusic:") -> AggregatePlatform.QQMusic to identifier.removePrefix("qqmusic:")
            identifier.startsWith("$ID:") -> {
                val parts = identifier.removePrefix("$ID:").split(':', limit = 2)
                val platform = AggregatePlatform.fromId(parts.getOrNull(0).orEmpty())
                platform to parts.getOrNull(1).orEmpty()
            }
            else -> null to ""
        }
        return if (songId.isNotBlank()) provider?.let { it to songId } else null
    }

    private fun toPlaybackPayload(
        track: MusicTrack,
        result: AggregateResolutionResult,
    ): PlaybackPayload? = (result as? AggregateResolutionResult.Success)?.let { success ->
        val audio = success.audio
        val provenLevel = audio.quality.evidenceLevel.rank >= AggregateQualityEvidenceLevel.DecodeVerified.rank
        val lossless = audio.quality.isLosslessClaim
        PlaybackPayload(
            url = audio.url,
            title = track.title,
            artists = track.artists,
            album = track.album,
            source = ID,
            headers = audio.cdnHeaders.ifEmpty { audio.headers },
            coverUrl = track.coverUrl,
            durationMs = track.durationMs,
            // K6.25-B：对外只输出标准展示文案，不透传 flac/lossless 原始声明。
            audioQuality = if (lossless) "无损" else audio.quality.declaredQuality,
            qualityProfile = AudioQualityProfile.of(
                tier = if (provenLevel) AudioQualityTier.fromBitrateKbps(audio.quality.declaredBitrateKbps) else null,
                bitrateKbps = audio.quality.declaredBitrateKbps,
                isLossless = lossless,
                evidence = AudioQualityEvidence.ProviderDeclared,
                rawLabel = if (lossless) "无损" else audio.quality.declaredQuality,
            ),
            providerName = NAME,
            backendId = audio.backendId,
            upstreamKey = audio.upstreamKey,
            lineAttemptKey = "$ID:${audio.backendId}:${++lineAttemptSequence}",
        )
    }

    @Volatile
    private var lineAttemptSequence: Long = 0L

    /**
     * K6.25-A：搜索结果跨平台交错/打分排序。
     *
     * 第一梯队：歌手匹配查询锚点、非翻唱、非 Live（查询本身要 Live 除外），且同录音组内
     * 至少含一个 6 后端支持平台的 ID（网易 / QQ / 酷狗）；只有酷我 ID 的同名条目与翻唱
     * 排到第二梯队，不抢占 Top1。
     */
    private fun rankSearchHits(
        hits: List<AggregateSongHit>,
        anchor: TrackIdentityAnchor,
    ): List<AggregateSongHit> {
        if (hits.isEmpty()) return hits
        val groups = LinkedHashMap<String, MutableList<AggregateSongHit>>()
        hits.forEach { hit ->
            val key = CatalogTextNormalizer.normalizeTitle(hit.title) + "|" +
                CatalogTextNormalizer.normalizeArtist(hit.artist)
            groups.getOrPut(key) { mutableListOf() }.add(hit)
        }
        data class RankedGroup(
            val tier: Int,
            val score: Double,
            val representative: AggregateSongHit,
            val hits: List<AggregateSongHit>,
        )
        val queryWantsLive = SongVersionKind.LIVE in anchor.versionKinds
        val ranked = groups.values.map { group ->
            val scored = group.map { hit ->
                hit to anchor.match(hit.title, hit.artist, hit.album, hit.durationMs)
            }
            val best = scored.maxByOrNull { it.second.score } ?: (group.first() to scored.first().second)
            val representative = best.first
            val match = best.second
            val cover = match.isCoverMismatch
            val live = SongVersionKind.LIVE in SongVersionMatcher.kindsOf(representative.title, representative.album)
            val artistMatched = if (anchor.artistKeys.isEmpty()) {
                true
            } else {
                anchor.artistKeys.intersect(TrackIdentityAnchor.artistKeysOf(representative.artist)).isNotEmpty()
            }
            val hasBackendPlatform = group.any { it.platform in BACKEND_SUPPORTED_PLATFORMS }
            val versionClean = !(live && !queryWantsLive)
            val tier = when {
                !cover && artistMatched && versionClean && hasBackendPlatform -> 0
                !cover && artistMatched && versionClean -> 1
                else -> 2
            }
            RankedGroup(tier, match.score, representative, group)
        }.sortedWith(
            compareBy<RankedGroup> { it.tier }
                .thenByDescending { it.score }
                .thenBy { platformOrder(it.representative.platform) },
        )
        val ordered = mutableListOf<AggregateSongHit>()
        ranked.forEach { rankedGroup ->
            rankedGroup.hits
                .distinctBy { it.platform }
                .sortedBy { platformOrder(it.platform) }
                .forEach { ordered += it }
        }
        return ordered
    }

    private fun versionTagOf(title: String, artist: String, album: String): String? {
        if (SongVersionMatcher.isCoverAnnotation(title, artist)) return "翻唱"
        val kinds = SongVersionMatcher.kindsOf(title, album)
        return when {
            SongVersionKind.COVER in kinds -> "翻唱"
            SongVersionKind.LIVE in kinds -> "Live"
            SongVersionKind.INSTRUMENTAL in kinds -> "伴奏"
            SongVersionKind.REMIX in kinds -> "Remix"
            else -> null
        }
    }

    /**
     * K6.25-A：把同一逻辑录音在各平台搜到的 ID 汇总为 [platformIds] 映射，以稳定 track.id
     * 为键缓存。同组内先选最匹配的原唱条目为主，其他平台条目必须逐条通过
     * [TrackIdentityAnchor.isBindable] 门禁（歌手交集 + 硬版本不冲突 + 时长差阈值）才写入；
     * 宁可缺某平台 ID，也不把翻唱/同名异曲的 ID 塞进原唱的 platformIds。
     */
    private suspend fun cachePlatformIds(hits: List<AggregateSongHit>) {
        if (hits.isEmpty()) return
        val byRecording = hits.groupBy {
            LibraryTrackIdentityResolver.recordingKeyFor(it.title, it.artist, it.album)
        }
        val resolved = LinkedHashMap<String, Map<AggregatePlatform, String>>()
        byRecording.values.forEach { group ->
            val primaryHit = group.maxByOrNull { hit ->
                val anchor = TrackIdentityAnchor.fromMetadata(hit.title, hit.artist, hit.album, hit.durationMs)
                val coverPenalty = if (SongVersionKind.COVER in anchor.versionKinds) -1.0 else 1.0
                val durationBonus = if ((hit.durationMs ?: 0L) > 0L) 0.2 else 0.0
                val backendBonus = if (hit.platform in BACKEND_SUPPORTED_PLATFORMS) 0.1 else 0.0
                coverPenalty + durationBonus + backendBonus
            } ?: group.first()
            val anchor = TrackIdentityAnchor.fromMetadata(
                primaryHit.title,
                primaryHit.artist,
                primaryHit.album,
                primaryHit.durationMs,
            )
            val mapping = LinkedHashMap<AggregatePlatform, String>()
            mapping[primaryHit.platform] = primaryHit.songId
            (listOf(primaryHit) + group.filter { it !== primaryHit }).forEach { hit ->
                if (hit.platform !in mapping && anchor.isBindable(hit.title, hit.artist, hit.album, hit.durationMs)) {
                    mapping[hit.platform] = hit.songId
                }
            }
            group.forEach { hit ->
                val bindableToAnchor = hit === primaryHit ||
                    anchor.isBindable(hit.title, hit.artist, hit.album, hit.durationMs)
                resolved[hit.identity] = if (bindableToAnchor) mapping else mapOf(hit.platform to hit.songId)
            }
        }
        platformIdsCacheMutex.withLock {
            resolved.forEach { (key, value) -> platformIdsCache[key] = value }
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
        totalBudgetMs: Long = 0L,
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
                title = track.originalTitle ?: track.title,
                artist = track.originalArtists ?: track.artists,
                artists = track.originalArtists ?: track.artists,
                durationMs = track.durationMs,
                platformIds = platformIds,
                allowedBackendIds = allowedBackendIds,
                disabledBackendIds = excludedBackendIds,
                totalBudgetMs = totalBudgetMs,
            ),
        )
    }

    /**
     * K6.25-A/D：缓存未命中时的 ≤2s 快速补搜。查询词带歌手词（不是只搜歌名），
     * 结果用统一身份锚点门禁过滤，替代旧的“只比 recordingKey 相等”导致专辑带 Live
     * 字样就把同曲跨平台 ID 全部过滤掉的问题。
     */
    private suspend fun recoverPlatformIds(track: MusicTrack): Map<AggregatePlatform, String> {
        val anchor = TrackIdentityAnchor.fromTrack(track)
        val cleanTitle = SongVersionMatcher.stripOriginalArtistAnnotation(track.originalTitle ?: track.title).trim()
        val artists = track.originalArtists ?: track.artists
        val query = listOf(cleanTitle, artists).filter { it.isNotBlank() }.joinToString(" ")
        if (query.isBlank()) return emptyMap()
        val outcomes = withTimeoutOrNull(2_000L) { searchClient.search(query, limit = 10) } ?: return emptyMap()
        val hits = outcomes.flatMap { it.hits }
        cachePlatformIds(hits)
        val mapping = LinkedHashMap<AggregatePlatform, String>()
        hits.forEach { hit ->
            if (hit.platform !in mapping && anchor.isBindable(hit.title, hit.artist, hit.album, hit.durationMs)) {
                mapping[hit.platform] = hit.songId
            }
        }
        return mapping
    }

    /**
     * K6.25-D：主聚合歌词跨平台兜底。
     *
     * 优先使用缓存中的网易 / QQ 平台 ID（无缓存时轻量补全 ≤2s），网易与 QQ 歌词接口并发，
     * 先拿到非空有效 LRC 即返回；总超时 3s，解析失败返回 null 不抛异常。
     */
    override suspend fun lyrics(track: MusicTrack): String? {
        val identifier = (track.providerId ?: track.id).removePrefix("$ID:")
        val ownPlatform = AggregatePlatform.fromId(identifier.substringBefore(':'))
        val ownSongId = identifier.substringAfter(':', "").takeIf { it.isNotBlank() }
        // 自带网易/QQ 平台 ID 时直接用已知 ID 拉歌词，不触发 4 平台关键词搜索补全；
        // 其它平台（酷狗/酷我/咪咕等）才走跨平台搜索补全网易/QQ ID。
        val hasDirectLyricId = ownSongId != null &&
            (ownPlatform == AggregatePlatform.Netease || ownPlatform == AggregatePlatform.QQMusic)
        val cached = platformIdsCacheMutex.withLock { platformIdsCache[identifier] }
        val ids = cached ?: if (hasDirectLyricId) {
            emptyMap()
        } else {
            runCatching { recoverPlatformIds(track) }.getOrDefault(emptyMap())
        }
        val neteaseId = ids[AggregatePlatform.Netease]
            ?: ownSongId?.takeIf { ownPlatform == AggregatePlatform.Netease }
        val qqMid = ids[AggregatePlatform.QQMusic]
            ?: ownSongId?.takeIf { ownPlatform == AggregatePlatform.QQMusic }
        if (neteaseId == null && qqMid == null) return null
        return withTimeoutOrNull(3_000L) {
            supervisorScope {
                val pending = mutableListOf<Deferred<String?>>()
                neteaseId?.let { id ->
                    pending += async { runCatching { fetchNeteaseLyric(id) }.getOrNull() }
                }
                qqMid?.let { mid ->
                    pending += async { runCatching { fetchQqLyric(mid) }.getOrNull() }
                }
                var result: String? = null
                val remaining = pending.toMutableList()
                while (remaining.isNotEmpty() && result == null) {
                    val done = select<Pair<Deferred<String?>, String?>> {
                        remaining.forEach { deferred ->
                            deferred.onAwait { value -> deferred to value }
                        }
                    }
                    remaining.remove(done.first)
                    val value = done.second?.trim()
                    if (!value.isNullOrBlank()) result = value
                }
                result
            }
        }?.takeIf { it.isNotBlank() }
    }

    private suspend fun fetchNeteaseLyric(songId: String): String? {
        val url = "https://music.163.com/api/song/lyric?id=${encodeQuery(songId)}&lv=-1&kv=-1&tv=-1"
        val body = http.getText(
            providerId = ID,
            url = url,
            headers = mapOf("Referer" to "https://music.163.com/"),
            cacheKey = "stellarwave:lyric:netease:$songId",
            cachePolicy = ProviderCachePolicies.lyric,
        ).value
        val root = json.parseToJsonElement(body) as? JsonObject ?: return null
        val lyric = root["lrc"]?.let { it as? JsonObject }?.get("lyric")?.let { runCatching { it.jsonPrimitive.contentOrNull }.getOrNull() }
        return lyric?.trim()?.takeIf { it.isNotBlank() && it != "null" }
    }

    private suspend fun fetchQqLyric(songMid: String): String? {
        val url = "https://c.y.qq.com/lyric/fcgi-bin/fcg_query_lyric_new.fcg" +
            "?songmid=${encodeQuery(songMid)}&format=json&nobase64=1"
        val body = http.getText(
            providerId = ID,
            url = url,
            headers = mapOf("Referer" to "https://y.qq.com/"),
            cacheKey = "stellarwave:lyric:qq:$songMid",
            cachePolicy = ProviderCachePolicies.lyric,
        ).value
        val root = runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return null
        val lyric = root["lyric"]?.let { runCatching { it.jsonPrimitive.contentOrNull }.getOrNull() }
        return lyric?.trim()?.takeIf { it.isNotBlank() && it != "null" }
    }

    private fun encodeQuery(value: String): String = buildString {
        for (byte in value.encodeToByteArray()) {
            val code = byte.toInt() and 0xff
            if (code in 0x30..0x39 || code in 0x41..0x5a || code in 0x61..0x7a || code in setOf(45, 46, 95, 126)) {
                append(code.toChar())
            } else {
                append('%')
                append("0123456789ABCDEF"[code ushr 4])
                append("0123456789ABCDEF"[code and 15])
            }
        }
    }

    private fun platformOrder(platform: AggregatePlatform): Int = when (platform) {
        AggregatePlatform.Netease -> 0
        AggregatePlatform.QQMusic -> 1
        AggregatePlatform.Kugou -> 2
        AggregatePlatform.Kuwo -> 3
        AggregatePlatform.Migu, AggregatePlatform.Qishui -> 4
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
        /** K6.25-A：6 个解析后端覆盖的平台（酷我暂无解析后端）。 */
        private val BACKEND_SUPPORTED_PLATFORMS = setOf(
            AggregatePlatform.Netease,
            AggregatePlatform.QQMusic,
            AggregatePlatform.Kugou,
        )
    }
}

object StellarWaveProviderFactory : KotlinProviderFactory {
    override val providerId: String = StellarWaveProvider.ID
    override val info: ProviderInfo = StellarWaveProvider.INFO

    override fun create(dependencies: ProviderRuntimeDependencies): KotlinMusicProvider =
        StellarWaveProvider(dependencies.credentials, dependencies)
}
