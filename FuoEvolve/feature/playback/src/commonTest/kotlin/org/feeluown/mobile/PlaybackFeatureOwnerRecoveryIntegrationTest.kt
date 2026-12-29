package org.feeluown.mobile

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.ContinuationInterceptor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * K6.26-A 包 A 真实驱动集成测试：直接组装生产 `PlaybackFeatureOwner` + `PlaybackStartCoordinator`
 * + `PlaybackLifecycleCoordinator` 与可控 fake 引擎/仓储，使用 runTest 虚拟时间验证跨 serial 连跳守卫、
 * 单曲循环、20s 同曲换线预算与滚动预载窗口，绝非纯函数 for 循环。
 */
/** 跨端单调行尝试序号（Kotlin/Native 无 System.nanoTime）。 */
private var lineAttemptSeq = 0L

private fun nextLineAttemptSeq(): Long = ++lineAttemptSeq

@OptIn(ExperimentalCoroutinesApi::class)
class PlaybackFeatureOwnerRecoveryIntegrationTest {

    @Test
    fun `连续 10 首 NO_SOURCE 在 RepeatMode QUEUE 下最多推进 5 次后停止且不绕回第 0 首`() = runTest {
        val tracks = (1..10).map { track("no-source-$it", "无源$it") }
        val playedPlans = mutableListOf<PlaybackPlan>()
        val fx = fixture(policy = UnavailablePlaybackPolicy.SmartReplace, tracks = tracks) { plan, engine ->
            playedPlans += plan
            val first = plan.requests.first()
            engine.scope.launch {
                delay(100L)
                engine.emit(
                    PlaybackState(
                        status = PlayerStatus.Error,
                        currentTrack = first.track,
                        playbackQueueEntryId = first.queueEntryId,
                        playbackGeneration = plan.generation,
                        errorKind = PlaybackErrorKind.NO_SOURCE,
                        errorBackendId = "bad-backend-${playedPlans.size}-${first.track.id}",
                    ),
                )
            }
        }

        fx.owner.transport.playTracks(tracks, 0)
        advanceUntilIdle()

        val playedIds = playedPlans.map { it.requests.first().track.id }
        assertTrue(playedPlans.size <= 6, "假引擎 play 次数必须 ≤6，实际=${playedPlans.size} 序列=$playedIds")
        assertEquals(6, playedPlans.size, "首曲 + 5 次自动推进恰好 6 次，实际=$playedIds")
        assertEquals(playedIds.toSet().size, playedIds.size, "每首无源曲目只被尝试一次，不得反复重试：$playedIds")
        val finalState = fx.owner.playbackState.value
        assertEquals(PlayerStatus.Error, finalState.status, "终止态必须为 Error，实际=$finalState")
        assertEquals(PlaybackErrorKind.NO_SOURCE, finalState.errorKind)
        assertEquals(PLAYBACK_UNAVAILABLE_STOP_MESSAGE, finalState.errorMessage)
        val mainIndex = fx.owner.transport.queueStateFlow?.value?.mainQueueIndex
        assertNotNull(mainIndex)
        assertTrue(mainIndex != 0, "严禁绕回第 0 首，实际 mainQueueIndex=$mainIndex")
        assertEquals(5, mainIndex)
    }

