package org.feeluown.mobile

import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import org.junit.After
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** K6.22-E 离线播放解析、收藏/歌单保留语义与索引磁盘对账测试（真实文件写盘）。 */
class OfflinePlaybackResolverTest {
    private data class PlaylistEntry(val entryId: String, val track: MusicTrack)

    private val tempDirs = mutableListOf<File>()

    @After
    fun cleanUp() {
        tempDirs.forEach { it.deleteRecursively() }
    }

    private fun newTempDir(): File =
        Files.createTempDirectory("offline-resolver").toFile().also { tempDirs += it }

    private fun mp3Bytes(size: Int, salt: Int = 0): ByteArray {
        val header = byteArrayOf(
            'I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), 3, 0, 0, 0, 0, 0, 0,
            0xFF.toByte(), 0xFB.toByte(),
        )
        return header + ByteArray(size - header.size) { index -> ((index * 13 + salt) % 251).toByte() }
    }

    private fun track(id: String = "openmusic:s1", source: String = "openmusic") = MusicTrack(
        id = id,
        title = "离线歌曲",
        artists = "艺人",
        album = "专辑",
        source = source,
        sourceType = TrackSourceType.Provider,
        providerId = source,
    )

    private fun assetFor(track: MusicTrack, file: File, size: Long = file.length()) = OfflineAsset(
        id = offlineAssetId(track),
        providerTrackId = track.id,
        providerId = track.providerId,
        providerName = track.source,
        source = track.source,
        title = track.title,
        artists = track.artists,
        album = track.album,
        localUri = file.toURI().toString(),
        fileSize = size,
    )

    private fun completedTask(track: MusicTrack, file: File) = DownloadTask(
        id = track.id,
        track = track,
        status = DownloadTaskStatus.Completed,
        createdAt = 100L,
        updatedAt = 200L,
        downloadedBytes = file.length(),
        totalBytes = file.length(),
        completedUri = file.toURI().toString(),
    )

    @Test
    fun localUriDirectReferenceAndSourceIdentityBothResolveOfflineCopy() {
        val dir = newTempDir()
        val file = File(dir, "song.mp3").apply { writeBytes(mp3Bytes(8_192)) }
        val t = track()
        val asset = assetFor(t, file)
        val resolver = OfflinePlaybackResolver()

        val byIdentity = resolver.resolve(t, listOf(asset))
        assertEquals(OfflinePlaybackStatus.AVAILABLE, byIdentity.status)
        assertEquals(file.toURI().toString(), byIdentity.playableUri)
        assertEquals(TrackSourceType.Downloaded, byIdentity.localTrack?.sourceType)
        assertEquals(file.toURI().toString(), byIdentity.localTrack?.localUri)

        val withLocalUri = t.copy(localUri = file.toURI().toString())
        val byLocalUri = resolver.resolve(withLocalUri, emptyList())
        assertEquals(OfflinePlaybackStatus.AVAILABLE, byLocalUri.status)
        assertEquals(file.toURI().toString(), byLocalUri.playableUri)
    }

    @Test
    fun missingAssetReturnsNotDownloadedAndDifferentSourceDoesNotCrossMatch() {
        val dir = newTempDir()
        val file = File(dir, "other.mp3").apply { writeBytes(mp3Bytes(8_192)) }
        val qqTrack = track(id = "qqmusic:s1", source = "qqmusic")
        val neteaseAsset = assetFor(track(id = "netease:s1", source = "netease"), file)
        val resolver = OfflinePlaybackResolver()

        val result = resolver.resolve(qqTrack, listOf(neteaseAsset))
        assertEquals(OfflinePlaybackStatus.NOT_DOWNLOADED, result.status)
        assertNull(result.playableUri)
        assertNotNull(result.reason)
    }

    @Test
    fun deletingDownloadedFileKeepsFavoritesAndPlaylistEntriesAsNotDownloaded() {
        val dir = newTempDir()
        val fileA = File(dir, "a.mp3").apply { writeBytes(mp3Bytes(8_192)) }
        val trackA = track("openmusic:a")
        val trackB = track("openmusic:b")
        val favorites = listOf(trackA, trackB)
        val playlistEntries = listOf(PlaylistEntry("pl-1", trackA), PlaylistEntry("pl-2", trackB))
        val index = InMemoryOfflineAssetIndex(listOf(assetFor(trackA, fileA)))
        val tasks = listOf(completedTask(trackA, fileA))
        val resolver = OfflinePlaybackResolver()

        val before = resolver.resolveCollection(favorites, { it }, index.all())
        assertEquals(OfflinePlaybackStatus.AVAILABLE, before[0].resolution.status)
        assertEquals(OfflinePlaybackStatus.NOT_DOWNLOADED, before[1].resolution.status)
        assertEquals("无离线副本", before[1].resolution.reason)

        // 用户从文件管理器删除已下载文件。
        assertTrue(fileA.delete())

        val afterFavorites = resolver.resolveCollection(favorites, { it }, index.all())
        val afterPlaylist = resolver.resolveCollection(playlistEntries, { it.track }, index.all())

        assertEquals(2, afterFavorites.size)
        assertEquals(2, afterPlaylist.size)
        assertEquals(favorites, afterFavorites.map { it.item })
        assertEquals(playlistEntries, afterPlaylist.map { it.item })
        assertEquals(OfflinePlaybackStatus.NOT_DOWNLOADED, afterFavorites[0].resolution.status)
        assertNull(afterFavorites[0].resolution.playableUri)
        assertEquals(OfflinePlaybackStatus.NOT_DOWNLOADED, afterPlaylist[0].resolution.status)

        // 对账后清理失效资产与任务 Completed 状态，收藏/歌单依然保留原条目。
        val report = OfflineIndexReconciler().reconcile(index, tasks)
        assertEquals(listOf(assetFor(trackA, fileA).id), report.removedStaleAssetIds)
        assertTrue(index.all().isEmpty())
        assertEquals(1, report.tasksMarkedFailed.size)
        assertEquals(DownloadTaskStatus.Failed, report.tasksMarkedFailed.single().status)
        assertNull(report.tasksMarkedFailed.single().completedUri)

        val reconciledView = resolver.resolveCollection(favorites, { it }, index.all())
        assertEquals(favorites, reconciledView.map { it.item })
        assertTrue(reconciledView.all { it.resolution.status == OfflinePlaybackStatus.NOT_DOWNLOADED })
    }

