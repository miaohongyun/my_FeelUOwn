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
enum class AuthorizedCatalogReviewStatus {
    UNREVIEWED,
    PENDING_REVIEW,
    APPROVED,
    REJECTED,
}

/**
 * 由具备文件访问能力的宿主工具预先读取并验证过的文件证据。
 * 导入器本身不访问文件系统，也不接受只有路径、没有验证结果的声明。
 */
@Serializable
data class AuthorizedFileEvidence(
    val path: String,
    val exists: Boolean = false,
    val declaredSha256: String? = null,
    val verifiedSha256: String? = null,
    val verifiedAt: String? = null,
    val verificationSource: String? = null,
) {
    val isVerified: Boolean
        get() = path.isNotBlank() && exists &&
            !declaredSha256.isNullOrBlank() && !verifiedSha256.isNullOrBlank() &&
            declaredSha256.equals(verifiedSha256, ignoreCase = true) &&
            SHA256_PATTERN.matches(declaredSha256) &&
            !verifiedAt.isNullOrBlank() && !verificationSource.isNullOrBlank()

    private companion object {
        val SHA256_PATTERN = Regex("^[0-9a-fA-F]{64}$")
    }
}

/** 作者联系与授权回应证据；必须由真实外部流程提供，导入器不得生成。 */
@Serializable
data class AuthorContactRecord(
    val contactId: String,
    val creatorIdentity: String,
    val channel: String,
    val contactedAt: String,
    val responseEvidencePath: String? = null,
    val consentEvidencePath: String? = null,
    val verifiedBy: String? = null,
    val creatorConfirmed: Boolean = false,
) {
    val isVerified: Boolean
        get() = contactId.isNotBlank() && creatorIdentity.isNotBlank() && channel.isNotBlank() &&
            contactedAt.isNotBlank() && !responseEvidencePath.isNullOrBlank() &&
            !consentEvidencePath.isNullOrBlank() && !verifiedBy.isNullOrBlank() && creatorConfirmed
}

@Serializable
data class RightsChainEvidence(
    val authorIdentity: String,
    val workCopyrightEvidence: String? = null,
    val recordingCopyrightEvidence: String? = null,
    val performerEvidence: String? = null,
    val thirdPartyVoiceBankEvidence: String? = null,
    val streamPermissionEvidencePath: String? = null,
    val cachePermissionEvidencePath: String? = null,
    val downloadPermissionEvidencePath: String? = null,
    val transcodePermissionEvidencePath: String? = null,
    val commercialUseEvidencePath: String? = null,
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
    val masterFileEvidence: AuthorizedFileEvidence? = null,
    val licenseFileEvidence: AuthorizedFileEvidence? = null,
    val contactRecord: AuthorContactRecord? = null,
    val reviewStatus: AuthorizedCatalogReviewStatus = AuthorizedCatalogReviewStatus.UNREVIEWED,
    val reviewedBy: String? = null,
    val reviewedAt: String? = null,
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
            reviewStatus == AuthorizedCatalogReviewStatus.APPROVED &&
            rights.isPlayAllowed &&
            rightsChain.permissionToStream &&
            originalMasterPath.isNullOrBlank().not() &&
            licenseDocumentPath.isNullOrBlank().not() &&
            sha256.isNotBlank() &&
            masterFileEvidence?.isVerified == true &&
            licenseFileEvidence?.isVerified == true &&
            contactRecord?.isVerified == true &&
            !reviewedBy.isNullOrBlank() && !reviewedAt.isNullOrBlank()

    fun withStatus(next: AuthorizedCatalogStatus, updatedAt: String): AuthorizedCatalogEntry = copy(
        status = next,
        updatedAt = updatedAt,
    )

    /** 审核通过只能由外部 reviewer 显式写入；未审核或被驳回不会进入生产曲库。 */
    fun withApproval(
        reviewer: String,
        reviewedAt: String,
        reviewStatus: AuthorizedCatalogReviewStatus,
    ): AuthorizedCatalogEntry = copy(
        reviewStatus = reviewStatus,
        reviewedBy = reviewer.takeIf { it.isNotBlank() },
        reviewedAt = reviewedAt.takeIf { it.isNotBlank() },
        updatedAt = reviewedAt,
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