    @Test
    fun `连续无源中途有一首真实 Playing 后守卫计数清零`() = runTest {
        val tracks = (1..12).map { track("mix-$it", "曲目$it") }
        val playedIds = mutableListOf<String>()
        val fx = fixture(policy = UnavailablePlaybackPolicy.SmartReplace, tracks = tracks) { plan, engine ->
            val first = plan.requests.first()
            playedIds += first.track.id
            engine.scope.launch {
                delay(100L)
                if (first.track.id == tracks[2].id) {
                    engine.emit(
                        PlaybackState(
                            status = PlayerStatus.Playing,
                            currentTrack = first.track,
                            playbackQueueEntryId = first.queueEntryId,
                            playbackGeneration = plan.generation,
                            positionMs = 1_000L,
                            activeLineAttemptKey = "ok-line-${playedIds.size}",
                        ),
                    )
                } else {
                    engine.emit(
                        PlaybackState(
                            status = PlayerStatus.Error,
                            currentTrack = first.track,
                            playbackQueueEntryId = first.queueEntryId,
                            playbackGeneration = plan.generation,
                            errorKind = PlaybackErrorKind.NO_SOURCE,
                            errorBackendId = "bad-${playedIds.size}",
                        ),
                    )
                }
            }
        }

        fx.owner.transport.playTracks(tracks, 0)
        advanceUntilIdle()
        assertEquals(listOf(tracks[0].id, tracks[1].id, tracks[2].id), playedIds.take(3))
        assertEquals(PlayerStatus.Playing, fx.owner.playbackState.value.status, "第 3 首已真实起播")

        // 第 3 首播完后自然结束触发队列 AUTO_NEXT，不应被前段 2 次失败计数提前掐死。
        fx.engine.emit(
            PlaybackState(
                status = PlayerStatus.Ended,
                currentTrack = tracks[2],
                playbackQueueEntryId = fx.lastKnownEntryIdForTrack(tracks[2].id),
                playbackGeneration = fx.owner.playbackState.value.playbackGeneration,
            ),
        )
        advanceUntilIdle()

        val afterPlayingReset = playedIds.drop(3)
        // 清零后第 4~9 首依次各尝试一次（第 4~8 首失败后推进第 9 首，第 9 首失败触发 >=5 上限停止），共 6 首。
        assertEquals(tracks.subList(3, 9).map { it.id }, afterPlayingReset, "Playing 后计数应已清零，实际=$playedIds")
        assertEquals(PlayerStatus.Error, fx.owner.playbackState.value.status)
        assertFalse(tracks[9].id in playedIds, "不应继续尝试第 10 首")
    }

    @Test
    fun `RepeatMode SINGLE 下失败不自动切到其他曲目`() = runTest {
        val tracks = listOf(track("single-1", "单曲一"), track("single-2", "单曲二"), track("single-3", "单曲三"))
        val playedIds = mutableListOf<String>()
        val fx = fixture(policy = UnavailablePlaybackPolicy.Skip, tracks = tracks) { plan, engine ->
            playedIds += plan.requests.first().track.id
            val first = plan.requests.first()
            engine.scope.launch {
                delay(100L)
                engine.emit(
                    PlaybackState(
                        status = PlayerStatus.Error,
                        currentTrack = first.track,
                        playbackQueueEntryId = first.queueEntryId,
                        playbackGeneration = plan.generation,
                        errorKind = PlaybackErrorKind.NO_SOURCE,
                    ),
                )
            }
        }
        fx.owner.transport.toggleRepeat()
        advanceUntilIdle()
        assertEquals(RepeatMode.SINGLE, fx.owner.transport.repeatMode)
        assertEquals(RepeatMode.SINGLE, fx.engine.repeatModes.lastOrNull(), "引擎收到单曲循环 setRepeatMode 同步")

        fx.owner.transport.playTracks(tracks, 0)
        advanceUntilIdle()

        assertTrue(playedIds.isNotEmpty())
        assertTrue(playedIds.all { it == tracks[0].id }, "所有 play 的 track.id 必须始终是当前单曲，实际=$playedIds")
        assertFalse(tracks[1].id in playedIds, "单曲循环下绝不自动切到第 2 首")
        assertEquals(PlayerStatus.Error, fx.owner.playbackState.value.status)
        assertEquals(PLAYBACK_SINGLE_UNAVAILABLE_MESSAGE, fx.owner.playbackState.value.errorMessage)
    }

