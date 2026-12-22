package org.feeluown.mobile

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** K6.16-B2/B3：索引一致性、权限撤销与扫描取消的纯逻辑验证。 */
class LocalMusicIndexSyncPolicyTest {
    private fun record(
        mediaId: Long,
        uri: String,
        title: String = "晴天",
        sourceType: TrackSourceType = TrackSourceType.LocalMediaStore,
        dateModified: Long = 100L,
    ) = IndexedTrackRecord(
        track = MusicTrack(
            id = "local:$uri",
            title = title,
            artists = "周杰伦",
            album = "叶惠美",
            source = if (sourceType == TrackSourceType.Downloaded) "netease" else "local",
            sourceType = sourceType,
            localUri = uri,
        ),
        directory = LocalMusicDirectory("Music/", "歌曲", 0),
        mediaId = mediaId,
        dateAdded = 100L,
        dateModified = dateModified,
        assetId = null,
    )

    @Test
    fun repeatedScanDoesNotRemoveAnyRow() {
        val records = listOf(record(1L, "content://media/1"), record(2L, "content://media/2"))
        val result = LocalMusicIndexSyncPolicy.reconcile(
            currentMediaIds = setOf(1L, 2L),
            existingMediaIds = listOf(1L, 2L),
            changedRecords = emptyList(),
        )
        assertTrue(result.mediaIdsToRemove.isEmpty())
        assertTrue(result.recordsToUpsert.isEmpty())
    }

    @Test
    fun deletedFileRemovesOnlyItsMediaId() {
        val result = LocalMusicIndexSyncPolicy.reconcile(
            currentMediaIds = setOf(1L),
            existingMediaIds = listOf(1L, 2L, 3L),
            changedRecords = emptyList(),
        )
        assertEquals(listOf(2L, 3L), result.mediaIdsToRemove)
    }

    @Test
    fun sameTitleDifferentFilesAreNeverMerged() {
        val first = record(1L, "content://media/1", title = "晴天")
        val second = record(2L, "content://media/2", title = "晴天")
        val result = LocalMusicIndexSyncPolicy.reconcile(
            currentMediaIds = setOf(1L, 2L),
            existingMediaIds = listOf(1L, 2L),
            changedRecords = listOf(first, second),
        )
        assertEquals(2, result.recordsToUpsert.size)
        assertEquals(
            setOf("content://media/1", "content://media/2"),
            result.recordsToUpsert.mapNotNull { it.track.localUri }.toSet(),
        )
    }

    @Test
    fun mediaIdChangeCreatesNewRowWithoutRemovingOtherFiles() {
        val moved = record(99L, "content://media/99")
        val result = LocalMusicIndexSyncPolicy.reconcile(
            currentMediaIds = setOf(1L, 99L),
            existingMediaIds = listOf(1L),
            changedRecords = listOf(moved),
        )
        assertTrue(result.mediaIdsToRemove.isEmpty())
        assertEquals(1, result.recordsToUpsert.size)
        assertEquals("content://media/99", result.recordsToUpsert.single().track.localUri)
    }

    @Test
    fun duplicateUpsertForSameUriKeepsLastRecord() {
        val old = record(1L, "content://media/1", dateModified = 100L)
        val fresh = record(1L, "content://media/1", dateModified = 200L)
        val result = LocalMusicIndexSyncPolicy.reconcile(
            currentMediaIds = setOf(1L),
            existingMediaIds = listOf(1L),
            changedRecords = listOf(old, fresh),
        )
        assertEquals(1, result.recordsToUpsert.size)
        assertEquals(200L, result.recordsToUpsert.single().dateModified)
    }

    @Test
    fun downloadedTrackKeepsItsOwnIdentity() {
        val downloaded = record(5L, "content://media/5", sourceType = TrackSourceType.Downloaded)
        val local = record(6L, "content://media/6")
        val result = LocalMusicIndexSyncPolicy.reconcile(
            currentMediaIds = setOf(5L, 6L),
            existingMediaIds = listOf(5L, 6L),
            changedRecords = listOf(downloaded, local),
        )
        assertEquals(2, result.recordsToUpsert.size)
        assertTrue(result.recordsToUpsert.any { it.track.sourceType == TrackSourceType.Downloaded })
        assertTrue(result.recordsToUpsert.any { it.track.sourceType == TrackSourceType.LocalMediaStore })
    }

    @Test
    fun missingSha256TriggersReInspectionWithoutMarkingVerified() {
        val signature = StoredIndexedSignature(
            dateModified = 100L,
            localUri = "content://media/1",
            assetId = null,
            sha256 = null,
            lyrics = null,
        )
        assertTrue(
            LocalMusicIndexSyncPolicy.needsInspection(
                signature, 100L, "content://media/1", null, null,
            ),
        )
    }

    @Test
    fun unchangedVerifiedSignatureSkipsReInspection() {
        val signature = StoredIndexedSignature(
            dateModified = 100L,
            localUri = "content://media/1",
            assetId = null,
            sha256 = "a".repeat(64),
            lyrics = null,
        )
        assertFalse(
            LocalMusicIndexSyncPolicy.needsInspection(
                signature, 100L, "content://media/1", null, null,
            ),
        )
    }

    @Test
    fun metadataChangeTriggersReInspection() {
        val signature = StoredIndexedSignature(
            dateModified = 100L,
            localUri = "content://media/1",
            assetId = null,
            sha256 = "a".repeat(64),
            lyrics = "旧歌词",
        )
        assertTrue(
            LocalMusicIndexSyncPolicy.needsInspection(
                signature, 200L, "content://media/1", null, "旧歌词",
            ),
        )
        assertTrue(
            LocalMusicIndexSyncPolicy.needsInspection(
                signature, 100L, "content://media/1", "asset-1", "旧歌词",
            ),
        )
        assertTrue(
            LocalMusicIndexSyncPolicy.needsInspection(
                signature, 100L, "content://media/1", null, "新歌词",
            ),
        )
    }

    @Test
    fun permissionDeniedOrCancellationKeepsExistingIndex() {
        assertTrue(LocalMusicIndexSyncPolicy.shouldKeepExistingIndex(accessDenied = true, cancelled = false))
        assertTrue(LocalMusicIndexSyncPolicy.shouldKeepExistingIndex(accessDenied = false, cancelled = true))
        assertFalse(LocalMusicIndexSyncPolicy.shouldKeepExistingIndex(accessDenied = false, cancelled = false))
    }
}
