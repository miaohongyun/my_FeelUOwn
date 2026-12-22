package org.feeluown.mobile

import kotlin.math.abs

/** 跨来源搜索结果合并器。只合并同一录音；不确定的候选保持独立，不冒进合并。 */
object CatalogSearchMerger {
    fun merge(
        query: String,
        candidates: List<CatalogTrackCandidate>,
        enabledProviderIds: Set<String>? = null,
        includeExternalOnly: Boolean = true,
    ): CatalogSearchResult {
        val eligible = candidates.filter { candidate ->
            candidate.providerId.isNotBlank() &&
                (enabledProviderIds == null || candidate.providerId in enabledProviderIds) &&
                (candidate.capability.canSearch || candidate.capability.canResolvePlayback || candidate.officialExternalUrl != null) &&
                (includeExternalOnly || !candidate.isExternalOnly)
        }
        if (eligible.isEmpty()) {
            return CatalogSearchResult(
                query = query,
                rejectedSourceCount = candidates.size,
                emptyStateMessage = "没有找到可展示的歌曲",
            )
        }

        val ordered = eligible.sortedWith(
            compareBy<CatalogTrackCandidate> { it.providerOrder }
                .thenBy { it.source.trackId }
                .thenBy { it.title },
        )
        // K6.16-G：预计算规范化字段并按确定性分桶，只在可能同录音的桶内做完整身份比对；
        // ISRC/指纹一致、标题缺失或归一化标题相同的组仍全部进入比对，身份门禁不降低。
        val indexed = ordered.map { candidate ->
            IndexedCandidate(
                candidate = candidate,
                titleKey = CatalogTextNormalizer.normalizeTitle(candidate.title),
                durationMs = candidate.durationMs ?: candidate.quality.durationMs,
                isrc = candidate.isrc?.takeIf { it.isNotBlank() },
                audioFingerprint = candidate.audioFingerprint?.takeIf { it.isNotBlank() },
            )
        }
        val groups = mutableListOf<MutableGroup>()
        val groupsByTitle = hashMapOf<String, MutableList<MutableGroup>>()
        val groupsByIsrc = hashMapOf<String, MutableList<MutableGroup>>()
        val groupsByFingerprint = hashMapOf<String, MutableList<MutableGroup>>()
        indexed.forEach { current ->
            val comparable = mutableListOf<MutableGroup>()
            fun addComparable(candidates: Collection<MutableGroup>) {
                candidates.forEach { group -> if (group !in comparable) comparable += group }
            }
            if (current.titleKey.isBlank()) addComparable(groups)
            else groupsByTitle[current.titleKey]?.let(::addComparable)
            current.isrc?.let { key -> groupsByIsrc[key.lowercase()]?.let(::addComparable) }
            current.audioFingerprint?.let { key -> groupsByFingerprint[key.lowercase()]?.let(::addComparable) }
            val best = comparable.mapNotNull { group ->
                if (current.mayBeComparedWith(group)) {
                    group to RecordingIdentityMatcher.compare(group.anchor, current.candidate)
                } else {
                    null
                }
            }.filter { (_, match) ->
                match.status == RecordingMatchStatus.SAME_RECORDING ||
                    match.status == RecordingMatchStatus.LIKELY_SAME_RECORDING
            }.maxByOrNull { (_, match) -> match.confidence }
            if (best != null) {
                best.first.add(current.candidate, best.second)
            } else {
                val group = MutableGroup(current.candidate).also {
                    it.add(current.candidate, RecordingMatch(RecordingMatchStatus.SAME_RECORDING, 1.0, listOf("anchor")))
                }
                groups += group
                if (group.titleKey.isNotBlank()) groupsByTitle.getOrPut(group.titleKey) { mutableListOf() } += group
                group.isrc?.let { key -> groupsByIsrc.getOrPut(key.lowercase()) { mutableListOf() } += group }
                group.audioFingerprint?.let { key -> groupsByFingerprint.getOrPut(key.lowercase()) { mutableListOf() } += group }
            }
        }

        val queryVersion = SongVersionMatcher.kindsOf(query)
        // 排序键只计算一次，避免比较器在每次两两比较时重复扫描 sources。
        val merged = groups.map { group ->
            val track = group.toMerged(queryVersion)
            MergeSortKey(
                track = track,
                bestTitleMatch = track.bestTitleMatch,
                bestArtistMatch = track.bestArtistMatch,
                versionRank = track.versionRank,
                hasFullTrack = track.hasFullTrack,
                hasAuthorizedPlayback = track.hasAuthorizedPlayback,
                qualityScore = qualitySortScore(track.bestQuality ?: QualityEvidence()),
                healthRank = healthRank(track.bestHealth),
                minProviderOrder = track.minProviderOrder,
            )
        }.sortedWith(mergeSortKeyComparator()).map { it.track }
        return CatalogSearchResult(query = query, tracks = merged)
    }