    @Test
    fun corruptedFileReportsCorruptedAndRedownloadRestoresOfflinePlayback() {
        val dir = newTempDir()
        val audio = mp3Bytes(8_192)
        val file = File(dir, "redownload.mp3").apply { writeBytes(audio) }
        val t = track()
        val asset = assetFor(t, file)
        val resolver = OfflinePlaybackResolver()

        // 截断一半 → 大小不符，判为损坏。
        file.writeBytes(audio.copyOfRange(0, audio.size / 2))
        val truncated = resolver.resolve(t, listOf(asset))
        assertEquals(OfflinePlaybackStatus.CORRUPTED, truncated.status)
        assertTrue(truncated.canRedownload)
        assertNull(truncated.playableUri)

        // 覆盖成同长度 HTML → 大小一致但文件头非法，仍判为损坏而不是可播。
        val html = ("<html><body>login required</body></html>".encodeToByteArray()).let { raw ->
            raw + ByteArray(audio.size - raw.size) { ' '.code.toByte() }
        }
        file.writeBytes(html)
        val htmlCorrupt = resolver.resolve(t, listOf(asset))
        assertEquals(OfflinePlaybackStatus.CORRUPTED, htmlCorrupt.status)
        assertTrue(htmlCorrupt.canRedownload)

        // 触发重新下载（经真实流水线原子提交覆盖损坏文件），重新解析恢复 AVAILABLE。
        var redownloadRequested = false
        if (htmlCorrupt.canRedownload) {
            redownloadRequested = true
            val result = VerifiedDownloadPipeline().execute(
                spec = VerifiedDownloadSpec(
                    taskId = t.id,
                    track = t.copy(
                        license = TrackLicense(
                            licenseType = "CC0 1.0", downloadLicense = true,
                            personalCopyAllowed = true, platformDownloadAllowed = true,
                            downloadPermissionStatus = DownloadPermissionStatus.ALLOWED_PERSONAL,
                            downloadPermissionEvidence = "provider-api:evidence",
                        ),
                    ),
                    directory = dir,
                    fileName = file.name,
                    format = "mp3",
                    expectedTotalBytes = audio.size.toLong(),
                    expectedContentLength = audio.size.toLong(),
                ),
                availableSpaceBytes = { 10_000_000L },
                openStream = { DownloadHttpStream(ByteArrayInputStream(audio), 200, audio.size.toLong()) },
            )
            assertEquals(VerifiedDownloadStatus.COMPLETED, result.status)
        }
        assertTrue(redownloadRequested)
        assertTrue(file.isFile)
        val restored = resolver.resolve(t, listOf(asset))
        assertEquals(OfflinePlaybackStatus.AVAILABLE, restored.status)
        assertEquals(audio.size.toLong(), file.length())
    }

    @Test
    fun diskFileExistsButIndexMissingIsRecoveredByReconciliation() {
        val dir = newTempDir()
        val file = File(dir, "recovered.mp3").apply { writeBytes(mp3Bytes(8_192)) }
        val t = track("openmusic:recover")
        val index = InMemoryOfflineAssetIndex(emptyList())
        val tasks = listOf(completedTask(t, file))

        val report = OfflineIndexReconciler().reconcile(index, tasks)
        assertTrue(report.recoveredAssetIds.contains(offlineAssetId(t)))
        assertEquals(1, index.all().size)
        assertEquals(file.toURI().toString(), index.all().single().localUri)

        val resolved = OfflinePlaybackResolver().resolve(t, index.all())
        assertEquals(OfflinePlaybackStatus.AVAILABLE, resolved.status)
    }

    @Test
    fun orphanDiskFilesAreReportedWithoutDeletionAndPartFilesIgnored() {
        val dir = newTempDir()
        val trackedFile = File(dir, "tracked.mp3").apply { writeBytes(mp3Bytes(8_192)) }
        val orphanFile = File(dir, "orphan.mp3").apply { writeBytes(mp3Bytes(4_096)) }
        val partFile = File(dir, ".interrupted.mp3.part").apply { writeBytes(mp3Bytes(2_048)) }
        val t = track("openmusic:tracked")
        val index = InMemoryOfflineAssetIndex(listOf(assetFor(t, trackedFile)))

        val report = OfflineIndexReconciler().reconcile(
            index = index,
            tasks = listOf(completedTask(t, trackedFile)),
            downloadDirectory = dir,
        )

        assertEquals(listOf(orphanFile.canonicalFile), report.orphanDiskFiles.map { it.canonicalFile })
        assertTrue(orphanFile.exists(), "对账只报告孤立文件，不擅自删除磁盘文件")
        assertTrue(partFile.exists(), "续传中的 .part 不应被当成孤立完成文件报告")
        assertFalse(partFile.name in report.orphanDiskFiles.map { it.name })
    }
}
