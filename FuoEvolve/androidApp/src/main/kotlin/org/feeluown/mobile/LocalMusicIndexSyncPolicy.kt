package org.feeluown.mobile

/**
 * K6.16-B2/B3：本地音乐索引同步的纯判定逻辑。
 *
 * 与 Android SQLite / ContentResolver 解耦，便于 JVM 单元测试覆盖
 * 权限撤销、扫描取消、重复扫描、文件移动/删除、标题相同不同文件等边界。
 */
internal object LocalMusicIndexSyncPolicy {
    data class Reconciliation(
        val mediaIdsToRemove: List<Long>,
        val recordsToUpsert: List<IndexedTrackRecord>,
    )

    /**
     * 仅按 media_id 删除已消失的媒体行；changedRecords 按 local_uri 去重，
     * 绝不按标题合并不同文件。
     */
    fun reconcile(
        currentMediaIds: Set<Long>,
        existingMediaIds: List<Long>,
        changedRecords: List<IndexedTrackRecord>,
    ): Reconciliation {
        val toRemove = existingMediaIds.asSequence()
            .filterNot(currentMediaIds::contains)
            .distinct()
            .toList()
        val toUpsert = linkedMapOf<String, IndexedTrackRecord>()
        changedRecords.forEach { record ->
            val key = record.track.localUri?.takeIf { it.isNotBlank() }
                ?: "media:${record.mediaId}"
            toUpsert[key] = record
        }
        return Reconciliation(toRemove, toUpsert.values.toList())
    }

    /** 是否需要重新流式检查文件并补算 SHA-256 / 音质证据。 */
    fun needsInspection(
        signature: StoredIndexedSignature?,
        dateModified: Long,
        localUri: String,
        assetId: String?,
        lyrics: String?,
    ): Boolean = signature == null ||
        signature.dateModified != dateModified ||
        signature.localUri != localUri ||
        signature.assetId != assetId ||
        signature.sha256.isNullOrBlank() ||
        signature.lyrics != lyrics

    /** 权限撤销或扫描取消时不得用空结果覆盖已有索引。 */
    fun shouldKeepExistingIndex(accessDenied: Boolean, cancelled: Boolean): Boolean =
        accessDenied || cancelled
}
