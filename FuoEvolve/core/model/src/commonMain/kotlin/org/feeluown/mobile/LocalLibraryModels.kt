package org.feeluown.mobile

import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
data class LocalAudioAsset(
    val trackId: String,
    val uri: String,
    val fileName: String = "",
    val fileSizeBytes: Long = 0L,
    val sha256: String = "",
    val quality: QualityEvidence = QualityEvidence(),
    val title: String = "",
    val artists: String = "",
    val album: String = "",
    val durationMs: Long? = null,
)

@Serializable
enum class LocalDuplicateRelation {
    EXACT_DUPLICATE,
    SAME_RECORDING_DIFFERENT_FORMAT,
    LIKELY_SAME_RECORDING,
}

/** 重复检测结果只给出建议，不删除任何用户文件。 */
@Serializable
data class LocalDuplicateGroup(
    val primaryTrackId: String,
    val relatedTrackIds: List<String>,
    val relation: LocalDuplicateRelation,
    val reason: String,
    val canAutoDelete: Boolean = false,
)

@Serializable
data class LocalOnlineMatch(
    val localTrackId: String,
    val onlineCanonicalTrackId: String,
    val onlineTitle: String,
    val onlineArtists: List<String>,
    val matchStatus: RecordingMatchStatus,
    val confidence: Double,
    val onlineQualities: List<String> = emptyList(),
    val defaultSwitchToOnline: Boolean = false,
)

object LocalLibraryDuplicateDetector {
    fun exactDuplicates(assets: List<LocalAudioAsset>): List<LocalDuplicateGroup> {
        return assets
            .filter { it.sha256.isNotBlank() }
            .groupBy { it.sha256 to it.fileSizeBytes }
            .values
            .filter { it.size > 1 }
            .map { group ->
                val ordered = group.sortedBy { it.trackId }
                LocalDuplicateGroup(
                    primaryTrackId = ordered.first().trackId,
                    relatedTrackIds = ordered.drop(1).map { it.trackId },
                    relation = LocalDuplicateRelation.EXACT_DUPLICATE,
                    reason = "sha256_and_size_equal",
                    canAutoDelete = false,
                )
            }
    }

    /**
     * 查找同一录音的不同编码/容器。只做疑似或同录音分组，不合并文件、不自动删除。
     */
    fun sameRecordingCandidates(assets: List<LocalAudioAsset>): List<LocalDuplicateGroup> {
        val exactPairs = exactDuplicates(assets).flatMap { group ->
            (listOf(group.primaryTrackId) + group.relatedTrackIds).map { id -> id to group.primaryTrackId }
        }.toMap()
        val groups = mutableListOf<LocalDuplicateGroup>()
        val consumed = mutableSetOf<String>()
        assets.sortedBy { it.trackId }.forEach { anchor ->
            if (anchor.trackId in consumed) return@forEach
            val anchorCandidate = anchor.toCatalogCandidate()
            val related = assets.filter { candidate ->
                candidate.trackId != anchor.trackId &&
                    candidate.trackId !in consumed &&
                    exactPairs[candidate.trackId] != anchor.trackId
            }.mapNotNull { candidate ->
                val match = RecordingIdentityMatcher.compare(anchorCandidate, candidate.toCatalogCandidate())
                if (match.status == RecordingMatchStatus.SAME_RECORDING ||
                    match.status == RecordingMatchStatus.LIKELY_SAME_RECORDING
                ) {
                    candidate to match
                } else {
                    null
                }
            }
            if (related.isNotEmpty()) {
                consumed += anchor.trackId
                related.forEach { consumed += it.first.trackId }
                val status = if (related.all { it.second.status == RecordingMatchStatus.SAME_RECORDING }) {
                    LocalDuplicateRelation.SAME_RECORDING_DIFFERENT_FORMAT
                } else {
                    LocalDuplicateRelation.LIKELY_SAME_RECORDING
                }
                groups += LocalDuplicateGroup(
                    primaryTrackId = anchor.trackId,
                    relatedTrackIds = related.map { it.first.trackId },
                    relation = status,
                    reason = related.joinToString(";") { "${it.first.trackId}:${it.second.status.name}" },
                    canAutoDelete = false,
                )
            }
        }
        return groups
    }

