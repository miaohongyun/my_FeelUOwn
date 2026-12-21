package org.feeluown.mobile

import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** 原创授权曲库导入请求；仅接受真实授权证据，测试夹具必须显式标记。 */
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
 * 原创授权曲库导入工具原型（内部工具，不进入用户默认来源）。
 *
 * 流程：识别音频头 -> 计算 SHA-256 -> 生成音质证据 -> 校验权利链与授权文件 -> 生成曲库条目。
 * 未取得授权的曲目不会生成可进入生产曲库的条目；原始母带路径与分发路径分离记录。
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

        if (request.catalogId.isBlank()) errors += "缺少曲库条目 ID"
        if (request.title.isBlank()) errors += "缺少作品名称"
        if (request.artists.none { it.name.isNotBlank() }) errors += "缺少作者信息"

        val detected = AudioFileQualityParser.detect(audioBytes)
        if (detected == null) {
            errors += "无法识别音频格式或文件损坏"
            return AuthorizedCatalogImportResult(errors = errors, warnings = warnings)
        }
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
        if (request.rightsChain.workCopyrightEvidence.isNullOrBlank()) {
            warnings += "未提供词曲著作权证据"
        }
        if (request.rightsChain.recordingCopyrightEvidence.isNullOrBlank()) {
            warnings += "未提供录音制品权证据"
        }
        if (request.rightsChain.thirdPartyVoiceBankEvidence.isNullOrBlank() &&
            request.rightsChain.performerEvidence.isNullOrBlank()
        ) {
            warnings += "未说明表演者/第三方声库情况，需人工复核"
        }
        if (!request.rights.isPlayAllowed) {
            errors += "播放授权未通过，不能进入曲库"
        }
        if (request.isTestFixture) {
            warnings += "测试夹具：仅用于自动化验证，不得进入生产曲库"
        }

        if (errors.isNotEmpty()) {
            return AuthorizedCatalogImportResult(errors = errors, warnings = warnings)
        }

        val sha256 = LocalAudioFileInspector.sha256Hex(audioBytes)
        val quality = AudioFileQualityParser.toQualityEvidence(
            detected = detected,
            fileSizeBytes = audioBytes.size.toLong(),
            sha256 = sha256,
            masterProvenance = request.masterProvenance,
            transcodeHistory = request.transcodeHistory,
        ).classified()
        val status = if (request.isTestFixture) AuthorizedCatalogStatus.DRAFT else AuthorizedCatalogStatus.ACTIVE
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
            licenseDocumentSha256 = request.licenseDocumentSha256,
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

    fun suspendEntry(entry: AuthorizedCatalogEntry, now: String): AuthorizedCatalogEntry =
        entry.withStatus(AuthorizedCatalogStatus.SUSPENDED, now)

    fun revokeEntry(entry: AuthorizedCatalogEntry, now: String): AuthorizedCatalogEntry =
        entry.withStatus(AuthorizedCatalogStatus.REVOKED, now)

    fun takedownEntry(entry: AuthorizedCatalogEntry, now: String): AuthorizedCatalogEntry =
        entry.withStatus(AuthorizedCatalogStatus.TAKEDOWN, now)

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

    /** 仅导出可进入生产曲库的条目；测试夹具与已下架条目被排除。 */
    fun exportProductionJson(entries: List<AuthorizedCatalogEntry>): String {
        val production = entries.filter(AuthorizedCatalogPolicy::canEnterProduction)
        return json.encodeToString(production)
    }

    fun exportEntryJson(entry: AuthorizedCatalogEntry): String = json.encodeToString(entry)

    fun parseEntry(payload: String): AuthorizedCatalogEntry? = runCatching {
        json.decodeFromString<AuthorizedCatalogEntry>(payload)
    }.getOrNull()
}
