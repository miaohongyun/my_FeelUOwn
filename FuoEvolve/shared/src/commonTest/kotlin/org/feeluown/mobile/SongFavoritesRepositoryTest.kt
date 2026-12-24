package org.feeluown.mobile

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** K6.22-B：歌曲级收藏身份、幂等、重启持久化、来源失效恢复与损坏保护测试。 */
class SongFavoritesRepositoryTest {
    private class MemoryStorage : LocalPlaylistFileStorage {
        val files = mutableMapOf<String, String>()
        var failWrites = false

        override suspend fun listFileNames(): List<String> = files.keys.toList()
        override suspend fun readText(fileName: String): String? = files[fileName]
        override suspend fun writeTextAtomically(fileName: String, content: String) {
            if (failWrites) error("模拟磁盘写入失败")
            files[fileName] = content
        }
        override suspend fun delete(fileName: String): Boolean = files.remove(fileName) != null
        override suspend fun exists(fileName: String): Boolean = fileName in files
    }

    private fun track(
        id: String,
        provider: String = "publicweb",
        title: String = "平凡之路",
        artists: String = "朴树",
        album: String = "猎户星座",
        durationMs: Long? = 302_000L,
    ) = MusicTrack(
        id = id,
        title = title,
        artists = artists,
        album = album,
        source = provider,
        sourceType = TrackSourceType.Provider,
        providerId = provider,
        durationMs = durationMs,
    )

    @Test
    fun favoriteBindsUnifiedRecordingKeyAndSurvivesRepositoryRestart() = runTest {
        val storage = MemoryStorage()
        var now = 1_000L
        val first = FileBackedSongFavoritesRepository(storage) { now }
        val result = first.favorite(track("song-1", provider = "publicweb"))
        assertTrue(result.success)
        assertTrue(result.changed)
        val expectedKey = LibraryTrackIdentityResolver.ofTrack(track("song-1")).recordingKey
        assertEquals(expectedKey, result.record?.recordingKey)

        // 同一进程重建仓储后从持久化字节恢复，身份与快照不丢失。
        now = 2_000L
        val restarted = FileBackedSongFavoritesRepository(storage) { now }
        assertEquals(1, restarted.list().size)
        assertTrue(restarted.isFavorite(expectedKey))
        assertEquals("平凡之路", restarted.findByRecordingKey(expectedKey)?.title)
        assertEquals("publicweb", restarted.findByRecordingKey(expectedKey)?.sourceProviderId)
    }

    @Test
    fun sameRecordingFromDifferentProvidersIsIdempotentAndKeepsSingleFavorite() = runTest {
        val storage = MemoryStorage()
        var now = 100L
        val repo = FileBackedSongFavoritesRepository(storage) { now }
        val first = repo.favorite(track("a-1", provider = "provider-a"))
        now = 200L
        val second = repo.favorite(track("b-2", provider = "provider-b"))
        assertTrue(first.success && second.success)
        assertEquals(first.record?.recordingKey, second.record?.recordingKey)
        assertEquals(1, repo.list().size)
        assertEquals(2, repo.list().single().sourceAssociations.size)
        // 重复收藏完全幂等，不刷新收藏时间也不产生重复记录。
        now = 300L
        val third = repo.favorite(track("a-1", provider = "provider-a"))
        assertTrue(third.success)
        assertFalse(third.changed)
        assertEquals(1, repo.list().size)
        assertEquals(100L, repo.list().single().favoritedAtMillis)
    }

    @Test
    fun localFileFavoriteIsIdempotentAndUsesStrictTitleArtistIdentity() = runTest {
        val storage = MemoryStorage()
        var now = 500L
        val repo = FileBackedSongFavoritesRepository(storage) { now }
        val local = MusicTrack(
            id = "local:file-hash",
            title = "晴天",
            artists = "周杰伦",
            album = "叶惠美",
            source = "local",
            sourceType = TrackSourceType.LocalMediaStore,
            localUri = "file:///music/qingtian.flac",
            durationMs = 269_000L,
        )
        val first = repo.favorite(local)
        assertTrue(first.success)
        assertTrue(first.changed)
        val key = first.record?.recordingKey
        assertNotNull(key)
        assertTrue(key.startsWith("lib-rec-meta-"), "本地文件无 ISRC 时应使用严格标题/歌手/专辑规则")
        now = 900L
        val second = repo.favorite(local)
        assertTrue(second.success)
        assertFalse(second.changed)
        assertEquals(1, repo.list().size)
        assertEquals(500L, repo.list().single().favoritedAtMillis)
        assertEquals(key, repo.list().single().recordingKey)
        // 重启后仍只有一条收藏记录。
        val restarted = FileBackedSongFavoritesRepository(storage) { now }
        assertEquals(1, restarted.list().size)
        assertTrue(restarted.isFavorite(key))
    }

