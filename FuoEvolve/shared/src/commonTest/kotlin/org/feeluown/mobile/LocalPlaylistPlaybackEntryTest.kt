package org.feeluown.mobile

import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * K6.23：本地歌单来源失效严格重搜接入真实播放入口（点击、整张播放、后续自动切歌队列）。
 *
 * 所有候选曲目都使用生产形态 `source = providerId`、`providerId = "providerId:trackId"`，
 * 防止把完整资源 ID 当作 Provider ID 去检查启用集合。
 */
class LocalPlaylistPlaybackEntryTest {
    private val qqmusic = ProviderInfo(providerId = "qqmusic", providerName = "QQ音乐")
    private val netease = ProviderInfo(providerId = "netease", providerName = "网易云音乐")

    @Test
    fun disabledSourcePlaysStrictCandidateWithoutRewritingPlaylistFile() = runTest {
        val storage = MemoryStorage()
        val repository = FileBackedLocalPlaylistRepository(storage)
        val queue = FakeQueue()
        val candidateTrack = candidate("qqmusic", "cand-1")
        val search = FakeSearch(mapOf("qqmusic" to listOf(candidateTrack)))
        val controller = createLocalPlaylistFeatureController(
            repository = repository,
            navigator = AppNavigator(),
            scope = backgroundScope,
            providers = { listOf(qqmusic) },
            enabledProviderIds = { setOf("qqmusic") },
            providerSearch = search,
            playbackQueue = queue,
        )
        runCurrent()
        controller.create("来源失效歌单")
        runCurrent()
        val created = controller.uiState.value.playlists.single()
        val added = controller.addTrack(created, onlineTrack("netease", "1001"))
        assertTrue(added.success)
        runCurrent()

        val playlist = repository.list().single()
        val beforeFile = storage.readText(playlist.fileName)
        controller.open(playlist)
        val rows = controller.uiState.value.selectedTracks
        assertEquals(1, rows.size)
        assertEquals("netease:1001", rows.single().id)

        controller.playTrack(playlist, rows, 0, PlaybackContextSnapshot(PlaybackContextType.Playlist, "local", playlist.id, playlist.title))
        runCurrent()

        // 播放对象是严格候选，不是已关闭来源的原 URI/原曲目。
        val call = queue.playlistCalls.single()
        val played = call.tracks.single()
        assertEquals("qqmusic:cand-1", played.id)
        assertEquals("qqmusic", played.source)
        assertTrue(played.isLocalPlaylistSubstitute())
        assertTrue(sourceLabel(played, null).contains(LOCAL_PLAYLIST_SUBSTITUTE_LABEL))
        assertEquals(LOCAL_PLAYLIST_SUBSTITUTE_LABEL, controller.playbackMessage.value)
        assertEquals(0, call.index)
        assertEquals(playlist.id, call.sourcePlaylistId)
        assertEquals(listOf<Pair<String, String?>>("平凡之路 朴树" to "qqmusic"), search.queries)

        // 磁盘歌单文件与歌单条目保持原 URI，不因替代播放被改写。
        assertEquals(beforeFile, storage.readText(playlist.fileName))
        val afterPlaylist = repository.list().single()
        assertEquals("netease", afterPlaylist.tracks.single().providerId)
        assertEquals("1001", afterPlaylist.tracks.single().identifier)
        assertEquals(1, controller.uiState.value.selectedTracks.size)
    }

    @Test
    fun availableOriginalSourcePlaysOriginalWithoutCandidateSearch() = runTest {
        val storage = MemoryStorage()
        val repository = FileBackedLocalPlaylistRepository(storage)
        val queue = FakeQueue()
        val search = FakeSearch(emptyMap())
        val controller = createLocalPlaylistFeatureController(
            repository = repository,
            navigator = AppNavigator(),
            scope = backgroundScope,
            providers = { listOf(netease) },
            enabledProviderIds = { setOf("netease") },
            providerSearch = search,
            playbackQueue = queue,
        )
        runCurrent()
        controller.create("原来源可用歌单")
        runCurrent()
        val created = controller.uiState.value.playlists.single()
        assertTrue(controller.addTrack(created, onlineTrack("netease", "1001")).success)
        runCurrent()
        val playlist = repository.list().single()
        controller.open(playlist)

        controller.playTrack(playlist, controller.uiState.value.selectedTracks, 0)
        runCurrent()

        val played = queue.playlistCalls.single().tracks.single()
        assertEquals("netease:1001", played.id)
        assertEquals("netease", played.source)
        assertFalse(played.isLocalPlaylistSubstitute())
        assertTrue(search.queries.isEmpty())
        assertNull(controller.playbackMessage.value)
    }