    fun analyze(assets: List<LocalAudioAsset>): List<LocalDuplicateGroup> =
        (exactDuplicates(assets) + sameRecordingCandidates(assets))
            .distinctBy { it.relation to (listOf(it.primaryTrackId) + it.relatedTrackIds).sorted() }
}

object LocalOnlineMatcher {
    fun findMatches(
        local: LocalAudioAsset,
        onlineTracks: List<MergedCatalogTrack>,
    ): List<LocalOnlineMatch> {
        val localIdentity = RecordingIdentityMatcher.identityOf(local.toCatalogCandidate())
        return onlineTracks.mapNotNull { online ->
            val source = online.sources.firstOrNull() ?: return@mapNotNull null
            val match = RecordingIdentityMatcher.compare(localIdentity, RecordingIdentityMatcher.identityOf(source))
            if (match.status != RecordingMatchStatus.SAME_RECORDING &&
                match.status != RecordingMatchStatus.LIKELY_SAME_RECORDING
            ) {
                return@mapNotNull null
            }
            LocalOnlineMatch(
                localTrackId = local.trackId,
                onlineCanonicalTrackId = online.canonicalTrackId,
                onlineTitle = online.title,
                onlineArtists = online.artists.map { it.name },
                matchStatus = match.status,
                confidence = match.confidence,
                onlineQualities = online.sources
                    .map { CatalogPresentationMapper.qualityLabel(it.quality.classified()) }
                    .distinct(),
                defaultSwitchToOnline = false,
            )
        }.sortedByDescending { it.confidence }
    }
}

private fun LocalAudioAsset.toCatalogCandidate(): CatalogTrackCandidate = CatalogTrackCandidate(
    title = title,
    artists = artists
        .split('/', ',', '&', ';', '、', '·')
        .map { ArtistRef(name = it.trim()) }
        .filter { it.name.isNotBlank() },
    album = album.takeIf { it.isNotBlank() },
    durationMs = durationMs ?: quality.durationMs,
    version = RecordingVersion(SongVersionMatcher.kindsOf(title, album)),
    source = SourceTrackRef(
        providerId = "local",
        trackId = trackId,
        providerName = "本地音乐",
        isFullTrack = true,
    ),
    capability = SourceCapabilityDeclaration(
        providerId = "local",
        canSearch = true,
        canProvideMetadata = true,
        canResolvePlayback = true,
        canProvideFullTrack = true,
        canProvideLicenseInfo = false,
        healthStatus = SourceHealthStatus.HEALTHY,
    ),
    quality = quality.classified(),
    rights = CatalogRightsBinding(playPermission = RightsPermissionStatus.NOT_APPLICABLE),
    trustTier = SourceTrustTier.LOCAL_USER_SELECTED,
)

@Serializable
data class LocalPlaylistBackup(
    val id: String,
    val name: String,
    val trackIds: List<String> = emptyList(),
)

/** 备份只保存用户数据与文件关联，不复制用户原始音乐文件。 */
@Serializable
data class LocalLibraryBackup(
    val version: Int = 1,
    val createdAt: String,
    val playlists: List<LocalPlaylistBackup> = emptyList(),
    val favoriteTrackIds: List<String> = emptyList(),
    val metadataOverrides: Map<String, LocalTrackMetadata> = emptyMap(),
    val lyricPreferences: Map<String, String> = emptyMap(),
    val localFileLinks: Map<String, String> = emptyMap(),
    val copiesAudioFiles: Boolean = false,
)

object LocalLibraryBackupCodec {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun encode(backup: LocalLibraryBackup): String = json.encodeToString(backup)

    fun decode(payload: String): LocalLibraryBackup? = runCatching {
        json.decodeFromString<LocalLibraryBackup>(payload)
    }.getOrNull()
}
