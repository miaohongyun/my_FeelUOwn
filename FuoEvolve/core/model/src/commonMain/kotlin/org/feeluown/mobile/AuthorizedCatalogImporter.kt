package org.feeluown.mobile

import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** 原创授权曲库导入请求；只接受外部已验证的文件/联系证据，测试夹具必须显式标记。 */
@Serializable
data class AuthorizedCatalogImportRequest(
    val catalogId: String,
    val title: String,
    val artists: List<ArtistRef>,
    val album: String? = null,
    val releaseDate: String? = null,
    val language: String? = null,
    val version: RecordingVersion = RecordingVersion(),
    val originalMasterPath: String? = null,
    val distributionPath: String? = null,
    val licenseDocumentPath: String? = null,
    val licenseDocumentSha256: String? = null,
    val masterFileEvidence: AuthorizedFileEvidence? = null,
    val licenseFileEvidence: AuthorizedFileEvidence? = null,
    val contactRecord: AuthorContactRecord? = null,
    val reviewStatus: AuthorizedCatalogReviewStatus = AuthorizedCatalogReviewStatus.UNREVIEWED,
    val reviewer: String? = null,
    val reviewedAt: String? = null,
    val rightsChain: RightsChainEvidence,
    val rights: CatalogRightsBinding,
    val attributionText: String? = null,
    val masterProvenance: String? = null,
    val transcodeHistory: List<String> = emptyList(),
    val isTestFixture: Boolean = false,
    val now: String,
)

@Serializable
data class AuthorizedCatalogImportResult(
    val entry: AuthorizedCatalogEntry? = null,
    val errors: List<String> = emptyList(),
    val warnings: List<String> = emptyList(),
) {
    val accepted: Boolean get() = entry != null && errors.isEmpty()
}

/**
 * 原创授权曲库导入工具（内部工具，不进入用户默认来源）。
 *
 * 导入器不访问文件系统，也不生成作者联系或审核记录；宿主必须先提供已验证的
 * [AuthorizedFileEvidence] 与 [AuthorContactRecord]，导入器再逐项强制校验。
 * 未取得完整授权链的曲目不会生成可进入生产曲库的条目。
 */
