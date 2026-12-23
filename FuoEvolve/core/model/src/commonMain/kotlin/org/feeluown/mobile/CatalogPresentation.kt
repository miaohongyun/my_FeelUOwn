package org.feeluown.mobile

import kotlinx.serialization.Serializable

/** 普通用户看到的版本选项；不暴露 Provider 技术字段。 */
@Serializable
data class CatalogVersionOption(
    val canonicalTrackId: String,
    val title: String,
    val artists: List<String>,
    val versionLabel: String,
    val isStudio: Boolean,
    val playable: Boolean,
    val availableQualities: List<String>,
    val sourceCount: Int,
    val officialExternalUrl: String? = null,
    val externalOnly: Boolean = false,
)

/** 统一搜索卡片；默认隐藏 Provider 名称，只有排障模式才显示技术细节。 */
@Serializable
data class CatalogTrackCard(
    val canonicalTrackId: String,
    val title: String,
    val artists: List<String>,
    val album: String? = null,
    val coverUrl: String? = null,
    val playable: Boolean = false,
    val statusText: String = "",
    val availableQualities: List<String> = emptyList(),
    val versions: List<CatalogVersionOption> = emptyList(),
    val officialExternalUrl: String? = null,
    val externalOnly: Boolean = false,
    /** K6.20：App 内不可播放时由官方平台公开页面兜底（需用户主动点击，不计入 App 内播放成功）。 */
    val officialFallbackUrl: String? = null,
    val sourceCount: Int = 0,
    val providerDetails: String? = null,
    val showProviderDetails: Boolean = false,
    /** 该卡片是否来自用户本地文件，用于在统一结果中区分本地与在线。 */
    val isLocal: Boolean = false,
)

@Serializable
data class CatalogSearchViewState(
    val query: String = "",
    val cards: List<CatalogTrackCard> = emptyList(),
    val isLoading: Boolean = false,
    val message: String? = null,
    val emptyStateMessage: String? = null,
    val showProviderDetails: Boolean = false,
)

/** 领域结果到用户展示的映射；所有面向普通用户的文案集中在这里。 */
object CatalogPresentationMapper {
    fun toViewState(
        result: CatalogSearchResult,
        isLoading: Boolean = false,
        showProviderDetails: Boolean = false,
    ): CatalogSearchViewState = CatalogSearchViewState(
        query = result.query,
        cards = toCards(result.tracks, showProviderDetails),
        isLoading = isLoading,
        message = when {
            isLoading -> "正在搜索：${result.query}"
            result.tracks.isEmpty() -> result.emptyStateMessage ?: "没有找到歌曲"
            else -> "找到 ${result.tracks.size} 首歌曲"
        },
        emptyStateMessage = if (result.tracks.isEmpty()) result.emptyStateMessage ?: "没有找到歌曲" else null,
        showProviderDetails = showProviderDetails,
    )

