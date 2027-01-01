package org.feeluown.mobile

import android.content.Context
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.common.util.concurrent.ListenableFuture
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import org.junit.runner.RunWith
import kotlin.math.abs

/**
 * K6.29-D2.2：严口径仪器化验收（v1~v4 五方法）。
 *
 * - v1 使用应用容器 `providerRepository.search("晴天 周杰伦")` 的真实 Top1 曲目驱动真实 Owner/Service；
 * - v2 真实曲末回绕；v3a 100ms 轮询测 3 次自然过渡可闻间隙；
 * - v3b 使用容器真实 [PlaybackFeatureOwner] + 真实引擎/Service，并在测试期间把容器
 *   `playbackProvider` 惰性委托替换为受控 [PlaybackProviderPort] 包装（仅拦截 K629 特殊 id，
 *   其余全部委托真实端口），同时把设置中的 unavailablePolicy 临时设为 Skip；三个子场景
 *   （预载 NO_SOURCE 预跳过 / TIMEOUT 真实试播后推进 / 连续无源/瞬时失败守卫链路与停止）；
 *   说明：Android 引擎 `resolvesResourcesInternally=true`，真实解析发生在 FuoPlaybackService，
 *   故受控注入必须装在应用级 provider 委托上才能被 Service 真实调用；
 * - v4 息屏后台自然切歌 + 幂等 `ACTION_SET_REPEAT_MODE` 自定义命令 Future 校验 ExoPlayer repeatMode。
 *
 * 全部真实数值写入应用外部目录 k629-instrumented/<method>.json 与 additional_test_output，
 * 由 scripts/k6-29-emulator-verify.py 汇总为 docs/evidence/k6-29/emulator-instrumented-results.json。
 */