    @Test
    fun `TIMEOUT 同曲换线总墙钟不超过 20 秒且排除键跨轮累加`() = runTest {
        val bad = track("timeout-a", "超时的歌")
        val good = track("timeout-b", "正常的歌")
        val requestsLog = mutableListOf<Pair<Long, PlaybackRequest>>()
        val startedAtByTrack = mutableMapOf<String, MutableList<Long>>()
        val fx = fixture(policy = UnavailablePlaybackPolicy.SmartReplace, tracks = listOf(bad, good)) { plan, engine ->
            val req = plan.requests.first()
            requestsLog += testScheduler.currentTime to req
            startedAtByTrack.getOrPut(req.track.id) { mutableListOf() }.add(testScheduler.currentTime)
            engine.scope.launch {
                if (req.track.id == good.id) {
                    delay(50L)
                    engine.emit(
                        PlaybackState(
                            status = PlayerStatus.Playing,
                            currentTrack = good,
                            playbackQueueEntryId = req.queueEntryId,
                            playbackGeneration = plan.generation,
                            activeLineAttemptKey = "good-line-${testScheduler.currentTime}",
                        ),
                    )
                } else {
                    delay(6_000L)
                    val round = startedAtByTrack.getValue(bad.id).size
                    engine.emit(
                        PlaybackState(
                            status = PlayerStatus.Error,
                            currentTrack = bad,
                            playbackQueueEntryId = req.queueEntryId,
                            playbackGeneration = plan.generation,
                            errorKind = PlaybackErrorKind.TIMEOUT,
                            errorBackendId = "timeout-b$round",
                            errorUpstreamKey = "upstream-b$round",
                            errorMessage = "timeout",
                        ),
                    )
                }
            }
        }

        fx.owner.transport.playTracks(listOf(bad, good), 0)
        advanceTimeBy(19_000L)
        runCurrent()

        val badPlans = requestsLog.filter { it.second.track.id == bad.id }.map { it.second }
        assertTrue(badPlans.size >= 3, "20s 预算内至少发生 3 轮尝试（首 + 2 轮换线），实际=${badPlans.size}")
        assertTrue("timeout-b1" in badPlans[1].excludedBackendKeys, "第 2 轮必须排除第 1 轮失败 backend：${badPlans[1].excludedBackendKeys}")
        assertTrue("upstream-b1" in badPlans[1].excludedBackendKeys)
        assertTrue("timeout-b1" in badPlans[2].excludedBackendKeys && "timeout-b2" in badPlans[2].excludedBackendKeys)
        assertTrue(badPlans[1].resolveBudgetMs != null && badPlans[1].resolveBudgetMs!! <= 8_000L)
        val goodStarts = startedAtByTrack[good.id].orEmpty()
        assertTrue(goodStarts.isNotEmpty(), "同曲换线预算耗尽后必须推进队列下一首")
        assertTrue(goodStarts.first() <= 20_000L, "进入队列推进的虚拟墙钟必须 ≤20s，实际=${goodStarts.first()}")
        advanceUntilIdle()
        assertEquals(PlayerStatus.Playing, fx.owner.playbackState.value.status)
    }

    @Test
    fun `lookahead 请求不继承当前曲 excludedBackendKeys 且 updateLookaheadPlan 滚动补充窗口`() = runTest {
        val tracks = (1..12).map { track("la-$it", "预载$it") }
        val plans = mutableListOf<PlaybackPlan>()
        val fx = fixture(policy = UnavailablePlaybackPolicy.SmartReplace, tracks = tracks) { plan, engine ->
            plans += plan
            val first = plan.requests.first()
            engine.scope.launch {
                delay(20L)
                engine.emit(
                    PlaybackState(
                        status = PlayerStatus.Playing,
                        currentTrack = first.track,
                        playbackQueueEntryId = first.queueEntryId,
                        playbackGeneration = plan.generation,
                        activeLineAttemptKey = "la-line-${plans.size}",
                        positionMs = 2_000L,
                    ),
                )
            }
        }

        fx.owner.transport.playTracks(tracks, 0)
        advanceUntilIdle()
        val initialPlan = plans.first()
        assertTrue(initialPlan.requests.drop(1).all { it.excludedBackendKeys.isEmpty() })
        assertTrue(initialPlan.requests.drop(1).all { it.queueEntryId != null })
        val maxInitialEntryId = initialPlan.requests.mapNotNull { it.queueEntryId }.maxOrNull()!!

        // 模拟当前曲一次 403 换线，使新起播 Plan 的当前曲携带 excludedBackendKeys。
        val activeEntryId = fx.owner.playbackState.value.playbackQueueEntryId
        fx.engine.emit(
            PlaybackState(
                status = PlayerStatus.Error,
                currentTrack = tracks[0],
                playbackQueueEntryId = activeEntryId,
                errorKind = PlaybackErrorKind.ADDRESS_EXPIRED,
                errorBackendId = "bad-l1",
            ),
        )
        advanceUntilIdle()
        val recoveryPlan = plans.filter { it.requests.first().track.id == tracks[0].id }.last()
        assertTrue("bad-l1" in recoveryPlan.requests.first().excludedBackendKeys)
        assertTrue(recoveryPlan.requests.drop(1).all { it.excludedBackendKeys.isEmpty() }, "lookahead 绝不继承当前曲排除键")
        assertEquals(RepeatMode.QUEUE, recoveryPlan.repeatMode)

        // 模拟时间线依次推进到第 6 首（窗口剩余未装载 <4），触发滚动 updateLookaheadPlan。
        for (index in 1..5) {
            val entryId = initialPlan.requests.getOrNull(index)?.queueEntryId
                ?: tracks.getOrNull(index)?.let { fx.entryIdForTrack(index) }
            advanceTimeBy(1_000L)
            fx.engine.emit(
                PlaybackState(
                    status = PlayerStatus.Playing,
                    currentTrack = tracks[index],
                    playbackQueueEntryId = entryId,
                    playbackGeneration = recoveryPlan.generation,
                    activeLineAttemptKey = "advance-line-$index",
                    positionMs = 10_000L + index,
                ),
            )
            advanceUntilIdle()
        }

        val lastLookahead = fx.engine.lookaheadPlans.lastOrNull()
        assertNotNull(lastLookahead, "窗口剩余 <4 时必须调用 updateLookaheadPlan")
        assertTrue(lastLookahead.requests.drop(1).all { it.excludedBackendKeys.isEmpty() })
        assertTrue(
            lastLookahead.requests.drop(1).mapNotNull { it.queueEntryId }.any { it > maxInitialEntryId },
            "滚动窗口必须包含第 10 首以后的 queueEntryId，实际=${lastLookahead.requests.map { it.queueEntryId }}",
        )
        val prevGeneration = lastLookahead.generation
        assertTrue(prevGeneration > 0L)
    }