    private fun mergeSortKeyComparator(): Comparator<MergeSortKey> = Comparator { left, right ->
        var result = right.bestTitleMatch.compareTo(left.bestTitleMatch)
        if (result != 0) return@Comparator result
        result = right.bestArtistMatch.compareTo(left.bestArtistMatch)
        if (result != 0) return@Comparator result
        result = right.versionRank.compareTo(left.versionRank)
        if (result != 0) return@Comparator result
        result = right.hasFullTrack.compareTo(left.hasFullTrack)
        if (result != 0) return@Comparator result
        result = right.hasAuthorizedPlayback.compareTo(left.hasAuthorizedPlayback)
        if (result != 0) return@Comparator result
        result = right.qualityScore.compareTo(left.qualityScore)
        if (result != 0) return@Comparator result
        result = right.healthRank.compareTo(left.healthRank)
        if (result != 0) return@Comparator result
        result = left.minProviderOrder.compareTo(right.minProviderOrder)
        if (result != 0) return@Comparator result
        left.track.canonicalTrackId.compareTo(right.track.canonicalTrackId)
    }

    private fun healthRank(status: SourceHealthStatus?): Int = when (status) {
        SourceHealthStatus.HEALTHY -> 4
        SourceHealthStatus.DEGRADED -> 3
        SourceHealthStatus.UNKNOWN -> 2
        SourceHealthStatus.UNAVAILABLE -> 1
        null -> 0
    }

    private data class VersionRankedTrack(
        val track: MergedCatalogTrack,
        val bestTitleMatch: Double,
        val bestArtistMatch: Double,
        val versionRank: Int,
        val bestHealth: SourceHealthStatus?,
        val minProviderOrder: Int,
    )

    private fun MutableGroup.toMerged(queryVersion: Set<SongVersionKind>): MergedCatalogTrack = toMergedInternal(queryVersion)
}

/** 预计算后的候选，规范化字段只算一次，避免 O(n²) 分组时反复规范化。 */
private data class IndexedCandidate(
    val candidate: CatalogTrackCandidate,
    val titleKey: String,
    val durationMs: Long?,
    val isrc: String?,
    val audioFingerprint: String?,
)

/** 排序键预计算，避免比较器在每次两两比较时重新扫描 sources。 */
private data class MergeSortKey(
    val track: MergedCatalogTrack,
    val bestTitleMatch: Double,
    val bestArtistMatch: Double,
    val versionRank: Int,
    val hasFullTrack: Boolean,
    val hasAuthorizedPlayback: Boolean,
    val qualityScore: Int,
    val healthRank: Int,
    val minProviderOrder: Int,
)

/**
 * 性能预筛，不是身份结论。
 * 只跳过明显不可能同一录音的 group；ISRC/指纹一致、标题缺失或标题归一化后相同的组仍进入完整比对。
 */
private fun IndexedCandidate.mayBeComparedWith(group: MutableGroup): Boolean {
    if (!isrc.isNullOrBlank() && isrc.equals(group.isrc, ignoreCase = true)) return true
    if (!audioFingerprint.isNullOrBlank() && audioFingerprint.equals(group.audioFingerprint, ignoreCase = true)) {
        return true
    }
    val leftDuration = durationMs
    val rightDuration = group.durationMs
    if (leftDuration != null && rightDuration != null && abs(leftDuration - rightDuration) > 20_000L) return false
    return titleKey.isBlank() || group.titleKey.isBlank() || titleKey == group.titleKey
}

