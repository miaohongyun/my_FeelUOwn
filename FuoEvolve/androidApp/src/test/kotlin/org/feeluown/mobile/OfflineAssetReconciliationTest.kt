package org.feeluown.mobile

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** K6.16-F：下载任务与离线资产一致性对账测试。 */
class OfflineAssetReconciliationTest {
    private fun track(id: String = "netease:1", source: String = "netease") = MusicTrack(
        id = id,
        title = "晴天",
        artists = "周杰伦",
        album = "叶惠美",
        source = source,
        sourceType = TrackSourceType.Provider,
        providerId = source,
        durationMs = 269_000L,
    )

    private fun task(
        id: String = "netease:1",
        status: DownloadTaskStatus = DownloadTaskStatus.Completed,
        uri: String? = "content://media/1",
    ) = DownloadTask(
        id = id,
        track = track(id),
        status = status,
        createdAt = 100L,
        completedUri = uri,
    )

    private fun asset(id: String = "netease:1", uri: String = "content://media/1", source: String = "netease") = OfflineAsset(
        id = offlineAssetId(track(id, source)),
        providerTrackId = id,
        providerId = source,
        providerName = source,
        source = source,
        title = "晴天",
        artists = "周杰伦",
        album = "叶惠美",
        localUri = uri,
    )

    private fun plan(
        tasks: List<DownloadTask>,
        existingAssets: List<OfflineAsset> = emptyList(),
        availableUris: Set<String> = emptySet(),
    ) = OfflineAssetReconciliation.plan(
        tasks = tasks,
        existingAssets = existingAssets,
        availableUris = availableUris,
        toAsset = { t, uri -> asset(t.id, uri, t.track.source) },
    )

    @Test
    fun completedTaskWithoutAssetUpsertsAsset() {
        val result = plan(tasks = listOf(task()))
        assertEquals(1, result.toUpsert.size)
        assertTrue(result.toRemoveIds.isEmpty())
    }

    @Test
    fun fileExistsButIndexMissingRecoversCompletedTaskAsset() {
        val result = plan(
            tasks = listOf(task(status = DownloadTaskStatus.Failed, uri = null)),
            existingAssets = listOf(asset()),
            availableUris = setOf("content://media/1"),
        )
        assertTrue(result.toUpsert.isEmpty())
        assertEquals(listOf(offlineAssetId(track())), result.toRemoveIds)
    }

    @Test
    fun indexExistsButFileMissingRemovesAsset() {
        val result = plan(
            tasks = listOf(task()),
            existingAssets = listOf(asset()),
            availableUris = setOf("content://media/999"),
        )
        assertTrue(result.toUpsert.isEmpty())
        assertEquals(listOf(offlineAssetId(track())), result.toRemoveIds)
    }

    @Test
    fun failedTaskIsNotTreatedAsCompleted() {
        val result = plan(
            tasks = listOf(task(status = DownloadTaskStatus.Failed, uri = null)),
            existingAssets = listOf(asset()),
        )
        assertTrue(result.toUpsert.isEmpty())
        assertEquals(listOf(offlineAssetId(track())), result.toRemoveIds)
    }

    @Test
    fun pausedTaskDoesNotKeepCompletedAsset() {
        val result = plan(
            tasks = listOf(task(status = DownloadTaskStatus.Paused, uri = "content://media/1")),
            existingAssets = listOf(asset()),
        )
        assertTrue(result.toUpsert.isEmpty())
        assertEquals(1, result.toRemoveIds.size)
    }

    @Test
    fun deletingTaskWithoutFileRemovesStaleAssetAndDoesNotTouchUserLocalIdentity() {
        val result = plan(
            tasks = emptyList(),
            existingAssets = listOf(asset()),
        )
        assertEquals(listOf(offlineAssetId(track())), result.toRemoveIds)
        // 用户本地音乐的 asset id 与下载资产 id 空间隔离，不会被误匹配为下载资产。
        assertTrue(offlineAssetId(track()) != "local:content://media/user")
    }

    @Test
    fun completedUriChangeReplacesOldAssetWithNewOne() {
        val result = plan(
            tasks = listOf(task(uri = "content://media/2")),
            existingAssets = listOf(asset(uri = "content://media/1")),
        )
        assertEquals("content://media/2", result.toUpsert.single().localUri)
        assertEquals(listOf(offlineAssetId(track())), result.toRemoveIds)
    }

    @Test
    fun stableCompletedAssetIsNotRemovedOrDuplicated() {
        val existing = asset()
        val result = plan(
            tasks = listOf(task()),
            existingAssets = listOf(existing),
        )
        // 对账层给出 upsert 建议，调用方按相等性跳过写盘；不产生删除。
        assertEquals(existing, result.toUpsert.single())
        assertTrue(result.toRemoveIds.isEmpty())
    }

    @Test
    fun multipleProvidersDoNotOverwriteEachOther() {
        val netease = task("netease:1")
        val qq = task("qqmusic:1").copy(track = track("qqmusic:1", "qqmusic"))
        val result = plan(tasks = listOf(netease, qq))
        assertEquals(2, result.toUpsert.size)
        assertEquals(
            setOf(offlineAssetId(track("netease:1")), offlineAssetId(track("qqmusic:1", "qqmusic"))),
            result.toUpsert.map { it.id }.toSet(),
        )
    }

    @Test
    fun emptyCompletedUriIsNotTreatedAsCompletedAsset() {
        val result = plan(tasks = listOf(task(uri = "  ")), existingAssets = listOf(asset()))
        assertTrue(result.toUpsert.isEmpty())
        assertEquals(1, result.toRemoveIds.size)
    }
}
