package org.feeluown.mobile

import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** K6.23：本地文件曲目加入本地歌单后，文件仓储重启仍能读回 localUri。 */
class LocalPlaylistLocalFileRoundTripTest {
    @Test
    fun localTrackLocalUriSurvivesFileBackedRepositoryRestart() = runTest {
        val storage = MemoryStorage()
        val first = createLocalPlaylistFeatureController(
            repository = FileBackedLocalPlaylistRepository(storage),
            navigator = AppNavigator(),
            scope = backgroundScope,
            providers = { emptyList() },
        )
        runCurrent()
        first.create("本地无损歌单")
        runCurrent()
        val created = first.uiState.value.playlists.single()

        val localTrack = MusicTrack(
            id = "local:file-1",
            title = "本地歌曲",
            artists = "本地歌手",
            album = "本地专辑",
            source = "local",
            sourceType = TrackSourceType.LocalMediaStore,
            localUri = "file:///music/lossless.flac",
            durationMs = 180_000L,
        )
        val added = first.addTrack(created, localTrack)
        assertTrue(added.success)
        runCurrent()

        // 模拟杀进程重启：重新创建文件仓储与控制器，从同一磁盘存储恢复。
        val restarted = createLocalPlaylistFeatureController(
            repository = FileBackedLocalPlaylistRepository(storage),
            navigator = AppNavigator(),
            scope = backgroundScope,
            providers = { emptyList() },
        )
        runCurrent()
        val reloaded = restarted.uiState.value.playlists.single()
        assertEquals("本地无损歌单", reloaded.title)
        restarted.open(reloaded)
        val restoredTrack = restarted.uiState.value.selectedTracks.single()
        assertEquals("file:///music/lossless.flac", restoredTrack.localUri)
        assertEquals(TrackSourceType.LocalMediaStore, restoredTrack.sourceType)
        assertEquals("本地歌曲", restoredTrack.title)
        assertEquals("本地歌手", restoredTrack.artists)
    }

    private class MemoryStorage : LocalPlaylistFileStorage {
        private val files = linkedMapOf<String, String>()
        override suspend fun listFileNames(): List<String> = files.keys.toList()
        override suspend fun readText(fileName: String): String? = files[fileName]
        override suspend fun writeTextAtomically(fileName: String, content: String) {
            files[fileName] = content
        }
        override suspend fun delete(fileName: String): Boolean = files.remove(fileName) != null
        override suspend fun exists(fileName: String): Boolean = fileName in files
    }
}