    fun toCards(
        tracks: List<MergedCatalogTrack>,
        showProviderDetails: Boolean = false,
    ): List<CatalogTrackCard> {
        // K6.15：按规范化标题预分组，避免每个卡片都对全部结果做一次 O(n) 版本扫描。
        val tracksByNormalizedTitle = tracks.groupBy { CatalogTextNormalizer.normalizeTitle(it.title) }
        val normalizedArtistsByTrackId = tracks.associate { track ->
            track.canonicalTrackId to track.artists.map { CatalogTextNormalizer.normalizeArtist(it.name) }.toSet()
        }
        return tracks.map { track ->
            val isLocal = track.sources.any { it.trustTier == SourceTrustTier.LOCAL_USER_SELECTED }
            val localPlayable = track.sources.any {
                it.trustTier == SourceTrustTier.LOCAL_USER_SELECTED && it.isFullTrack
            }
            val playable = track.hasAuthorizedPlayback || localPlayable
            val externalOnly = !playable && track.officialExternalUrl != null
            val fallbackUrl = if (!playable && track.officialExternalUrl == null) {
                val primary = track.sources.firstOrNull { it.providerId != "local" }
                OfficialPlatformLinks.fallbackForTrack(
                    providerId = primary?.providerId,
                    trackId = primary?.source?.trackId,
                    title = track.title,
                    artist = track.artists.joinToString(" ") { it.name },
                )?.url
            } else null
            CatalogTrackCard(
                canonicalTrackId = track.canonicalTrackId,
                title = track.title,
                artists = track.artists.map { it.name },
                album = track.album,
                coverUrl = track.coverUrl,
                playable = playable,
                statusText = when {
                    playable && isLocal -> "可播放（本地）"
                    playable -> "可播放"
                    externalOnly -> "仅可查看官方来源"
                    track.sources.any { it.source.isPreview } -> "仅试听，不是完整歌曲"
                    else -> "暂时没有可用播放来源"
                },
                availableQualities = track.sources
                    .map { qualityLabel(it.quality.classified()) }
                    .filter(String::isNotBlank)
                    .distinct(),
                versions = versionOptions(
                    track = track,
                    sameTitleTracks = tracksByNormalizedTitle[
                        CatalogTextNormalizer.normalizeTitle(track.title),
                    ].orEmpty(),
                    normalizedArtistsByTrackId = normalizedArtistsByTrackId,
                ),
                officialExternalUrl = track.officialExternalUrl,
                externalOnly = externalOnly,
                officialFallbackUrl = fallbackUrl,
                sourceCount = track.sources.size,
                providerDetails = if (showProviderDetails) {
                    track.sources.joinToString("；") { source ->
                        "${source.providerId}:${source.source.trackId}(${source.source.providerName ?: "未知来源"})"
                    }
                } else {
                    null
                },
                showProviderDetails = showProviderDetails,
                isLocal = isLocal,
            )
        }
    }

    private fun versionOptions(
        track: MergedCatalogTrack,
        sameTitleTracks: List<MergedCatalogTrack>,
        normalizedArtistsByTrackId: Map<String, Set<String>>,
    ): List<CatalogVersionOption> {
        val artists = normalizedArtistsByTrackId[track.canonicalTrackId].orEmpty()
        return sameTitleTracks
            .filter { candidate ->
                val candidateArtists = normalizedArtistsByTrackId[candidate.canonicalTrackId].orEmpty()
                candidateArtists.intersect(artists).isNotEmpty()
            }
            .map { candidate ->
                val localPlayable = candidate.sources.any {
                    it.trustTier == SourceTrustTier.LOCAL_USER_SELECTED && it.isFullTrack
                }
                val playable = candidate.hasAuthorizedPlayback || localPlayable
                CatalogVersionOption(
                    canonicalTrackId = candidate.canonicalTrackId,
                    title = candidate.title,
                    artists = candidate.artists.map { it.name },
                    versionLabel = versionLabel(candidate.version),
                    isStudio = candidate.version.isStudio,
                    playable = playable,
                    availableQualities = candidate.sources
                        .map { qualityLabel(it.quality.classified()) }
                        .filter(String::isNotBlank)
                        .distinct(),
                    sourceCount = candidate.sources.size,
                    officialExternalUrl = candidate.officialExternalUrl,
                    externalOnly = !playable && candidate.officialExternalUrl != null,
                )
            }
            .sortedWith(
                compareBy<CatalogVersionOption> { if (it.isStudio) 0 else 1 }
                    .thenByDescending { it.playable }
                    .thenBy { it.versionLabel },
            )
    }

    fun versionLabel(version: RecordingVersion): String {
        if (version.kinds.isEmpty()) return "录音室版"
        return version.kinds.sortedBy { it.name }.joinToString(" / ") { it.label }
    }

    fun qualityLabel(evidence: QualityEvidence): String = when (classifyQualityTier(evidence)) {
        QualityTier.LOSSLESS_VERIFIED -> "无损（已核验）"
        QualityTier.LOSSLESS_FORMAT_ONLY -> "无损格式"
        QualityTier.HIGH_BITRATE_LOSSY -> "高码率"
        QualityTier.STANDARD_AUDIO -> "标准音质"
        QualityTier.UNKNOWN -> "音质未知"
    }
}
