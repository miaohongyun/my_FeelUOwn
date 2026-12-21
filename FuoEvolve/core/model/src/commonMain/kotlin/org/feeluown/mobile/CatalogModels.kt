package org.feeluown.mobile

import kotlinx.serialization.Serializable

/** 统一曲库中的艺术家引用；保留稳定 ID 时优先使用，缺失时以归一化名称参与匹配。 */
@Serializable
data class ArtistRef(
    val artistId: String? = null,
    val name: String,
    val role: String = "primary",
)

/** 录音版本。一个录音可以同时带多个标记（例如 Live + Cover）。 */
@Serializable
data class RecordingVersion(
    val kinds: Set<SongVersionKind> = emptySet(),
    val editionLabel: String? = null,
) {
    val isStudio: Boolean get() = kinds.isEmpty()
}

/** 来源平台内的曲目引用；一个 CanonicalTrack 可以对应多个来源曲目。 */
@Serializable
data class SourceTrackRef(
    val providerId: String,
    val trackId: String,
    val providerName: String? = null,
    val sourceUrl: String? = null,
    val isFullTrack: Boolean = true,
    val isPreview: Boolean = false,
    val durationMs: Long? = null,
)

/** 统一曲目实体，只描述“这首歌是什么”，不携带某个来源的临时播放地址。 */
@Serializable
data class CanonicalTrack(
    val canonicalTrackId: String,
    val title: String,
    val artists: List<ArtistRef>,
    val albumId: String? = null,
    val releaseDate: String? = null,
    val language: String? = null,
    val durationMs: Long? = null,
    val version: RecordingVersion = RecordingVersion(),
    val coverUrl: String? = null,
    val isrc: String? = null,
    val sourceTrackIds: List<SourceTrackRef> = emptyList(),
    val recordingIdentity: RecordingIdentity? = null,
    /**
     * K6.14：身份模型版本与证据。
     *
     * 旧数据没有这些字段，反序列化时必须保守标记为 V1/provisional；
     * 只有经过 [StableCatalogIdentityResolver] 重新解析后才升级为 V2。
     */
    val identityVersion: CatalogModelVersion = CatalogModelVersion.V1,
    val identityKind: CatalogIdentityKind = CatalogIdentityKind.RECORDING,
    val identityConfidence: Double = 0.0,
    val identityProvisional: Boolean = true,
    val legacyCanonicalId: String? = null,
)

@Serializable
enum class RecordingMatchStatus {
    SAME_RECORDING,
    LIKELY_SAME_RECORDING,
    DIFFERENT_RECORDING,
    UNCERTAIN,
}

/** 录音身份证据；confidence 只描述本次比较，不代表版权或许可状态。 */
@Serializable
data class RecordingIdentity(
    val isrc: String? = null,
    val normalizedTitle: String = "",
    val normalizedArtists: Set<String> = emptySet(),
    val album: String? = null,
    val durationMs: Long? = null,
    val releaseDate: String? = null,
    val version: RecordingVersion = RecordingVersion(),
    val audioFingerprint: String? = null,
    val confidence: Double = 0.0,
    val status: RecordingMatchStatus = RecordingMatchStatus.UNCERTAIN,
    val evidence: List<String> = emptyList(),
)

@Serializable
data class RecordingMatch(
    val status: RecordingMatchStatus,
    val confidence: Double,
    val evidence: List<String>,
)

@Serializable
enum class SourcePlatform {
    ANDROID,
    IOS,
    DESKTOP,
}

@Serializable
enum class SourceLoginMode {
    NONE,
    OAUTH,
    COOKIE,
    HEADERS,
    WEBVIEW,
}

@Serializable
enum class SourceHealthStatus {
    HEALTHY,
    DEGRADED,
    UNAVAILABLE,
    UNKNOWN,
}

