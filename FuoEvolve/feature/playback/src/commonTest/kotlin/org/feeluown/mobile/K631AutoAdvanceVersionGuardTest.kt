package org.feeluown.mobile

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.ContinuationInterceptor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * K6.31 FIX-K631-1 生产集成回归：直接组装真实 `PlaybackFeatureOwner` 与队列协调器，
 * 验证「原唱首点失败自动推进」不再偷换同队列里的同名 Live/Cover/DJ/伴奏，
 * 同时不破坏 Skip 不同歌名的无源跳下一首、手动 next() 与自然播完语义。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class K631AutoAdvanceVersionGuardTest {

    @Test
    fun `Skip策略下原唱失败跳过同名Live翻唱DJ伴奏并推进不同歌名的下一首`() = runTest {
        val studio = track("netease:studio", "遇见")
        val live = track("netease:live", "遇见 (Live)")
        val cover = track("netease:cover", "遇见 (Cover 孙燕姿)", artists = "黄宁")
        val dj = track("netease:dj", "遇见 (DJ 阿若版)")
        val inst = track("netease:inst", "遇见 (伴奏)")
        val nextSong = track("netease:next", "夜曲")
        val tracks = listOf(studio, live, cover, dj, inst, nextSong)
        val attempted = mutableListOf<String>()

        val fx = fixture(policy = UnavailablePlaybackPolicy.Skip) { plan, engine ->
            val first = plan.requests.first()
            attempted += first.track.id
            engine.scope.launch {
                delay(100L)
                engine.emit(
                    if (first.track.id == nextSong.id) {
                        playingState(first.track, first.queueEntryId, plan.generation)
                    } else {
                        noSourceState(first.track, first.queueEntryId, plan.generation)
                    },
                )
            }
        }

        fx.owner.transport.playTracks(tracks, 0)
        advanceUntilIdle()

        assertEquals(listOf(studio.id, nextSong.id), attempted, "同名变体不得进入自动推进序列，实际=$attempted")
        assertEquals(PlayerStatus.Playing, fx.owner.playbackState.value.status)
        assertEquals(nextSong.id, fx.owner.playbackState.value.currentTrack?.id)
    }

    @Test
    fun `SmartReplace策略下原唱失败同样跳过同名Live并推进不同歌名的下一首`() = runTest {
        val studio = track("netease:studio-sr", "阴天")
        val live = track("netease:live-sr", "阴天 (Live)")
        val nextSong = track("netease:next-sr", "晴天")
        val attempted = mutableListOf<String>()

        val fx = fixture(policy = UnavailablePlaybackPolicy.SmartReplace) { plan, engine ->
            val first = plan.requests.first()
            attempted += first.track.id
            engine.scope.launch {
                delay(100L)
                engine.emit(
                    if (first.track.id == nextSong.id) {
                        playingState(first.track, first.queueEntryId, plan.generation)
                    } else {
                        noSourceState(first.track, first.queueEntryId, plan.generation)
                    },
                )
            }
        }

        fx.owner.transport.playTracks(listOf(studio, live, nextSong), 0)
        advanceUntilIdle()

        assertEquals(listOf(studio.id, nextSong.id), attempted, "SmartReplace 不得借队列内 AUTO_NEXT 偷换 Live，实际=$attempted")
        assertEquals(PlayerStatus.Playing, fx.owner.playbackState.value.status)
    }

    @Test
    fun `队列只剩同名Live或Cover时含QUEUE绕回也停在NO_SOURCE而不顶包`() = runTest {
        val studio = track("netease:md-studio", "米店")
        val live = track("netease:md-live", "米店(Live)")
        val cover = track("netease:md-cover", "米店 (翻唱)", artists = "其他歌手")
        val attempted = mutableListOf<String>()

        val fx = fixture(policy = UnavailablePlaybackPolicy.Skip) { plan, engine ->
            val first = plan.requests.first()
            attempted += first.track.id
            engine.scope.launch {
                delay(100L)
                engine.emit(noSourceState(first.track, first.queueEntryId, plan.generation))
            }
        }

        fx.owner.transport.playTracks(listOf(studio, live, cover), 0)
        advanceUntilIdle()

        assertEquals(listOf(studio.id), attempted, "QUEUE 绕回分支也不得把同名 Live/翻唱重新捞出，实际=$attempted")
        val state = fx.owner.playbackState.value
        assertEquals(PlayerStatus.Error, state.status)
        assertEquals(PlaybackErrorKind.NO_SOURCE, state.errorKind)
        assertEquals(PLAYBACK_UNAVAILABLE_STOP_MESSAGE, state.errorMessage)
    }

    @Test
    fun `用户显式点击Live版本失败后同样不自动偷换为同名录音室版`() = runTest {
        val live = track("netease:live-first", "晴天 (Live)")
        val studio = track("netease:studio-second", "晴天")
        val attempted = mutableListOf<String>()

        val fx = fixture(policy = UnavailablePlaybackPolicy.Skip) { plan, engine ->
            val first = plan.requests.first()
            attempted += first.track.id
            engine.scope.launch {
                delay(100L)
                engine.emit(noSourceState(first.track, first.queueEntryId, plan.generation))
            }
        }

        fx.owner.transport.playTracks(listOf(live, studio), 0)
        advanceUntilIdle()

        assertEquals(listOf(live.id), attempted, "双向版本冲突校验：显式点 Live 也不得自动切成录音室版，实际=$attempted")
        assertEquals(PlayerStatus.Error, fx.owner.playbackState.value.status)
        assertEquals(PlaybackErrorKind.NO_SOURCE, fx.owner.playbackState.value.errorKind)
    }

    @Test
    fun `手动next与自然播完不受失败版本护栏影响`() = runTest {
        val studio = track("netease:manual-studio", "遇见")
        val live = track("netease:manual-live", "遇见 (Live)")
        val attempted = mutableListOf<String>()

        val fx = fixture(policy = UnavailablePlaybackPolicy.Skip) { plan, engine ->
            val first = plan.requests.first()
            attempted += first.track.id
            engine.scope.launch {
                delay(50L)
                engine.emit(playingState(first.track, first.queueEntryId, plan.generation))
            }
        }

        fx.owner.transport.playTracks(listOf(studio, live), 0)
        advanceUntilIdle()
        assertEquals(listOf(studio.id), attempted)

        // 1. 用户手动下一首：队列里下一项就是 Live，用户主动操作应照常执行。
        fx.owner.transport.next()
        advanceUntilIdle()
        assertEquals(listOf(studio.id, live.id), attempted, "用户手动 next() 必须保持队列顺序，不被自动护栏拦截")

        // 2. 再次回到原唱并模拟自然播完：自然播完走 nextSkipping，不套失败推进版本护栏。
        fx.owner.transport.playTracks(listOf(studio, live), 0)
        advanceUntilIdle()
        attempted.clear()
        val currentEntryId = fx.owner.playbackState.value.playbackQueueEntryId
        fx.engine.emit(
            PlaybackState(
                status = PlayerStatus.Ended,
                currentTrack = studio,
                playbackQueueEntryId = currentEntryId,
                playbackGeneration = fx.owner.playbackState.value.playbackGeneration,
            ),
        )
        advanceUntilIdle()
        assertFalse(attempted.isEmpty(), "自然播完应推进队列下一项")
        assertEquals(live.id, attempted.first(), "自然播完推进下一项语义不变")
    }

    @Test
    fun `仅平台标签标为Live的曲目失败后不被同名录音室版自动顶包`() = runTest {
        // K6.31 F-2（B-04 缺口）：标题本身不带版本词，只有平台标签 providerTags=live 的 Live 曲失败后，
        // 自动推进也必须跳过同主标题的录音室版，直接落到不同歌名的下一首。
        val taggedLive = track("netease:tagged-live", "遇见").copy(providerTags = listOf("live"))
        val studio = track("netease:tagged-studio", "遇见")
        val nextSong = track("netease:tagged-next", "晴天")
        val attempted = mutableListOf<String>()

        val fx = fixture(policy = UnavailablePlaybackPolicy.Skip) { plan, engine ->
            val first = plan.requests.first()
            attempted += first.track.id
            engine.scope.launch {
                delay(100L)
                engine.emit(
                    if (first.track.id == nextSong.id) {
                        playingState(first.track, first.queueEntryId, plan.generation)
                    } else {
                        noSourceState(first.track, first.queueEntryId, plan.generation)
                    },
                )
            }
        }

        fx.owner.transport.playTracks(listOf(taggedLive, studio, nextSong), 0)
        advanceUntilIdle()

        assertEquals(listOf(taggedLive.id, nextSong.id), attempted,
            "providerTags 标为 live 的曲目失败后不得被同名录音室版自动顶包，实际=$attempted")
        assertEquals(PlayerStatus.Playing, fx.owner.playbackState.value.status)
        assertEquals(nextSong.id, fx.owner.playbackState.value.currentTrack?.id)
    }

    private class RecordingEngine(
        val scope: CoroutineScope,
    ) : PlaybackEngine {
        private val mutableState = MutableStateFlow(PlaybackState())
        override val state: StateFlow<PlaybackState> = mutableState
        override val resolvesResourcesInternally: Boolean get() = true
        var playHandler: ((PlaybackPlan, RecordingEngine) -> Unit)? = null

        override fun play(plan: PlaybackPlan) {
            playHandler?.invoke(plan, this)
        }

        override fun play(track: MusicTrack, payload: PlaybackPayload) = Unit
        override fun updateLookaheadPlan(plan: PlaybackPlan) = Unit
        override fun setRepeatMode(repeatMode: RepeatMode) = Unit
        override fun pause() {
            mutableState.value = mutableState.value.copy(status = PlayerStatus.Paused)
        }

        override fun resume() = Unit
        override fun stop() {
            mutableState.value = mutableState.value.copy(status = PlayerStatus.Idle)
        }

        override fun seekTo(positionMs: Long) = Unit
        fun emit(snapshot: PlaybackState) {
            mutableState.value = snapshot
        }
    }

    private class StaticProvider : PlaybackProviderPort {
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
        ): PlaybackPayload = payloadOf(track)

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
        ): PlaybackPayload = payloadOf(track)

        override suspend fun resolveSelectedReplacement(
            track: MusicTrack,
            smartReplacementUseOriginalMetadata: Boolean,
            smartReplacementUseOriginalLyrics: Boolean,
            smartReplacementProviderIds: Set<String>,
        ): PlaybackPayload = payloadOf(track)

        override suspend fun replacementCandidates(
            track: MusicTrack,
            smartReplacementProviderIds: Set<String>,
            smartReplacementMinScore: Double,
        ): List<ReplacementCandidate> = emptyList()

        private fun payloadOf(track: MusicTrack) = PlaybackPayload(
            url = "https://cdn.example.test/${track.id}.mp3",
            title = track.title,
            artists = track.artists,
            album = track.album.orEmpty(),
            source = track.source,
            durationMs = track.durationMs,
            backendId = "b1",
            lineAttemptKey = "${track.id}:b1",
        )
    }

    private class Fixture(
        val owner: PlaybackFeatureOwner,
        val engine: RecordingEngine,
    )

    private fun TestScope.fixture(
        policy: UnavailablePlaybackPolicy,
        handler: (PlaybackPlan, RecordingEngine) -> Unit,
    ): Fixture {
        val engineScope = CoroutineScope(
            SupervisorJob(backgroundScope.coroutineContext[Job]) + coroutineContext[ContinuationInterceptor]!!,
        )
        val engine = RecordingEngine(engineScope)
        engine.playHandler = handler
        val ownerScope = CoroutineScope(
            SupervisorJob(backgroundScope.coroutineContext[Job]) + coroutineContext[ContinuationInterceptor]!!,
        )
        val owner = createPlaybackFeatureOwner(
            providerRepository = StaticProvider(),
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
            navigation = object : PlaybackNavigationPort {
                override val isFullPlayerOpen: Boolean = false
                override val isQueueOpen: Boolean = false
                override fun openFullPlayer() = Unit
                override fun closeFullPlayer() = Unit
                override fun toggleQueue() = Unit
            },
            scope = ownerScope,
            openTrackDetail = {},
            nowMillis = { testScheduler.currentTime },
        )
        runCurrent()
        return Fixture(owner, engine)
    }

    private fun track(id: String, title: String, artists: String = "孙燕姿") = MusicTrack(
        id = id,
        title = title,
        artists = artists,
        album = "专辑",
        source = "netease",
        sourceType = TrackSourceType.Provider,
        providerId = id,
        durationMs = 240_000L,
    )

    private fun playingState(track: MusicTrack, entryId: Long?, generation: Long) = PlaybackState(
        status = PlayerStatus.Playing,
        currentTrack = track,
        playbackQueueEntryId = entryId,
        playbackGeneration = generation,
        positionMs = 1_000L,
    )

    private fun noSourceState(track: MusicTrack, entryId: Long?, generation: Long) = PlaybackState(
        status = PlayerStatus.Error,
        currentTrack = track,
        playbackQueueEntryId = entryId,
        playbackGeneration = generation,
        errorKind = PlaybackErrorKind.NO_SOURCE,
        errorBackendId = "bad-backend",
    )
}
