package org.feeluown.mobile

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 统一路由在生产播放链中的可观测快照；只记录决策，不伪造播放成功。 */
data class PlaybackUnifiedRouteSnapshot(
    val targetTrackId: String,
    val plannedProviderIds: List<String> = emptyList(),
    val exclusions: List<PlaybackRouteExclusion> = emptyList(),
    val selectedProviderId: String? = null,
) {
    val hasPlan: Boolean get() = plannedProviderIds.isNotEmpty()
}

/** 可选诊断端口；只有真正接入统一路由的 ProviderPort 才实现。 */
interface PlaybackUnifiedRouteDiagnosticPort {
    val unifiedRouteSnapshot: StateFlow<PlaybackUnifiedRouteSnapshot?>
}

/**
 * K6.14 统一播放路由生产适配器。
 *
 * 它把现有 [MusicTrack] 候选转换为统一曲库候选，交给 [UnifiedPlaybackRouter] 做录音身份、
 * 完整曲目、来源启用、重复来源和音质排序；实际解析仍由原有 Provider resolver 完成，
 * 从而保持既有协议重定向安全、健康冷却、取消传播与用户停止语义不变。
 */
class UnifiedPlaybackRoutePlanner(
    private val capabilities: SourceCapabilityRegistry,
    private val router: UnifiedPlaybackRouter = UnifiedPlaybackRouter(
        policy = PlaybackRoutePolicy(
            enforceRights = false,
            enforceCapabilities = false,
            enforceHealth = false,
            enforceRegion = false,
        ),
    ),
    private val enabledProviderIds: () -> Set<String>? = { null },
    private val providerOrder: () -> List<String> = { emptyList() },
) {
    data class Result(
        val orderedTracks: List<MusicTrack>,
        val exclusions: List<PlaybackRouteExclusion>,
    )

    /** 只规划候选顺序，不解析播放地址；地址解析仍属于现有播放链路。 */
    fun plan(
        original: MusicTrack,
        candidates: List<MusicTrack>,
        preferredTracks: List<MusicTrack> = emptyList(),
    ): Result {
        val sourceCandidates = buildList {
            add(original)
            addAll(preferredTracks)
            addAll(candidates)
        }.distinctBy(::routeKey)
        if (sourceCandidates.isEmpty()) return Result(emptyList(), emptyList())

        val order = providerOrder().mapIndexed { index, id -> id to index }.toMap()
        val catalogCandidates = sourceCandidates.map { track ->
            val providerId = track.playbackProviderId().ifBlank { track.id }
            val capability = capabilities.resolve(providerId)
            val isLocal = track.localUri != null || track.sourceType != TrackSourceType.Provider
            val isPreferred = preferredTracks.any { it.id == track.id }
            val fullTrack = if (capability.providerId in KNOWN_PREVIEW_PROVIDER_IDS) {
                false
            } else {
                capability.canProvideFullTrack || isLocal
            }
            val version = RecordingVersion(SongVersionMatcher.kindsOf(track.title, track.album))
            CatalogTrackCandidate(
                title = track.title,
                artists = splitArtists(track.artists),
                album = track.album.takeIf(String::isNotBlank),
                durationMs = track.durationMs,
                version = version,
                isrc = null,
                source = SourceTrackRef(
                    providerId = providerId,
                    trackId = track.id,
                    providerName = track.providerName ?: providerId,
                    isFullTrack = fullTrack,
                    isPreview = !fullTrack,
                    durationMs = track.durationMs,
                ),
                capability = capability,
                rights = catalogRightsFromLicense(track.license),
                trustTier = when {
                    isLocal -> SourceTrustTier.LOCAL_USER_SELECTED
                    isPreferred -> SourceTrustTier.USER_SELECTED_REPLACEMENT
                    else -> SourceTrustTier.AUTHORIZED_ONLINE
                },
                providerOrder = order[providerId] ?: Int.MAX_VALUE,
            )
        }
        val target = RecordingIdentityMatcher.identityOf(catalogCandidates.first())
        val routePlan = router.plan(
            PlaybackRouteRequest(
                target = target,
                candidates = catalogCandidates.map { candidate ->
                    PlaybackRouteCandidate(
                        candidate = candidate,
                        isUserSelectedLocal = candidate.trustTier == SourceTrustTier.LOCAL_USER_SELECTED,
                        isUserSelectedReplacement = candidate.trustTier == SourceTrustTier.USER_SELECTED_REPLACEMENT,
                    )
                },
                enabledProviderIds = enabledProviderIds(),
                userPreferredCandidateKey = preferredTracks.firstOrNull()?.let(::routeKey),
            ),
        )
        val tracksByKey = sourceCandidates.associateBy(::routeKey)
        val ordered = buildList {
            routePlan.eligible.forEach { routeCandidate ->
                val key = "${routeCandidate.candidate.providerId}:${routeCandidate.candidate.source.trackId}"
                tracksByKey[key]?.let { add(it) }
                    // 来源级 key 与内部 track.id 可能不同，补充按 trackId 兜底。
                    ?: tracksByKey.values.firstOrNull { it.id == routeCandidate.candidate.source.trackId }
                        ?.let { add(it) }
            }
        }
        // 身份/完整曲目/启用/重复是硬门禁；策略关闭的 rights/capability/health 不应阻断既有播放链。
        if (ordered.isEmpty()) {
            return Result(sourceCandidates, routePlan.exclusions)
        }
        return Result(ordered, routePlan.exclusions)
    }

    private fun routeKey(track: MusicTrack): String =
        "${track.playbackProviderId().ifBlank { track.id }}:${track.id}"

    private fun splitArtists(artists: String): List<ArtistRef> = artists
        .split('/', ',', '&', ';', '、', '·')
        .map { ArtistRef(name = it.trim()) }
        .filter { it.name.isNotBlank() }

    private companion object {
        val KNOWN_PREVIEW_PROVIDER_IDS = setOf("nianxin-preview", "apple-music-preview")
    }
}

/** 供 ProviderPort 内部写入最近一次路由决策；不向 UI 暴露播放地址。 */
internal class MutablePlaybackUnifiedRouteDiagnostic : PlaybackUnifiedRouteDiagnosticPort {
    private val mutableSnapshot = MutableStateFlow<PlaybackUnifiedRouteSnapshot?>(null)
    override val unifiedRouteSnapshot: StateFlow<PlaybackUnifiedRouteSnapshot?> = mutableSnapshot.asStateFlow()

    fun update(snapshot: PlaybackUnifiedRouteSnapshot) {
        mutableSnapshot.value = snapshot
    }
}
