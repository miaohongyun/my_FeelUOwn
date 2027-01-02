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
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * K6.31 G-FIX 修复轮 1：QUEUE 循环模式下，环绕首项必须提前到「倒数第 2 首」播放时
 * 就进入预载窗口，给上游冷解析留出整首歌的跑道（G14b v3a「夜曲→晴天」间隙 3007ms 的
 * 结构性竞速：末位才把晴天入窗，测试随即 seek 到末曲尾部，仅剩 ~2s，冷解析需 2.8–7s）。
 *
 * 本测试同时覆盖负向契约：SINGLE/OFF/乱序/upNext/currentIsUpNext/单首队列均不提前环绕，
 * 且预载窗口纯函数保证 entryId 去重与长度上限。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class K631GFixWrapLookaheadIntegrationTest {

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

    private open class LookaheadCaptureProvider : PlaybackProviderPort {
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
        ): PlaybackPayload = payloadFor(track)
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
        ): PlaybackPayload = payloadFor(track)
        override suspend fun resolveSelectedReplacement(
            track: MusicTrack,
            smartReplacementUseOriginalMetadata: Boolean,
            smartReplacementUseOriginalLyrics: Boolean,
            smartReplacementProviderIds: Set<String>,
        ): PlaybackPayload = payloadFor(track)
        override suspend fun replacementCandidates(
            track: MusicTrack,
            smartReplacementProviderIds: Set<String>,
            smartReplacementMinScore: Double,
        ): List<ReplacementCandidate> = emptyList()

        companion object {
            fun payloadFor(track: MusicTrack): PlaybackPayload = PlaybackPayload(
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
    }

    private class CapturingFakeEngine(
        private val coroutineScope: CoroutineScope,
    ) : PlaybackEngine {
        private val mutableState = MutableStateFlow(PlaybackState())
        override val state: StateFlow<PlaybackState> = mutableState
        override val resolvesResourcesInternally: Boolean = true
        val scope: CoroutineScope get() = coroutineScope
        var playHandler: ((PlaybackPlan, CapturingFakeEngine) -> Unit)? = null

        /** 捕获全部下发的 lookahead 计划（G-FIX 修复轮 1 断言数据源）。 */
        val lookaheadPlans = mutableListOf<PlaybackPlan>()

        override fun play(plan: PlaybackPlan) {
            playHandler?.invoke(plan, this)
        }
        override fun play(track: MusicTrack, payload: PlaybackPayload) = Unit
        override fun updateLookaheadPlan(plan: PlaybackPlan) {
            lookaheadPlans += plan
        }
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

    private data class Fixture(
        val owner: PlaybackFeatureOwner,
        val engine: CapturingFakeEngine,
    )

    private fun TestScope.fixture(
        policy: UnavailablePlaybackPolicy,
        handler: (PlaybackPlan, CapturingFakeEngine) -> Unit,
    ): Fixture {
        val engineScope = CoroutineScope(
            SupervisorJob(backgroundScope.coroutineContext[Job]) + coroutineContext[ContinuationInterceptor]!!,
        )
        val engine = CapturingFakeEngine(engineScope)
        engine.playHandler = handler
        val ownerScope = CoroutineScope(
            SupervisorJob(backgroundScope.coroutineContext[Job]) + coroutineContext[ContinuationInterceptor]!!,
        )
        val owner = createPlaybackFeatureOwner(
            providerRepository = LookaheadCaptureProvider(),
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

    @Test
    fun `倒数第2首播放时环绕首项必须已提前进入预载窗口`() = runTest {
        val a = track("gfix-wrap-a", "晴天")
        val b = track("gfix-wrap-b", "七里香")
        val c = track("gfix-wrap-c", "夜曲")
        val entryIdByTrack = mutableMapOf<String, Long>()
        val fx = fixture(policy = UnavailablePlaybackPolicy.Skip) { plan, engine ->
            plan.requests.forEach { req ->
                req.queueEntryId?.let { entryIdByTrack.putIfAbsent(req.track.id, it) }
            }
            val first = plan.requests.first()
            val entry = first.queueEntryId ?: return@fixture
            when (first.track.id) {
                a.id -> engine.scope.launch {
                    delay(50)
                    engine.emit(
                        PlaybackState(
                            status = PlayerStatus.Playing,
                            currentTrack = first.track,
                            playbackQueueEntryId = entry,
                            playbackGeneration = plan.generation,
                            positionMs = 1_000L,
                        ),
                    )
                    delay(50)
                    engine.emit(
                        PlaybackState(
                            status = PlayerStatus.Ended,
                            currentTrack = first.track,
                            playbackQueueEntryId = entry,
                            playbackGeneration = plan.generation,
                        ),
                    )
                }
                // b（七里香，倒数第 2 首）仅进入 Playing，不结束，确保 c 未成为 current。
                b.id -> engine.scope.launch {
                    delay(50)
                    engine.emit(
                        PlaybackState(
                            status = PlayerStatus.Playing,
                            currentTrack = first.track,
                            playbackQueueEntryId = entry,
                            playbackGeneration = plan.generation,
                            positionMs = 1_000L,
                        ),
                    )
                }
            }
        }

        fx.owner.transport.playTracks(listOf(a, b, c), 0)
        advanceUntilIdle()

        val queueState = fx.owner.transport.queueStateFlow?.value
        assertEquals(RepeatMode.QUEUE, fx.owner.transport.repeatMode, "循环模式须为 QUEUE")
        assertEquals(b.id, queueState?.currentTrack()?.id, "断言点须停在倒数第 2 首 b 播放中")
        assertEquals(
            (queueState?.mainQueue?.size ?: 0) - 2,
            queueState?.mainQueueIndex,
            "当前曲须位于主队列倒数第 2 位（提前预载跑道断言点）",
        )

        val entryA = entryIdByTrack[a.id]!!
        val entryB = entryIdByTrack[b.id]!!
        assertTrue(entryA != entryB, "环绕首项与倒数第 2 首的 entryId 必须不同")
        // b 进入 Playing 时下发的 lookahead 计划（requests[0] 为 current b）必须已含环绕首项 a。
        val bWindowPlans = fx.engine.lookaheadPlans.filter { plan ->
            plan.requests.firstOrNull()?.queueEntryId == entryB
        }
        assertTrue(
            bWindowPlans.any { plan ->
                plan.requests.drop(1).any { it.track.id == a.id && it.queueEntryId == entryA }
            },
            "倒数第 2 首(${b.title})播放时必须已提前把环绕首项(${a.title})纳入预载窗口；" +
                "实际以 b 为 current 的 lookahead=${bWindowPlans.map { plan -> plan.requests.drop(1).map { it.track.title } }}，" +
                "全部下发=${fx.engine.lookaheadPlans.map { plan -> plan.requests.firstOrNull()?.track?.title to plan.requests.drop(1).map { it.track.title } }}",
        )
    }

    private fun controllerAtPenultimate(tracks: List<MusicTrack>): PlaybackQueueController =
        PlaybackQueueController().apply {
            mainQueue = tracks
            mainQueueIndex = tracks.lastIndex - 1
            repeatMode = RepeatMode.QUEUE
        }

    @Test
    fun `非QUEUE循环乱序upNext与单首队列均不提前环绕`() {
        val a = track("gfix-neg-a", "晴天")
        val b = track("gfix-neg-b", "七里香")
        val c = track("gfix-neg-c", "夜曲")
        val tracks = listOf(a, b, c)

        val single = controllerAtPenultimate(tracks).apply { repeatMode = RepeatMode.SINGLE }
        assertNull(single.wrapAroundEntry(), "SINGLE 模式不得提前环绕")
        val off = controllerAtPenultimate(tracks).apply { repeatMode = RepeatMode.OFF }
        assertNull(off.wrapAroundEntry(), "OFF 模式不得提前环绕")
        val shuffled = controllerAtPenultimate(tracks).apply { shuffleEnabled = true }
        assertNull(shuffled.wrapAroundEntry(), "乱序模式不得提前环绕")
        val withUpNext = controllerAtPenultimate(tracks).apply { upNextQueue = listOf(track("gfix-neg-x", "临时")) }
        assertNull(withUpNext.wrapAroundEntry(), "upNext 非空时不得提前环绕")
        val currentUpNext = controllerAtPenultimate(tracks).apply { currentIsUpNext = true }
        assertNull(currentUpNext.wrapAroundEntry(), "当前为 upNext 项时不得提前环绕")
        val oneTrack = controllerAtPenultimate(listOf(a)).apply { mainQueueIndex = 0 }
        assertNull(oneTrack.wrapAroundEntry(), "单首队列不得环绕到自身")
    }

    @Test
    fun `预载窗口纯函数去重且长度不超过上限`() {
        val entries = (0..9).map { track("gfix-win-$it", "曲目$it") }.mapIndexed { index, t ->
            PlaybackQueueEntry(id = index + 1L, track = t)
        }
        val current = entries[0]
        val full = buildLookaheadWindowEntries(
            currentEntryId = current.id,
            afterCurrent = entries.drop(1),
            wrapEntry = entries[1], // 环绕项已在前向窗口内，不得重复追加
        )
        assertEquals(8, full.size, "窗口长度不得超过上限 8")
        assertEquals(full.map { it.id }.toSet().size, full.size, "窗口内 entryId 不得重复")

        val selfWrap = buildLookaheadWindowEntries(
            currentEntryId = current.id,
            afterCurrent = entries.drop(1).take(2),
            wrapEntry = current, // 环绕项等于当前曲，不得追加
        )
        assertEquals(2, selfWrap.size, "环绕项等于当前曲时不得追加")

        val wrapped = buildLookaheadWindowEntries(
            currentEntryId = current.id,
            afterCurrent = entries.drop(1).take(2),
            wrapEntry = entries[5],
        )
        assertEquals(3, wrapped.size, "前向未满且环绕项不重复时应追加环绕首项")
        assertEquals(entries[5].id, wrapped.last().id)
    }
}
