package org.feeluown.mobile

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.ContinuationInterceptor
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * K6.28-A2/A4/A5 真实驱动 `PlaybackFeatureOwner` + `PlaybackQueueCoordinator` +
 * `PlaybackLifecycleCoordinator`：
 * - 预载 TIMEOUT 不剥夺试播权（先尝试曲 2，失败后才按守卫推进曲 3）；
 * - 预载 NO_SOURCE 直接预跳过曲 2；
 * - 迟到 Ended（endedQueueEntryId 为旧 entry）不得再次推进当前队列。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class K628NaturalAdvanceIntegrationTest {

    private var lineSeq = 0L
    private fun nextLineSeq(): Long = ++lineSeq

    @Test
    fun `预载TIMEOUT先给曲2试播机会失败后再推进曲3`() = runTest {
        val tracks = (1..3).map { track("timeout-$it", "曲目$it") }
        val plans = mutableListOf<PlaybackPlan>()
        val entryIdByTrack = mutableMapOf<String, Long>()
        val fx = fixture(UnavailablePlaybackPolicy.Skip) { plan, engine ->
            plans += plan
            plan.requests.forEach { req ->
                req.queueEntryId?.let { if (!entryIdByTrack.containsKey(req.track.id)) entryIdByTrack[req.track.id] = it }
            }
            val first = plan.requests.first()
            if (first.track.id == tracks[0].id) {
                val entry1 = first.queueEntryId!!
                val entry2 = entryIdByTrack[tracks[1].id]!!
                engine.scope.launch {
                    delay(50)
                    engine.emit(
                        PlaybackState(
                            status = PlayerStatus.Playing,
                            currentTrack = first.track,
                            playbackQueueEntryId = entry1,
                            playbackGeneration = plan.generation,
                            positionMs = 1_000L,
                        ),
                    )
                    delay(50)
                    engine.emit(
                        PlaybackState(
                            status = PlayerStatus.Playing,
                            currentTrack = first.track,
                            playbackQueueEntryId = entry1,
                            playbackGeneration = plan.generation,
                            positionMs = 2_000L,
                            preloadFailedEntryIds = setOf(entry2),
                            preloadSkippableEntryIds = emptySet(),
                        ),
                    )
                    delay(50)
                    engine.emit(
                        PlaybackState(
                            status = PlayerStatus.Ended,
                            currentTrack = first.track,
                            playbackQueueEntryId = entry1,
                            playbackGeneration = plan.generation,
                            endedQueueEntryId = entry1,
                            preloadFailedEntryIds = setOf(entry2),
                            preloadSkippableEntryIds = emptySet(),
                        ),
                    )
                }
            } else if (first.track.id == tracks[1].id) {
                // 曲 2 获得试播机会后真实失败为 NO_SOURCE，Owner 再按守卫推进曲 3。
                val entry2 = first.queueEntryId!!
                engine.scope.launch {
                    delay(50)
                    engine.emit(
                        PlaybackState(
                            status = PlayerStatus.Error,
                            currentTrack = first.track,
                            playbackQueueEntryId = entry2,
                            playbackGeneration = plan.generation,
                            errorKind = PlaybackErrorKind.NO_SOURCE,
                            preloadFailedEntryIds = setOf(entry2),
                            preloadSkippableEntryIds = emptySet(),
                        ),
                    )
                }
            }
        }

        fx.owner.transport.playTracks(tracks, 0)
        advanceUntilIdle()

        assertEquals(
            listOf(tracks[0].id, tracks[1].id, tracks[2].id),
            plans.map { it.requests.first().track.id },
            "TIMEOUT 预载失败必须仍先尝试曲 2，失败后才推进曲 3，实际=${plans.map { it.requests.first().track.id }}",
        )
        assertEquals(3, plans.size)
        assertEquals(2, fx.owner.transport.queueStateFlow?.value?.mainQueueIndex)
    }

    @Test
    fun `预载NO_SOURCE直接跳过曲2起播曲3`() = runTest {
        val tracks = (1..3).map { track("nosource-$it", "曲目$it") }
        val plans = mutableListOf<PlaybackPlan>()
        val entryIdByTrack = mutableMapOf<String, Long>()
        val fx = fixture(UnavailablePlaybackPolicy.Skip) { plan, engine ->
            plans += plan
            plan.requests.forEach { req ->
                req.queueEntryId?.let { if (!entryIdByTrack.containsKey(req.track.id)) entryIdByTrack[req.track.id] = it }
            }
            val first = plan.requests.first()
            if (first.track.id == tracks[0].id) {
                val entry1 = first.queueEntryId!!
                val entry2 = entryIdByTrack[tracks[1].id]!!
                engine.scope.launch {
                    delay(50)
                    engine.emit(
                        PlaybackState(
                            status = PlayerStatus.Playing,
                            currentTrack = first.track,
                            playbackQueueEntryId = entry1,
                            playbackGeneration = plan.generation,
                            positionMs = 1_000L,
                        ),
                    )
                    delay(50)
                    engine.emit(
                        PlaybackState(
                            status = PlayerStatus.Ended,
                            currentTrack = first.track,
                            playbackQueueEntryId = entry1,
                            playbackGeneration = plan.generation,
                            endedQueueEntryId = entry1,
                            preloadFailedEntryIds = setOf(entry2),
                            preloadSkippableEntryIds = setOf(entry2),
                        ),
                    )
                }
            }
        }

        fx.owner.transport.playTracks(tracks, 0)
        advanceUntilIdle()

        assertEquals(
            listOf(tracks[0].id, tracks[2].id),
            plans.map { it.requests.first().track.id },
            "NO_SOURCE 预载失败应直接跳过曲 2 起播曲 3",
        )
        assertEquals(2, plans.size)
        assertEquals(2, fx.owner.transport.queueStateFlow?.value?.mainQueueIndex)
    }

    @Test
    fun `迟到Ended携带旧endedQueueEntryId不重复推进`() = runTest {
        val tracks = (1..3).map { track("stale-$it", "曲目$it") }
        val plans = mutableListOf<PlaybackPlan>()
        val entryIdByTrack = mutableMapOf<String, Long>()
        val fx = fixture(UnavailablePlaybackPolicy.Skip) { plan, engine ->
            plans += plan
            plan.requests.forEach { req ->
                req.queueEntryId?.let { if (!entryIdByTrack.containsKey(req.track.id)) entryIdByTrack[req.track.id] = it }
            }
            val first = plan.requests.first()
            if (first.track.id == tracks[0].id) {
                val entry1 = first.queueEntryId!!
                engine.scope.launch {
                    delay(50)
                    engine.emit(
                        PlaybackState(
                            status = PlayerStatus.Playing,
                            currentTrack = first.track,
                            playbackQueueEntryId = entry1,
                            playbackGeneration = plan.generation,
                            positionMs = 1_000L,
                        ),
                    )
                    delay(50)
                    engine.emit(
                        PlaybackState(
                            status = PlayerStatus.Ended,
                            currentTrack = first.track,
                            playbackQueueEntryId = entry1,
                            playbackGeneration = plan.generation,
                            endedQueueEntryId = entry1,
                        ),
                    )
                    // 队列已推进到曲 2（entry2），此时迟到一条仍指向旧 entry1 的 Ended。
                    delay(100)
                    engine.emit(
                        PlaybackState(
                            status = PlayerStatus.Ended,
                            currentTrack = first.track,
                            playbackQueueEntryId = entry1,
                            playbackGeneration = plan.generation,
                            endedQueueEntryId = entry1,
                        ),
                    )
                }
            }
        }

        fx.owner.transport.playTracks(tracks, 0)
        advanceUntilIdle()

        assertEquals(
            listOf(tracks[0].id, tracks[1].id),
            plans.map { it.requests.first().track.id },
            "迟到的旧 endedQueueEntryId 不得把队列再次推进到曲 3",
        )
        assertEquals(2, plans.size)
        assertEquals(1, fx.owner.transport.queueStateFlow?.value?.mainQueueIndex)
    }

    private fun track(id: String, title: String): MusicTrack = MusicTrack(
        id = id,
        title = title,
        artists = "周杰伦",
        album = "叶惠美",
        source = "netease",
        sourceType = TrackSourceType.Provider,
        providerId = id,
        durationMs = 269_000L,
    )

    private fun defaultNavigation() = object : PlaybackNavigationPort {
        override val isFullPlayerOpen: Boolean = false
        override val isQueueOpen: Boolean = false
        override fun openFullPlayer() = Unit
        override fun closeFullPlayer() = Unit
        override fun toggleQueue() = Unit
    }

    private inner class Fixture(
        val owner: PlaybackFeatureOwner,
        val engine: InternalFakeEngine,
    )

    private open class FakePlaybackProvider : PlaybackProviderPort {
        override suspend fun initialize() = Unit
        override suspend fun providers(): List<ProviderInfo> = listOf(ProviderInfo("netease", "网易云音乐"))
        override suspend fun search(keyword: String, providerId: String?): List<MusicTrack> = emptyList()
        override suspend fun features(): List<ProviderFeature> = emptyList()
        override suspend fun loadFeature(feature: ProviderFeature): ProviderContentSection = ProviderContentSection(feature)
        override suspend fun playlistTracks(playlist: ProviderPlaylist): List<MusicTrack> = emptyList()
        override suspend fun mediaItemTracks(item: MediaRef): List<MusicTrack> = emptyList()
        override fun failureMessage(throwable: Throwable, fallback: String, providerId: String?): String =
            throwable.message ?: fallback
        override suspend fun resolve(
            track: MusicTrack,
            unavailablePolicy: UnavailablePlaybackPolicy,
            smartReplacementProviderIds: Set<String>,
            smartReplacementMinScore: Double,
            smartReplacementUseOriginalMetadata: Boolean,
            smartReplacementUseOriginalLyrics: Boolean,
        ): PlaybackPayload = payloadForStatic(track, "b1", 0L)
        override suspend fun resolveExcluding(
            track: MusicTrack,
            unavailablePolicy: UnavailablePlaybackPolicy,
            smartReplacementProviderIds: Set<String>,
            smartReplacementMinScore: Double,
            smartReplacementUseOriginalMetadata: Boolean,
            smartReplacementUseOriginalLyrics: Boolean,
            excludedBackendKeys: Set<String>,
            excludedCandidateTrackIds: Set<String>,
            startPositionMs: Long,
        ): PlaybackPayload = payloadForStatic(track, "b1", startPositionMs)
        override suspend fun resolveSelectedReplacement(
            track: MusicTrack,
            smartReplacementUseOriginalMetadata: Boolean,
            smartReplacementUseOriginalLyrics: Boolean,
            smartReplacementProviderIds: Set<String>,
        ): PlaybackPayload = payloadForStatic(track, "b1", 0L)
        override suspend fun replacementCandidates(
            track: MusicTrack,
            smartReplacementProviderIds: Set<String>,
            smartReplacementMinScore: Double,
        ): List<ReplacementCandidate> = emptyList()

        companion object {
            fun payloadForStatic(track: MusicTrack, backendId: String, start: Long): PlaybackPayload = PlaybackPayload(
                url = "https://cdn.example.test/${track.id}-$backendId.mp3",
                title = track.title,
                artists = track.artists,
                album = track.album.orEmpty(),
                source = track.source,
                durationMs = track.durationMs,
                backendId = backendId,
                lineAttemptKey = "${track.id}:$backendId:$start",
                startPositionMs = start.takeIf { it > 0L },
            )
        }
    }

    private class InternalFakeEngine(
        private val coroutineScope: CoroutineScope,
    ) : PlaybackEngine {
        private val mutableState = MutableStateFlow(PlaybackState())
        override val state: StateFlow<PlaybackState> = mutableState
        override val resolvesResourcesInternally: Boolean = true
        val scope: CoroutineScope get() = coroutineScope
        var playHandler: ((PlaybackPlan, InternalFakeEngine) -> Unit)? = null

        override fun play(plan: PlaybackPlan) {
            playHandler?.invoke(plan, this)
        }
        override fun play(track: MusicTrack, payload: PlaybackPayload) = Unit
        override fun updateLookaheadPlan(plan: PlaybackPlan) = Unit
        override fun setRepeatMode(repeatMode: RepeatMode) = Unit
        override fun pause() { mutableState.value = mutableState.value.copy(status = PlayerStatus.Paused) }
        override fun resume() = Unit
        override fun stop() { mutableState.value = mutableState.value.copy(status = PlayerStatus.Idle) }
        override fun seekTo(positionMs: Long) = Unit
        fun emit(snapshot: PlaybackState) { mutableState.value = snapshot }
    }

    private fun TestScope.fixture(
        policy: UnavailablePlaybackPolicy,
        handler: (PlaybackPlan, InternalFakeEngine) -> Unit,
    ): Fixture {
        val engineScope = CoroutineScope(
            SupervisorJob(backgroundScope.coroutineContext[Job]) + coroutineContext[ContinuationInterceptor]!!,
        )
        val engine = InternalFakeEngine(engineScope)
        engine.playHandler = handler
        val ownerScope = CoroutineScope(
            SupervisorJob(backgroundScope.coroutineContext[Job]) + coroutineContext[ContinuationInterceptor]!!,
        )
        val owner = createPlaybackFeatureOwner(
            providerRepository = FakePlaybackProvider(),
            playbackEngine = engine,
            playbackQueueStore = NoOpPlaybackQueueStore,
            settings = object : PlaybackSettingsPort {
                private val mutable = MutableStateFlow(
                    PlaybackFeatureSettings(
                        enabledProviderIds = setOf("netease"),
                        unavailablePlaybackPolicy = policy,
                    ),
                )
                override val state: StateFlow<PlaybackFeatureSettings> = mutable
                override suspend fun awaitSettings(): PlaybackFeatureSettings = state.value
                override suspend fun storeSmartReplacementSelections(value: Map<String, SmartReplacementSelection>) = Unit
                override suspend fun storeLyricsAssociations(value: Map<String, String>) = Unit
                override suspend fun storeLyricsAlignmentOffsetsMs(value: Map<String, Long>) = Unit
            },
            downloads = PlaybackDownloadPort { null },
            navigation = defaultNavigation(),
            scope = ownerScope,
            openTrackDetail = {},
            nowMillis = { testScheduler.currentTime },
        )
        runCurrent()
        return Fixture(owner, engine)
    }
}
