package org.feeluown.mobile

/**
 * 本地曲库增强适配层。
 *
 * 复用既有 [MusicTrack] 与 [LocalTrackMetadata]，只补充音质证据、SHA-256、重复检测与
 * 在线匹配的纯领域逻辑；不移动、不删除任何用户文件，也不擅自把本地播放切换为在线播放。
 */
object LocalLibraryEnhancer {
    /**
     * 把本地曲目与已解析的音质证据/SHA-256 组装为统一本地资产记录。
     * 音质证据缺省时保持 UNKNOWN，不因扩展名或文件名升级档位。
     */
    fun toAudioAsset(
        track: MusicTrack,
        quality: QualityEvidence = QualityEvidence(),
        sha256: String? = null,
        fileSizeBytes: Long? = null,
        fileName: String = "",
    ): LocalAudioAsset = LocalAudioAsset(
        trackId = track.id,
        uri = track.localUri.orEmpty(),
        fileName = fileName,
        fileSizeBytes = fileSizeBytes ?: quality.fileSizeBytes ?: 0L,
        sha256 = sha256 ?: quality.sha256.orEmpty(),
        quality = quality.classified(),
        title = track.title,
        artists = track.artists,
        album = track.album,
        durationMs = track.durationMs ?: quality.durationMs,
    )

    /** 从音频字节检查并生成本地资产；无法识别格式时返回 null，不抛异常。 */
    fun inspectTrack(
        track: MusicTrack,
        bytes: ByteArray,
        fileName: String = "",
        masterProvenance: String? = null,
    ): LocalAudioAsset? = LocalAudioFileInspector.inspect(
        bytes = bytes,
        trackId = track.id,
        uri = track.localUri.orEmpty(),
        fileName = fileName,
        title = track.title,
        artists = track.artists,
        album = track.album,
        durationMs = track.durationMs,
        masterProvenance = masterProvenance,
    )

    /** 流式检查入口：平台负责分批读取与哈希，公共层只做格式识别和资产组装。 */
    fun inspectFromStream(
        track: MusicTrack,
        headerBytes: ByteArray,
        fileSizeBytes: Long,
        sha256: String,
        fileName: String = "",
        masterProvenance: String? = null,
    ): LocalAudioAsset = LocalAudioFileInspector.inspectFromStream(
        headerBytes = headerBytes,
        fileSizeBytes = fileSizeBytes,
        sha256 = sha256,
        trackId = track.id,
        uri = track.localUri.orEmpty(),
        fileName = fileName,
        title = track.title,
        artists = track.artists,
        album = track.album,
        durationMs = track.durationMs,
        masterProvenance = masterProvenance,
    )

    /** 把真实扫描结果写回曲目；检查失败时保持原字段，不把未知音质升级为高音质。 */
    fun trackWithInspection(track: MusicTrack, asset: LocalAudioAsset?): MusicTrack {
        if (asset == null) return track
        return track.copy(
            quality = asset.quality,
            sha256 = asset.sha256.takeIf { it.isNotBlank() } ?: track.sha256,
            fileSizeBytes = asset.fileSizeBytes.takeIf { it > 0 } ?: track.fileSizeBytes,
        )
    }

    /** 把真实扫描结果写回元数据覆盖；不覆盖调用方显式传入的标题/歌手/专辑。 */
    fun metadataWithInspection(metadata: LocalTrackMetadata, asset: LocalAudioAsset?): LocalTrackMetadata {
        if (asset == null) return metadata
        return metadata.copy(
            quality = asset.quality,
            sha256 = asset.sha256.takeIf { it.isNotBlank() } ?: metadata.sha256,
            fileSizeBytes = asset.fileSizeBytes.takeIf { it > 0 } ?: metadata.fileSizeBytes,
        )
    }

    /** 分析本地重复与在线匹配，只产出建议，不执行删除或切换。 */
    fun analyze(
        assets: List<LocalAudioAsset>,
        onlineTracks: List<MergedCatalogTrack> = emptyList(),
    ): LocalLibraryEnhancementReport {
        val duplicateGroups = LocalLibraryDuplicateDetector.analyze(assets)
        val matches = if (onlineTracks.isEmpty()) {
            emptyList()
        } else {
            assets.flatMap { asset -> LocalOnlineMatcher.findMatches(asset, onlineTracks) }
                .sortedWith(compareByDescending<LocalOnlineMatch> { it.confidence }.thenBy { it.localTrackId })
        }
        return LocalLibraryEnhancementReport(
            duplicateGroups = duplicateGroups,
            onlineMatches = matches,
            autoDeleteEnabled = false,
            autoSwitchToOnlineEnabled = false,
        )
    }

    /** 生成备份；始终声明不复制用户原始音频文件。 */
    fun buildBackup(
        createdAt: String,
        playlists: List<LocalPlaylistBackup> = emptyList(),
        favoriteTrackIds: List<String> = emptyList(),
        metadataOverrides: Map<String, LocalTrackMetadata> = emptyMap(),
        lyricPreferences: Map<String, String> = emptyMap(),
        localFileLinks: Map<String, String> = emptyMap(),
    ): LocalLibraryBackup = LocalLibraryBackup(
        createdAt = createdAt,
        playlists = playlists,
        favoriteTrackIds = favoriteTrackIds,
        metadataOverrides = metadataOverrides,
        lyricPreferences = lyricPreferences,
        localFileLinks = localFileLinks,
        copiesAudioFiles = false,
    )

    /**
     * 恢复备份时只合并元数据覆盖与歌词偏好，不覆盖已有本地文件关联中的有效值，
     * 也不触碰任何音频文件。无效备份返回 null。
     */
    fun restoreBackup(
        payload: String,
        existingMetadataOverrides: Map<String, LocalTrackMetadata> = emptyMap(),
        existingLyricPreferences: Map<String, String> = emptyMap(),
    ): LocalLibraryRestoreResult? {
        val backup = LocalLibraryBackupCodec.decode(payload) ?: return null
        if (backup.copiesAudioFiles) return null
        val mergedOverrides = backup.metadataOverrides + existingMetadataOverrides
        val mergedLyrics = backup.lyricPreferences + existingLyricPreferences
        return LocalLibraryRestoreResult(
            playlists = backup.playlists,
            favoriteTrackIds = backup.favoriteTrackIds,
            metadataOverrides = mergedOverrides,
            lyricPreferences = mergedLyrics,
            localFileLinks = backup.localFileLinks,
        )
    }
}

data class LocalLibraryEnhancementReport(
    val duplicateGroups: List<LocalDuplicateGroup>,
    val onlineMatches: List<LocalOnlineMatch>,
    val autoDeleteEnabled: Boolean,
    val autoSwitchToOnlineEnabled: Boolean,
)

data class LocalLibraryRestoreResult(
    val playlists: List<LocalPlaylistBackup>,
    val favoriteTrackIds: List<String>,
    val metadataOverrides: Map<String, LocalTrackMetadata>,
    val lyricPreferences: Map<String, String>,
    val localFileLinks: Map<String, String>,
)