    @Test
    fun noStrictCandidateDoesNotCallPlaybackAndShowsExactReason() = runTest {
        val storage = MemoryStorage()
        val repository = FileBackedLocalPlaylistRepository(storage)
        val queue = FakeQueue()
        val search = FakeSearch(
            mapOf(
                "qqmusic" to listOf(
                    // 试听候选：标题带试听且时长短。
                    candidate("qqmusic", "preview", title = "平凡之路（试听）", durationMs = 30_000L, tags = listOf("试听")),
                    // 同名但录音身份不同（不同歌手）。
                    candidate("qqmusic", "other-artist", artists = "李四"),
                    // 同名但版本不同（Live）。
                    candidate("qqmusic", "live-version", title = "平凡之路 (Live)"),
                    // 未启用来源的候选：网易云已关闭，不在启用集合。
                    candidate("netease", "disabled-source"),
                ),
            ),
        )
        val controller = createLocalPlaylistFeatureController(
            repository = repository,
            navigator = AppNavigator(),
            scope = backgroundScope,
            providers = { listOf(qqmusic) },
            enabledProviderIds = { setOf("qqmusic") },
            providerSearch = search,
            playbackQueue = queue,
        )
        runCurrent()
        controller.create("无候选歌单")
        runCurrent()
        val created = controller.uiState.value.playlists.single()
        assertTrue(controller.addTrack(created, onlineTrack("netease", "1001")).success)
        runCurrent()
        val playlist = repository.list().single()
        controller.open(playlist)

        controller.playTrack(playlist, controller.uiState.value.selectedTracks, 0)
        runCurrent()

        assertTrue(queue.playlistCalls.isEmpty())
        assertTrue(queue.playTracksCalls.isEmpty())
        assertTrue(queue.playAllCalls.isEmpty())
        assertEquals(
            "原音乐来源暂不可用，未找到身份严格匹配的替代线路，歌曲已保留在歌单中",
            controller.playbackMessage.value,
        )
        // 歌单行保留，不删除。
        assertEquals(1, repository.list().single().tracks.size)
        assertEquals(1, controller.uiState.value.selectedTracks.size)
    }

    @Test
    fun missingIdentityShowsMissingInfoReasonAndNeverSearches() = runTest {
        val repository = FileBackedLocalPlaylistRepository(MemoryStorage())
        val queue = FakeQueue()
        val search = FakeSearch(emptyMap())
        val playlist = LocalPlaylist(
            id = "legacy",
            fileName = "legacy.fuo",
            title = "旧歌单",
            tracks = listOf(
                LocalPlaylistTrack(
                    uri = "fuo://netease/songs/9",
                    providerId = "netease",
                    identifier = "9",
                    title = "",
                    artists = "",
                ),
            ),
        )
        val controller = createLocalPlaylistFeatureController(
            repository = repository,
            navigator = AppNavigator(),
            scope = backgroundScope,
            providers = { listOf(qqmusic) },
            enabledProviderIds = { setOf("qqmusic") },
            providerSearch = search,
            playbackQueue = queue,
        )
        runCurrent()
        controller.open(playlist)
        controller.playTrack(playlist, controller.uiState.value.selectedTracks, 0)
        runCurrent()

        assertTrue(queue.playlistCalls.isEmpty())
        assertTrue(search.queries.isEmpty())
        assertEquals(
            "原音乐来源暂不可用，且歌单条目缺少可用于严格匹配的歌曲信息",
            controller.playbackMessage.value,
        )
    }