    @Test
    fun `用户暂停后迟到的恢复不得自动播放`() = runTest {
        val a = track("pause-a", "暂停甲")
        val gate = CompletableDeferred<PlaybackPayload>()
        var call = 0
        val nonInternalEngine = NonInternalEngine()
        val repo = object : FakePlaybackProvider() {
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
            ): PlaybackPayload {
                call += 1
                return if (call == 1) payloadFor(track, "b1", 0L) else gate.await()
            }
        }
        val ownerScope = CoroutineScope(SupervisorJob(backgroundScope.coroutineContext[Job]) + coroutineContext[ContinuationInterceptor]!!)
        val owner = createPlaybackFeatureOwner(
            providerRepository = repo,
            playbackEngine = nonInternalEngine,
            playbackQueueStore = NoOpPlaybackQueueStore,
            settings = object : PlaybackSettingsPort {
                private val mutable = MutableStateFlow(PlaybackFeatureSettings(unavailablePlaybackPolicy = UnavailablePlaybackPolicy.SmartReplace))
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
        owner.transport.playTracks(listOf(a), 0)
        advanceUntilIdle()
        nonInternalEngine.emit(PlaybackState(status = PlayerStatus.Playing, currentTrack = a, positionMs = 10_000L))
        advanceUntilIdle()

        nonInternalEngine.emit(
            PlaybackState(
                status = PlayerStatus.Error,
                currentTrack = a,
                positionMs = 10_000L,
                errorKind = PlaybackErrorKind.ADDRESS_EXPIRED,
                errorBackendId = "b1",
            ),
        )
        runCurrent()
        owner.notifyUserPauseRequested()
        nonInternalEngine.emit(PlaybackState(status = PlayerStatus.Paused, currentTrack = a, positionMs = 10_000L))
        runCurrent()
        gate.complete(payloadFor(a, "b2", 10_000L))
        advanceUntilIdle()

        assertEquals(1, nonInternalEngine.playCount, "恢复期间用户暂停后迟到结果不得触发自动 play")
        assertEquals(PlayerStatus.Paused, owner.playbackState.value.status)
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

    private fun payloadFor(track: MusicTrack, backendId: String, start: Long): PlaybackPayload = PlaybackPayload(
        url = "https://cdn.example.test/${track.id}-$backendId.mp3",
        title = track.title,
        artists = track.artists,
        album = track.album.orEmpty(),
        source = track.source,
        durationMs = track.durationMs,
        backendId = backendId,
        lineAttemptKey = "${track.id}:$backendId:${nextLineAttemptSeq()}",
        startPositionMs = start.takeIf { it > 0L },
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
        private val tracks: List<MusicTrack>,
    ) {
        fun lastKnownEntryIdForTrack(trackId: String): Long? {
            val entries = owner.transport.queueStateFlow?.value
            val allTracks = entries?.mainQueue.orEmpty()
            val targetIdx = allTracks.indexOfFirst { it.id == trackId }
            val entryIds = engine.lastKnownPlans.flatMap { it.requests }.mapNotNull { r -> r.queueEntryId?.let { r.track.id to it } }
            return entryIds.firstOrNull { it.first == trackId && (targetIdx < 0 || true) }?.second
        }

        fun entryIdForTrack(index: Int): Long? =
            engine.lastKnownPlans.flatMap { it.requests }.firstOrNull { it.track.id == tracks[index].id }?.queueEntryId
    }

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
                lineAttemptKey = "${track.id}:$backendId:$start:${nextLineAttemptSeq()}",
                startPositionMs = start.takeIf { it > 0L },
            )
        }
    }

    private class NonInternalEngine : PlaybackEngine {
        private val mutableState = MutableStateFlow(PlaybackState())
        override val state: StateFlow<PlaybackState> = mutableState
        var playCount = 0
        override fun play(track: MusicTrack, payload: PlaybackPayload) { playCount += 1 }
        override fun pause() { mutableState.value = mutableState.value.copy(status = PlayerStatus.Paused) }
        override fun resume() = Unit
        override fun stop() { mutableState.value = mutableState.value.copy(status = PlayerStatus.Idle) }
        override fun seekTo(positionMs: Long) = Unit
        fun emit(snapshot: PlaybackState) { mutableState.value = snapshot }
    }

    private class InternalFakeEngine(
        private val coroutineScope: CoroutineScope,
        val resolvesInternally: Boolean,
    ) : PlaybackEngine {
        private val mutableState = MutableStateFlow(PlaybackState())
        override val state: StateFlow<PlaybackState> = mutableState
        override val resolvesResourcesInternally: Boolean get() = resolvesInternally
        val scope: CoroutineScope get() = coroutineScope
        val repeatModes = mutableListOf<RepeatMode>()
        val lookaheadPlans = mutableListOf<PlaybackPlan>()
        val lastKnownPlans = mutableListOf<PlaybackPlan>()
        var playHandler: ((PlaybackPlan, InternalFakeEngine) -> Unit)? = null

        override fun play(plan: PlaybackPlan) {
            lastKnownPlans += plan
            playHandler?.invoke(plan, this)
        }
        override fun play(track: MusicTrack, payload: PlaybackPayload) = Unit
        override fun updateLookaheadPlan(plan: PlaybackPlan) { lookaheadPlans += plan }
        override fun setRepeatMode(repeatMode: RepeatMode) { repeatModes += repeatMode }
        override fun pause() { mutableState.value = mutableState.value.copy(status = PlayerStatus.Paused) }
        override fun resume() = Unit
        override fun stop() { mutableState.value = mutableState.value.copy(status = PlayerStatus.Idle) }
        override fun seekTo(positionMs: Long) = Unit
        fun emit(snapshot: PlaybackState) { mutableState.value = snapshot }
    }

    private fun TestScope.fixture(
        policy: UnavailablePlaybackPolicy,
        tracks: List<MusicTrack>,
        resolvesInternally: Boolean = true,
        handler: (PlaybackPlan, InternalFakeEngine) -> Unit,
    ): Fixture {
        // 注意：不能直接用 backgroundScope 驱动假引擎延迟回调——backgroundScope 带 BackgroundWork 标记，
        // 属于后台任务，TestScope.advanceUntilIdle() 只推进前台任务会直接跳过；这里用前台子作用域。
        val engineScope = CoroutineScope(
            SupervisorJob(backgroundScope.coroutineContext[Job]) + coroutineContext[ContinuationInterceptor]!!,
        )
        val engine = InternalFakeEngine(engineScope, resolvesInternally)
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
        return Fixture(owner, engine, tracks)
    }
}
