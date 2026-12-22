package org.feeluown.mobile

import java.util.Locale

/**
 * K6.17-A2：本地音乐索引同步编排。
 *
 * 把 [AndroidIndexedLocalMusicRepository] 中依赖 MediaStore 权限与数据库写入边界的决策集中到
 * 可注入端口的纯编排类，供 JVM 单元测试直接驱动真实 sqlite-jdbc 数据库执行，无需 Android 设备。
 *
 * 关键不变式：
 * - [MediaStoreAudioQueryOutcome.AccessDenied] / [MediaStoreAudioQueryOutcome.QueryReturnedNull]
 *   一律保留既有索引、元数据、歌词与 SHA-256，且不更新 fingerprint / initialized；
 * - 只有 [MediaStoreAudioQueryOutcome.Rows] 才允许进入 syncIndex；
 * - 扫描取消（isActive=false）不写入半成品；
 * - 图片封面查询失败被隔离为空封面映射，不影响歌曲索引。
 */
internal class LocalMusicIndexSyncCoordinator(
    private val audioQuery: MediaStoreAudioQueryPort,
    private val store: () -> IndexedLocalMusicStore,
    private val scanSettings: () -> LocalMusicScanSettings,
    private val coverQuery: () -> Map<String, String>,
    private val lyricsQuery: () -> Map<String, String>,
    private val appLyricsQuery: () -> Map<String, String>,
    private val metadataOverridesQuery: () -> Map<String, LocalTrackMetadata>,
    private val metadataOverridesSink: (Map<String, LocalTrackMetadata>) -> Unit,
    private val assetsByUri: () -> Map<String, OfflineAsset>,
    private val inspect: (IndexedAudioRow, MusicTrack, () -> Boolean) -> LocalAudioAsset?,
    private val coverUriOf: (String, Long) -> String,
    private val logWarning: (String) -> Unit = {},
    private val tag: String = "IndexedLocalMusic",
) {
    fun isDatabaseStale(): Boolean {
        val db = store()
        if (db.indexMeta(INDEX_KEY_LAYOUT_VERSION) != INDEX_LAYOUT_VERSION) return true
        val rows = when (val outcome = audioQuery.queryAudioRows()) {
            is MediaStoreAudioQueryOutcome.Rows -> outcome.rows
            MediaStoreAudioQueryOutcome.AccessDenied,
            MediaStoreAudioQueryOutcome.QueryReturnedNull,
            -> {
                // K6.17-A1：权限被拒或查询返回 null 时保留既有索引，不判定为过期也不触发清空重扫。
                logWarning("$tag: MediaStore audio unavailable in isDatabaseStale; keep existing index")
                return false
            }
        }
        if (db.indexMeta(INDEX_KEY_FINGERPRINT) != mediaFingerprint(rows)) return true
        val stored = db.readStoredSignatures()
        val assets = assetsByUri()
        val folderLyrics = lyricsQuery()
        val appLyrics = appLyricsQuery()
        return rows.any { row ->
            val uri = row.uri
            val signature = stored[row.mediaId] ?: return@any true
            signature.localUri != uri ||
                signature.assetId != assets[uri]?.id ||
                signature.sha256.isNullOrBlank() ||
                signature.lyrics != row.indexedLyrics(folderLyrics, appLyrics)
        }
    }

    fun refreshDatabase(isActive: () -> Boolean): List<MusicTrack> {
        val db = store()
        val rows = when (val outcome = audioQuery.queryAudioRows()) {
            is MediaStoreAudioQueryOutcome.Rows -> outcome.rows
            MediaStoreAudioQueryOutcome.AccessDenied,
            MediaStoreAudioQueryOutcome.QueryReturnedNull,
            -> {
                // K6.17-A1：权限撤销或查询不可用后绝不能用空集合调用 syncIndex 清空已有本地歌曲索引。
                logWarning("$tag: MediaStore audio unavailable; keep existing index")
                return db.readIndexedTracks(scanSettings())
            }
        }
        val fingerprint = mediaFingerprint(rows)
        // K6.17-A1：图片封面查询失败被隔离，不影响歌曲索引写入。
        val imageCovers = runCatching(coverQuery).getOrDefault(emptyMap())
        val fallbackCovers = rows
            .groupBy { it.directory.id }
            .mapValues { (_, directoryRows) ->
                directoryRows
                    .sortedWith(
                        compareBy<IndexedAudioRow> { it.displayName.lowercase(Locale.ROOT) }
                            .thenBy { it.mediaId },
                    )
                    .firstOrNull()
                    ?.let { coverUriOf(it.uri, it.albumId) }
            }
        val directories = rows
            .map { it.directory }
            .distinctBy { it.id }
            .map { directory ->
                directory.copy(coverUrl = imageCovers[directory.id] ?: fallbackCovers[directory.id])
            }

        val assets = assetsByUri()
        val metadataOverrides = metadataOverridesQuery().toMutableMap()
        val folderLyrics = lyricsQuery()
        val appLyrics = appLyricsQuery()
        val stored = db.readStoredSignatures()
        val currentIds = rows.mapTo(linkedSetOf()) { it.mediaId }
        val changed = rows.mapNotNull { row ->
            val uri = row.uri
            val asset = assets[uri]
            val signature = stored[row.mediaId]
            val lyrics = row.indexedLyrics(folderLyrics, appLyrics)
            if (!LocalMusicIndexSyncPolicy.needsInspection(
                    signature = signature,
                    dateModified = row.dateModified,
                    localUri = uri,
                    assetId = asset?.id,
                    lyrics = lyrics,
                )
            ) {
                return@mapNotNull null
            }
            val metadataOverride = metadataOverrides[uri]
            val baseTrack = row.toTrack(
                asset = asset,
                metadataOverride = metadataOverride,
                lyrics = lyrics,
                coverUriOf = coverUriOf,
            )
            val inspected = inspect(row, baseTrack, isActive)
            if (inspected != null && metadataOverride != null) {
                metadataOverrides[uri] = LocalLibraryEnhancer.metadataWithInspection(metadataOverride, inspected)
            }
            row.toRecord(
                baseTrack = LocalLibraryEnhancer.trackWithInspection(baseTrack, inspected),
                directory = row.directory,
                mediaId = row.mediaId,
                dateAdded = row.dateAdded,
                dateModified = row.dateModified,
                assetId = asset?.id,
            )
        }
        metadataOverridesSink(metadataOverrides)
        // K6.17-A2：取消中的扫描不得继续写入索引或覆盖已有数据。
        if (!isActive()) return db.readIndexedTracks(scanSettings())
        db.inTransaction {
            val existingIds = db.existingMediaIds()
            val reconciliation = LocalMusicIndexSyncPolicy.reconcile(currentIds, existingIds, changed)
            reconciliation.mediaIdsToRemove.forEach(db::deleteTrack)
            reconciliation.recordsToUpsert.forEach(db::replaceTrack)
            db.clearDirectories()
            directories.forEach(db::replaceDirectory)
            db.putIndexMeta(INDEX_KEY_INITIALIZED, "1")
            db.putIndexMeta(INDEX_KEY_LAYOUT_VERSION, INDEX_LAYOUT_VERSION)
            db.putIndexMeta(INDEX_KEY_FINGERPRINT, fingerprint)
        }
        return db.readIndexedTracks(scanSettings())
    }
}
