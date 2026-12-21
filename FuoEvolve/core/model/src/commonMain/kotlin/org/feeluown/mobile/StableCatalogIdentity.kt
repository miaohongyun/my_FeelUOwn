package org.feeluown.mobile

import kotlinx.serialization.Serializable

/** K6.14 统一曲库身份模型版本：V1 为 K6.13 标题派生 ID，V2 使用分级证据稳定 ID。 */
@Serializable
enum class CatalogModelVersion {
    V1,
    V2,
}

/** 曲库身份层级：作品 / 录音 / 发行版本 / 来源平台曲目。 */
@Serializable
enum class CatalogIdentityKind {
    COMPOSITION,
    RECORDING,
    RELEASE,
    SOURCE_TRACK,
}

/**
 * 稳定身份解析结果。
 *
 * - [provisional] 为 true 时表示证据不足，ID 只作为当前会话内临时标识，不能被永久化；
 * - [legacyId] 保留 K6.13 标题派生 ID，供旧收藏/播放列表迁移；
 * - [confidence] 只描述身份证据强度，与版权许可无关。
 */
@Serializable
data class StableCatalogIdentity(
    val id: String,
    val kind: CatalogIdentityKind,
    val confidence: Double,
    val provisional: Boolean,
    val legacyId: String,
    val evidence: List<String>,
)

/**
 * 生产级稳定 ID 解析器。
 *
 * 优先级：ISRC > 音频指纹 > 显式录音/发行标识 > 多来源一致证据（临时）> 来源级 ID。
 * 同一录音跨来源保持稳定；不同录音即使标题/艺术家相同也不会共用 ID。
 */
object StableCatalogIdentityResolver {
    fun resolve(
        candidates: List<CatalogTrackCandidate>,
        matchStatus: RecordingMatchStatus = RecordingMatchStatus.UNCERTAIN,
        matchConfidence: Double = 0.0,
    ): StableCatalogIdentity {
        val legacyId = legacyId(candidates.firstOrNull())
        val isrc = candidates.firstNotNullOfOrNull { normalizeIsrc(it.isrc) }
        if (isrc != null) {
            return StableCatalogIdentity(
                id = "rec-isrc-${hash(isrc)}",
                kind = CatalogIdentityKind.RECORDING,
                confidence = 0.99,
                provisional = false,
                legacyId = legacyId,
                evidence = listOf("isrc=$isrc"),
            )
        }
        val fingerprint = candidates.firstNotNullOfOrNull { normalizeToken(it.audioFingerprint) }
        if (fingerprint != null) {
            return StableCatalogIdentity(
                id = "rec-fp-${hash(fingerprint)}",
                kind = CatalogIdentityKind.RECORDING,
                confidence = 0.99,
                provisional = false,
                legacyId = legacyId,
                evidence = listOf("fingerprint=present"),
            )
        }
        val consistentCrossSource = candidates.size > 1 &&
            matchStatus != RecordingMatchStatus.DIFFERENT_RECORDING &&
            candidates.map { CatalogTextNormalizer.normalizeTitle(it.title) }.distinct().size == 1 &&
            candidates.map { artistKey(it.artists) }.distinct().size == 1 &&
            candidates.map { it.version.kinds }.distinct().size == 1 &&
            candidates.any { it.releaseDate != null || it.durationMs != null }
        if (consistentCrossSource) {
            // 多来源一致证据仍不是 ISRC/指纹级证据：必须标记为 provisional，不永久化。
            val key = listOf(
                CatalogTextNormalizer.normalizeTitle(candidates.first().title),
                artistKey(candidates.first().artists),
                candidates.first().version.kinds.sortedBy { it.name }.joinToString(","),
                candidates.firstNotNullOfOrNull { it.releaseDate?.trim() }.orEmpty(),
                candidates.firstNotNullOfOrNull { it.durationMs?.toString() }.orEmpty(),
            ).joinToString("|")
            return StableCatalogIdentity(
                id = "rec-ev-${hash(key)}",
                kind = CatalogIdentityKind.RECORDING,
                confidence = matchConfidence.coerceIn(0.0, 0.89),
                provisional = true,
                legacyId = legacyId,
                evidence = listOf("multi_source_evidence", "provisional=true"),
            )
        }
        val source = candidates.firstOrNull()
        return StableCatalogIdentity(
            id = if (source == null) "src-unknown" else sourceTrackId(source.providerId, source.source.trackId),
            kind = CatalogIdentityKind.SOURCE_TRACK,
            confidence = if (source == null) 0.0 else 1.0,
            provisional = true,
            legacyId = legacyId,
            evidence = listOf("source_level_identity", "provisional=true"),
        )
    }

    /** 作品身份：只由归一化标题与主艺术家决定，不含版本，不用作录音合并键。 */
    fun compositionId(title: String, artists: List<ArtistRef>): String =
        "cmp-${hash("${CatalogTextNormalizer.normalizeTitle(title)}|${artistKey(artists)}")}"