    @Test
    fun playAllResolvesEveryEntryAndQueueContainsSubstituteForAutoNext() = runTest {
        val repository = FileBackedLocalPlaylistRepository(MemoryStorage())
        val queue = FakeQueue()
        val candidateTrack = candidate("qqmusic", "cand-1")
        val search = FakeSearch(mapOf("qqmusic" to listOf(candidateTrack)))
        val playlist = LocalPlaylist(
            id = "mixed",
            fileName = "mixed.fuo",
            title = "混合歌单",
            tracks = listOf(
                LocalPlaylistTrack(
                    uri = "fuo://netease/songs/1001",
                    providerId = "netease",
                    identifier = "1001",
                    title = "平凡之路",
                    artists = "朴树",
                    album = "猎户星座",
                ),
                LocalPlaylistTrack(
                    uri = "fuo://netease/songs/1002",
                    providerId = "netease",
                    identifier = "1002",
                    title = "不存在的歌",
                    artists = "未知歌手",
                    album = "未知专辑",
                ),
                LocalPlaylistTrack(
                    uri = "fuo://qqmusic/songs/3003",
                    providerId = "qqmusic",
                    identifier = "3003",
                    title = "晴天",
                    artists = "周杰伦",
                    album = "叶惠美",
                ),
            ),
        )
        val controller = createLocalPlaylistFeatureController(
            repository = repository,
            navigator = AppNavigator(),
            scope = backgroundScope,
            providers = { listOf(qqmusic) },
            enabledProviderIds = { setOf("qqmusic") },
            providerSearch = search,
            playbackQueue = queue,
        )
        runCurrent()
        controller.open(playlist)

        controller.playAll(playlist, controller.uiState.value.selectedTracks)
        runCurrent()

        // 队列只包含可播条目：严格候选在前、原来源可用曲目在后；暂不可播条目保留在歌单但不进队列。
        val call = queue.playAllCalls.single()
        assertEquals(listOf("qqmusic:cand-1", "qqmusic:3003"), call.tracks.map { it.id })
        assertTrue(call.tracks[0].isLocalPlaylistSubstitute())
        assertFalse(call.tracks[1].isLocalPlaylistSubstitute())
        assertTrue(call.tracks.none { it.id.startsWith("netease:") })
        assertTrue(controller.playbackMessage.value?.contains("暂不可播") == true)
        assertTrue(
            controller.playbackMessage.value?.contains(
                "原音乐来源暂不可用，未找到身份严格匹配的替代线路，歌曲已保留在歌单中",
            ) == true,
        )
        assertEquals(3, playlist.tracks.size)
    }

    @Test
    fun candidateSearchOnlyQueriesEnabledNonGrayProviders() = runTest {
        val repository = FileBackedLocalPlaylistRepository(MemoryStorage())
        val queue = FakeQueue()
        val aggregate = ProviderInfo(providerId = "stellarwave-aggregate", providerName = "星澜聚合")
        val search = FakeSearch(
            mapOf(
                "qqmusic" to listOf(candidate("qqmusic", "cand-1")),
                "stellarwave-aggregate" to listOf(candidate("stellarwave-aggregate", "gray-1")),
            ),
        )
        val controller = createLocalPlaylistFeatureController(
            repository = repository,
            navigator = AppNavigator(),
            scope = backgroundScope,
            providers = { listOf(qqmusic, aggregate) },
            // 即使灰色聚合来源被显式启用，也不得被候选重搜查询或选中。
            enabledProviderIds = { setOf("qqmusic", "stellarwave-aggregate") },
            providerSearch = search,
            playbackQueue = queue,
        )
        runCurrent()
        controller.create("灰源歌单")
        runCurrent()
        val created = controller.uiState.value.playlists.single()
        assertTrue(controller.addTrack(created, onlineTrack("netease", "1001")).success)
        runCurrent()
        val playlist = repository.list().single()
        controller.open(playlist)

        controller.playTrack(playlist, controller.uiState.value.selectedTracks, 0)
        runCurrent()

        assertEquals(listOf<Pair<String, String?>>("平凡之路 朴树" to "qqmusic"), search.queries)
        val played = queue.playlistCalls.single().tracks.single()
        assertEquals("qqmusic:cand-1", played.id)
    }

    @Test
    fun providerIdentityUsesRealProviderIdNotCompositeResourceId() {
        val entry = LocalPlaylistTrack(
            uri = "fuo://netease/songs/1001",
            providerId = "netease",
            identifier = "1001",
            title = "平凡之路",
            artists = "朴树",
            album = "猎户星座",
        )
        val realShapeCandidate = candidate("qqmusic", "abc")
        assertEquals("qqmusic", realShapeCandidate.providerIdentity())
        assertEquals("qqmusic", realShapeCandidate.copy(source = "", providerId = "qqmusic:abc").providerIdentity())

        val selected = LocalPlaylistIdentitySupport.resolveMissingSourceCandidate(
            item = entry,
            sourceStillAvailable = false,
            enabledProviderIds = setOf("qqmusic"),
            candidates = listOf(realShapeCandidate),
        )
        assertIs<LocalPlaylistSourceResolution.StrictCandidate>(selected)
        assertEquals("qqmusic:abc", selected.track.id)

        // 完整资源 ID 不能被当作 Provider ID：启用集合里只有 "qqmusic:abc" 时不得命中。
        val wrongEnabled = LocalPlaylistIdentitySupport.resolveMissingSourceCandidate(
            item = entry,
            sourceStillAvailable = false,
            enabledProviderIds = setOf("qqmusic:abc"),
            candidates = listOf(realShapeCandidate),
        )
        assertIs<LocalPlaylistSourceResolution.TemporarilyUnplayable>(wrongEnabled)

        // 灰色聚合来源即使出现在候选与启用集合中也不得被选中。
        val gray = LocalPlaylistIdentitySupport.resolveMissingSourceCandidate(
            item = entry,
            sourceStillAvailable = false,
            enabledProviderIds = setOf("stellarwave-aggregate"),
            candidates = listOf(candidate("stellarwave-aggregate", "gray-1")),
        )
        assertIs<LocalPlaylistSourceResolution.TemporarilyUnplayable>(gray)

        assertTrue(
            LocalPlaylistIdentitySupport.canAddTrack(
                candidate("qqmusic", "abc"),
                setOf("qqmusic"),
            ),
        )
        assertFalse(
            LocalPlaylistIdentitySupport.canAddTrack(
                candidate("qqmusic", "abc"),
                setOf("qqmusic:abc"),
            ),
        )
    }