/** 来源能力声明；与具体 Provider 实现解耦，供搜索、排序和播放路由共同读取。 */
@Serializable
data class SourceCapabilityDeclaration(
    val providerId: String,
    val canSearch: Boolean = false,
    val canProvideMetadata: Boolean = false,
    val canResolvePlayback: Boolean = false,
    val canProvideFullTrack: Boolean = false,
    val canProvideHighQuality: Boolean = false,
    val canProvideLicenseInfo: Boolean = false,
    val canDownload: Boolean = false,
    val requiresLogin: Boolean = false,
    val requiresMembership: Boolean = false,
    val supportedPlatforms: Set<SourcePlatform> = SourcePlatform.entries.toSet(),
    val regionAvailability: Set<String> = setOf("GLOBAL"),
    val loginMode: SourceLoginMode = SourceLoginMode.NONE,
    val healthStatus: SourceHealthStatus = SourceHealthStatus.UNKNOWN,
)

@Serializable
enum class QualityTier {
    LOSSLESS_VERIFIED,
    LOSSLESS_FORMAT_ONLY,
    HIGH_BITRATE_LOSSY,
    STANDARD_AUDIO,
    UNKNOWN,
}

@Serializable
enum class QualityVerificationMethod {
    DECLARED,
    CONTAINER_HEADER,
    DECODER_REPORT,
    SPECTRAL_ANALYSIS,
    FINGERPRINT,
    UNKNOWN,
}

/**
 * 统一音质证据。音质结论必须与版权证据分离；扩展名、标题里的 Hi-Res、码率标签都不能
 * 单独升级为 LOSSLESS_VERIFIED。
 */
@Serializable
data class QualityEvidence(
    val codec: String? = null,
    val container: String? = null,
    val bitrateKbps: Int? = null,
    val sampleRateHz: Int? = null,
    val bitDepth: Int? = null,
    val channels: Int? = null,
    val durationMs: Long? = null,
    val fileSizeBytes: Long? = null,
    val sha256: String? = null,
    val masterProvenance: String? = null,
    val transcodeHistory: List<String> = emptyList(),
    val verificationMethod: QualityVerificationMethod = QualityVerificationMethod.UNKNOWN,
    val qualityTier: QualityTier = QualityTier.UNKNOWN,
) {
    /** 用当前字段重新计算档位；调用方不应信任外部传入的 qualityTier 而不校验。 */
    fun classified(): QualityEvidence = copy(qualityTier = classifyQualityTier(this))
}

@Serializable
enum class RightsPermissionStatus {
    ALLOWED,
    DENIED,
    UNKNOWN,
    NOT_APPLICABLE,
}

/**
 * 曲库层权利绑定。播放、缓存、下载必须分别判断；未知状态绝不自动升级为允许。
 * 下载仍以现有 TrackLicense / evaluateDownloadPermission 为唯一权威门禁。
 */
@Serializable
data class CatalogRightsBinding(
    val license: TrackLicense? = null,
    val playPermission: RightsPermissionStatus = RightsPermissionStatus.UNKNOWN,
    val cachePermission: RightsPermissionStatus = RightsPermissionStatus.UNKNOWN,
    val downloadPermission: RightsPermissionStatus = RightsPermissionStatus.UNKNOWN,
    val evidenceSource: String? = null,
    val verifiedAt: String? = null,
) {
    val isPlayAllowed: Boolean
        get() = playPermission == RightsPermissionStatus.ALLOWED && license?.playLicense == true

    val isCacheAllowed: Boolean
        get() = cachePermission == RightsPermissionStatus.ALLOWED && isPlayAllowed

    val isDownloadAllowed: Boolean
        get() = downloadPermission == RightsPermissionStatus.ALLOWED &&
            license != null &&
            license.downloadLicense &&
            license.personalCopyAllowed &&
            license.platformDownloadAllowed
}

@Serializable
enum class SourceTrustTier {
    LOCAL_USER_SELECTED,
    AUTHORIZED_ONLINE,
    USER_SELECTED_REPLACEMENT,
    OFFICIAL_PARTNER,
    OTHER_AUTHORIZED,
    EXTERNAL_LINK_ONLY,
}