    @Test
    fun previewFavoriteUpgradesToFullTrackWithoutDuplicating() = runTest {
        val storage = MemoryStorage()
        var now = 10L
        val repo = FileBackedSongFavoritesRepository(storage) { now }
        val preview = repo.favorite(track("prev-1", durationMs = 30_000L), isPreview = true)
        assertTrue(preview.record!!.isPreview)
        now = 20L
        val full = repo.favorite(track("full-1", durationMs = 302_000L), isPreview = false)
        assertEquals(preview.record?.recordingKey, full.record?.recordingKey)
        assertEquals(1, repo.list().size)
        assertFalse(repo.list().single().isPreview)
        assertNotNull(repo.list().single().playbackResourceKey)
    }

    @Test
    fun unqualifiedAndToggleCancelWorkAndDifferentVersionsStayDistinct() = runTest {
        val storage = MemoryStorage()
        val repo = FileBackedSongFavoritesRepository(storage) { 42L }
        val studio = track("s-1", title = "平凡之路", artists = "朴树")
        val live = track("s-2", title = "平凡之路 (Live)", artists = "朴树")
        val studioKey = LibraryTrackIdentityResolver.ofTrack(studio).recordingKey
        val liveKey = LibraryTrackIdentityResolver.ofTrack(live).recordingKey
        assertTrue(studioKey != liveKey, "Live 与录音室版本不得归并为同一收藏")
        assertTrue(repo.toggle(studio).record != null)
        assertTrue(repo.toggle(live).record != null)
        assertEquals(2, repo.list().size)
        assertTrue(repo.toggle(studio).record == null)
        assertEquals(1, repo.list().size)
        assertFalse(repo.isFavorite(studioKey))
        assertTrue(repo.isFavorite(liveKey))
        // 取消不存在的收藏幂等。
        assertTrue(repo.unfavorite("lib-rec-meta-not-exist").success)
    }

    @Test
    fun sourceLossKeepsFavoriteAndStrictRecoveryNeverDeletes() = runTest {
        val repo = FileBackedSongFavoritesRepository(MemoryStorage()) { 50L }
        val original = track("orig-1", provider = "provider-a")
        val added = repo.favorite(original)
        val favorite = added.record!!
        val candidates = listOf(
            track("other-1", provider = "provider-b", title = "别的歌"),
            track("preview-2", provider = "provider-b", durationMs = 30_000L).copy(
                title = "平凡之路（试听）",
            ),
            track("strict-3", provider = "provider-b"),
        )
        // 原来源失效，且允许来源不含试听/不匹配项 -> 明确提示暂不可播，收藏仍在。
        val unavailable = SongFavoriteSourceRecovery.resolve(
            favorite = favorite,
            sourceStillAvailable = false,
            enabledProviderIds = setOf("provider-b"),
            candidates = candidates.take(2),
        )
        assertIs<SongFavoriteReplacement.Unavailable>(unavailable)
        assertTrue(unavailable.reason.contains("暂不可用"))
        assertEquals(1, repo.list().size)

        val replacement = SongFavoriteSourceRecovery.resolve(
            favorite = favorite,
            sourceStillAvailable = false,
            enabledProviderIds = setOf("provider-b"),
            candidates = candidates,
        )
        assertIs<SongFavoriteReplacement.Available>(replacement)
        assertEquals("strict-3", replacement.track.id)
        val updated = repo.replaceSource(favorite.recordingKey, replacement.track, isPreview = false)
        assertTrue(updated.success)
        assertEquals(1, repo.list().size)
        assertEquals("provider-b", repo.list().single().sourceProviderId)
        // 身份不一致的替代来源被拒绝，收藏不被覆盖。
        assertFalse(repo.replaceSource(favorite.recordingKey, candidates.first(), isPreview = false).success)
    }

    @Test
    fun corruptedSnapshotIsNotSilentlyOverwrittenAndWriteFailureDoesNotFakeSuccess() = runTest {
        val storage = MemoryStorage()
        storage.files["song-favorites.json"] = "{broken-json"
        val repo = FileBackedSongFavoritesRepository(storage) { 1L }
        assertTrue(repo.list().isEmpty())
        assertNotNull(repo.lastLoadError)
        assertEquals("{broken-json", storage.files["song-favorites.json"], "损坏文件不得在读取时被覆盖")

        storage.failWrites = true
        val failed = repo.favorite(track("x-1"))
        assertFalse(failed.success)
        assertTrue(repo.list().isEmpty())
        storage.failWrites = false
        assertTrue(repo.favorite(track("x-1")).success)
        assertNull(repo.lastLoadError)
    }

    @Test
    fun favoriteCatalogMapsSongRecordsWithoutInternalFields() {
        val record = FavoriteSongRecord(
            recordingKey = "lib-rec-meta-test",
            playbackResourceKey = "lib-play-test",
            title = "平凡之路",
            artists = "朴树",
            sourceProviderId = "internal-provider",
            sourceUri = "fuo://internal-provider/songs/secret-token",
        )
        val entries = FavoriteCatalog.songFavorites(listOf(record, record.copy()))
        assertEquals(1, entries.size)
        assertEquals(FavoriteResourceType.Song, entries.single().type)
        assertEquals("lib-rec-meta-test", entries.single().id)
        assertFalse(entries.single().title.contains("secret"))
    }
}
