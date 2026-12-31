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
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.ContinuationInterceptor
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * K6.27-C1 包 C 真实驱动集成测试：组装生产 `PlaybackFeatureOwner` 与 fake `PlaybackEngine`，
 * 验证自然播完与无源跳过都会排除 `PlaybackState.preloadFailedEntryIds` 中的后台预载失败项。
 */
/** 跨端单调行尝试序号（Kotlin/Native 无 System.nanoTime）。 */
private var k627LineAttemptSeqValue = 0L

private fun k627LineAttemptSeq(): Long = ++k627LineAttemptSeqValue

@OptIn(ExperimentalCoroutinesApi::class)
class K627OwnerPreloadIntegrationTest {

    @Test
    fun `预载第2第3首失败第4首就绪时自然播完直接播放第4首`() = runTest {
        val tracks = (1..5).map { track("natural-$it", "曲目$it") }
        val plans = mutableListOf<PlaybackPlan>()
        val entryIdByTrack = mutableMapOf<String, Long>()
        val fx = fixture(policy = UnavailablePlaybackPolicy.Skip, tracks = tracks) { plan, engine ->
            plans += plan
            plan.requests.forEach { req -> req.queueEntryId?.let { if (!entryIdByTrack.containsKey(req.track.id)) entryIdByTrack[req.track.id] = it } }
            val first = plan.requests.first()
            if (first.track.id == tracks[0].id) {
                val entry1 = first.queueEntryId!!
                val entry2 = entryIdByTrack[tracks[1].id]!!
                val entry3 = entryIdByTrack[tracks[2].id]!!
                val entry4 = entryIdByTrack[tracks[3].id]!!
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
                            preloadFailedEntryIds = setOf(entry2, entry3),
                            preloadSkippableEntryIds = setOf(entry2, entry3),
                            preloadReadyEntryIds = setOf(entry4),
                        ),
                    )
                    delay(50)
                    engine.emit(
                        PlaybackState(
                            status = PlayerStatus.Ended,
                            currentTrack = first.track,
                            playbackQueueEntryId = entry1,
                            playbackGeneration = plan.generation,
                            preloadFailedEntryIds = setOf(entry2, entry3),
                            preloadSkippableEntryIds = setOf(entry2, entry3),
                            preloadReadyEntryIds = setOf(entry4),
                        ),
                    )
                }
            }
        }

        fx.owner.transport.playTracks(tracks, 0)
        advanceUntilIdle()

        assertEquals(
            listOf(tracks[0].id, tracks[3].id),
            plans.map { it.requests.first().track.id },
            "自然播完必须跳过预载失败的第 2、3 首直接播放第 4 首，实际=${plans.map { it.requests.first().track.id }}",
        )
        assertEquals(2, plans.size, "只允许当前首与第 4 首两次起播，不得经过第 2、3 首")
        assertEquals(3, fx.owner.transport.queueStateFlow?.value?.mainQueueIndex, "队列 UI 当前下标必须同步到第 4 首")
    }

    @Test
    fun `预载第2首失败第3首就绪时当前首播放中预载完成后Ended直接播放第3首`() = runTest {
        val tracks = (1..4).map { track("mid-$it", "曲目$it") }
        val plans = mutableListOf<PlaybackPlan>()
        val entryIdByTrack = mutableMapOf<String, Long>()
        val fx = fixture(policy = UnavailablePlaybackPolicy.Skip, tracks = tracks) { plan, engine ->
            plans += plan
            plan.requests.forEach { req -> req.queueEntryId?.let { if (!entryIdByTrack.containsKey(req.track.id)) entryIdByTrack[req.track.id] = it } }
            val first = plan.requests.first()
            if (first.track.id == tracks[0].id) {
                val entry1 = first.queueEntryId!!
                val entry2 = entryIdByTrack[tracks[1].id]!!
                val entry3 = entryIdByTrack[tracks[2].id]!!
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
                            positionMs = 60_000L,
                            preloadFailedEntryIds = setOf(entry2),
                            preloadSkippableEntryIds = setOf(entry2),
                            preloadReadyEntryIds = setOf(entry3),
                        ),
                    )
                    delay(50)
                    engine.emit(
                        PlaybackState(
                            status = PlayerStatus.Ended,
                            currentTrack = first.track,
                            playbackQueueEntryId = entry1,
                            playbackGeneration = plan.generation,
                            preloadFailedEntryIds = setOf(entry2),
                            preloadSkippableEntryIds = setOf(entry2),
                            preloadReadyEntryIds = setOf(entry3),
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
            "第 2 首预载失败后 Ended 必须直接播放第 3 首",
        )
        assertEquals(2, plans.size)
        assertEquals(2, fx.owner.transport.queueStateFlow?.value?.mainQueueIndex)
    }

    @Test
    fun `队列剩余后续全部预载失败且列表循环时停止推进并给出明确提示`() = runTest {
        val tracks = (1..3).map { track("allfailed-$it", "曲目$it") }
        val plans = mutableListOf<PlaybackPlan>()
        val fx = fixture(policy = UnavailablePlaybackPolicy.Skip, tracks = tracks) { plan, engine ->
            plans += plan
            val first = plan.requests.first()
            if (first.track.id == tracks[0].id) {
                val entry1 = first.queueEntryId!!
                val failed = plan.requests.drop(1).mapNotNull { it.queueEntryId }.toSet()
                engine.scope.launch {
                    delay(50)
                    engine.emit(
                        PlaybackState(
                            status = PlayerStatus.Playing,
                            currentTrack = first.track,
                            playbackQueueEntryId = entry1,
                            playbackGeneration = plan.generation,
                            positionMs = 1_000L,
                            preloadFailedEntryIds = failed,
                            preloadSkippableEntryIds = failed,
                        ),
                    )
                    delay(50)
                    engine.emit(
                        PlaybackState(
                            status = PlayerStatus.Ended,
                            currentTrack = first.track,
                            playbackQueueEntryId = entry1,
                            playbackGeneration = plan.generation,
                            preloadFailedEntryIds = failed,
                            preloadSkippableEntryIds = failed,
                        ),
                    )
                }
            }
        }

        fx.owner.transport.playTracks(tracks, 0)
        advanceUntilIdle()

        assertEquals(1, plans.size, "后续全部预载失败时不得再发起任何起播")
        assertEquals(PlayerStatus.Error, fx.owner.playbackState.value.status)
        assertEquals(PLAYBACK_UNAVAILABLE_STOP_MESSAGE, fx.owner.playbackState.value.errorMessage)
        assertEquals(0, fx.owner.transport.queueStateFlow?.value?.mainQueueIndex, "不得绕回重播当前曲形成无限循环")
    }

    @Test
    fun `无源跳过同时排除预载失败项直接推进到下一可播项`() = runTest {
        val tracks = (1..4).map { track("errskip-$it", "曲目$it") }
        val plans = mutableListOf<PlaybackPlan>()
        val entryIdByTrack = mutableMapOf<String, Long>()
        val fx = fixture(policy = UnavailablePlaybackPolicy.Skip, tracks = tracks) { plan, engine ->
            plans += plan
            plan.requests.forEach { req -> req.queueEntryId?.let { if (!entryIdByTrack.containsKey(req.track.id)) entryIdByTrack[req.track.id] = it } }
            val first = plan.requests.first()
            if (first.track.id == tracks[0].id) {
                val entry1 = first.queueEntryId!!
                val entry2 = entryIdByTrack[tracks[1].id]!!
                val entry3 = entryIdByTrack[tracks[2].id]!!
                engine.scope.launch {
                    delay(50)
                    engine.emit(
                        PlaybackState(
                            status = PlayerStatus.Error,
                            currentTrack = first.track,
                            playbackQueueEntryId = entry1,
                            playbackGeneration = plan.generation,
                            errorKind = PlaybackErrorKind.NO_SOURCE,
                            errorBackendId = "bad-backend",
                            preloadFailedEntryIds = setOf(entry2),
                            preloadSkippableEntryIds = setOf(entry2),
                            preloadReadyEntryIds = setOf(entry3),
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
            "无源跳过必须排除预载失败的第 2 首直接推进第 3 首",
        )
        assertEquals(2, plans.size)
        assertEquals(2, fx.owner.transport.queueStateFlow?.value?.mainQueueIndex)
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
                lineAttemptKey = "${track.id}:$backendId:$start:${k627LineAttemptSeq()}",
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
        tracks: List<MusicTrack>,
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

    @Test
    fun `K630外部IPC改SINGLE时应用队列repeatMode同步且不被本地切换旧状态覆盖`() = runTest {
        val track = track("k630-repeat", "循环同步曲目")
        val fx = fixture(policy = UnavailablePlaybackPolicy.Skip, tracks = listOf(track)) { plan, engine ->
            engine.scope.launch {
                delay(30)
                engine.emit(
                    PlaybackState(
                        status = PlayerStatus.Playing,
                        currentTrack = plan.requests.first().track,
                        playbackQueueEntryId = plan.requests.first().queueEntryId,
                        playbackGeneration = plan.generation,
                        positionMs = 1_000L,
                        playMode = PlayMode.ListLoop,
                    ),
                )
            }
        }
        fx.owner.transport.playTracks(listOf(track), 0)
        advanceUntilIdle()
        assertEquals(RepeatMode.QUEUE, fx.owner.transport.repeatMode, "初始队列循环模式须为 QUEUE")

        // 外部 IPC（通知栏/锁屏/外设）把 Service playMode 改为 SINGLE，应用队列须跟随同步。
        fx.engine.emit(
            PlaybackState(
                status = PlayerStatus.Playing,
                currentTrack = track,
                positionMs = 2_000L,
                playMode = PlayMode.SingleLoop,
            ),
        )
        advanceUntilIdle()
        assertEquals(RepeatMode.SINGLE, fx.owner.transport.repeatMode, "外部 IPC 改 SINGLE 后应用队列须同步为 SINGLE")

        // 本地 toggleRepeat 发起 IPC 后，旧 engineState.playMode 不得反向覆盖本地新值。
        fx.owner.transport.toggleRepeat()
        advanceUntilIdle()
        fx.engine.emit(
            PlaybackState(
                status = PlayerStatus.Playing,
                currentTrack = track,
                positionMs = 3_000L,
                playMode = PlayMode.SingleLoop,
            ),
        )
        advanceUntilIdle()
        assertEquals(RepeatMode.OFF, fx.owner.transport.repeatMode, "本地从 SINGLE 切到 OFF 不得被旧 SINGLE 引擎态覆盖")
        fx.engine.emit(
            PlaybackState(
                status = PlayerStatus.Playing,
                currentTrack = track,
                positionMs = 4_000L,
                playMode = PlayMode.ListLoop,
            ),
        )
        advanceUntilIdle()
        assertEquals(RepeatMode.OFF, fx.owner.transport.repeatMode, "IPC 生效后仍须保持 OFF")

        // 3s 保护窗彻底过期后，ListLoop 也不得把「不循环(OFF)」改回 QUEUE。
        advanceTimeBy(4_000L)
        runCurrent()
        fx.engine.emit(
            PlaybackState(
                status = PlayerStatus.Playing,
                currentTrack = track,
                positionMs = 5_000L,
                playMode = PlayMode.ListLoop,
            ),
        )
        advanceUntilIdle()
        assertEquals(RepeatMode.OFF, fx.owner.transport.repeatMode, "保护窗过期后 ListLoop 仍不得覆盖 OFF")
    }
}