/** 搜索/播放管线中的一条来源候选；不包含临时签名播放地址。 */
@Serializable
data class CatalogTrackCandidate(
    val title: String,
    val artists: List<ArtistRef>,
    val album: String? = null,
    val releaseDate: String? = null,
    val language: String? = null,
    val durationMs: Long? = null,
    val version: RecordingVersion = RecordingVersion(),
    val coverUrl: String? = null,
    val isrc: String? = null,
    val audioFingerprint: String? = null,
    val source: SourceTrackRef,
    val capability: SourceCapabilityDeclaration,
    val quality: QualityEvidence = QualityEvidence(),
    val rights: CatalogRightsBinding = CatalogRightsBinding(),
    val trustTier: SourceTrustTier = SourceTrustTier.OTHER_AUTHORIZED,
    val officialExternalUrl: String? = null,
    val providerOrder: Int = 0,
    val titleMatchScore: Double = 1.0,
    val artistMatchScore: Double = 1.0,
) {
    val providerId: String get() = source.providerId

    val isFullTrack: Boolean
        get() = source.isFullTrack && !source.isPreview

    val isExternalOnly: Boolean
        get() = officialExternalUrl != null &&
            (!capability.canResolvePlayback || !rights.isPlayAllowed || !isFullTrack)
}

@Serializable
data class MergedCatalogTrack(
    val canonicalTrackId: String,
    val title: String,
    val artists: List<ArtistRef>,
    val album: String? = null,
    val releaseDate: String? = null,
    val language: String? = null,
    val durationMs: Long? = null,
    val version: RecordingVersion = RecordingVersion(),
    val coverUrl: String? = null,
    val isrc: String? = null,
    val sources: List<CatalogTrackCandidate>,
    val matchStatus: RecordingMatchStatus = RecordingMatchStatus.UNCERTAIN,
    val matchConfidence: Double = 0.0,
    val bestPlayableSource: CatalogTrackCandidate? = null,
    val bestQuality: QualityEvidence? = null,
    val hasFullTrack: Boolean = false,
    val hasAuthorizedPlayback: Boolean = false,
    val officialExternalUrl: String? = null,
    /**
     * K6.14：稳定身份；provisional 身份不写入用户持久化收藏。
     *
     * 默认值代表 K6.13 及更早的标题派生 ID：可读取，但必须重新解析后才可升级为 V2。
     */
    val identityVersion: CatalogModelVersion = CatalogModelVersion.V1,
    val identityKind: CatalogIdentityKind = CatalogIdentityKind.RECORDING,
    val identityConfidence: Double = 0.0,
    val identityProvisional: Boolean = true,
    val legacyCanonicalId: String? = null,
    val compositionId: String? = null,
    val releaseId: String? = null,
) {
    fun toCanonicalTrack(): CanonicalTrack = CanonicalTrack(
        canonicalTrackId = canonicalTrackId,
        title = title,
        artists = artists,
        albumId = album,
        releaseDate = releaseDate,
        language = language,
        durationMs = durationMs,
        version = version,
        coverUrl = coverUrl,
        isrc = isrc,
        sourceTrackIds = sources.map { it.source },
        identityVersion = identityVersion,
        identityKind = identityKind,
        identityConfidence = identityConfidence,
        identityProvisional = identityProvisional,
        legacyCanonicalId = legacyCanonicalId,
    )
}

@Serializable
data class CatalogSearchResult(
    val query: String,
    val tracks: List<MergedCatalogTrack> = emptyList(),
    val rejectedSourceCount: Int = 0,
    val emptyStateMessage: String? = null,
)

fun catalogRightsFromLicense(
    license: TrackLicense?,
    playPermission: RightsPermissionStatus = if (license?.playLicense == true) {
        RightsPermissionStatus.ALLOWED
    } else {
        RightsPermissionStatus.UNKNOWN
    },
    cachePermission: RightsPermissionStatus = RightsPermissionStatus.UNKNOWN,
    downloadPermission: RightsPermissionStatus = if (
        license != null &&
        license.downloadLicense &&
        license.personalCopyAllowed &&
        license.platformDownloadAllowed &&
        license.downloadPermissionStatus == DownloadPermissionStatus.ALLOWED_PERSONAL
    ) {
        RightsPermissionStatus.ALLOWED
    } else {
        RightsPermissionStatus.UNKNOWN
    },
    evidenceSource: String? = license?.licenseSource,
    verifiedAt: String? = license?.licenseVerifiedAt,
): CatalogRightsBinding = CatalogRightsBinding(
    license = license,
    playPermission = playPermission,
    cachePermission = cachePermission,
    downloadPermission = downloadPermission,
    evidenceSource = evidenceSource,
    verifiedAt = verifiedAt,
)
