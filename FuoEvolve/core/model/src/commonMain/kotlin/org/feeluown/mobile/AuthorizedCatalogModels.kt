package org.feeluown.mobile

import kotlinx.serialization.Serializable

@Serializable
enum class AuthorizedCatalogStatus {
    DRAFT,
    ACTIVE,
    SUSPENDED,
    REVOKED,
    TAKEDOWN,
}

@Serializable
data class RightsChainEvidence(
    val authorIdentity: String,
    val workCopyrightEvidence: String? = null,
    val recordingCopyrightEvidence: String? = null,
    val performerEvidence: String? = null,
    val thirdPartyVoiceBankEvidence: String? = null,
    val permissionToStream: Boolean = false,
    val permissionToCache: Boolean = false,
    val permissionToDownload: Boolean = false,
    val permissionToTranscode: Boolean = false,
    val commercialUseAllowed: Boolean = false,
    val attributionRequired: Boolean = true,
    val territory: List<String> = listOf("CN"),
    val validFrom: String? = null,
    val validUntil: String? = null,
    val withdrawalMechanism: String? = null,
)

/**
 * 原创授权曲库条目。只有真实授权文件、原始音源和完整权利链齐全后才允许 ACTIVE；
 * 测试夹具必须显式标记 isTestFixture=true，不能混入生产曲库。
 */
@Serializable
data class AuthorizedCatalogEntry(
    val catalogId: String,
    val title: String,
    val artists: List<ArtistRef>,
    val album: String? = null,
    val releaseDate: String? = null,
    val language: String? = null,
    val durationMs: Long? = null,
    val version: RecordingVersion = RecordingVersion(),
    val originalMasterPath: String? = null,
    val distributionPath: String? = null,
    val sha256: String,
    val quality: QualityEvidence,
    val rights: CatalogRightsBinding,
    val rightsChain: RightsChainEvidence,
    val attributionText: String? = null,
    val licenseDocumentPath: String? = null,
    val licenseDocumentSha256: String? = null,
    val territory: List<String> = rightsChain.territory,
    val validFrom: String? = rightsChain.validFrom,
    val validUntil: String? = rightsChain.validUntil,
    val status: AuthorizedCatalogStatus = AuthorizedCatalogStatus.DRAFT,
    val isTestFixture: Boolean = false,
    val createdAt: String? = null,
    val updatedAt: String? = null,
) {
    val isProductionUsable: Boolean
        get() = !isTestFixture &&
            status == AuthorizedCatalogStatus.ACTIVE &&
            rights.isPlayAllowed &&
            rightsChain.permissionToStream &&
            originalMasterPath.isNullOrBlank().not() &&
            licenseDocumentPath.isNullOrBlank().not() &&
            sha256.isNotBlank()

    fun withStatus(next: AuthorizedCatalogStatus, updatedAt: String): AuthorizedCatalogEntry = copy(
        status = next,
        updatedAt = updatedAt,
    )
}

object AuthorizedCatalogPolicy {
    /** 仅允许完整权利链、非测试夹具且状态 ACTIVE 的条目进入生产曲库。 */
    fun canEnterProduction(entry: AuthorizedCatalogEntry): Boolean = entry.isProductionUsable

    fun canStream(entry: AuthorizedCatalogEntry): Boolean =
        canEnterProduction(entry) && entry.rights.isPlayAllowed

    fun canCache(entry: AuthorizedCatalogEntry): Boolean =
        canEnterProduction(entry) && entry.rights.isCacheAllowed && entry.rightsChain.permissionToCache

    fun canDownload(entry: AuthorizedCatalogEntry): Boolean =
        canEnterProduction(entry) && entry.rights.isDownloadAllowed && entry.rightsChain.permissionToDownload
}
