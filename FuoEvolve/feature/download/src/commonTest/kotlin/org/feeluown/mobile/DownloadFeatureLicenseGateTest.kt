package org.feeluown.mobile

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** K6.22-E Feature 层下载门禁：默认 fail-closed，带音质策略的入口同样不可绕开。 */
@OptIn(ExperimentalCoroutinesApi::class)
class DownloadFeatureLicenseGateTest {
    private data class Track(val id: String, val title: String, val provider: Boolean = true, val allowed: Boolean = false)
    private data class Task(val id: String, val completed: Boolean = false)

    private class RecordingRepository : DownloadFeatureRepository<Track, String, Task, String> {
        override val states = kotlinx.coroutines.flow.MutableStateFlow<Map<String, String>>(emptyMap())
        override val tasks = kotlinx.coroutines.flow.MutableStateFlow<List<Task>>(emptyList())
        val enqueued = mutableListOf<Track>()
        override suspend fun load() = Unit
        override suspend fun download(track: Track, payload: String) { enqueued += track }
        override suspend fun updateParallelism(value: Int) = Unit
        override suspend fun pause(taskId: String) = Unit
        override suspend fun resume(taskId: String) = Unit
        override suspend fun retry(taskId: String) = Unit
        override suspend fun deleteTask(taskId: String, deleteFile: Boolean) = Unit
        override suspend fun deleteDownloaded(track: Track) = Unit
    }

    @Test
    fun defaultOperationsCanDownloadIsFailClosed() {
        val operations = object : DownloadFeatureOperations<Track, Task> {
            override fun isProviderTrack(track: Track) = track.provider
            override fun trackTitle(track: Track) = track.title
            override fun taskId(task: Task) = task.id
            override fun isCompleted(task: Task) = task.completed
        }
        assertFalse(operations.canDownload(Track("unknown", "未知许可")))
    }

    @Test
    fun unoverriddenLicenseGateBlocksPlainAndQualityDownloads() = runTest {
        val repository = RecordingRepository()
        var resolveCount = 0
        val owner = createDownloadFeatureOwner(
            repository = repository,
            resolver = object : DownloadMediaResolver<Track, String> {
                override suspend fun resolve(track: Track): String {
                    resolveCount += 1
                    return "payload"
                }
            },
            localLibrary = object : DownloadLocalLibraryPort {
                override val mediaChangeEvents = kotlinx.coroutines.flow.emptyFlow<Unit>()
                override val hasPermission = false
                override suspend fun isDatabaseReady() = false
                override fun refresh(forceRefresh: Boolean, showLoading: Boolean) = Unit
            },
            operations = object : DownloadFeatureOperations<Track, Task> {
                override fun isProviderTrack(track: Track) = track.provider
                override fun trackTitle(track: Track) = track.title
                override fun taskId(task: Task) = task.id
                override fun isCompleted(task: Task) = task.completed
            },
            scope = backgroundScope,
            shouldShowLocalMusicLoading = { false },
            persistParallelism = {},
        )

        owner.download(Track("unknown", "Unknown"))
        owner.download(Track("unknown", "Unknown"), ">>>")
        runCurrent()

        assertEquals(0, resolveCount)
        assertEquals(0, repository.enqueued.size)
        assertEquals("该曲目许可不允许下载，仅可在线播放", owner.state.value.queueFeedback)
    }

    @Test
    fun explicitQualityDownloadCannotBypassLicenseDenial() = runTest {
        val repository = RecordingRepository()
        val resolvedPolicies = mutableListOf<String?>()
        val owner = createDownloadFeatureOwner(
            repository = repository,
            resolver = object : DownloadMediaResolver<Track, String> {
                override suspend fun resolve(track: Track): String = resolve(track, null)
                override suspend fun resolve(track: Track, qualityPolicy: String?): String {
                    resolvedPolicies += qualityPolicy
                    return "payload:${track.id}"
                }
            },
            localLibrary = object : DownloadLocalLibraryPort {
                override val mediaChangeEvents = kotlinx.coroutines.flow.emptyFlow<Unit>()
                override val hasPermission = false
                override suspend fun isDatabaseReady() = false
                override fun refresh(forceRefresh: Boolean, showLoading: Boolean) = Unit
            },
            operations = object : DownloadFeatureOperations<Track, Task> {
                override fun isProviderTrack(track: Track) = track.provider
                override fun trackTitle(track: Track) = track.title
                override fun taskId(task: Task) = task.id
                override fun isCompleted(task: Task) = task.completed
                override fun canDownload(track: Track) = track.allowed
                override fun downloadDenialMessage(track: Track) = "许可未核实"
            },
            scope = backgroundScope,
            shouldShowLocalMusicLoading = { false },
            persistParallelism = {},
        )

        owner.download(Track("stream-only", "仅在线可播", allowed = false), "sq<>")
        runCurrent()
        assertTrue(resolvedPolicies.isEmpty())
        assertNull(repository.enqueued.firstOrNull())

        val allowed = Track("cc0", "明确授权", allowed = true)
        owner.download(allowed, "sq<>")
        runCurrent()
        assertEquals(listOf<String?>("sq<>"), resolvedPolicies)
        assertEquals(listOf(allowed), repository.enqueued)
    }
}