    /** 发行版本身份：专辑 + 发行日期 + 版本标记；信息不全返回 null。 */
    fun releaseId(album: String?, releaseDate: String?, version: RecordingVersion): String? {
        val albumKey = CatalogTextNormalizer.normalizeAlbum(album)
        if (albumKey.isBlank() || releaseDate.isNullOrBlank() && version.kinds.isEmpty()) return null
        return "rel-${hash("$albumKey|${releaseDate.orEmpty()}|${version.kinds.sortedBy { it.name }.joinToString(",")}")}"
    }

    fun sourceTrackId(providerId: String, trackId: String): String =
        "src-${hash("$providerId|$trackId")}"

    /** 由 K6.13 标题派生 ID 迁移到 V2；不修改旧 ID 本身，只记录映射。 */
    fun migrate(legacyCanonicalId: String, identity: StableCatalogIdentity): CatalogIdentityMigration =
        CatalogIdentityMigration(
            legacyCanonicalId = legacyCanonicalId,
            newCanonicalId = identity.id,
            identityVersion = CatalogModelVersion.V2,
            provisional = identity.provisional,
            evidence = identity.evidence,
        )

    /**
     * 将历史 MergedCatalogTrack 升级到 V2。
     *
     * - 已经是 V2 的数据原样返回，避免重复迁移覆盖证据；
     * - 有来源候选时重新解析稳定身份，旧 ID 保留在 [MergedCatalogTrack.legacyCanonicalId]；
     * - 无来源候选时保留原 ID，但必须标记为 provisional，不能当作稳定录音 ID 使用。
     */
    fun migrate(track: MergedCatalogTrack): MergedCatalogTrack {
        if (track.identityVersion == CatalogModelVersion.V2) return track
        val legacyId = track.legacyCanonicalId ?: track.canonicalTrackId
        val resolved = if (track.sources.isEmpty()) {
            StableCatalogIdentity(
                id = track.canonicalTrackId,
                kind = track.identityKind,
                confidence = 0.0,
                provisional = true,
                legacyId = legacyId,
                evidence = listOf("legacy_v1_without_sources", "provisional=true"),
            )
        } else {
            resolve(track.sources, track.matchStatus, track.matchConfidence)
        }
        return track.copy(
            canonicalTrackId = resolved.id,
            identityVersion = CatalogModelVersion.V2,
            identityKind = resolved.kind,
            identityConfidence = resolved.confidence,
            identityProvisional = resolved.provisional,
            legacyCanonicalId = legacyId,
            compositionId = compositionId(track.title, track.artists),
            releaseId = releaseId(track.album, track.releaseDate, track.version),
        )
    }

    /**
     * 将历史 CanonicalTrack 标记为待重新识别。
     *
     * CanonicalTrack 不携带完整来源候选，无法凭空升级为稳定录音 ID；
     * 因此只补全迁移字段，并保留 [CanonicalTrack.identityProvisional]=true。
     */
    fun migrate(track: CanonicalTrack): CanonicalTrack {
        if (track.identityVersion == CatalogModelVersion.V2 && !track.identityProvisional) return track
        return track.copy(
            identityVersion = CatalogModelVersion.V1,
            identityConfidence = 0.0,
            identityProvisional = true,
            legacyCanonicalId = track.legacyCanonicalId ?: track.canonicalTrackId,
        )
    }

    private fun legacyId(candidate: CatalogTrackCandidate?): String {
        if (candidate == null) return "ct-empty"
        val input = "${CatalogTextNormalizer.normalizeTitle(candidate.title)}|" +
            "${candidate.artists.map { CatalogTextNormalizer.normalizeArtist(it.name) }.sorted().joinToString(",")}|" +
            candidate.version.kinds.sortedBy { it.name }.joinToString(",")
        var value = 0xcbf29ce484222325UL
        input.forEach { char ->
            value = value xor char.code.toULong()
            value *= 0x100000001b3UL
        }
        return "ct-" + value.toString(16).padStart(16, '0')
    }

    private fun hash(value: String): String {
        var left = 0xcbf29ce484222325UL
        var right = 0x9e3779b97f4a7c15UL
        value.forEach { char ->
            left = (left xor char.code.toULong()) * 0x100000001b3UL
            right = (right + char.code.toULong() + (left shl 7)) * 0x100000001b3UL
        }
        return (left.toString(16) + right.toString(16)).take(24)
    }

    private fun normalizeIsrc(value: String?): String? = value
        ?.trim()
        ?.uppercase()
        ?.filter { it.isLetterOrDigit() }
        ?.takeIf { it.length >= 8 }

    private fun normalizeToken(value: String?): String? = value?.trim()?.takeIf { it.isNotBlank() }

    private fun artistKey(artists: List<ArtistRef>): String = artists
        .map { CatalogTextNormalizer.normalizeArtist(it.name) }
        .filter(String::isNotBlank)
        .sorted()
        .joinToString(",")
}

@Serializable
data class CatalogIdentityMigration(
    val legacyCanonicalId: String,
    val newCanonicalId: String,
    val identityVersion: CatalogModelVersion,
    val provisional: Boolean,
    val evidence: List<String>,
)