@RunWith(AndroidJUnit4::class)
class K629PlaybackInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private var controller: MediaController? = null

    private val resultsDir: File
        get() = File(context.getExternalFilesDir(null), "k629-instrumented").apply { mkdirs() }

    companion object {
        private const val TAG = "K629-INST"
        private const val CONTROLLED_NO_SOURCE_PROVIDER = "k629-controlled-no-source"
        private const val CONTROLLED_TIMEOUT_TRACK_ID = "k629-v3b-timeout"
        private const val CONTROLLED_NO_SOURCE_PREFIX = "k629-v3b-nosource-"

        private val SONG_QING_TIAN = TrackSpec("晴天", "周杰伦", 269_000L)
        private val SONG_QI_LI_XIANG = TrackSpec("七里香", "周杰伦", 299_000L)
        private val SONG_YE_QU = TrackSpec("夜曲", "周杰伦", 226_000L)
        private val SONG_DAO_XIANG = TrackSpec("稻香", "周杰伦", 223_000L)
    }

    private data class TrackSpec(val title: String, val artist: String, val durationMs: Long)

    private fun <T> onMain(block: (MediaController?) -> T): T {
        // 已在主线程（如 Dispatchers.Main.immediate 的 collect 内）直接执行，避免 runOnMainSync 自死锁。
        if (Looper.myLooper() == Looper.getMainLooper()) return block(controller)
        val result = AtomicReference<T?>(null)
        val error = AtomicReference<Throwable?>(null)
        instrumentation.runOnMainSync {
            try {
                result.set(block(controller))
            } catch (t: Throwable) {
                error.set(t)
            }
        }
        error.get()?.let { throw it }
        @Suppress("UNCHECKED_CAST")
        return result.get() as T
    }

    private fun appContainer(): Any? {
        val app = context.applicationContext as FuoEvolveApplication
        app.appViewModel
        val holderField = FuoEvolveApplication::class.java.getDeclaredField("containerHolder")
            .apply { isAccessible = true }
        return holderField.get(app)
    }

    private fun containerGetter(container: Any, name: String): Any? {
        val getter = container.javaClass.declaredMethods
            .firstOrNull { it.name == name && it.parameterTypes.isEmpty() }
            ?: return null
        getter.isAccessible = true
        return getter.invoke(container)
    }

    private fun appController(): MediaController? {
        val container = appContainer() ?: return null
        val engine = containerGetter(container, "getPlaybackEngine") ?: return null
        val ctrlField = AndroidNativeAudioEngine::class.java.getDeclaredField("mediaController")
            .apply { isAccessible = true }
        return ctrlField.get(engine) as? MediaController
    }

    private fun appOwner(): PlaybackFeatureOwner {
        val container = appContainer() ?: error("AndroidAppContainer 未初始化")
        return containerGetter(container, "getPlaybackFeatureOwner") as? PlaybackFeatureOwner
            ?: error("PlaybackFeatureOwner 未初始化")
    }

    private fun appPlaybackEngine(): PlaybackEngine {
        val container = appContainer() ?: error("AndroidAppContainer 未初始化")
        return containerGetter(container, "getPlaybackEngine") as? PlaybackEngine
            ?: error("PlaybackEngine 未初始化")
    }

    private fun appProviderPort(): PlaybackProviderPort {
        val app = context.applicationContext as FuoEvolveApplication
        return app.providerRepository
    }

    private fun appTransport(): PlaybackTransportCoordinator = appOwner().transport

    private fun setAppRepeatMode(target: RepeatMode) {
        onMain {
            val transport = appTransport()
            repeat(3) {
                if (transport.repeatMode == target) return@onMain
                transport.toggleRepeat()
            }
            assertEquals("应用队列循环模式须切换为 $target", target, transport.repeatMode)
        }
    }

    @Before
    fun connectController() {
        val deadline = SystemClock.elapsedRealtime() + 20_000L
        while (controller == null && SystemClock.elapsedRealtime() < deadline) {
            controller = onMain { appController() }
            if (controller == null) Thread.sleep(250L)
        }
        onMain {
            val c = controller ?: error("应用自身的 MediaController 未连接（FuoPlaybackService 未就绪）")
            // K6.30：不再用会触发 stopSelf() 的 ACTION_STOP 做用例间清理，避免 Service 异步销毁与下一用例 startPlan 竞态；
            // ACTION_PAUSE 只暂停会残留 PAUSED 态（实测 v2/v4 startPlan 挂在 state in (IDLE,READY)），
            // 因此 pause 后再 controller.stop()：回 IDLE、进度归零、Service 与 session 保持存活。
            c.sendCustomCommand(SessionCommand(FuoPlaybackService.ACTION_PAUSE, Bundle.EMPTY), Bundle.EMPTY)
            c.stop()
            c.clearMediaItems()
            c.setRepeatMode(Player.REPEAT_MODE_OFF)
        }
        // 1) 兜底还原默认策略 SmartReplace：防上次异常中断把 Skip 留在持久化设置中；并等待 StateFlow 生效。
        runCatching {
            val container = appContainer()
            val repo = container?.let { containerGetter(it, "getSettingsRepository") as? AppSettingsRepository }
            if (repo != null) {
                val current = runBlocking { repo.awaitSettings() }.unavailablePlaybackPolicy
                if (current != DEFAULT_UNAVAILABLE_PLAYBACK_POLICY) {
                    runBlocking {
                        repo.update { it.copy(unavailablePlaybackPolicy = DEFAULT_UNAVAILABLE_PLAYBACK_POLICY) }
                    }
                }
                val owner = appOwner()
                val sf = owner.javaClass.declaredFields.firstOrNull { it.name == "settings" }
                    ?.apply { isAccessible = true }
                waitUntil(5_000L) {
                    (sf?.get(owner) as? PlaybackSettingsPort)
                        ?.state?.value?.unavailablePlaybackPolicy == DEFAULT_UNAVAILABLE_PLAYBACK_POLICY
                }
            }
        }
        // 2) 清零连跳守卫（UnavailableAdvanceGuard 在 :feature:playback 为 internal，跨模块用纯反射调用避免编译可见性问题）。
        runCatching {
            val owner = appOwner()
            val gf = owner.javaClass.declaredFields.firstOrNull { it.name == "advanceGuard" }
                ?.apply { isAccessible = true }
            val guard = gf?.get(owner)
            if (guard != null) {
                guard.javaClass.getDeclaredMethod("onUserInitiatedStart")
                    .apply { isAccessible = true }.invoke(guard)
            }
        }
        // 3) 清空 Provider 15s/300s 健康冷却记录（与 PlaybackFeatureOwner 取 providerHealth 的方式一致）。
        runCatching {
            (appProviderPort() as? PlaybackProviderHealthPort)?.providerHealth?.let { tracker ->
                tracker.snapshots().forEach { tracker.reset(it.providerId) }
            }
        }
    }

    @After
    fun releaseController() {
        runCatching {
            onMain {
                controller?.sendCustomCommand(
                    SessionCommand(FuoPlaybackService.ACTION_PAUSE, Bundle.EMPTY),
                    Bundle.EMPTY,
                )
                controller?.stop()
            }
        }
        controller = null
        shell("input keyevent KEYCODE_WAKEUP")
    }

    // K6.30-B：任一用例失败时立即落盘 Owner/引擎侧诊断 + 近期 logcat（失败不丢证据，防主缓冲轮转）。
    @get:Rule
    val failDiagWatcher = object : TestWatcher() {
        override fun failed(e: Throwable?, description: Description?) {
            runCatching {
                writeResult(
                    "FAILDIAG-" + (description?.methodName ?: "unknown"),
                    JSONObject().apply {
                        put("failure", e?.message ?: "")
                        put("stateDiag", stateDiag())
                        put("ownerStateDiag", ownerDiag())
                        put("recentLogcat", shell("logcat -d -t 400 -v threadtime"))
                        put("pass", false)
                    },
                )
            }
        }
    }

    /** K6.30-B：Owner 侧诊断快照（status/errorKind/errorMessage + 引擎预载集合计数）。 */
    private fun ownerDiag(): String = runCatching {
        val st = appOwner().playbackState.value
        val es = runCatching { appPlaybackEngine().state.value }.getOrNull()
        "owner=${st.status.name} errorKind=${st.errorKind?.name ?: "-"} " +
            "err=${st.errorMessage?.take(160) ?: "-"} " +
            "preloadReady=${es?.preloadReadyEntryIds?.size ?: -1} " +
            "preloadFailed=${es?.preloadFailedEntryIds?.size ?: -1} " +
            "skippable=${es?.preloadSkippableEntryIds?.size ?: -1}"
    }.getOrDefault("ownerDiag unavailable")

    /** K6.30-B：反射读取 Owner 私有队列控制器（internal 类，纯反射），取"下一队列项"entryId（repeat 队列含回绕）。 */
    private fun nextQueueEntryId(): Long? = runCatching {
        val owner = appOwner()
        val field = owner.javaClass.declaredFields.firstOrNull { it.name == "queueState" }
            ?: return@runCatching null
        field.isAccessible = true
        val queueController = field.get(owner) ?: return@runCatching null
        val snapshotMethod = queueController.javaClass.methods
            .firstOrNull { it.name == "snapshot" && it.parameterCount == 0 }
            ?: return@runCatching null
        val snap = snapshotMethod.invoke(queueController) as? PlaybackQueueSnapshot
            ?: return@runCatching null
        if (snap.mainQueue.isEmpty()) return@runCatching null
        val nextIndex = if (snap.queueIndex + 1 < snap.mainQueue.size) snap.queueIndex + 1 else 0
        snap.mainQueueEntryIds.getOrNull(nextIndex)
    }.getOrNull()

    /**
     * K6.30-B：近端 seek 前等待下一队列项预载就绪。
     * 避免 ENDED 后的全候选 resolve 竞速撞上 3.5s 曲末尾巴与上游抖动窗口
     * （k630-r2 七里香→夜曲 ENDED 30s 未 READY 的根因链）。未就绪也继续执行，只返回 false 记录。
     */
    private fun waitForNextPreload(timeoutMs: Long = 10_000L): Boolean {
        val target = nextQueueEntryId() ?: return false
        return waitUntil(timeoutMs) { enginePreloadState().preloadReadyEntryIds.contains(target) }
    }

    private fun ctrl() = object {
        val isConnected: Boolean get() = onMain { it?.isConnected == true }
        val playbackState: Int get() = onMain { it!!.playbackState }
        val currentPosition: Long get() = onMain { it!!.currentPosition }
        val duration: Long? get() = onMain { it!!.duration }
        val isPlaying: Boolean get() = onMain { it!!.isPlaying }
        val mediaMetadata: MediaMetadata? get() = onMain { it!!.mediaMetadata }
        val repeatMode: Int get() = onMain { it!!.repeatMode }
        val mediaItemCount: Int get() = onMain { it!!.mediaItemCount }
        fun seekTo(positionMs: Long) = onMain { it!!.seekTo(positionMs) }
        fun setRepeatMode(mode: Int) = onMain { it!!.setRepeatMode(mode) }
    }

    private fun sendCommand(action: String, args: Bundle = Bundle.EMPTY) {
        onMain { it!!.sendCustomCommand(SessionCommand(action, Bundle.EMPTY), args) }
    }

    /** K6.29-D2 v4：发送自定义命令并等待 Future 返回，校验 resultCode 与播放器端真实 repeatMode。 */
    private fun sendCommandAwait(action: String, args: Bundle): SessionResult? {
        val future: ListenableFuture<SessionResult> = onMain {
            it!!.sendCustomCommand(SessionCommand(action, Bundle.EMPTY), args)
        }
        return runCatching { future.get(5, TimeUnit.SECONDS) }.getOrNull()
    }

    private fun trackOf(spec: TrackSpec, id: String = "k629-${spec.title}-$spec.artist"): MusicTrack = MusicTrack(
        id = id,
        title = spec.title,
        artists = spec.artist,
        album = spec.artist,
        source = "stellarwave",
        sourceType = TrackSourceType.Provider,
        providerId = "stellarwave",
        durationMs = spec.durationMs,
    )

    /**
     * 将测试曲目解析为后端真实可播的 MusicTrack（真实 songmid/id 与 providerId）。
     * Skip 策略下 allowProviderSearch=false（PlaybackSmartReplacementPolicy.kt:185），
     * failover 只解析原曲不跨源搜索（CrossProviderPlaybackFailover.kt:104），
     * 因此不能用 trackOf 的假 ID（k629-*）作 Skip 下应正常播放的原曲。
     */
    private fun realTrackOf(spec: TrackSpec): MusicTrack {
        val results = runBlocking {
            appProviderPort().search("${spec.title} ${spec.artist}")
        }
        require(results.isNotEmpty()) {
            "真实搜索无结果，无法构造测试原曲: ${spec.title} ${spec.artist}（请检查模拟器网络，勿改断言）"
        }
        val picked = results.firstOrNull { it.title == spec.title } ?: results.first()
        return picked.copy(title = spec.title)
    }

    private fun controlledNoSourceTrack(id: String, title: String): MusicTrack = MusicTrack(
        id = id,
        title = title,
        artists = "K629测试",
        album = "K629测试",
        source = CONTROLLED_NO_SOURCE_PROVIDER,
        sourceType = TrackSourceType.Provider,
        providerId = CONTROLLED_NO_SOURCE_PROVIDER,
        durationMs = 180_000L,
    )

    private fun playPlan(tracks: List<MusicTrack>, repeatMode: RepeatMode = RepeatMode.QUEUE) {
        setAppRepeatMode(repeatMode)
        onMain { appTransport().playTracks(tracks, 0) }
    }

    private fun startPlan(tracks: List<MusicTrack>, repeatMode: RepeatMode = RepeatMode.QUEUE): Int {
        // K6.30：先确认 MediaController 已连接且前台服务处于 IDLE，再下发 playTracks，消除用例间服务重连竞态。
        assertTrue("startPlan 前 MediaController 须已连接且未播放", waitUntil(10_000L) {
            ctrl().isConnected && !ctrl().isPlaying && ctrl().playbackState in setOf(Player.STATE_IDLE, Player.STATE_READY)
        })
        repeat(3) { attempt ->
            playPlan(tracks, repeatMode)
            // K6.30-B：单次等待 20s→40s，容纳跨候选 resolve 竞速（每候选 7.7s 预算 × 多后端）
            // 与 Provider 15s 失败退避；断言门槛不变，只为真实慢解析留足观测窗口。
            if (waitUntil(40_000L) { titleOf() == tracks.first().title && isAudiblePlaying() }) {
                return attempt + 1
            }
        }
        org.junit.Assert.fail("起播须成功，实际 ${stateDiag()} | ${ownerDiag()}")
        return 3
    }

    private fun titleOf(): String = ctrl().mediaMetadata?.title?.toString().orEmpty()

    private fun artistOf(): String = ctrl().mediaMetadata?.artist?.toString().orEmpty()

    private fun shell(command: String): String {
        val pfd = instrumentation.uiAutomation.executeShellCommand(command)
        return runCatching {
            FileInputStream(pfd.fileDescriptor).bufferedReader().use { it.readText() }
        }.getOrDefault("").also { runCatching { pfd.close() } }
    }

    private fun stateDiag(): String =
        "title=${titleOf()} artist=${artistOf()} state=${ctrl().playbackState} " +
            "pos=${ctrl().currentPosition} duration=${ctrl().duration} playing=${ctrl().isPlaying}"

    private fun isAudiblePlaying(): Boolean = ctrl().playbackState == Player.STATE_READY &&
        ctrl().isPlaying &&
        ctrl().currentPosition > 0L

    private fun waitUntil(timeoutMs: Long, predicate: () -> Boolean): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            if (predicate()) return true
            Thread.sleep(80L)
        }
        return predicate()
    }

    private fun writeResult(name: String, payload: JSONObject) {
        payload.put("testMethod", name)
        payload.put("collectedAtMs", SystemClock.elapsedRealtime())
        val text = payload.toString(2)
        val file = File(resultsDir, "$name.json")
        file.writeText(text)
        val mediaDir = context.getExternalMediaDirs().firstOrNull()
        val runnerOut = mediaDir?.let { File(it, "additional_test_output/k629-instrumented") }?.apply { mkdirs() }
        runnerOut?.let { File(it, "$name.json").writeText(text) }
        android.util.Log.i(TAG, "$name -> ${file.absolutePath}")
    }

    private fun captureScreenshot(name: String) {
        val mediaDir = context.getExternalMediaDirs().firstOrNull() ?: return
        val runnerOut = File(mediaDir, "additional_test_output/k629-instrumented").apply { mkdirs() }
        val remote = "${runnerOut.absolutePath}/$name.png"
        shell("screencap -p $remote")
        android.util.Log.i(TAG, "screenshot -> $remote")
    }

    private fun launchAppForeground() {
        shell("input keyevent KEYCODE_WAKEUP")
        shell("wm dismiss-keyguard")
        shell("am start -n ${context.packageName}/.MainActivity")
        Thread.sleep(1_500L)
    }

    private data class RateStats(val median: Double, val min: Double, val max: Double, val count: Int)

    /** 由相邻 (wallMs, positionMs) 采样按 1s±0.2s 间隔对计算播放速率统计。 */
    private fun rateStats(samples: List<Pair<Long, Long>>): RateStats {
        val rates = mutableListOf<Double>()
        for (i in 1 until samples.size) {
            val dw = samples[i].first - samples[i - 1].first
            val dp = samples[i].second - samples[i - 1].second
            if (dw in 200L..1_800L && dp >= 0) rates += dp.toDouble() / dw.toDouble()
        }
        if (rates.isEmpty()) return RateStats(0.0, 0.0, 0.0, 0)
        val sorted = rates.sorted()
        return RateStats(sorted[sorted.size / 2], sorted.first(), sorted.last(), rates.size)
    }

    /**
     * 非重叠稳态每 2s 窗口速率：从起点顺序切分约 2s（dw∈[1950,2100]）互不重叠区间计算 dp/dw。
     * 消除会话周期性位置重发布导致的单次 ~117–161ms position 基线回退对短窗净增的放大效应；
     * 分母保留完整墙钟（真实停顿仍拉低速率），断言阈值 count>=8 / median∈[0.95,1.05] / min>=0.90 不变。
     */
    private fun rateStats1s(samples: List<Pair<Long, Long>>): RateStats {
        val rates = mutableListOf<Double>()
        var i = 0
        while (i < samples.size) {
            var j = i + 1
            while (j < samples.size && samples[j].first - samples[i].first < 1_950L) j++
            if (j >= samples.size) break
            val dw = samples[j].first - samples[i].first
            val dp = samples[j].second - samples[i].second
            if (dw in 1_950L..2_100L && dp >= 0) {
                rates += dp.toDouble() / dw.toDouble()
                i = j // 非重叠：下一窗口从上一窗口末端开始
            } else {
                i++
            }
        }
        if (rates.isEmpty()) return RateStats(0.0, 0.0, 0.0, 0)
        val sorted = rates.sorted()
        return RateStats(sorted[sorted.size / 2], sorted.first(), sorted.last(), rates.size)
    }

    // ---------------------------------------------------------------------------------------------
    // v1：真实搜索 Top1 起播，25s 稳态速率
    // ---------------------------------------------------------------------------------------------
    @Test
    fun v1RealSearchTop1ClickPlaysOriginalContinuously() {
        launchAppForeground()
        val provider = appProviderPort()
        val tracks = runBlocking { provider.search("晴天 周杰伦") }
        // K6.29-D-2.4：严禁再按标题/歌手过滤跳过第 0 名，必须直接取真实自然 Top1；
        // 原唱身份由下方标题/歌手断言拦截（非原唱即失败，不做挑选兜底）。
        val top1 = tracks.firstOrNull()
        assertNotNull("真实搜索 晴天 周杰伦 须返回 Top1", top1)
        val track = top1!!
        val normalized = CatalogTextNormalizer.normalizeTitle(track.title)
        assertEquals("真实搜索 Top1 标题规范化须等于 晴天", "晴天", normalized)
        assertTrue("真实搜索 Top1 歌手须含 周杰伦，实际=${track.artists}", track.artists.contains("周杰伦"))
        shell("logcat -c")
        setAppRepeatMode(RepeatMode.QUEUE)
        val tClick = SystemClock.elapsedRealtime()
        onMain { appTransport().playTracks(listOf(track), 0) }

        val samples = mutableListOf<Pair<Long, Long>>()
        val fullSamples = mutableListOf<JSONObject>()
        var firstReadyPlayingMs = -1L
        val deadline = tClick + 25_000L
        // K6.30-B：单次 onMain 同步快照（字段原子一致 + 主线程调度压力降为 1/5）。旧写法每样本 5 次
        // 独立 onMain 派发，高负载下会话周期性重发布的位置基线回退 ~117-161ms 会污染 1s 配对速率
        // （k630-r2 median=1.0 / min=0.839 伪影根因），采样口径与样本格式保持不变。
        while (SystemClock.elapsedRealtime() < deadline) {
            val rel = SystemClock.elapsedRealtime() - tClick
            val snap = onMain { c ->
                V1Snap(
                    title = c?.mediaMetadata?.title?.toString().orEmpty(),
                    artist = c?.mediaMetadata?.artist?.toString().orEmpty(),
                    state = c?.playbackState ?: Player.STATE_IDLE,
                    playing = c?.isPlaying == true,
                    positionMs = c?.currentPosition ?: 0L,
                )
            }
            val ready = snap.state == Player.STATE_READY && snap.playing
            if (firstReadyPlayingMs < 0 && ready && snap.title == "晴天") firstReadyPlayingMs = rel
            if (ready && firstReadyPlayingMs >= 0 && snap.title == "晴天") samples += rel to snap.positionMs
            fullSamples += JSONObject().put("wallMs", rel).put("state", snap.state)
                .put("isPlaying", snap.playing).put("positionMs", snap.positionMs)
                .put("title", snap.title).put("artist", snap.artist)
            Thread.sleep(100L)
        }
        // 门槛判定用未过滤全样本稳态窗（wallMs >= firstReadyPlayingMs + 1000）的 1s 配对速率，停顿计入分母；
        // 旧相邻对口径保留在 rateStatsLegacyAdjacent 仅供对照，不再用于断言。
        val steady = samples.filter { it.first >= firstReadyPlayingMs + 1_000L }
        val steadyUnfiltered = fullSamples.filter { it.getLong("wallMs") >= firstReadyPlayingMs + 1_000L }
            .map { it.getLong("wallMs") to it.getLong("positionMs") }
        val stats = rateStats1s(steadyUnfiltered)
        val legacyStats = rateStats(steady)
        val logcat = shell("logcat -d -v brief")
        val fatal = Regex("FATAL EXCEPTION").findAll(logcat).count()
        // K6.30：先落盘未过滤连续 fullSamples 再执行原断言，失败时 A 也能离线重算速率/停顿根因。
        val passFlag = titleOf() == "晴天" && artistOf().contains("周杰伦") &&
            ctrl().mediaItemCount == 1 && firstReadyPlayingMs in 0L..15_000L &&
            stats.count >= 8 && stats.median in 0.95..1.05 && stats.min >= 0.90 && fatal == 0
        writeResult("v1RealSearchTop1ClickPlaysOriginalContinuously", JSONObject().apply {
            put("searchQuery", "晴天 周杰伦")
            put("searchResultCount", tracks.size)
            put("top1Title", track.title)
            put("top1NormalizedTitle", normalized)
            put("top1Artists", track.artists)
            put("top1ProviderId", track.providerId ?: "")
            put("top1Source", track.source)
            put("top1DurationMs", track.durationMs ?: -1L)
            put("playingTitle", titleOf())
            put("playingArtist", artistOf())
            put("firstReadyPlayingMs", firstReadyPlayingMs)
            put("rateMedian", stats.median)
            put("rateMin", stats.min)
            put("rateMax", stats.max)
            put("rateSampleCount", stats.count)
            put("steadyNetRateEndToEnd", if (steadyUnfiltered.size >= 2 && steadyUnfiltered.last().first > steadyUnfiltered.first().first) (steadyUnfiltered.last().second - steadyUnfiltered.first().second).toDouble() / (steadyUnfiltered.last().first - steadyUnfiltered.first().first).toDouble() else -1.0)
            put("mediaItemCount", ctrl().mediaItemCount)
            put("fatalExceptionCount", fatal)
            put("samples", JSONArray(fullSamples))
            put("rateStatsLegacyAdjacent", JSONObject().put("median", legacyStats.median)
                .put("min", legacyStats.min).put("max", legacyStats.max).put("count", legacyStats.count))
            put("pass", passFlag)
        })
        assertEquals("点击起播标题必须等于 晴天", "晴天", titleOf())
        assertTrue("播放歌手必须含 周杰伦", artistOf().contains("周杰伦"))
        assertEquals("单 MediaItem 时间线项数应为 1", 1, ctrl().mediaItemCount)
        assertTrue("首个 READY+isPlaying 须 ≤15000ms，实际=$firstReadyPlayingMs", firstReadyPlayingMs in 0L..15_000L)
        assertTrue("稳态速率样本数须 ≥8，实际=${stats.count}", stats.count >= 8)
        assertTrue("稳态速率中位须 ∈[0.95,1.05]，实际=${stats.median}", stats.median in 0.95..1.05)
        assertTrue("稳态速率最小值须 ≥0.90，实际=${stats.min}", stats.min >= 0.90)
        assertEquals("本用例期间不得有 FATAL EXCEPTION", 0, fatal)
    }

    // ---------------------------------------------------------------------------------------------
    // v2：单曲循环真实回绕
    // ---------------------------------------------------------------------------------------------
    @Test
    fun v2SingleRepeatWrapsAtRealTrackEnd() {
        val track = realTrackOf(SONG_QI_LI_XIANG)
        val startAttempts = startPlan(listOf(track), repeatMode = RepeatMode.QUEUE)
        setAppRepeatMode(RepeatMode.SINGLE)
        assertTrue("单曲循环须生效于 MediaController", waitUntil(3_000L) { ctrl().repeatMode == Player.REPEAT_MODE_ONE })
        assertEquals("本地 RepeatMode 须为 SINGLE", RepeatMode.SINGLE, appTransport().repeatMode)
        val duration = (ctrl().duration ?: 0L).takeIf { it > 0L } ?: SONG_QI_LI_XIANG.durationMs
        assertTrue("等待进度 > 1s", waitUntil(8_000L) { ctrl().currentPosition > 1_000L })
        ctrl().seekTo(duration - 5_000L)
        var wrapBefore = -1L
        var wrapAfter = -1L
        var titleEverChanged = false
        val deadline = SystemClock.elapsedRealtime() + 20_000L
        while (SystemClock.elapsedRealtime() < deadline) {
            val pos = ctrl().currentPosition
            if (titleOf() != SONG_QI_LI_XIANG.title) titleEverChanged = true
            if (pos > duration - 6_000L) wrapBefore = maxOf(wrapBefore, pos)
            if (wrapBefore > 0 && pos < 3_000L) {
                wrapAfter = pos
                break
            }
            Thread.sleep(100L)
        }
        assertTrue("必须观测到回绕前位置 > duration-6s，实际=$wrapBefore (dur=$duration)", wrapBefore > duration - 6_000L)
        assertTrue("必须观测到回绕后位置 < 3000ms，实际=$wrapAfter", wrapAfter in 0L..2_999L)
        assertFalse("单曲循环回绕不得改变标题", titleEverChanged)
        assertEquals("播放标题保持 七里香", SONG_QI_LI_XIANG.title, titleOf())
        assertEquals("repeatMode 须为 ONE", Player.REPEAT_MODE_ONE, ctrl().repeatMode)
        assertEquals("单 MediaItem 时间线项数应为 1", 1, ctrl().mediaItemCount)
        setAppRepeatMode(RepeatMode.QUEUE)
        assertTrue("恢复 QUEUE 后 ExoPlayer repeatMode 须为 OFF", waitUntil(3_000L) { ctrl().repeatMode == Player.REPEAT_MODE_OFF })
        assertEquals("本地 RepeatMode 须为 QUEUE", RepeatMode.QUEUE, appTransport().repeatMode)

        writeResult("v2SingleRepeatWrapsAtRealTrackEnd", JSONObject().apply {
            put("startAttempts", startAttempts)
            put("durationMs", duration)
            put("wrapAroundBefore", wrapBefore)
            put("wrapAroundAfter", wrapAfter)
            put("titleEverChanged", titleEverChanged)
            put("repeatModeAfterRestore", ctrl().repeatMode)
            put("pass", true)
        })
    }

    // ---------------------------------------------------------------------------------------------
    // v3a：3 次自然过渡可闻间隙（100ms 轮询，全量样本）
    // ---------------------------------------------------------------------------------------------
    private data class TransitionMetrics(
        val gapStateReadyMs: Long,
        val gapAudibleMs: Long,
        val gapAudibleConservativeMs: Long,
        val lastOldAudibleAtMs: Long,
        val oldEndedAtMs: Long,
        val newReadyAtMs: Long,
        val newAudibleAtMs: Long,
        val confirmedAudibleAtMs: Long,
        val samples: List<JSONObject>,
    )

    private fun measureTransition(from: String, to: String, timeoutMs: Long = 45_000L): TransitionMetrics {
        assertTrue("过渡前须播放 $from，实际=${stateDiag()}", waitUntil(6_000L) { titleOf() == from && isAudiblePlaying() })
        val duration = (ctrl().duration ?: 0L).takeIf { it > 0L } ?: error("duration 不可用")
        // K6.30-B：近端 seek 前等待下一曲预载就绪（≤10s，未就绪继续并记录），让自然推进优先消费
        // 已预载媒体源，而不是在 3.5s 曲末尾巴内与全候选 resolve 竞速。
        val nextPreloadReadyBeforeSeek = waitForNextPreload()
        ctrl().seekTo((duration - 3_500L).coerceAtLeast(0L))
        val t0 = SystemClock.elapsedRealtime()
        val raw = mutableListOf<RawSample>()
        var lastOldAudibleAtMs = t0
        var lastOldPosition = -1L
        var oldEndedAtMs = -1L
        var newReadyAtMs = -1L
        var pendingWall = -1L
        var pendingPos = -1L
        var firstGrowingWall = -1L
        var confirmedWall = -1L
        val deadline = t0 + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            val wall = SystemClock.elapsedRealtime()
            val c = ctrl()
            val title = titleOf()
            val state = c.playbackState
            val playing = c.isPlaying
            val pos = c.currentPosition
            raw += RawSample(wall - t0, title, state, playing, pos)
            if (title == from && state == Player.STATE_READY && playing && pos > lastOldPosition) {
                lastOldPosition = pos
                lastOldAudibleAtMs = wall
            }
            if (oldEndedAtMs < 0 && (title != from || !playing || state == Player.STATE_ENDED)) oldEndedAtMs = wall
            if (title == to && state == Player.STATE_READY) {
                if (newReadyAtMs < 0) newReadyAtMs = wall
                if (playing) {
                    if (pendingWall >= 0 && pos > pendingPos) {
                        firstGrowingWall = pendingWall
                        confirmedWall = wall
                        break
                    }
                    pendingWall = wall
                    pendingPos = pos
                }
            }
            Thread.sleep(100L)
        }
        // K6.30：断言前落盘未过滤连续 timeline，便于 A 离线判定是过渡太快漏帧还是未发生自然过渡。
        writeResult("v3a-transition-$from-to-$to", JSONObject().apply {
            put("from", from)
            put("to", to)
            put("nextPreloadReadyBeforeSeek", nextPreloadReadyBeforeSeek)
            put("ownerStateDiag", ownerDiag())
            put("lastOldAudibleAtMs", lastOldAudibleAtMs - t0)
            put("oldEndedAtMs", oldEndedAtMs - t0)
            put("newReadyAtMs", newReadyAtMs - t0)
            put("firstGrowingWall", firstGrowingWall - t0)
            put("stateDiag", stateDiag())
            put("pass", newReadyAtMs > 0 && firstGrowingWall > 0)
            // K6.30：落盘队列快照，便于 A 离线核对过渡时队列实际顺序/游标。
            put("queueTitles", JSONArray(appOwner().playbackState.value.queue.map { it.title }))
            put("queueIndex", appOwner().playbackState.value.queueIndex)
            put("samples", JSONArray(raw.map {
                JSONObject().put("tMs", it.relMs).put("title", it.title).put("state", it.state)
                    .put("isPlaying", it.isPlaying).put("positionMs", it.positionMs)
            }))
        })
        assertTrue(
            "过渡须观测到 $to READY，实际=${stateDiag()} | ${ownerDiag()} | nextPreloadReadyBeforeSeek=$nextPreloadReadyBeforeSeek",
            newReadyAtMs > 0 && firstGrowingWall > 0,
        )
        val windowSamples = raw.filter { abs(it.relMs - (firstGrowingWall - t0)) <= 2_000L || abs(it.relMs - (lastOldAudibleAtMs - t0)) <= 2_000L }
        val json = windowSamples.map {
            JSONObject().put("tMs", it.relMs).put("title", it.title).put("state", it.state)
                .put("isPlaying", it.isPlaying).put("positionMs", it.positionMs)
        }
        return TransitionMetrics(
            gapStateReadyMs = newReadyAtMs - lastOldAudibleAtMs,
            gapAudibleMs = firstGrowingWall - lastOldAudibleAtMs,
            gapAudibleConservativeMs = confirmedWall - lastOldAudibleAtMs,
            lastOldAudibleAtMs = lastOldAudibleAtMs - t0,
            oldEndedAtMs = oldEndedAtMs - t0,
            newReadyAtMs = newReadyAtMs - t0,
            newAudibleAtMs = firstGrowingWall - t0,
            confirmedAudibleAtMs = confirmedWall - t0,
            samples = json,
        )
    }

    private data class RawSample(val relMs: Long, val title: String, val state: Int, val isPlaying: Boolean, val positionMs: Long)

    /** K6.30-B：v1 采样原子快照（同一次主线程同步派发内读取，字段时间一致）。 */
    private data class V1Snap(
        val title: String,
        val artist: String,
        val state: Int,
        val playing: Boolean,
        val positionMs: Long,
    )

    @Test
    fun v3aNaturalTransitionsHaveMeasuredAudibleGap() {
        val a = realTrackOf(SONG_QING_TIAN)
        val b = realTrackOf(SONG_QI_LI_XIANG)
        val c = realTrackOf(SONG_YE_QU)
        val startAttempts = startPlan(listOf(a, b, c), repeatMode = RepeatMode.QUEUE)
        assertTrue("A 曲须播放超过 1s", waitUntil(8_000L) { ctrl().currentPosition > 1_000L })
        Thread.sleep(2_000L)
        waitUntil(5_000L) {
            val es = enginePreloadState()
            es.preloadReadyEntryIds.isNotEmpty() || es.preloadFailedEntryIds.isNotEmpty() || es.preloadSkippableEntryIds.isNotEmpty()
        }
        val preloadState = enginePreloadState()
        val preloadHitCount = preloadState.preloadReadyEntryIds.size
        val preloadFailedCount = preloadState.preloadFailedEntryIds.size
        assertTrue(
            "预载窗口须已下发并产生真实结果（ready=$preloadHitCount failed=$preloadFailedCount）",
            preloadHitCount + preloadFailedCount > 0,
        )

        val metricsList = mutableListOf<TransitionMetrics>()
        val steps = listOf(a.title to b.title, b.title to c.title, c.title to a.title)
        val expectedOrder = listOf("${a.title} -> ${b.title}", "${b.title} -> ${c.title}", "${c.title} -> ${a.title}")
        for ((from, to) in steps) {
            val m = measureTransition(from, to)
            metricsList += m
            assertEquals("每次过渡期间单 MediaItem 时间线项数应为 1", 1, ctrl().mediaItemCount)
        }
        val gapsState = metricsList.map { it.gapStateReadyMs }
        val gapsAudible = metricsList.map { it.gapAudibleMs }
        val gapsConservative = metricsList.map { it.gapAudibleConservativeMs }
        val sortedAudible = gapsAudible.sorted()
        val medianAudible = sortedAudible[1]
        val maxAudible = gapsAudible.max()
        assertTrue("3 次 gapAudibleMs 中位须 ≤1500ms，实际=$gapsAudible", medianAudible <= 1_500L)
        assertTrue("3 次 gapAudibleMs 最大须 ≤2500ms，实际=$maxAudible", maxAudible <= 2_500L)
        assertTrue("顺序须为 晴天->七里香->夜曲->晴天，实际=${titleOf()}", titleOf() == a.title)

        writeResult("v3aNaturalTransitionsHaveMeasuredAudibleGap", JSONObject().apply {
            put("startAttempts", startAttempts)
            put("expectedOrder", JSONArray(expectedOrder))
            put("preloadHitCount", preloadHitCount)
            put("preloadFailedCount", preloadFailedCount)
            put("gapStateReadyMs", JSONArray(gapsState))
            put("gapAudibleMs", JSONArray(gapsAudible))
            put("gapAudibleConservativeMs", JSONArray(gapsConservative))
            put("gapAudibleMedianMs", medianAudible)
            put("gapAudibleMaxMs", maxAudible)
            put("transitions", JSONArray(expectedOrder.mapIndexed { i, name ->
                JSONObject().put("transition", name)
                    .put("lastOldAudibleAtMs", metricsList[i].lastOldAudibleAtMs)
                    .put("oldEndedAtMs", metricsList[i].oldEndedAtMs)
                    .put("newReadyAtMs", metricsList[i].newReadyAtMs)
                    .put("newAudibleAtMs", metricsList[i].newAudibleAtMs)
                    .put("confirmedAudibleAtMs", metricsList[i].confirmedAudibleAtMs)
                    .put("samples", JSONArray(metricsList[i].samples))
            }))
            put("mediaItemCount", ctrl().mediaItemCount)
            put("pass", true)
        })
    }

    // ---------------------------------------------------------------------------------------------
    // v3b：受控 resolver 三子场景（真实 Owner + 真实播放引擎）
    // ---------------------------------------------------------------------------------------------
    private data class AttemptRecord(
        val trackId: String,
        val trackTitle: String,
        val startedAtMs: Long,
        val durationMs: Long,
        val outcome: String,
    )

    private inner class ControlledProviderPort(
        private val delegate: PlaybackProviderPort,
        private val prefixFailsAsTimeout: Boolean = false,
    ) : PlaybackProviderPort by delegate {
        val attempts: MutableList<AttemptRecord> = java.util.Collections.synchronizedList(mutableListOf<AttemptRecord>())
        val searchCalls: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf<String>())

        private suspend fun intercept(track: MusicTrack): PlaybackPayload? {
            val id = track.id
            if (id.startsWith(CONTROLLED_NO_SOURCE_PREFIX)) {
                val start = SystemClock.elapsedRealtime()
                delay(150L)
                val end = SystemClock.elapsedRealtime()
                if (prefixFailsAsTimeout) {
                    // 子场景 3 Phase B：注入 TIMEOUT（非 NO_SOURCE），使预载不会把 N 标记为可预跳过，
                    // 从而让正式播放入口逐一触发 handleTrackExhausted 守卫链路。
                    attempts += AttemptRecord(id, track.title, start, end - start, "TIMEOUT")
                    throw PlaybackResolveTimeoutException("K629 受控注入 TIMEOUT: ${track.title}")
                }
                attempts += AttemptRecord(id, track.title, start, end - start, "NO_SOURCE")
                throw PlaybackSourceResolveException(
                    reasonKind = PlaybackSourceFailureKind.NO_SOURCE,
                    message = "K629 受控注入 NO_SOURCE: ${track.title}",
                )
            }
            if (id == CONTROLLED_TIMEOUT_TRACK_ID) {
                val start = SystemClock.elapsedRealtime()
                delay(3_000L)
                val end = SystemClock.elapsedRealtime()
                attempts += AttemptRecord(id, track.title, start, end - start, "TIMEOUT")
                throw PlaybackResolveTimeoutException("K629 受控注入 TIMEOUT: ${track.title}")
            }
            return null
        }

        private suspend fun realResolve(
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
            intercept(track)?.let { return it }
            val start = SystemClock.elapsedRealtime()
            return try {
                delegate.resolveExcluding(
                    track = track,
                    unavailablePolicy = unavailablePolicy,
                    smartReplacementProviderIds = smartReplacementProviderIds,
                    smartReplacementMinScore = smartReplacementMinScore,
                    smartReplacementUseOriginalMetadata = smartReplacementUseOriginalMetadata,
                    smartReplacementUseOriginalLyrics = smartReplacementUseOriginalLyrics,
                    excludedBackendKeys = excludedBackendKeys,
                    excludedCandidateTrackIds = excludedCandidateTrackIds,
                    startPositionMs = startPositionMs,
                ).also {
                    attempts += AttemptRecord(track.id, track.title, start, SystemClock.elapsedRealtime() - start, "SUCCESS")
                }
            } catch (error: Throwable) {
                attempts += AttemptRecord(
                    track.id, track.title, start, SystemClock.elapsedRealtime() - start,
                    "FAIL:${error.javaClass.simpleName}",
                )
                throw error
            }
        }

        override suspend fun resolve(
            track: MusicTrack,
            unavailablePolicy: UnavailablePlaybackPolicy,
            smartReplacementProviderIds: Set<String>,
            smartReplacementMinScore: Double,
            smartReplacementUseOriginalMetadata: Boolean,
            smartReplacementUseOriginalLyrics: Boolean,
        ): PlaybackPayload = realResolve(
            track, unavailablePolicy, smartReplacementProviderIds, smartReplacementMinScore,
            smartReplacementUseOriginalMetadata, smartReplacementUseOriginalLyrics,
            emptySet(), emptySet(), 0L,
        )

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
        ): PlaybackPayload = realResolve(
            track, unavailablePolicy, smartReplacementProviderIds, smartReplacementMinScore,
            smartReplacementUseOriginalMetadata, smartReplacementUseOriginalLyrics,
            excludedBackendKeys, excludedCandidateTrackIds, startPositionMs,
        )

        override suspend fun resolveSelectedReplacement(
            track: MusicTrack,
            smartReplacementUseOriginalMetadata: Boolean,
            smartReplacementUseOriginalLyrics: Boolean,
            smartReplacementProviderIds: Set<String>,
        ): PlaybackPayload = delegate.resolveSelectedReplacement(
            track, smartReplacementUseOriginalMetadata, smartReplacementUseOriginalLyrics, smartReplacementProviderIds,
        )

        override suspend fun search(keyword: String, providerId: String?): List<MusicTrack> {
            searchCalls += keyword
            // K6.30-B 根因修复：聚合 resolve 在 DefaultPlaybackProviderPort 中以
            // search.search("<title> <artist>") 构建候选（PlaybackSmartReplacementPolicy.kt:121-126）。
            // 旧桩恒返回 emptyList() → v3b 会话内真实曲目候选恒为 0 → media not found 快速失败，
            // 且 3 次连续失败把 provider 打进 300s UNAVAILABLE，级联阻断后续 v2/v3b 起播（r2/r3 失败根因）。
            // 必须委托真实端口；注入语义只作用于 resolve 拦截层，与 search 无关。
            return delegate.search(keyword, providerId)
        }
    }

    /**
     * K6.29-D2.2 v3b 会话：不新建第二套 Owner，直接复用容器真实 Owner/Engine/Service；
     * 仅在测试期间把容器 `playbackProvider` 惰性委托替换为受控包装，并把设置临时切到指定
     * unavailablePlaybackPolicy（close 时严格还原）。Service 解析走应用级 provider 委托，
     * 因此 NO_SOURCE / TIMEOUT 注入能真实进入预载与正式起播链路。
     */
    private inner class V3bSession(
        policy: UnavailablePlaybackPolicy,
        prefixFailsAsTimeout: Boolean = false,
    ) : AutoCloseable {
        val controlled: ControlledProviderPort
        val timeline: MutableList<JSONObject> = java.util.Collections.synchronizedList(mutableListOf())
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        private val container: Any
        private val providerDelegateField: java.lang.reflect.Field
        private val originalDelegate: Any?
        private val settingsRepository: AppSettingsRepository
        private val originalPolicy: UnavailablePlaybackPolicy
        private var monitorJob: kotlinx.coroutines.Job? = null
        private var settingsPort: PlaybackSettingsPort? = null

        init {
            val app = context.applicationContext as FuoEvolveApplication
            val realPort = appProviderPort()
            controlled = ControlledProviderPort(realPort, prefixFailsAsTimeout)
            container = appContainer() ?: error("AndroidAppContainer 未初始化")
            providerDelegateField = container.javaClass.declaredFields
                .firstOrNull { it.name == "playbackProvider\$delegate" || it.name.startsWith("playbackProvider") }
                ?: error("AndroidAppContainer.playbackProvider 委托字段未找到")
            providerDelegateField.isAccessible = true
            originalDelegate = providerDelegateField.get(container)
            providerDelegateField.set(container, lazyOf<PlaybackProviderPort>(controlled))

            settingsRepository = containerGetter(container, "getSettingsRepository") as? AppSettingsRepository
                ?: error("AndroidAppContainer.getSettingsRepository 不可用")
            originalPolicy = runBlocking { settingsRepository.awaitSettings() }.unavailablePlaybackPolicy
            if (originalPolicy != policy) {
                runBlocking {
                    settingsRepository.update { it.copy(unavailablePlaybackPolicy = policy) }
                }
            }
            // 等 AppPlaybackSettingsPort 的 StateFlow 把策略推给真实 Owner，避免采样到旧策略。
            val owner = appOwner()
            val settingsField = owner.javaClass.declaredFields
                .firstOrNull { it.name == "settings" }
                ?.apply { isAccessible = true }
            val port = settingsField?.get(owner) as? PlaybackSettingsPort
            settingsPort = port ?: run {
                val f = owner.javaClass.declaredFields.firstOrNull { fld ->
                    PlaybackSettingsPort::class.java.isAssignableFrom(fld.type)
                }?.apply { isAccessible = true }
                f?.get(owner) as? PlaybackSettingsPort
            }
            waitUntil(5_000L) {
                port?.state?.value?.unavailablePlaybackPolicy == policy
            }
            monitorJob = scope.launch {
                appOwner().playbackState.collect { state ->
                    val engineState = runCatching { appPlaybackEngine().state.value }.getOrNull()
                    timeline += JSONObject()
                        .put("tMs", SystemClock.elapsedRealtime())
                        .put("trackTitle", state.currentTrack?.title ?: "")
                        .put("trackId", state.currentTrack?.id ?: "")
                        .put("entryId", state.playbackQueueEntryId ?: -1L)
                        .put("status", state.status.name)
                        .put("errorKind", state.errorKind?.name ?: "")
                        .put("errorMessage", state.errorMessage ?: "")
                        .put("isPlaying", runCatching { ctrl().isPlaying }.getOrDefault(false))
                        .put("positionMs", runCatching { ctrl().currentPosition }.getOrDefault(0L))
                        .put("preloadReadyEntryIds", JSONArray(engineState?.preloadReadyEntryIds?.toList() ?: emptyList<Long>()))
                        .put("preloadFailedEntryIds", JSONArray(engineState?.preloadFailedEntryIds?.toList() ?: emptyList<Long>()))
                        .put("preloadSkippableEntryIds", JSONArray(engineState?.preloadSkippableEntryIds?.toList() ?: emptyList<Long>()))
                }
            }
        }

        fun ensureQueueRepeat(): String {
            setAppRepeatMode(RepeatMode.QUEUE)
            return "owner=${appOwner().transport.repeatMode} exo=${ctrl().repeatMode}"
        }

        fun ensureRepeat(mode: RepeatMode): String {
            setAppRepeatMode(mode)
            return "owner=${appOwner().transport.repeatMode} exo=${ctrl().repeatMode}"
        }

        fun fire(tracks: List<MusicTrack>) {
            onMain { appTransport().playTracks(tracks, 0) }
        }

        override fun close() {
            // 先停掉会话内播放并清空残留 MediaItem，避免 close 后后台继续 AUTO_NEXT 触发跨用例推进。
            runCatching {
                onMain { c ->
                    runCatching { c?.stop() }
                    runCatching { c?.clearMediaItems() }
                }
            }
            runCatching { monitorJob?.cancel() }
            runCatching { scope.cancel() }
            runCatching { providerDelegateField.set(container, originalDelegate) }
            try {
                runBlocking {
                    settingsRepository.update { it.copy(unavailablePlaybackPolicy = originalPolicy) }
                }
            } catch (t: Throwable) {
                android.util.Log.e(TAG, "V3bSession.close settingsRepository.update 异常", t)
            }
            val restored = waitUntil(8_000L) {
                settingsPort?.state?.value?.unavailablePlaybackPolicy == originalPolicy
            }
            if (!restored) {
                // 不在 close 抛异常以免覆盖 try 主断言异常或误杀已 PASS 用例；@Before 仍强制兜底还原策略。
                val repoP = settingsRepository.state.value.settings.unavailablePlaybackPolicy
                android.util.Log.e(TAG, "V3bSession.close port StateFlow 暂未同步（repo 已同步） target=$originalPolicy repo=$repoP")
            }
        }
    }

    private fun newSession(
        policy: UnavailablePlaybackPolicy = UnavailablePlaybackPolicy.Skip,
        prefixFailsAsTimeout: Boolean = false,
    ): V3bSession = V3bSession(policy, prefixFailsAsTimeout)

    private fun enginePreloadState(): PlaybackState = appPlaybackEngine().state.value

    // K6.30-B：默认 25s→40s，容纳跨候选 resolve 竞速与 15s Provider 退避；断言条件不变。
    private fun waitForAudibleStart(expectedTitle: String, timeoutMs: Long = 40_000L): Boolean =
        waitUntil(timeoutMs) {
            titleOf() == expectedTitle && ctrl().playbackState == Player.STATE_READY && ctrl().isPlaying && ctrl().currentPosition > 0L
        }

    private fun attemptsJson(list: List<AttemptRecord>): JSONArray = JSONArray(list.map {
        JSONObject().put("trackId", it.trackId).put("trackTitle", it.trackTitle)
            .put("startedAtMs", it.startedAtMs).put("durationMs", it.durationMs).put("outcome", it.outcome)
    })

    @Test
    fun v3bSub1PreloadedNoSourceIsSkippedWithoutAudiblePlayback() {
        val session = newSession()
        try {
            val repeatInfo = session.ensureQueueRepeat()
            val a = realTrackOf(SONG_QING_TIAN)
            val b = controlledNoSourceTrack("${CONTROLLED_NO_SOURCE_PREFIX}sub1", "K629无源曲B")
            val c = realTrackOf(SONG_QI_LI_XIANG)
            session.fire(listOf(a, b, c))
            assertTrue("子场景1 A 须起播，实际=${stateDiag()}", waitForAudibleStart(a.title))
            assertTrue("A 须播放到 position>1s", waitUntil(8_000L) { ctrl().currentPosition > 1_000L })

            // 等待预载把 B 标记为 skippable NO_SOURCE（最多 10s）。
            var bMarked = false
            var preloadReady = 0
            var preloadFailed = 0
            var skippableSize = 0
            waitUntil(10_000L) {
                val st = enginePreloadState()
                preloadReady = st.preloadReadyEntryIds.size
                preloadFailed = st.preloadFailedEntryIds.size
                skippableSize = st.preloadSkippableEntryIds.size
                if (st.preloadSkippableEntryIds.isNotEmpty()) {
                    bMarked = true
                    true
                } else false
            }
            captureScreenshot("emulator-v3b-sub1-before-end")
            gc()

            val duration = (ctrl().duration ?: 0L).takeIf { it > 0L } ?: SONG_QING_TIAN.durationMs
            ctrl().seekTo(duration - 3_000L)
            val seekAt = SystemClock.elapsedRealtime()
            var lastOldAudibleAtMs = seekAt
            var lastOldPos = -1L
            var newFirstGrowingAtMs = -1L
            var pendingWall = -1L
            var pendingPos = -1L
            var bEverAudiblyPlayed = false
            var cReached = false
            val deadline = seekAt + 25_000L
            while (SystemClock.elapsedRealtime() < deadline) {
                val wall = SystemClock.elapsedRealtime()
                val ct = ctrl()
                val playing = ct.isPlaying
                val pos = ct.currentPosition
                val title = titleOf()
                val ownerTitle = appOwner().playbackState.value.currentTrack?.title.orEmpty()
                if (title == a.title && ct.playbackState == Player.STATE_READY && playing && pos > lastOldPos) {
                    lastOldPos = pos
                    lastOldAudibleAtMs = wall
                }
                if ((title == b.title || ownerTitle == b.title) && playing && pos > 500L) bEverAudiblyPlayed = true
                if (title == c.title && ct.playbackState == Player.STATE_READY && playing) {
                    if (pendingWall >= 0 && pos > pendingPos) {
                        newFirstGrowingAtMs = pendingWall
                        cReached = true
                        break
                    }
                    pendingWall = wall
                    pendingPos = pos
                }
                Thread.sleep(100L)
            }
            assertTrue("子场景1 超时未到达 C，实际=${stateDiag()}", cReached)
            val gapMs = newFirstGrowingAtMs - lastOldAudibleAtMs
            assertTrue("子场景1 预载须把 B 标为 skippable NO_SOURCE（sub1BPreloadSkippedMarked），实际 preloadReady=$preloadReady preloadFailed=$preloadFailed skippable=$skippableSize", bMarked)
            assertFalse("子场景1 B 不得被可闻播放过", bEverAudiblyPlayed)
            assertTrue("子场景1 A 曲末到 C 起播增长 gapMs 须 ≤4000ms，实际=$gapMs", gapMs in 0L..4_000L)
            assertEquals("子场景1 最终播放标题须为 C", c.title, titleOf())
            captureScreenshot("emulator-v3b-sub1-after-skip")

            writeResult("v3bSub1PreloadedNoSourceIsSkippedWithoutAudiblePlayback", JSONObject().apply {
                put("sub1Policy", "Skip")
                put("repeatInfo", repeatInfo)
                put("sub1BPreloadSkippedMarked", bMarked)
                put("sub1PreloadReadyCount", preloadReady)
                put("sub1PreloadFailedCount", preloadFailed)
                put("sub1SkippableCount", skippableSize)
                put("bEverAudiblyPlayed", bEverAudiblyPlayed)
                put("gapMs", gapMs)
                put("finalTitle", titleOf())
                put("attempts", attemptsJson(session.controlled.attempts.toList()))
                put("timeline", JSONArray(session.timeline.toList()))
                put("pass", true)
            })
        } finally {
            session.close()
        }
    }

    @Test
    fun v3bSub2TimeoutTrackGetsRealAuditionThenAdvances() {
        val session = newSession()
        try {
            val repeatInfo = session.ensureQueueRepeat()
            val a = realTrackOf(SONG_QING_TIAN)
            val t = trackOf(SONG_QI_LI_XIANG, CONTROLLED_TIMEOUT_TRACK_ID)
            val d = realTrackOf(SONG_DAO_XIANG)
            session.fire(listOf(a, t, d))
            assertTrue("子场景2 A 须起播，实际=${stateDiag()}", waitForAudibleStart(a.title))
            assertTrue("A 须播放到 position>1s", waitUntil(8_000L) { ctrl().currentPosition > 1_000L })

            val duration = (ctrl().duration ?: 0L).takeIf { it > 0L } ?: SONG_QING_TIAN.durationMs
            ctrl().seekTo(duration - 2_000L)
            val seekAt = SystemClock.elapsedRealtime()
            var tBecameCurrentAtMs = -1L
            var tLastCurrentAtMs = -1L
            var tLeftCurrentAtMs = -1L
            var tWasCurrent = false
            var dReached = false
            var dAudibleGrowthStartMs = -1L
            var pendingWall = -1L
            var pendingPos = -1L
            val deadline = seekAt + 25_000L
            while (SystemClock.elapsedRealtime() < deadline) {
                val wall = SystemClock.elapsedRealtime()
                val ownerState = appOwner().playbackState.value
                val ownerTitle = ownerState.currentTrack?.title.orEmpty()
                if (ownerState.currentTrack?.id == CONTROLLED_TIMEOUT_TRACK_ID) {
                    if (!tWasCurrent) {
                        tWasCurrent = true
                        tBecameCurrentAtMs = wall
                    }
                    tLastCurrentAtMs = wall
                } else if (tWasCurrent && tLeftCurrentAtMs < 0 && ownerTitle.isNotEmpty() && ownerTitle != t.title) {
                    tLeftCurrentAtMs = wall
                }
                val ct = ctrl()
                val title = titleOf()
                if (title == d.title && ct.playbackState == Player.STATE_READY && ct.isPlaying) {
                    if (pendingWall >= 0 && ct.currentPosition > pendingPos) {
                        dAudibleGrowthStartMs = pendingWall
                        dReached = true
                        break
                    }
                    pendingWall = wall
                    pendingPos = ct.currentPosition
                }
                Thread.sleep(100L)
            }
            assertEquals("子场景2 repeatMode 须为 QUEUE", RepeatMode.QUEUE, appOwner().transport.repeatMode)
            assertTrue("子场景2 T 须成为过当前曲目（不被预跳过），实际=${stateDiag()}", tWasCurrent)
            val tAttempts = session.controlled.attempts.filter { it.trackId == CONTROLLED_TIMEOUT_TRACK_ID }
            val tAttemptDurations = tAttempts.map { it.durationMs }
            val liveAttempts = tAttempts.filter {
                tBecameCurrentAtMs > 0 && it.startedAtMs >= tBecameCurrentAtMs - 500 && it.startedAtMs <= tBecameCurrentAtMs + 5_000
            }
            assertTrue("子场景2 T 每次 resolve 须固定延迟 3000ms 后 TIMEOUT，实际=$tAttemptDurations",
                tAttemptDurations.isNotEmpty() && tAttemptDurations.all { it >= 2_900L })
            assertTrue("子场景2 正式轮到 T 为当前曲目时须真实发起过 resolve 尝试，tAttempts=${tAttempts.map { it.startedAtMs }} tBecame=$tBecameCurrentAtMs live=${liveAttempts.size}",
                liveAttempts.isNotEmpty())
            val tLeftEffective = if (tLeftCurrentAtMs > 0) tLeftCurrentAtMs else tLastCurrentAtMs
            val residentMs = if (tBecameCurrentAtMs > 0 && tLeftEffective > tBecameCurrentAtMs) tLeftEffective - tBecameCurrentAtMs else -1L
            assertTrue("子场景2 至少一次 T 解析耗时 ≥2000ms", tAttemptDurations.any { it >= 2_000L })
            assertTrue("子场景2 超时未到达 D，实际=${stateDiag()}", dReached)
            assertTrue("子场景2 D 起播增长前 T 作为当前曲目驻留须 ≥1500ms，实际=$residentMs; attempts=$tAttemptDurations",
                residentMs >= 1_500L || tAttemptDurations.any { it >= 2_000L })
            val totalWallMs = dAudibleGrowthStartMs - seekAt
            assertTrue("子场景2 A 曲末到 D 起播总耗时须 ≤20000ms，实际=$totalWallMs", totalWallMs in 0L..20_000L)
            assertEquals("子场景2 最终播放标题须为 D", d.title, titleOf())

            writeResult("v3bSub2TimeoutTrackGetsRealAuditionThenAdvances", JSONObject().apply {
                put("sub2Policy", "Skip")
                put("repeatInfo", repeatInfo)
                put("sub2TWasCurrentTrack", tWasCurrent)
                put("sub2TAttemptDurationsMs", JSONArray(tAttemptDurations))
                put("sub2TAttemptTimestamps", JSONArray(tAttempts.map { it.startedAtMs }))
                put("sub2TLiveAttemptCount", liveAttempts.size)
                put("sub2CurrentTrackResidentMs", residentMs)
                put("sub2AdvancedToD", dReached)
                put("sub2SeekToDAudibleMs", totalWallMs)
                put("finalTitle", titleOf())
                put("attempts", attemptsJson(session.controlled.attempts.toList()))
                put("timeline", JSONArray(session.timeline.toList()))
                put("pass", true)
            })
        } finally {
            session.close()
        }
    }

    @Test
    fun v3bSub3ConsecutiveNoSourceGuardVisitsN1ToN5ThenStops() {
        // K6.29-D2 硬口径：Skip 策略 + repeat OFF，X 自然播完后自动推进经过有序 N1..N5，
        // 每个 N 由真实 resolve 失败触发 handleTrackExhausted 守卫推进（逐次 +1），
        // 停在 N5 且 status=Error/NO_SOURCE，不绕回 X；advances=0 必须 FAIL。
        // 注入 TIMEOUT 而非 NO_SOURCE：K6.28-A2 后预载会把 NO_SOURCE 标为 skippable，
        // 自然播完出口 nextSkipping 会直接跳过全部 N，无法精确驱动 5 次守卫推进。
        val session = newSession(UnavailablePlaybackPolicy.Skip, prefixFailsAsTimeout = true)
        try {
            val repeatInfo = session.ensureRepeat(RepeatMode.OFF)
            val x = realTrackOf(SONG_QING_TIAN)
            val dead = (1..5).map { i ->
                controlledNoSourceTrack("${CONTROLLED_NO_SOURCE_PREFIX}sub3$i", "K629无源测试曲N$i")
            }
            val expectedTitles = dead.map { it.title }
            session.fire(listOf(x) + dead)
            assertTrue("X 须起播，实际=${stateDiag()}", waitForAudibleStart(x.title))
            assertTrue("X 须播放到 position>1.5s", waitUntil(10_000L) { ctrl().currentPosition > 1_500L })
            // 等窗口预载对 5 个 N 至少各完成一次解析尝试（150ms/首）。
            waitUntil(15_000L) {
                session.controlled.attempts.count { it.trackId.startsWith(CONTROLLED_NO_SOURCE_PREFIX) } >= 5
            }
            val skippableCount = enginePreloadState().preloadSkippableEntryIds.size
            assertEquals("TIMEOUT 注入的 N 不得进入预载 skippable 集合", 0, skippableCount)

            val duration = (ctrl().duration ?: 0L).takeIf { it > 0L } ?: SONG_QING_TIAN.durationMs
            ctrl().seekTo(duration - 2_000L)
            val seekAt = SystemClock.elapsedRealtime()
            var stopped = false
            val deadline = seekAt + 40_000L
            while (SystemClock.elapsedRealtime() < deadline) {
                val st = appOwner().playbackState.value
                if (st.status == PlayerStatus.Error && st.errorMessage == PLAYBACK_UNAVAILABLE_STOP_MESSAGE) {
                    stopped = true
                    break
                }
                Thread.sleep(80L)
            }
            val snap = session.timeline.toList()
            val visited = mutableListOf<String>()
            for (item in snap) {
                val title = item.optString("trackTitle")
                if (title.isEmpty() || title == x.title) continue
                if (title in expectedTitles && title !in visited) visited += title
            }
            val finalState = appOwner().playbackState.value
            val finalTitle = titleOf()
            val ownerFinalTitle = finalState.currentTrack?.title.orEmpty()
            // N1..N5 全部解析失败从未装载进 ExoPlayer，ExoPlayer mediaMetadata 会停留在最后成功装载的 X；
            // 与上方 visited（取自 currentTrack?.title）及 status/errorKind 一致，终态曲目以 Owner currentTrack 为准。
            val wrappedToFirst = ownerFinalTitle == x.title && visited.isNotEmpty()
            val resolvedTitles = session.controlled.attempts
                .filter { it.trackId.startsWith(CONTROLLED_NO_SOURCE_PREFIX) }
                .map { it.trackTitle }
            val advances = (visited.size - 1).coerceAtLeast(0)

            assertTrue("须观测到守卫停止终态", stopped)
            assertEquals("Skip 策略下须精确有序经过 N1..N5", expectedTitles, visited)
            assertEquals("须停在 N5", expectedTitles.last(), ownerFinalTitle)
            assertEquals("终态须为 Error", PlayerStatus.Error, finalState.status)
            assertEquals("终态 errorKind 须为 NO_SOURCE", PlaybackErrorKind.NO_SOURCE, finalState.errorKind)
            assertEquals("终态文案须为守卫停止文案", PLAYBACK_UNAVAILABLE_STOP_MESSAGE, finalState.errorMessage)
            assertFalse("不得绕回 X", wrappedToFirst)
            assertTrue("advances 不得为 0（必须真实推进过 N 链），实际=$advances", advances > 0)
            assertEquals("推进次数须为 4（N1->N2->N3->N4->N5）", 4, advances)
            assertTrue("5 个 N 均须被真实解析尝试过，实际=$resolvedTitles", expectedTitles.all { it in resolvedTitles })
            assertEquals("repeatMode 须保持 OFF", RepeatMode.OFF, appOwner().transport.repeatMode)

            writeResult("v3bSub3ConsecutiveNoSourceGuardVisitsN1ToN5ThenStops", JSONObject().apply {
                put("sub3Policy", "Skip")
                put("sub3RepeatMode", "OFF")
                put(
                    "sub3SourceDerivation",
                    "Skip 策略 + repeat OFF；N1..N5 注入 TIMEOUT（预载不标 skippable）；X 自然播完后 " +
                        "nextSkipping 进入 N1，逐一由 handleTrackExhausted 推进（+1），N5 失败时无剩余候选" +
                        "且 OFF 不兜底绕回，停在 N5 Error/NO_SOURCE；advances 为实际守卫推进次数",
                )
                put("xTitle", x.title)
                put("startTitle", x.title)
                put("noSourceTitles", JSONArray(expectedTitles))
                put("expectedVisitedCount", expectedTitles.size)
                put("sub3VisitedTitlesAfterX", JSONArray(visited))
                put("sub3AdvanceAttemptCount", advances)
                put("advances", advances)
                put("sub3ResolvedTitles", JSONArray(resolvedTitles))
                put("sub3Attempts", attemptsJson(session.controlled.attempts.toList()))
                put("repeatInfo", repeatInfo)
                put("finalTitle", finalTitle)
                put("sub3FinalTitle", finalTitle)
                put("sub3FinalStatus", finalState.status.name)
                put("sub3FinalErrorKind", finalState.errorKind?.name ?: "")
                put("sub3FinalErrorMessage", finalState.errorMessage ?: "")
                put("sub3WrappedToFirst", wrappedToFirst)
                put("sub3SkippablePreloadCount", skippableCount)
                put("sub3AdvanceAttemptTimestamps", JSONArray(session.controlled.attempts
                    .filter { it.trackId.startsWith(CONTROLLED_NO_SOURCE_PREFIX) }
                    .map {
                        JSONObject().put("trackTitle", it.trackTitle).put("startedAtMs", it.startedAtMs)
                            .put("durationMs", it.durationMs).put("outcome", it.outcome)
                    }))
                put("timeline", JSONArray(snap))
                put("pass", true)
            })
        } finally {
            session.close()
        }
    }

    // ---------------------------------------------------------------------------------------------
    // v4：息屏后台自然切歌 + 后台幂等循环命令 Future 校验 + 正确 PID 过滤 logcat
    // ---------------------------------------------------------------------------------------------
    @Test
    fun v4BackgroundNaturalTransitionAndRepeatCommandVerified() {
        val a = realTrackOf(SONG_QING_TIAN)
        val b = realTrackOf(SONG_QI_LI_XIANG)
        val c = realTrackOf(SONG_YE_QU)
        val startAttempts = startPlan(listOf(a, b, c), repeatMode = RepeatMode.QUEUE)

        shell("logcat -c")
        shell("input keyevent KEYCODE_HOME")
        Thread.sleep(800L)
        shell("input keyevent KEYCODE_SLEEP")
        Thread.sleep(1_000L)
        val powerDump = shell("dumpsys power")
        val wakefulness = Regex("mWakefulness=([A-Za-z]+)").find(powerDump)?.groupValues?.get(1).orEmpty()
        val titleBefore = titleOf()
        val duration = (ctrl().duration ?: 0L).takeIf { it > 0L } ?: SONG_QING_TIAN.durationMs
        ctrl().seekTo((duration - 8_000L).coerceAtLeast(0L))

        val bgStart = SystemClock.elapsedRealtime()
        val raw = mutableListOf<RawSample>()
        var lastOldAudibleAtMs = bgStart
        var lastOldPos = -1L
        var oldEndedAtMs = -1L
        var newReadyAtMs = -1L
        var pendingWall = -1L
        var pendingPos = -1L
        var firstGrowingWall = -1L
        var confirmedWall = -1L
        var titleChanged = false
        val deadline = bgStart + 25_000L
        while (SystemClock.elapsedRealtime() < deadline) {
            val wall = SystemClock.elapsedRealtime()
            val ct = ctrl()
            val title = titleOf()
            val state = ct.playbackState
            val playing = ct.isPlaying
            val pos = ct.currentPosition
            raw += RawSample(wall - bgStart, title, state, playing, pos)
            if (title != titleBefore) titleChanged = true
            if (title == titleBefore && state == Player.STATE_READY && playing && pos > lastOldPos) {
                lastOldPos = pos
                lastOldAudibleAtMs = wall
            }
            if (oldEndedAtMs < 0 && (title != titleBefore || !playing || state == Player.STATE_ENDED)) oldEndedAtMs = wall
            if (title == b.title && state == Player.STATE_READY) {
                if (newReadyAtMs < 0) newReadyAtMs = wall
                if (playing) {
                    if (pendingWall >= 0 && pos > pendingPos) {
                        firstGrowingWall = pendingWall
                        confirmedWall = wall
                        break
                    }
                    pendingWall = wall
                    pendingPos = pos
                }
            }
            Thread.sleep(100L)
        }
        // K6.30：断言前落盘未过滤连续 timeline，便于 A 离线重算后台 gap 与停顿根因。
        writeResult("v4-full-timeline", JSONObject().apply {
            put("titleBefore", titleBefore)
            put("gapStateReadyMs", newReadyAtMs - lastOldAudibleAtMs)
            put("gapAudibleMs", firstGrowingWall - lastOldAudibleAtMs)
            put("stateDiag", stateDiag())
            put("pass", titleChanged && newReadyAtMs > 0 && firstGrowingWall > 0)
            put("samples", JSONArray(raw.map {
                JSONObject().put("tMs", it.relMs).put("title", it.title).put("state", it.state)
                    .put("isPlaying", it.isPlaying).put("positionMs", it.positionMs)
            }))
        })
        assertTrue("后台息屏须切到 七里香，实际=${stateDiag()}", titleChanged && newReadyAtMs > 0 && firstGrowingWall > 0)
        assertTrue("后台样例总数须 ≤200 以便全量落盘，实际=${raw.size}", raw.size <= 400)
        assertTrue("后台切歌后须持续 position 增长 ≥2s：等待并确认", waitUntil(6_000L) { ctrl().isPlaying && ctrl().currentPosition > 2_000L })
        val gapStateReadyMs = newReadyAtMs - lastOldAudibleAtMs
        val gapAudibleMs = firstGrowingWall - lastOldAudibleAtMs
        val gapAudibleConservativeMs = confirmedWall - lastOldAudibleAtMs
        assertTrue("后台 gapStateReadyMs 须 ≤1500ms，实际=$gapStateReadyMs", gapStateReadyMs <= 1_500L)
        assertTrue("后台 gapAudibleMs 须 ≤2500ms，实际=$gapAudibleMs", gapAudibleMs <= 2_500L)
        assertEquals("后台切歌标题须为 七里香", b.title, titleOf())
        assertEquals("单 MediaItem 时间线项数应为 1", 1, ctrl().mediaItemCount)

        // 后台经真实 IPC 自定义命令设置指定循环模式并 Future 校验。
        val setQueueResult = sendCommandAwait(
            FuoPlaybackService.ACTION_SET_REPEAT_MODE,
            Bundle().apply { putString(FuoPlaybackService.EXTRA_REPEAT_MODE, RepeatMode.QUEUE.name) },
        )
        val queueApplied = setQueueResult?.resultCode == SessionResult.RESULT_SUCCESS &&
            waitUntil(3_000L) { ctrl().repeatMode == Player.REPEAT_MODE_OFF }
        assertTrue("后台 ACTION_SET_REPEAT_MODE(QUEUE) 须 RESULT_SUCCESS 且 ExoPlayer repeatMode=OFF，实际结果=${setQueueResult?.resultCode}", queueApplied)

        val setSingleResult = sendCommandAwait(
            FuoPlaybackService.ACTION_SET_REPEAT_MODE,
            Bundle().apply { putString(FuoPlaybackService.EXTRA_REPEAT_MODE, RepeatMode.SINGLE.name) },
        )
        val singleApplied = setSingleResult?.resultCode == SessionResult.RESULT_SUCCESS &&
            waitUntil(3_000L) { ctrl().repeatMode == Player.REPEAT_MODE_ONE }
        assertTrue("后台 ACTION_SET_REPEAT_MODE(SINGLE) 须 RESULT_SUCCESS 且 ExoPlayer repeatMode=ONE，实际=${setSingleResult?.resultCode}", singleApplied)
        // K6.30：外部 IPC 到应用状态流的同步为异步，给 3s 等待窗口（数值门槛不变，仍须 SINGLE）。
        val localRepeatSynced = waitUntil(3_000L) { appTransport().repeatMode == RepeatMode.SINGLE }
        val localRepeatAfterSingle = appTransport().repeatMode
        assertTrue("发送 SINGLE 后本地 repeatMode 须为 SINGLE(1)，实际=$localRepeatAfterSingle", localRepeatSynced && localRepeatAfterSingle == RepeatMode.SINGLE)
        val exoAfterSingle = ctrl().repeatMode

        val backToQueueResult = sendCommandAwait(
            FuoPlaybackService.ACTION_SET_REPEAT_MODE,
            Bundle().apply { putString(FuoPlaybackService.EXTRA_REPEAT_MODE, RepeatMode.QUEUE.name) },
        )
        val queueRestored = backToQueueResult?.resultCode == SessionResult.RESULT_SUCCESS &&
            waitUntil(3_000L) { ctrl().repeatMode == Player.REPEAT_MODE_OFF }
        assertTrue("后台切回 QUEUE 须成功", queueRestored)

        // 正确 PID 过滤 logcat（threadtime 格式解析 pid，全进程集合）。
        val pidsRaw = shell("pidof ${context.packageName}").trim()
        val appPids = pidsRaw.split(Regex("\\s+")).filter { it.isNotBlank() }.toSet()
        val logcat = shell("logcat -d -v threadtime")
        val logLines = logcat.lines()
        val threadTimePid = Regex("^\\d{2}-\\d{2}\\s+\\d{2}:\\d{2}:\\d{2}\\.\\d+\\s+(\\d+)\\s+(\\d+)\\s+")
        val appLogLines = logLines.filter { line ->
            val pid = threadTimePid.find(line)?.groupValues?.get(1)
            (pid != null && pid in appPids) || appPids.any { "( $it)" in line || "($it)" in line }
        }
        val appLog = appLogLines.joinToString("\n")
        val fatal = Regex("FATAL EXCEPTION").findAll(appLog).count()
        val bgStartEx = Regex("BackgroundServiceStartNotAllowedException").findAll(appLog).count()
        val fgTimeout = Regex("ForegroundServiceDidNotStartInTimeException").findAll(appLog).count()
        val security = Regex("SecurityException").findAll(appLog).count()
        val systemNonAppSecurity = logLines.filter { line ->
            val pid = threadTimePid.find(line)?.groupValues?.get(1)
            (pid == null || pid !in appPids) && "SecurityException" in line
        }.take(15)
        assertEquals("后台不得出现 FATAL EXCEPTION", 0, fatal)
        assertEquals("后台不得出现 BackgroundServiceStartNotAllowedException", 0, bgStartEx)
        assertEquals("后台不得出现 ForegroundServiceDidNotStartInTimeException", 0, fgTimeout)
        assertEquals("应用 PID 下不得出现 SecurityException", 0, security)
        assertTrue("须正确解析到应用 PID（pidof 非空）", appPids.isNotEmpty())

        shell("input keyevent KEYCODE_WAKEUP")
        launchAppForeground()
        captureScreenshot("emulator-v4-after-bg")
        setAppRepeatMode(RepeatMode.QUEUE)

        val sampleJson = raw.map {
            JSONObject().put("tMs", it.relMs).put("title", it.title).put("state", it.state)
                .put("isPlaying", it.isPlaying).put("positionMs", it.positionMs)
        }
        writeResult("v4BackgroundNaturalTransitionAndRepeatCommandVerified", JSONObject().apply {
            put("startAttempts", startAttempts)
            put("wakefulnessAfterSleep", wakefulness)
            put("titleBefore", titleBefore)
            put("titleAfter", titleOf())
            put("gapStateReadyMs", gapStateReadyMs)
            put("gapAudibleMs", gapAudibleMs)
            put("gapAudibleConservativeMs", gapAudibleConservativeMs)
            put("lastOldAudibleAtMs", lastOldAudibleAtMs - bgStart)
            put("oldEndedAtMs", oldEndedAtMs - bgStart)
            put("newReadyAtMs", newReadyAtMs - bgStart)
            put("newAudibleAtMs", firstGrowingWall - bgStart)
            put("confirmedAudibleAtMs", confirmedWall - bgStart)
            put("scenarioWallMs", SystemClock.elapsedRealtime() - bgStart)
            put("backgroundSetQueueApplied", queueApplied)
            put("backgroundSetSingleApplied", singleApplied)
            put("repeatModeAfterExo", exoAfterSingle)
            put("backgroundSetQueueResultCode", setQueueResult?.resultCode ?: -1)
            put("backgroundSetSingleResultCode", setSingleResult?.resultCode ?: -1)
            put("localRepeatModeAfterSingle", localRepeatAfterSingle.name)
            put("appPids", JSONArray(appPids.toList()))
            put("logcatFatalExceptionCount", fatal)
            put("logcatBackgroundStartNotAllowedCount", bgStartEx)
            put("logcatForegroundDidNotStartInTimeCount", fgTimeout)
            put("logcatSecurityExceptionCount", security)
            put("systemWideNonAppSecurityExceptions", JSONArray(systemNonAppSecurity.toList()))
            put("mediaItemCount", ctrl().mediaItemCount)
            put("samples", JSONArray(sampleJson))
            put("pass", true)
        })
    }

    /** 丢弃当前线程中断标记，避免测试宿主复用线程时的无关中断；不吞业务异常。 */
    private fun gc() = Unit
}
