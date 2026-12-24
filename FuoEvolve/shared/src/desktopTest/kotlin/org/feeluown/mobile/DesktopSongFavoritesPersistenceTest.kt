package org.feeluown.mobile

import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** K6.22-B：桌面真实临时目录文件字节持久化与损坏保护测试。 */
class DesktopSongFavoritesPersistenceTest {
    private fun tempStorage(): Pair<DesktopLocalPlaylistFileStorage, Path> {
        val dir = Files.createTempDirectory("k622-song-favorites")
        return DesktopLocalPlaylistFileStorage(dir) to dir
    }

    private fun track(id: String) = MusicTrack(
        id = id,
        title = "晴天",
        artists = "周杰伦",
        album = "叶惠美",
        source = "provider-a",
        sourceType = TrackSourceType.Provider,
        providerId = "provider-a",
        durationMs = 269_000L,
    )

    @Test
    fun realFileBytesPersistAcrossRestartAndAtomicWriteLeavesNoTempFiles() = runTest {
        val (storage, dir) = tempStorage()
        try {
            val first = FileBackedSongFavoritesRepository(storage) { 1L }
            assertTrue(first.favorite(track("t-1")).success)
            val saved = Files.readString(dir.resolve("song-favorites.json"))
            assertTrue(saved.contains("晴天"))
            assertTrue(saved.contains("lib-rec-"))

            val restarted = FileBackedSongFavoritesRepository(storage) { 2L }
            assertEquals(1, restarted.list().size)
            assertEquals("晴天", restarted.list().single().title)
            assertTrue(restarted.unfavorite(restarted.list().single().recordingKey).success)
            assertTrue(restarted.list().isEmpty())
            assertEquals(
                0L,
                Files.list(dir).use { stream ->
                    stream.filter { path -> path.fileName.toString().endsWith(".tmp") }.count()
                },
            )
        } finally {
            Files.walk(dir).use { stream -> stream.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) } }
        }
    }

    @Test
    fun corruptedRealFileIsPreservedReadonly() = runTest {
        val (storage, dir) = tempStorage()
        try {
            val file = dir.resolve("song-favorites.json")
            Files.writeString(file, "NOT_JSON")
            val repo = FileBackedSongFavoritesRepository(storage) { 1L }
            assertTrue(repo.list().isEmpty())
            assertFalse(repo.lastLoadError.isNullOrBlank())
            assertEquals("NOT_JSON", Files.readString(file))
        } finally {
            Files.walk(dir).use { stream -> stream.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) } }
        }
    }
}