    private fun onlineTrack(
        provider: String,
        identifier: String,
        title: String = "平凡之路",
        artists: String = "朴树",
        album: String = "猎户星座",
    ) = MusicTrack(
        id = "$provider:$identifier",
        title = title,
        artists = artists,
        album = album,
        source = provider,
        sourceType = TrackSourceType.Provider,
        providerId = "$provider:$identifier",
        durationMs = 302_000L,
    )

    private fun candidate(
        provider: String,
        identifier: String,
        title: String = "平凡之路",
        artists: String = "朴树",
        album: String = "猎户星座",
        durationMs: Long? = 302_000L,
        tags: List<String> = emptyList(),
    ) = MusicTrack(
        id = "$provider:$identifier",
        title = title,
        artists = artists,
        album = album,
        source = provider,
        sourceType = TrackSourceType.Provider,
        providerId = "$provider:$identifier",
        durationMs = durationMs,
        providerTags = tags,
    )

    private class FakeSearch(
        private val results: Map<String, List<MusicTrack>>,
    ) : ProviderSearchRepository {
        val queries = mutableListOf<Pair<String, String?>>()

        override suspend fun search(keyword: String, providerId: String?): List<MusicTrack> {
            queries += keyword to providerId
            return results[providerId].orEmpty()
        }

        override suspend fun searchAll(keyword: String, providerId: String?): ProviderSearchResults =
            ProviderSearchResults(tracks = search(keyword, providerId))
    }

    private data class PlaylistCall(
        val tracks: List<MusicTrack>,
        val index: Int,
        val sourcePlaylistId: String,
        val context: PlaybackContextSnapshot?,
    )

    private data class PlayAllCall(
        val tracks: List<MusicTrack>,
        val sourcePlaylistId: String,
        val context: PlaybackContextSnapshot?,
    )

    private class FakeQueue : PlaybackQueueUiPort {
        val playlistCalls = mutableListOf<PlaylistCall>()
        val playAllCalls = mutableListOf<PlayAllCall>()
        val playTracksCalls = mutableListOf<Pair<List<MusicTrack>, Int>>()

        override val currentQueueTrack: MusicTrack? = null
        override val queue: List<MusicTrack> = emptyList()
        override val displayUpNextCount: Int = 0
        override val isShuffleEnabled: Boolean = false
        override val repeatMode: RepeatMode = RepeatMode.OFF
        override val isFmQueueActive: Boolean = false
        override val trackChangeDirection: TrackChangeDirection = TrackChangeDirection.Next

        override fun playTracks(tracks: List<MusicTrack>, index: Int) {
            playTracksCalls += tracks to index
        }

        override fun playPlaylistTracks(tracks: List<MusicTrack>, index: Int, sourcePlaylistId: String) {
            playlistCalls += PlaylistCall(tracks, index, sourcePlaylistId, null)
        }

        override fun playPlaylistTracks(
            tracks: List<MusicTrack>,
            index: Int,
            sourcePlaylistId: String,
            context: PlaybackContextSnapshot,
        ) {
            playlistCalls += PlaylistCall(tracks, index, sourcePlaylistId, context)
        }

        override fun playAllPlaylistTracks(tracks: List<MusicTrack>, sourcePlaylistId: String) {
            playAllCalls += PlayAllCall(tracks, sourcePlaylistId, null)
        }

        override fun playAllPlaylistTracks(
            tracks: List<MusicTrack>,
            sourcePlaylistId: String,
            context: PlaybackContextSnapshot,
        ) {
            playAllCalls += PlayAllCall(tracks, sourcePlaylistId, context)
        }

        override fun toggleShuffle() = Unit
        override fun toggleRepeat() = Unit
        override fun clearQueue() = Unit
        override fun playQueueIndex(index: Int) = Unit
        override fun removeFromQueue(track: MusicTrack) = Unit
        override fun playPlaybackPart(index: Int) = Unit
        override fun addToUpNext(track: MusicTrack) = Unit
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