private data class MutableGroup(
    val anchor: CatalogTrackCandidate,
    val candidates: MutableList<CatalogTrackCandidate> = mutableListOf(),
    var matchStatus: RecordingMatchStatus = RecordingMatchStatus.SAME_RECORDING,
    var matchConfidence: Double = 1.0,
    val titleKey: String = CatalogTextNormalizer.normalizeTitle(anchor.title),
    val durationMs: Long? = anchor.durationMs ?: anchor.quality.durationMs,
    val isrc: String? = anchor.isrc?.takeIf { it.isNotBlank() },
    val audioFingerprint: String? = anchor.audioFingerprint?.takeIf { it.isNotBlank() },
) {
    fun add(candidate: CatalogTrackCandidate, match: RecordingMatch) {
        if (candidates.none { it.providerId == candidate.providerId && it.source.trackId == candidate.source.trackId }) {
            candidates += candidate
        }
        if (match.status == RecordingMatchStatus.LIKELY_SAME_RECORDING) {
            matchStatus = RecordingMatchStatus.LIKELY_SAME_RECORDING
        }
        matchConfidence = minOf(matchConfidence, match.confidence)
    }

    fun toMergedInternal(queryVersion: Set<SongVersionKind>): MergedCatalogTrack {
        val orderedSources = candidates.sortedWith(
            compareBy<CatalogTrackCandidate> { trustRank(it.trustTier) }
                .thenByDescending { qualitySortScore(it.quality.classified()) }
                .thenBy { it.providerOrder }
                .thenBy { it.source.trackId },
        )
        val bestPlayable = orderedSources.firstOrNull(::isPlayableCandidate)
        val bestQuality = orderedSources.maxByOrNull { qualitySortScore(it.quality.classified()) }
            ?.quality
            ?.classified()
        val hasFull = orderedSources.any { it.isFullTrack }
        val hasAuthorized = bestPlayable != null
        val externalUrl = orderedSources.firstNotNullOfOrNull { it.officialExternalUrl }
        val representative = bestPlayable ?: orderedSources.first()
        val versionKinds = orderedSources
            .flatMap { it.version.kinds + SongVersionMatcher.kindsOf(it.title, it.album) }
            .toSet()
        val version = RecordingVersion(versionKinds, representative.version.editionLabel)
        val stableIdentity = StableCatalogIdentityResolver.resolve(
            candidates = orderedSources,
            matchStatus = matchStatus,
            matchConfidence = matchConfidence,
        )
        val canonicalId = stableIdentity.id
        return MergedCatalogTrack(
            canonicalTrackId = canonicalId,
            identityVersion = CatalogModelVersion.V2,
            identityKind = stableIdentity.kind,
            identityConfidence = stableIdentity.confidence,
            identityProvisional = stableIdentity.provisional,
            legacyCanonicalId = stableIdentity.legacyId,
            compositionId = StableCatalogIdentityResolver.compositionId(
                representative.title,
                representative.artists,
            ),
            releaseId = StableCatalogIdentityResolver.releaseId(representative.album, representative.releaseDate, version),
            title = representative.title,
            artists = representative.artists,
            album = orderedSources.firstNotNullOfOrNull { it.album },
            releaseDate = orderedSources.firstNotNullOfOrNull { it.releaseDate },
            language = orderedSources.firstNotNullOfOrNull { it.language },
            durationMs = orderedSources.firstNotNullOfOrNull { it.durationMs },
            version = version,
            coverUrl = orderedSources.firstNotNullOfOrNull { it.coverUrl },
            isrc = orderedSources.firstNotNullOfOrNull { it.isrc },
            sources = orderedSources,
            matchStatus = matchStatus,
            matchConfidence = matchConfidence,
            bestPlayableSource = bestPlayable,
            bestQuality = bestQuality,
            hasFullTrack = hasFull,
            hasAuthorizedPlayback = hasAuthorized,
            officialExternalUrl = externalUrl,
        )
    }

    private fun isPlayableCandidate(candidate: CatalogTrackCandidate): Boolean =
        candidate.capability.canResolvePlayback &&
            candidate.capability.canProvideFullTrack &&
            candidate.capability.healthStatus != SourceHealthStatus.UNAVAILABLE &&
            candidate.rights.isPlayAllowed &&
            candidate.isFullTrack

    private fun trustRank(tier: SourceTrustTier): Int = when (tier) {
        SourceTrustTier.LOCAL_USER_SELECTED -> 1
        SourceTrustTier.AUTHORIZED_ONLINE -> 2
        SourceTrustTier.USER_SELECTED_REPLACEMENT -> 3
        SourceTrustTier.OFFICIAL_PARTNER -> 4
        SourceTrustTier.OTHER_AUTHORIZED -> 5
        SourceTrustTier.EXTERNAL_LINK_ONLY -> 6
    }

    private fun canonicalId(title: String, artists: List<String>, version: List<SongVersionKind>): String {
        val input = "$title|${artists.joinToString(",")}|${version.joinToString(",")}"
        var hash = 0xcbf29ce484222325UL
        input.forEach { char ->
            hash = hash xor char.code.toULong()
            hash *= 0x100000001b3UL
        }
        return "ct-" + hash.toString(16).padStart(16, '0')
    }
}

/** 排序辅助数据，不参与持久化；由 MergedCatalogTrack 重新计算。 */
private val MergedCatalogTrack.bestTitleMatch: Double
    get() = sources.maxOfOrNull { it.titleMatchScore } ?: 0.0

private val MergedCatalogTrack.bestArtistMatch: Double
    get() = sources.maxOfOrNull { it.artistMatchScore } ?: 0.0

private val MergedCatalogTrack.versionRank: Int
    get() = SongVersionMatcher.rank(SongVersionMatcher.kindsOf(title), version.kinds)

private val MergedCatalogTrack.bestHealth: SourceHealthStatus?
    get() = sources.minByOrNull { healthRankForSort(it.capability.healthStatus) }?.capability?.healthStatus

private val MergedCatalogTrack.minProviderOrder: Int
    get() = sources.minOfOrNull { it.providerOrder } ?: Int.MAX_VALUE

private fun healthRankForSort(status: SourceHealthStatus): Int = when (status) {
    SourceHealthStatus.HEALTHY -> 0
    SourceHealthStatus.DEGRADED -> 1
    SourceHealthStatus.UNKNOWN -> 2
    SourceHealthStatus.UNAVAILABLE -> 3
}
