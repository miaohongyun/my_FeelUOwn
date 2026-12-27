package org.feeluown.mobile

import java.io.File
import kotlin.coroutines.ContinuationInterceptor
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.AfterClass
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * K6.25 5.4：生产状态机故障注入套件。
 *
 * 直接驱动真实 `PlaybackFeatureOwner` + `PlaybackStartCoordinator` + 可控 fake `PlaybackEngine`
 * 与可控 fake `PlaybackProviderPort`，覆盖计划要求的 6 个场景与单曲循环无源保护。
 * 全部使用 `runTest` 虚拟时间，不使用 Thread.sleep。执行后导出真实状态迁移序列 JSON。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class K625PlaybackStateMachineFaultInjectionTest {

    @Test
    fun fault1_首线路起播即403_排除后端换线成功并恢复播放() = runTest {
        val a = track("netease:1", "晴天")
        val fx = fixture(policy = UnavailablePlaybackPolicy.SmartReplace) { track, excluded, _, start ->
            val nextBackend = if ("b1" in excluded) "b2" else "b1"
            payloadFor(track, nextBackend, start)
        }

        fx.owner.transport.playTracks(listOf(a), 0)
        advanceUntilIdle()
        val first = fx.engine.playCalls.single()
        fx.engine.emit(playing(a, first, positionMs = 0L))
        advanceUntilIdle()

        fx.engine.emit(
            PlaybackState(
                status = PlayerStatus.Error,
                currentTrack = a,
                positionMs = 0L,
                errorKind = PlaybackErrorKind.ADDRESS_EXPIRED,
                errorBackendId = "b1",
                errorLineAttemptKey = first.lineAttemptKey,
            ),
        )
        advanceUntilIdle()

        assertEquals(2, fx.engine.playCalls.size, "首线路 403 后必须换线一次")
        val second = fx.engine.playCalls.last()
        assertEquals("b2", second.backendId, "换线后不得再选回失败后端 b1")
        assertFalse("b1" in providerBackendOf(second) || "b1" == second.backendId)
        assertTrue("b1" in fx.provider.lastExcludedBackends(a.id))
        val secondLine = second.lineAttemptKey
        fx.engine.emit(playing(a, second, positionMs = 800L))
        advanceUntilIdle()
        assertEquals(PlayerStatus.Playing, fx.owner.playbackState.value.status)
        assertTrue(secondLine != first.lineAttemptKey, "每次换线 lineAttemptKey 必须唯一用于回调归属")
        fx.record("fault1_403_switch", passed = true)
    }

    @Test
    fun fault2_播放至30s断流_从30s断点恢复且Loading不闪0() = runTest {
        val a = track("netease:1", "晴天")
        val fx = fixture(policy = UnavailablePlaybackPolicy.SmartReplace) { track, excluded, _, start ->
            payloadFor(track, if ("b1" in excluded) "b2" else "b1", start)
        }

        fx.owner.transport.playTracks(listOf(a), 0)
        advanceUntilIdle()
        val first = fx.engine.playCalls.single()
        fx.engine.emit(playing(a, first, positionMs = 0L))
        advanceUntilIdle()
        fx.engine.emit(playing(a, first, positionMs = 30_000L))
        advanceUntilIdle()

        fx.loadingPositions.clear()
        fx.observeLoading = true
        fx.engine.emit(
            PlaybackState(
                status = PlayerStatus.Error,
                currentTrack = a,
                positionMs = 30_000L,
                errorKind = PlaybackErrorKind.NETWORK,
                errorBackendId = "b1",
                errorLineAttemptKey = first.lineAttemptKey,
            ),
        )
        advanceUntilIdle()
        fx.observeLoading = false

        assertEquals(30_000L, fx.provider.lastStartPosition(a.id), "换线解析请求必须收到约 30s 的 startPositionMs")
        assertEquals(2, fx.engine.playCalls.size)
        val second = fx.engine.playCalls.last()
        assertEquals("b2", second.backendId)
        assertEquals(30_000L, second.startPositionMs, "下一线路 payload 必须携带 30s 断点")
        assertTrue(
            fx.loadingPositions.isNotEmpty() && fx.loadingPositions.all { it >= 30_000L },
            "换线期间 Loading 状态 position 不得闪回 0：实际=${fx.loadingPositions}",
        )
        fx.engine.emit(playing(a, second, positionMs = 30_200L))
        advanceUntilIdle()
        assertEquals(PlayerStatus.Playing, fx.owner.playbackState.value.status)
        fx.record("fault2_30s_resume", passed = true)
    }

    @Test
    fun fault3_下一首全源无源_当前首播完自动跳过坏曲目播到再下一首且当前首不报错() = runTest {
        val a = track("netease:1", "第一首")
        val bad = track("netease:2", "无源第二首")
        val c = track("netease:3", "第三首")
        val fx = fixture(policy = UnavailablePlaybackPolicy.SmartReplace) { track, _, _, start ->
            if (track.id == bad.id) throw noSourceFailure(track.id)
            payloadFor(track, "b1", start)
        }

        fx.owner.transport.playTracks(listOf(a, bad, c), 0)
        advanceUntilIdle()
        val firstPayload = fx.engine.playCalls.single()
        fx.engine.emit(playing(a, firstPayload, positionMs = 5_000L))
        advanceUntilIdle()

        // 当前首正常播放结束 → 触发自动下一首。
        fx.engine.emit(PlaybackState(status = PlayerStatus.Ended, currentTrack = a, positionMs = 269_000L))
        advanceUntilIdle()

        assertEquals(c.id, fx.engine.playTrackIds.last(), "无源第二首必须被自动跳过，最终播第三首")
        assertEquals(1, fx.provider.calls.count { it == a.id }, "当前首不得因下一首无源被重播或重解析")
        assertEquals(1, fx.provider.calls.count { it == bad.id }, "无源下一首只解析一次")
        assertTrue(fx.observedStates.none { it.status == PlayerStatus.Error && it.currentTrack?.id == a.id }, "当前首不得发布 Error")
        fx.record("fault3_skip_unavailable_next", passed = true)
    }

    @Test
    fun fault4_无源歌曲点击_解析次数不超过两轮即跳过不循环4轮() = runTest {
        val bad = track("netease:bad", "无源曲")
        val good = track("netease:good", "可播曲")
        val fx = fixture(policy = UnavailablePlaybackPolicy.SmartReplace) { track, _, _, start ->
            if (track.id == bad.id) throw noSourceFailure(track.id)
            payloadFor(track, "b1", start)
        }

        fx.owner.transport.playTracks(listOf(bad, good), 0)
        advanceUntilIdle()

        val badResolveCount = fx.provider.calls.count { it == bad.id }
        assertTrue(badResolveCount in 1..2, "无源曲目解析轮数必须 ≤2，实际=$badResolveCount")
        assertEquals(good.id, fx.owner.playbackState.value.currentTrack?.id)
        assertEquals(good.id, fx.engine.playTrackIds.last())
        fx.record("fault4_no_source_bounded_resolve", passed = true)
    }

    @Test
    fun fault4b_单曲循环下一首或本首无源_不连续跳曲() = runTest {
        val bad = track("netease:bad", "单曲无源")
        val other = track("netease:other", "另一首")
        val fx = fixture(policy = UnavailablePlaybackPolicy.Skip) { _, _, _, _ ->
            throw noSourceFailure(bad.id)
        }

        // RepeatMode.QUEUE → toggle 一次为 SINGLE，再点播无源曲目。
        fx.owner.transport.toggleRepeat()
        assertEquals(RepeatMode.SINGLE, fx.owner.transport.repeatMode)
        fx.owner.transport.playTracks(listOf(bad, other), 0)
        advanceUntilIdle()

        assertTrue(other.id !in fx.provider.calls, "单曲循环下无源不得连跳到队列其它歌曲")
        assertEquals(1, fx.provider.calls.count { it == bad.id }, "单曲循环无源不得重复解析 4 轮")
        fx.record("fault4b_single_loop_no_skip", passed = true)
    }

    @Test
    fun fault5_换线过程中用户暂停_恢复条件满足也不自动play() = runTest {
        val a = track("netease:1", "晴天")
        val gate = CompletableDeferred<PlaybackPayload>()
        var firstCall = true
        val fx = fixture(policy = UnavailablePlaybackPolicy.SmartReplace) { track, _, _, _ ->
            // 第一次起播立即给 b1；换线解析挂起直到测试放开 gate。
            if (firstCall) {
                firstCall = false
                payloadFor(track, "b1", 0L)
            } else {
                gate.await()
            }
        }

        fx.owner.transport.playTracks(listOf(a), 0)
        advanceUntilIdle()
        val first = fx.engine.playCalls.single()
        fx.engine.emit(playing(a, first, positionMs = 12_000L))
        advanceUntilIdle()

        fx.engine.emit(
            PlaybackState(
                status = PlayerStatus.Error,
                currentTrack = a,
                positionMs = 12_000L,
                errorKind = PlaybackErrorKind.ADDRESS_EXPIRED,
                errorBackendId = "b1",
                errorLineAttemptKey = first.lineAttemptKey,
            ),
        )
        runCurrent()

        // 换线 resolve 仍在等待 gate，此时用户主动点击暂停。
        fx.owner.notifyUserPauseRequested()
        fx.engine.emit(PlaybackState(status = PlayerStatus.Paused, currentTrack = a, positionMs = 12_000L))
        runCurrent()

        // 放开恢复条件：恢复解析拿到 b2，但绝不能自动 play 出声。
        gate.complete(payloadFor(a, "b2", 12_000L))
        advanceUntilIdle()

        assertEquals(1, fx.engine.playCalls.size, "用户暂停期间恢复完成后绝不调用引擎 play()")
        assertEquals(PlayerStatus.Paused, fx.owner.playbackState.value.status, "状态必须保持 Paused")
        assertEquals(PlayerStatus.Paused, fx.engine.state.value.status)
        fx.record("fault5_pause_during_recovery", passed = true)
    }

    @Test
    fun fault6_连续切歌ABC_旧线路迟到错误回调被丢弃不影响C() = runTest {
        val a = track("netease:A", "A")
        val b = track("netease:B", "B")
        val c = track("netease:C", "C")
        val fx = fixture(policy = UnavailablePlaybackPolicy.SmartReplace) { track, _, _, start ->
            payloadFor(track, "backend-${track.id.takeLast(1)}", start)
        }

        fx.owner.transport.playTracks(listOf(a, b, c), 0)
        advanceUntilIdle()
        val pa = fx.engine.playCalls.last()
        fx.engine.emit(playing(a, pa, positionMs = 3_000L))
        advanceUntilIdle()

        fx.owner.transport.next()
        advanceUntilIdle()
        val pb = fx.engine.playCalls.last()
        fx.engine.emit(playing(b, pb, positionMs = 4_000L))
        advanceUntilIdle()

        fx.owner.transport.next()
        advanceUntilIdle()
        val pc = fx.engine.playCalls.last()
        fx.engine.emit(playing(c, pc, positionMs = 0L))
        advanceUntilIdle()

        val playsBeforeLate = fx.engine.playCalls.size
        val resolvesBeforeLate = fx.provider.calls.size
        // A、B 的迟到错误携带各自的 lineAttemptKey 到达。
        fx.engine.emit(
            PlaybackState(
                status = PlayerStatus.Error,
                currentTrack = a,
                errorKind = PlaybackErrorKind.ADDRESS_EXPIRED,
                errorBackendId = pa.backendId,
                errorLineAttemptKey = pa.lineAttemptKey,
            ),
        )
        fx.engine.emit(
            PlaybackState(
                status = PlayerStatus.Error,
                currentTrack = b,
                errorKind = PlaybackErrorKind.HTTP_ERROR,
                errorBackendId = pb.backendId,
                errorLineAttemptKey = pb.lineAttemptKey,
            ),
        )
        advanceUntilIdle()

        assertEquals(c.id, fx.owner.playbackState.value.currentTrack?.id, "迟到错误不得抢歌")
        assertEquals(PlayerStatus.Playing, fx.owner.playbackState.value.status, "C 播放状态不得被迟到 Error 覆盖")
        assertEquals(playsBeforeLate, fx.engine.playCalls.size, "不得因迟到 Error 触发额外换线播放")
        assertEquals(resolvesBeforeLate, fx.provider.calls.size, "不得因迟到 Error 触发额外解析")
        fx.record("fault6_late_error_ignored", passed = true)
    }

    private fun providerBackendOf(payload: PlaybackPayload): String = payload.backendId.orEmpty()

    private fun playing(track: MusicTrack, payload: PlaybackPayload, positionMs: Long): PlaybackState = PlaybackState(
        status = PlayerStatus.Playing,
        currentTrack = track,
        positionMs = positionMs,
        durationMs = track.durationMs ?: 240_000L,
        activeLineAttemptKey = payload.lineAttemptKey,
        activeBackendId = payload.backendId,
    )

    private fun noSourceFailure(id: String): CrossProviderPlaybackFailure = CrossProviderPlaybackFailure(
        attempts = listOf(
            PlaybackFailoverAttempt(id, "stellarwave-aggregate", PlaybackCandidateOrigin.ORIGINAL, PlaybackFailoverAttemptOutcome.NO_PAYLOAD),
        ),
    )

    private fun payloadFor(track: MusicTrack, backendId: String, startPositionMs: Long): PlaybackPayload = PlaybackPayload(
        url = "https://cdn.example.test/${track.id.replace(':', '_')}-$backendId.mp3",
        title = track.title,
        artists = track.artists,
        album = track.album.orEmpty(),
        source = track.source,
        durationMs = track.durationMs,
        backendId = backendId,
        upstreamKey = backendId,
        lineAttemptKey = "${track.id}:$backendId:${startPositionMs}ms",
        startPositionMs = startPositionMs.takeIf { it > 0L },
    )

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

    private class RecordingEngine : PlaybackEngine {
        private val mutableState = MutableStateFlow(PlaybackState())
        override val state: StateFlow<PlaybackState> = mutableState
        val playCalls = mutableListOf<PlaybackPayload>()
        val playTrackIds = mutableListOf<String>()

        override fun play(track: MusicTrack, payload: PlaybackPayload) {
            playCalls += payload
            playTrackIds += track.id
            // 不在 play() 内同步改 state：模拟真实 Media3 异步状态回调，由测试显式 emit。
        }

        override fun pause() {
            mutableState.value = mutableState.value.copy(status = PlayerStatus.Paused)
        }

        override fun resume() {
            mutableState.value = mutableState.value.copy(status = PlayerStatus.Playing)
        }

        override fun stop() {
            mutableState.value = mutableState.value.copy(status = PlayerStatus.Idle)
        }

        override fun seekTo(positionMs: Long) {
            mutableState.value = mutableState.value.copy(positionMs = positionMs)
        }

        fun emit(snapshot: PlaybackState) {
            mutableState.value = snapshot
        }
    }

    private class FakeSettingsPort(policy: UnavailablePlaybackPolicy) : PlaybackSettingsPort {
        private val mutable = MutableStateFlow(PlaybackFeatureSettings(unavailablePlaybackPolicy = policy))
        override val state: StateFlow<PlaybackFeatureSettings> = mutable
        override suspend fun awaitSettings(): PlaybackFeatureSettings = state.value
        override suspend fun storeSmartReplacementSelections(value: Map<String, SmartReplacementSelection>) = Unit
        override suspend fun storeLyricsAssociations(value: Map<String, String>) = Unit
        override suspend fun storeLyricsAlignmentOffsetsMs(value: Map<String, Long>) = Unit
    }

    private class FakePlaybackProvider(
        private val handler: suspend (MusicTrack, Set<String>, Set<String>, Long) -> PlaybackPayload,
    ) : PlaybackProviderPort {
        val calls = mutableListOf<String>()
        private val excludedBackendsByTrack = mutableListOf<Pair<String, Set<String>>>()
        private val startPositionsByTrack = mutableListOf<Pair<String, Long>>()

        private object Registry : ProviderRegistryRepository {
            override suspend fun initialize() = Unit
            override suspend fun providers(): List<ProviderInfo> = listOf(ProviderInfo("netease", "网易云音乐"))
        }
        private object Search : ProviderSearchRepository {
            override suspend fun search(keyword: String, providerId: String?): List<MusicTrack> = emptyList()
        }
        private object Catalog : ProviderCatalogRepository {
            override suspend fun features(): List<ProviderFeature> = emptyList()
            override suspend fun loadFeature(feature: ProviderFeature): ProviderContentSection = ProviderContentSection(feature)
            override suspend fun playlistTracks(playlist: ProviderPlaylist): List<MusicTrack> = emptyList()
            override suspend fun mediaItemTracks(item: MediaRef): List<MusicTrack> = emptyList()
        }

        override suspend fun initialize() = Registry.initialize()
        override suspend fun providers(): List<ProviderInfo> = Registry.providers()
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
        ): PlaybackPayload = resolveExcluding(track = track, excludedBackendKeys = emptySet())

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
            calls += track.id
            excludedBackendsByTrack += track.id to excludedBackendKeys
            startPositionsByTrack += track.id to startPositionMs
            return handler(track, excludedBackendKeys, excludedCandidateTrackIds, startPositionMs)
        }

        override suspend fun resolveSelectedReplacement(
            track: MusicTrack,
            smartReplacementUseOriginalMetadata: Boolean,
            smartReplacementUseOriginalLyrics: Boolean,
            smartReplacementProviderIds: Set<String>,
        ): PlaybackPayload = resolveExcluding(track = track)

        override suspend fun replacementCandidates(
            track: MusicTrack,
            smartReplacementProviderIds: Set<String>,
            smartReplacementMinScore: Double,
        ): List<ReplacementCandidate> = emptyList()

        override suspend fun lyrics(track: MusicTrack): String? = null

        fun lastExcludedBackends(trackId: String): Set<String> =
            excludedBackendsByTrack.lastOrNull { it.first == trackId }?.second.orEmpty()

        fun lastStartPosition(trackId: String): Long =
            startPositionsByTrack.lastOrNull { it.first == trackId }?.second ?: -1L
    }

    private class Fixture(
        val owner: PlaybackFeatureOwner,
        val engine: RecordingEngine,
        val provider: FakePlaybackProvider,
        val observedStates: MutableList<PlaybackState>,
        val loadingPositions: MutableList<Long>,
        @Volatile var observeLoading: Boolean = false,
    ) {
        fun record(scenario: String, passed: Boolean) {
            recordedResults[scenario] = ScenarioTrace(
                passed,
                observedStates.map { stateLine(it) }.takeLast(60),
            )
        }

        private fun stateLine(s: PlaybackState): String =
            "status=${s.status.name}|pos=${s.positionMs}|err=${s.errorKind?.name.orEmpty()}|backend=${s.activeBackendId ?: s.errorBackendId ?: ""}"
    }

    private class ScenarioTrace(val passed: Boolean, val transitions: List<String>)

    private fun kotlinx.coroutines.test.TestScope.fixture(
        policy: UnavailablePlaybackPolicy,
        handler: suspend (MusicTrack, Set<String>, Set<String>, Long) -> PlaybackPayload,
    ): Fixture {
        val engine = RecordingEngine()
        val provider = FakePlaybackProvider(handler)
        val settings = FakeSettingsPort(policy)
        // owner 的 init 会启动若干永久 collect 协程；挂在 backgroundScope 下由 runTest 结束自动取消，
        // 同时 dispatcher 继承 testScheduler，advanceUntilIdle 能驱动 resolveAndStart 等一次性任务。
        val ownerScope = CoroutineScope(
            SupervisorJob(backgroundScope.coroutineContext[Job]) +
                (coroutineContext[ContinuationInterceptor] ?: kotlinx.coroutines.Dispatchers.Default),
        )
        val owner = createPlaybackFeatureOwner(
            providerRepository = provider,
            playbackEngine = engine,
            playbackQueueStore = NoOpPlaybackQueueStore,
            settings = settings,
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
            nowMillis = { 1_000_000L },
        )
        val states = mutableListOf<PlaybackState>()
        val loadingPositions = mutableListOf<Long>()
        val fx = Fixture(owner, engine, provider, states, loadingPositions)
        backgroundScope.launch {
            owner.playbackState.collect { snapshot ->
                states.add(snapshot)
                if (fx.observeLoading && snapshot.status == PlayerStatus.Loading) {
                    loadingPositions += snapshot.positionMs
                }
            }
        }
        runCurrent()
        states.clear()
        return fx
    }

    companion object {
        private val recordedResults = linkedMapOf<String, ScenarioTrace>()

        @AfterClass
        @JvmStatic
        fun dumpEvidenceJson() {
            val expectedKeys = listOf(
                "fault1_403_switch",
                "fault2_30s_resume",
                "fault3_skip_unavailable_next",
                "fault4_no_source_bounded_resolve",
                "fault4b_single_loop_no_skip",
                "fault5_pause_during_recovery",
                "fault6_late_error_ignored",
            )
            // 全类执行时必须 7 个场景全部落盘且断言通过。
            expectedKeys.forEach { key ->
                val trace = assertNotNull(recordedResults[key], "缺少场景结果：$key")
                assertTrue(trace.passed, "$key 断言未通过")
            }
            val dir = File(System.getProperty("k625.evidence.dir") ?: "../../docs/evidence/k6-25")
            dir.mkdirs()
            val sb = StringBuilder()
            sb.append("{\n")
            sb.append("  \"suite\": \"K625PlaybackStateMachineFaultInjectionTest\",\n")
            sb.append("  \"engine\": \"PlaybackFeatureOwner+PlaybackStartCoordinator (production state machine)\",\n")
            sb.append("  \"clock\": \"kotlinx.coroutines.test virtual time (runTest)\",\n")
            sb.append("  \"note\": \"JVM 生产状态机层验证，非真实 Android Media3 渲染或物理扬声器出声证据\",\n")
            sb.append("  \"scenarios\": [\n")
            expectedKeys.forEachIndexed { index, name ->
                val trace = recordedResults.getValue(name)
                sb.append("    {\n")
                sb.append("      \"name\": ").append(quote(name)).append(",\n")
                sb.append("      \"passed\": ").append(trace.passed).append(",\n")
                sb.append("      \"transitions\": [\n")
                trace.transitions.forEachIndexed { tIndex, line ->
                    sb.append("        {")
                    val parts = line.split("|")
                    parts.forEachIndexed { pIndex, part ->
                        val kv = part.split("=", limit = 2)
                        if (kv.size == 2) {
                            if (pIndex > 0) sb.append(", ")
                            sb.append(quote(kv[0])).append(": ")
                            if (kv[0] == "pos") {
                                sb.append(kv[1].toLongOrNull() ?: 0L)
                            } else {
                                sb.append(quote(kv[1]))
                            }
                        }
                    }
                    sb.append("}")
                    if (tIndex < trace.transitions.lastIndex) sb.append(",")
                    sb.append("\n")
                }
                sb.append("      ]\n")
                sb.append("    }")
                if (index < expectedKeys.lastIndex) sb.append(",")
                sb.append("\n")
            }
            sb.append("  ]\n")
            sb.append("}\n")
            File(dir, "fault-injection-jvm.json").writeText(sb.toString(), Charsets.UTF_8)
        }

        private fun quote(raw: String): String {
            val sb = StringBuilder(raw.length + 2)
            sb.append('"')
            raw.forEach { ch ->
                when (ch) {
                    '"' -> sb.append("\\\"")
                    '\\' -> sb.append("\\\\")
                    '\n' -> sb.append("\\n")
                    '\r' -> sb.append("\\r")
                    '\t' -> sb.append("\\t")
                    else -> if (ch.code < 0x20) sb.append("\\u%04x".format(ch.code)) else sb.append(ch)
                }
            }
            sb.append('"')
            return sb.toString()
        }
    }
}