object AuthorizedCatalogImporter {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }

    fun import(request: AuthorizedCatalogImportRequest, audioBytes: ByteArray): AuthorizedCatalogImportResult {
        val errors = mutableListOf<String>()
        val warnings = mutableListOf<String>()
        val production = !request.isTestFixture

        if (request.catalogId.isBlank()) errors += "缺少曲库条目 ID"
        if (request.title.isBlank()) errors += "缺少作品名称"
        if (request.artists.none { it.name.isNotBlank() }) errors += "缺少作者信息"

        val detected = AudioFileQualityParser.detect(audioBytes)
        if (detected == null) {
            errors += "无法识别音频格式或文件损坏"
            return AuthorizedCatalogImportResult(errors = errors, warnings = warnings)
        }
        val sha256 = LocalAudioFileInspector.sha256Hex(audioBytes)

        if (request.transcodeHistory.isNotEmpty()) {
            warnings += "存在转码记录：${request.transcodeHistory.joinToString(" -> ")}，不按无损母带宣传"
        }
        if (request.masterProvenance.isNullOrBlank()) {
            warnings += "未提供母带来源说明，音质最多为 LOSSLESS_FORMAT_ONLY"
        }
        if (request.originalMasterPath.isNullOrBlank()) {
            errors += "缺少原始母带路径，不能作为授权样板入库"
        }
        if (request.licenseDocumentPath.isNullOrBlank()) {
            errors += "缺少授权文件路径"
        }
        if (!request.rightsChain.permissionToStream) {
            errors += "授权链未明确允许在线播放"
        }
        if (request.rightsChain.authorIdentity.isBlank()) {
            errors += "缺少作者身份说明"
        }
        if (!request.rights.isPlayAllowed) {
            errors += "播放授权未通过，不能进入曲库"
        }

        if (production) {
            validateProductionEvidence(request, sha256, errors)
        } else {
            warnings += "测试夹具：仅用于自动化验证，不得进入生产曲库"
            if (request.rightsChain.workCopyrightEvidence.isNullOrBlank()) warnings += "未提供词曲著作权证据"
            if (request.rightsChain.recordingCopyrightEvidence.isNullOrBlank()) warnings += "未提供录音制品权证据"
            if (request.rightsChain.performerEvidence.isNullOrBlank()) warnings += "未提供表演者权证据"
            if (request.rightsChain.thirdPartyVoiceBankEvidence.isNullOrBlank()) warnings += "未说明第三方声库情况"
        }

        if (request.rightsChain.permissionToDownload && !request.rights.isDownloadAllowed) {
            errors += "声明允许下载，但下载许可字段未全部满足，下载入口保持关闭"
        }
        if (request.rightsChain.permissionToCache && !request.rights.isCacheAllowed) {
            errors += "声明允许缓存，但缓存许可字段未全部满足"
        }

        if (errors.isNotEmpty()) {
            return AuthorizedCatalogImportResult(errors = errors, warnings = warnings)
        }

        val quality = AudioFileQualityParser.toQualityEvidence(
            detected = detected,
            fileSizeBytes = audioBytes.size.toLong(),
            sha256 = sha256,
            masterProvenance = request.masterProvenance,
            transcodeHistory = request.transcodeHistory,
        ).classified()
        val licenseSha256 = request.licenseFileEvidence?.verifiedSha256 ?: request.licenseDocumentSha256
        val status = if (request.isTestFixture) {
            AuthorizedCatalogStatus.DRAFT
        } else {
            AuthorizedCatalogStatus.ACTIVE
        }
        val entry = AuthorizedCatalogEntry(
            catalogId = request.catalogId,
            title = request.title,
            artists = request.artists,
            album = request.album,
            releaseDate = request.releaseDate,
            language = request.language,
            durationMs = detected.durationMs,
            version = request.version,
            originalMasterPath = request.originalMasterPath,
            distributionPath = request.distributionPath,
            sha256 = sha256,
            quality = quality,
            rights = request.rights,
            rightsChain = request.rightsChain,
            attributionText = request.attributionText,
            licenseDocumentPath = request.licenseDocumentPath,
            licenseDocumentSha256 = licenseSha256,
            masterFileEvidence = request.masterFileEvidence,
            licenseFileEvidence = request.licenseFileEvidence,
            contactRecord = request.contactRecord,
            reviewStatus = if (request.isTestFixture) {
                AuthorizedCatalogReviewStatus.UNREVIEWED
            } else {
                request.reviewStatus
            },
            reviewedBy = request.reviewer,
            reviewedAt = request.reviewedAt,
            territory = request.rightsChain.territory,
            validFrom = request.rightsChain.validFrom,
            validUntil = request.rightsChain.validUntil,
            status = status,
            isTestFixture = request.isTestFixture,
            createdAt = request.now,
            updatedAt = request.now,
        )
        if (request.rightsChain.permissionToDownload && !AuthorizedCatalogPolicy.canDownload(entry)) {
            warnings += "声明允许下载，但下载许可字段未全部满足，下载入口保持关闭"
        }
        return AuthorizedCatalogImportResult(entry = entry, warnings = warnings)
    }

    private fun validateProductionEvidence(
        request: AuthorizedCatalogImportRequest,
        audioSha256: String,
        errors: MutableList<String>,
    ) {
        val chain = request.rightsChain
        if (chain.workCopyrightEvidence.isNullOrBlank()) errors += "缺少词曲著作权证据"
        if (chain.recordingCopyrightEvidence.isNullOrBlank()) errors += "缺少录音制品权证据"
        if (chain.performerEvidence.isNullOrBlank()) errors += "缺少表演者权证据"
        if (chain.thirdPartyVoiceBankEvidence.isNullOrBlank()) errors += "缺少第三方声库情况说明"
        if (chain.withdrawalMechanism.isNullOrBlank()) errors += "缺少撤权/下架机制"

        val masterEvidence = request.masterFileEvidence
        if (masterEvidence?.isVerified != true) {
            errors += "母带文件证据未通过存在性与 SHA-256 校验"
        } else if (!masterEvidence.verifiedSha256.equals(audioSha256, ignoreCase = true)) {
            errors += "母带文件 SHA-256 与导入音频字节不一致"
        }
        val licenseEvidence = request.licenseFileEvidence
        if (licenseEvidence?.isVerified != true) {
            errors += "授权文件证据未通过存在性与 SHA-256 校验"
        } else if (request.licenseDocumentSha256.isNullOrBlank() ||
            !request.licenseDocumentSha256.equals(licenseEvidence.verifiedSha256, ignoreCase = true)
        ) {
            errors += "授权文件 SHA-256 声明与验证结果不一致"
        }
        if (request.contactRecord?.isVerified != true) {
            errors += "作者联系与授权回应证据未验证，不得代替作者声明授权"
        }

        if (request.reviewStatus != AuthorizedCatalogReviewStatus.APPROVED) errors += "授权条目未审核通过"
        if (request.reviewer.isNullOrBlank()) errors += "缺少审核人"
        if (request.reviewedAt.isNullOrBlank()) errors += "缺少审核时间"

        if (chain.permissionToStream && chain.streamPermissionEvidencePath.isNullOrBlank()) {
            errors += "缺少在线播放许可证据"
        }
        if (chain.permissionToCache && chain.cachePermissionEvidencePath.isNullOrBlank()) {
            errors += "缺少缓存许可证据"
        }
        if (chain.permissionToDownload && chain.downloadPermissionEvidencePath.isNullOrBlank()) {
            errors += "缺少下载许可证据"
        }
        if (chain.permissionToTranscode && chain.transcodePermissionEvidencePath.isNullOrBlank()) {
            errors += "缺少转码许可证据"
        }
        if (chain.commercialUseAllowed && chain.commercialUseEvidencePath.isNullOrBlank()) {
            errors += "缺少商业使用许可证据"
        }
    }

    fun suspendEntry(entry: AuthorizedCatalogEntry, now: String): AuthorizedCatalogEntry =
        entry.withStatus(AuthorizedCatalogStatus.SUSPENDED, now)

    fun revokeEntry(entry: AuthorizedCatalogEntry, now: String): AuthorizedCatalogEntry =
        entry.withStatus(AuthorizedCatalogStatus.REVOKED, now)

    fun takedownEntry(entry: AuthorizedCatalogEntry, now: String): AuthorizedCatalogEntry =
        entry.withStatus(AuthorizedCatalogStatus.TAKEDOWN, now)

    fun approveEntry(
        entry: AuthorizedCatalogEntry,
        reviewer: String,
        now: String,
    ): AuthorizedCatalogEntry = entry.withApproval(reviewer, now, AuthorizedCatalogReviewStatus.APPROVED)

    fun rejectEntry(
        entry: AuthorizedCatalogEntry,
        reviewer: String,
        now: String,
    ): AuthorizedCatalogEntry = entry.withApproval(reviewer, now, AuthorizedCatalogReviewStatus.REJECTED)

    /** 只有仍可进入生产曲库的条目才能生成播放层记录。 */
    fun toCatalogCandidate(entry: AuthorizedCatalogEntry): CatalogTrackCandidate? {
        if (!AuthorizedCatalogPolicy.canStream(entry)) return null
        return CatalogTrackCandidate(
            title = entry.title,
            artists = entry.artists,
            album = entry.album,
            releaseDate = entry.releaseDate,
            language = entry.language,
            durationMs = entry.durationMs,
            version = entry.version,
            quality = entry.quality.classified(),
            rights = entry.rights,
            source = SourceTrackRef(
                providerId = "authorized-original",
                trackId = entry.catalogId,
                providerName = "原创授权曲库",
                isFullTrack = true,
                durationMs = entry.durationMs,
            ),
            capability = SourceCapabilityDeclaration(
                providerId = "authorized-original",
                canSearch = true,
                canProvideMetadata = true,
                canResolvePlayback = true,
                canProvideFullTrack = true,
                canProvideHighQuality = entry.quality.classified().qualityTier == QualityTier.LOSSLESS_VERIFIED,
                canProvideLicenseInfo = true,
                canDownload = AuthorizedCatalogPolicy.canDownload(entry),
                healthStatus = SourceHealthStatus.HEALTHY,
            ),
            trustTier = SourceTrustTier.AUTHORIZED_ONLINE,
        )
    }

    /** 仅导出可进入生产曲库的条目；测试夹具、未审核与已下架条目被排除。 */
    fun exportProductionJson(entries: List<AuthorizedCatalogEntry>): String {
        val production = entries.filter(AuthorizedCatalogPolicy::canEnterProduction)
        return json.encodeToString(production)
    }

    fun exportEntryJson(entry: AuthorizedCatalogEntry): String = json.encodeToString(entry)

    fun parseEntry(payload: String): AuthorizedCatalogEntry? = runCatching {
        json.decodeFromString<AuthorizedCatalogEntry>(payload)
    }.getOrNull()
}
