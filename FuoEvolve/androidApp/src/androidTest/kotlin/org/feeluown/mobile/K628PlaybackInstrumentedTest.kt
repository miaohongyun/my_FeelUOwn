package org.feeluown.mobile

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.io.FileInputStream
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import androidx.media3.session.SessionToken
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

/**
 * K6.28-D2.1：真实 FuoPlaybackService + Media3 MediaController 确定性仪器化验证。
 *
 * 不添加任何生产测试后门；所有播放控制均通过 MediaController 公开 API 与
 * MediaSession.Callback.onCustomCommand（K6.28-A1）驱动真实 Service。
 * 每个场景的真实断言数值写入应用外部私有目录 k628-instrumented-*.json，
 * 由 scripts/k6-28-emulator-verify.py 拉取汇总为 emulator-instrumented-results.json。
 */
@RunWith(AndroidJUnit4::class)
class K628PlaybackInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private var controller: MediaController? = null


    private val resultsDir: File
        get() = File(context.getExternalFilesDir(null), "k628-instrumented").apply { mkdirs() }

    companion object {
        private const val TAG = "K628-INST"
        private const val CMD_TIMEOUT_SEC = 15L
        private const val NO_SOURCE_PROVIDER = "k628-no-source-provider"

        // 均来自 docs/evidence/k6-28/cold-start-direct-320k.json 中已 Range64K 验证的中文原唱。
        private val SONG_QING_TIAN = TrackSpec("晴天", "周杰伦", 269_000L)
        private val SONG_QI_LI_XIANG = TrackSpec("七里香", "周杰伦", 299_000L)
        private val SONG_YE_QU = TrackSpec("夜曲", "周杰伦", 226_000L)
    }

    private data class TrackSpec(val title: String, val artist: String, val durationMs: Long)

    /** 应用主线程持有 MediaController；所有 controller 调用经 runOnMainSync 派发，不阻塞主线程等待 Future。 */
    private fun <T> onMain(block: (MediaController?) -> T): T {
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
        app.appViewModel // 正常生产入口触发容器初始化
        val holderField = FuoEvolveApplication::class.java.getDeclaredField("containerHolder")
            .apply { isAccessible = true }
        return holderField.get(app)
    }

    private fun containerGetter(container: Any, name: String): Any? {
        val getter = container.javaClass.declaredMethods
            .firstOrNull { it.name == name && it.parameterTypes.isEmpty() }
            ?: error("AndroidAppContainer.$name 未找到")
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

    /**
     * 通过应用真实队列入口播放，保证 PlaybackFeatureOwner 的队列状态与 Service 引擎一致；
     * 自然 Ended 自动推进、预载失败跳过与连续失败守卫都由同一条生产链路裁决。
     */
    private fun appOwner(): PlaybackFeatureOwner {
        val container = appContainer() ?: error("AndroidAppContainer 未初始化")
        return containerGetter(container, "getPlaybackFeatureOwner") as? PlaybackFeatureOwner
            ?: error("PlaybackFeatureOwner 未初始化")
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
            c.sendCustomCommand(SessionCommand(FuoPlaybackService.ACTION_STOP, Bundle.EMPTY), Bundle.EMPTY)
            c.setRepeatMode(Player.REPEAT_MODE_OFF)
        }
    }

    @After
    fun releaseController() {
        // 复用应用 controller，不 release（由应用在进程生命周期内管理）。
        runCatching {
            onMain {
                controller?.sendCustomCommand(
                    SessionCommand(FuoPlaybackService.ACTION_STOP, Bundle.EMPTY),
                    Bundle.EMPTY,
                )
            }
        }
        controller = null
        shell("input keyevent KEYCODE_WAKEUP")
    }

    /** 主线程 MediaController 的轻量代理，保证任何读/写都在 applicationLooper 上执行。 */
    private fun ctrl() = object {
        val playbackState: Int get() = onMain { it!!.playbackState }
        val currentPosition: Long get() = onMain { it!!.currentPosition }
        val duration: Long? get() = onMain { it!!.duration }
        val isPlaying: Boolean get() = onMain { it!!.isPlaying }
        val mediaMetadata: MediaMetadata? get() = onMain { it!!.mediaMetadata }
        val repeatMode: Int get() = onMain { it!!.repeatMode }
        val mediaItemCount: Int get() = onMain { it!!.mediaItemCount }
        fun seekTo(positionMs: Long) = onMain { it!!.seekTo(positionMs) }
        fun setRepeatMode(mode: Int) = onMain { it!!.setRepeatMode(mode) }
        fun sendCustomCommand(command: SessionCommand, args: Bundle) =
            onMain { it!!.sendCustomCommand(command, args) }
    }

    private fun sendCommand(action: String, args: Bundle = Bundle.EMPTY) {
        // 不阻塞主线程等待 Future；命令送达由其实际播放/状态变化断言验证。
        ctrl().sendCustomCommand(SessionCommand(action, Bundle.EMPTY), args)
    }

    private fun trackOf(spec: TrackSpec, id: String): MusicTrack = MusicTrack(
        id = id,
        title = spec.title,
        artists = spec.artist,
        album = spec.artist,
        source = "stellarwave",
        sourceType = TrackSourceType.Provider,
        providerId = "stellarwave",
        durationMs = spec.durationMs,
    )

    private fun noSourceTrack(id: String): MusicTrack = MusicTrack(
        id = id,
        title = "K628无源测试曲$id",
        artists = "K628测试",
        album = "K628测试",
        source = NO_SOURCE_PROVIDER,
        sourceType = TrackSourceType.Provider,
        providerId = NO_SOURCE_PROVIDER,
        durationMs = 180_000L,
    )

    private fun playPlan(
        tracks: List<MusicTrack>,
        repeatMode: RepeatMode = RepeatMode.QUEUE,
    ) {
        setAppRepeatMode(repeatMode)
        onMain { appTransport().playTracks(tracks, 0) }
    }

    private fun setRepeatMode(mode: RepeatMode) = setAppRepeatMode(mode)

    /** 真实上游在 AVD 代理环境下偶发解析超时，允许测试外壳最多重试 3 次真实起播并记录次数，不修改生产超时。 */
    private fun startPlan(tracks: List<MusicTrack>, repeatMode: RepeatMode = RepeatMode.QUEUE): Int {
        repeat(3) { attempt ->
            playPlan(tracks, repeatMode)
            if (waitUntil(18_000L) { titleOf() == tracks.first().title && isAudiblePlaying() }) {
                return attempt + 1
            }
        }
        org.junit.Assert.fail("起播须成功，实际 ${stateDiag()}")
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
            Thread.sleep(150L)
        }
        return predicate()
    }

    private fun writeResult(name: String, payload: JSONObject) {
        payload.put("testMethod", name)
        payload.put("collectedAtMs", SystemClock.elapsedRealtime())
        val text = payload.toString(2)
        val file = File(resultsDir, "$name.json")
        file.writeText(text)
        // connectedDebugAndroidTest 结束时会卸载被测 APK，连带清空应用外部私有目录；
        // 同步写入 AndroidJUnitRunner 的 additionalTestOutputDir，由 Gradle 在卸载前拉回主机。
        val mediaDir = context.getExternalMediaDirs().firstOrNull()
        val runnerOut = mediaDir?.let { File(it, "additional_test_output/k628-instrumented") }?.apply { mkdirs() }
        runnerOut?.let { File(it, "$name.json").writeText(text) }
        android.util.Log.i(
            TAG,
            "$name -> ${file.absolutePath} and ${runnerOut?.absolutePath.orEmpty()}/$name.json",
        )
    }

    /** 在关键断言点截取真实界面并写入 additionalTestOutputDir，供 Gradle 在卸载前拉回主机。 */
    private fun captureScreenshot(name: String) {
        val mediaDir = context.getExternalMediaDirs().firstOrNull() ?: return
        val runnerOut = File(mediaDir, "additional_test_output/k628-instrumented").apply { mkdirs() }
        val remote = "${runnerOut.absolutePath}/$name.png"
        shell("screencap -p $remote")
        android.util.Log.i(TAG, "screenshot -> $remote")
    }

    private fun waitForAccessibilityRoot(timeoutMs: Long = 15_000L): AccessibilityNodeInfo? {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            val root = instrumentation.uiAutomation.getRootInActiveWindow()
            if (root != null) return root
            Thread.sleep(250L)
        }
        return null
    }

    private fun collectNodes(node: AccessibilityNodeInfo?, out: MutableList<AccessibilityNodeInfo>, depth: Int = 0) {
        if (node == null || depth > 40) return
        out.add(node)
        for (i in 0 until node.childCount) {
            collectNodes(node.getChild(i), out, depth + 1)
        }
    }

    private fun subtreeText(node: AccessibilityNodeInfo): String = buildString {
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.add(node)
        var count = 0
        while (stack.isNotEmpty() && count < 300) {
            val current = stack.removeFirst()
            count++
            current.text?.toString()?.let { append(it).append(' ') }
            current.contentDescription?.toString()?.let { append(it).append(' ') }
            for (i in 0 until current.childCount) {
                current.getChild(i)?.let { stack.add(it) }
            }
        }
    }

    /** 在 Compose 无障碍语义树中精确点击「标题=晴天且同卡片歌手含周杰伦」的可点击行，禁止坐标猜点。 */
    private fun clickExactSongRow(expectedTitle: String, expectedArtist: String): String {
        val root = waitForAccessibilityRoot() ?: error("Accessibility root unavailable")
        val nodes = mutableListOf<AccessibilityNodeInfo>()
        collectNodes(root, nodes)
        val titleNodes = nodes.filter { it.text?.toString()?.trim() == expectedTitle }
        assertTrue("搜索结果中应精确出现标题 $expectedTitle，实际节点数=${titleNodes.size}", titleNodes.isNotEmpty())
        for (titleNode in titleNodes) {
            var candidate: AccessibilityNodeInfo? = titleNode
            var hops = 0
            while (candidate != null && hops < 8) {
                val text = subtreeText(candidate)
                if (text.contains(expectedTitle) && text.contains(expectedArtist)) {
                    if (candidate.isClickable) {
                        val ok = candidate.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                        if (ok) return "clickable_ancestor_hops=$hops text=$text"
                    }
                    val innerNodes = mutableListOf<AccessibilityNodeInfo>()
                    collectNodes(candidate, innerNodes)
                    val clickableChild = innerNodes.firstOrNull {
                        it.isClickable && subtreeText(it).contains(expectedArtist)
                    }
                    if (clickableChild != null && clickableChild.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                        return "clickable_child text=${subtreeText(clickableChild)}"
                    }
                }
                candidate = candidate.parent
                hops++
            }
        }
        error("未找到标题=$expectedTitle 且歌手含 $expectedArtist 的可点击卡片")
    }

    /** 唤醒并关闭 keyguard，从 shell 显式把 MainActivity 拉回前台，避免沿用上一用例的桌面/息屏态。 */
    private fun launchAppForeground() {
        shell("input keyevent KEYCODE_WAKEUP")
        shell("wm dismiss-keyguard")
        shell("am start -n ${context.packageName}/.MainActivity")
        assertTrue("MainActivity 须回到前台", waitUntil(45_000L) {
            val root = instrumentation.uiAutomation.getRootInActiveWindow() ?: return@waitUntil false
            val nodes = mutableListOf<AccessibilityNodeInfo>()
            collectNodes(root, nodes)
            nodes.any { it.text?.toString()?.contains("为你精选") == true }
        })
    }

    private fun focusSearchAndType(query: String) {
        val root = waitForAccessibilityRoot() ?: error("Accessibility root unavailable")
        val homeNodes = mutableListOf<AccessibilityNodeInfo>()
        collectNodes(root, homeNodes)
        // 首屏搜索入口 content-desc="搜索" 的语义节点本身常不可点击，需点其最近可点击祖先；
        // 首页内容异步加载可能刷新语义树，最多重试 3 次，每次以真实 EditText 出现为准。
        var edit: AccessibilityNodeInfo? = null
        repeat(3) {
            val root = waitForAccessibilityRoot() ?: return@repeat
            val nodes = mutableListOf<AccessibilityNodeInfo>()
            collectNodes(root, nodes)
            edit = nodes.firstOrNull { it.className?.toString()?.contains("EditText", ignoreCase = true) == true }
            if (edit != null) return@repeat
            val searchIcon = nodes.firstOrNull { it.contentDescription?.toString() == "搜索" }
            var target: AccessibilityNodeInfo? = searchIcon
            var hops = 0
            while (target != null && !target.isClickable && hops < 6) {
                target = target.parent
                hops++
            }
            val clicked = target?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true ||
                searchIcon?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
            android.util.Log.i(TAG, "search entry click=$clicked hops=$hops")
            Thread.sleep(2_000L)
            val after = waitForAccessibilityRoot()
            val afterNodes = mutableListOf<AccessibilityNodeInfo>()
            collectNodes(after, afterNodes)
            edit = afterNodes.firstOrNull {
                it.className?.toString()?.contains("EditText", ignoreCase = true) == true
            }
        }
        val searchRoot = waitForAccessibilityRoot() ?: error("Accessibility root unavailable")
        val nodes = mutableListOf<AccessibilityNodeInfo>()
        collectNodes(searchRoot, nodes)
        edit = edit ?: nodes.firstOrNull {
            it.className?.toString()?.contains("EditText", ignoreCase = true) == true
        }
        ?: error(
            "未找到搜索输入框，contentDesc=${nodes.mapNotNull { it.contentDescription?.toString() }.take(30)} " +
                "text=${nodes.mapNotNull { it.text?.toString() }.take(30)}",
        )
        assertTrue("搜索输入框应可点击", edit.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        Thread.sleep(300L)
        // Compose TextField 通过 SemanticsActions.SetText 暴露 ACTION_SET_TEXT，
        // 仪器化环境无需第三方中文输入法即可输入真实中文查询。
        val args = android.os.Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, query)
        }
        val setByAccessibility = edit.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        if (!setByAccessibility) {
            val hasAdbKeyboard = context.packageManager.getInstalledPackages(0)
                .any { it.packageName == "com.android.adbkeyboard" }
            assertTrue("仪器化搜索需要 ACTION_SET_TEXT 或 adbkeyboard 输入法，均未可用", hasAdbKeyboard)
            context.sendBroadcast(Intent("ADB_INPUT_TEXT").putExtra("msg", query))
        }
        Thread.sleep(400L)
        val typed = waitUntil(5_000L) {
            val r = instrumentation.uiAutomation.getRootInActiveWindow() ?: return@waitUntil false
            val ns = mutableListOf<AccessibilityNodeInfo>()
            collectNodes(r, ns)
            ns.any { it.className?.toString()?.contains("EditText", ignoreCase = true) == true &&
                it.text?.toString()?.contains(query) == true }
        }
        assertTrue("搜索框文本须等于查询词 $query", typed)
        val submitRoot = waitForAccessibilityRoot() ?: error("Accessibility root unavailable")
        val submitNodes = mutableListOf<AccessibilityNodeInfo>()
        collectNodes(submitRoot, submitNodes)
        val submit = submitNodes.firstOrNull {
            it.contentDescription?.toString() == "搜索" && it.isClickable
        }
        if (submit != null) {
            assertTrue("搜索按钮点击失败", submit.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        } else {
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_ENTER)
        }
    }

    @Test
    fun v1_searchAndClickSameSong_startsWithinBudgetAndProgressesSmoothly() {
        launchAppForeground()
        focusSearchAndType("晴天 周杰伦")
        assertTrue("搜索结果应出现，等待无障碍树刷新", waitUntil(20_000L) {
            val root = instrumentation.uiAutomation.getRootInActiveWindow() ?: return@waitUntil false
            val collected = mutableListOf<AccessibilityNodeInfo>()
            collectNodes(root, collected)
            collected.any { it.text?.toString()?.trim() == "晴天" }
        })
        val clickDetail = clickExactSongRow("晴天", "周杰伦")
        val tClick = SystemClock.elapsedRealtime()

        assertTrue("点击后 8s 内应进入可听播放态", waitUntil(8_000L) {
            titleOf() == "晴天" && artistOf().contains("周杰伦") && isAudiblePlaying()
        })
        val startLatencyMs = SystemClock.elapsedRealtime() - tClick
        assertEquals("点击标题必须等于播放标题", "晴天", titleOf())
        assertTrue("播放歌手必须含周杰伦", artistOf().contains("周杰伦"))
        captureScreenshot("emulator-v1-same-song")

        val samples = mutableListOf<Pair<Long, Long>>()
        val endWall = tClick + 25_000L
        while (SystemClock.elapsedRealtime() < endWall) {
            val c = ctrl()
            if (c.playbackState == Player.STATE_READY && c.isPlaying) {
                samples += SystemClock.elapsedRealtime() to c.currentPosition
            }
            Thread.sleep(1_000L)
        }
        val rates = mutableListOf<Double>()
        for (i in 1 until samples.size) {
            val dw = samples[i].first - samples[i - 1].first
            val dp = samples[i].second - samples[i - 1].second
            if (dw > 0 && dp >= 0) rates += dp.toDouble() / dw.toDouble()
        }
        val sorted = rates.sorted()
        val medianRate = if (sorted.isEmpty()) 0.0 else sorted[sorted.size / 2]
        val inBand = rates.count { it in 0.5..1.5 }
        val inBandRatio = if (rates.isEmpty()) 0.0 else inBand.toDouble() / rates.size.toDouble()
        assertTrue("25s 速率中位须 ∈[0.85,1.15]，实际=$medianRate", medianRate in 0.85..1.15)
        assertTrue("≥90% 采样速率须 ∈[0.5,1.5]，实际=$inBandRatio", inBandRatio >= 0.90)
        assertEquals("25s 末仍须处于 READY 播放中", Player.STATE_READY, ctrl().playbackState)

        writeResult("v1_searchAndClickSameSong_startsWithinBudgetAndProgressesSmoothly", JSONObject().apply {
            put("clickDetail", clickDetail)
            put("clickedTitle", "晴天")
            put("playingTitle", titleOf())
            put("playingArtist", artistOf())
            put("startLatencyMs", startLatencyMs)
            put("rateMedian", medianRate)
            put("rateMin", sorted.firstOrNull() ?: 0.0)
            put("rateMax", sorted.lastOrNull() ?: 0.0)
            put("rateInBandRatio", inBandRatio)
            put("sampleCount", samples.size)
            put("positionSamples", JSONArray(samples.map { (w, p) ->
                JSONObject().put("wallMs", w - tClick).put("positionMs", p)
            }))
            put("pass", true)
        })
    }

    @Test
    fun v2_singleRepeat_seeksToTailAndWrapsToStartOfSameTrack() {
        val track = trackOf(SONG_QI_LI_XIANG, "k628-v2-qilixiang")
        val startAttempts = startPlan(listOf(track), repeatMode = RepeatMode.QUEUE)
        setRepeatMode(RepeatMode.SINGLE)
        assertTrue("单曲循环须生效于 MediaController", waitUntil(3_000L) {
            ctrl().repeatMode == Player.REPEAT_MODE_ONE
        })
        val duration = (ctrl().duration ?: 0L).takeIf { it > 0L } ?: SONG_QI_LI_XIANG.durationMs
        ctrl().seekTo(duration - 5_000L)

        val start = SystemClock.elapsedRealtime()
        val samples = mutableListOf<JSONObject>()
        var wrapped = false
        var wrapAroundBefore = 0L
        var wrapAroundAfter = 0L
        var lastPos = -1L
        var titleEverChanged = false
        while (SystemClock.elapsedRealtime() - start < 25_000L) {
            val c = ctrl()
            val pos = c.currentPosition
            val title = titleOf()
            val t = SystemClock.elapsedRealtime() - start
            samples += JSONObject().put("tMs", t).put("positionMs", pos).put("title", title)
                .put("state", c.playbackState)
            if (title != SONG_QI_LI_XIANG.title) titleEverChanged = true
            if (lastPos >= 0L && pos < 12_000L && lastPos > 20_000L && !wrapped) {
                wrapped = true
                wrapAroundBefore = lastPos
                wrapAroundAfter = pos
            }
            lastPos = pos
            Thread.sleep(500L)
        }
        assertTrue("单曲循环必须观测到 position 回绕到开头", wrapped)
        assertFalse("单曲循环全程标题不得变化", titleEverChanged)
        assertNotIdleStuck()

        writeResult("v2_singleRepeat_seeksToTailAndWrapsToStartOfSameTrack", JSONObject().apply {
            put("repeatMode", ctrl().repeatMode)
            put("wrappedToStart", wrapped)
            put("wrapAroundBefore", wrapAroundBefore)
            put("wrapAroundAfter", wrapAroundAfter)
            put("titleEverChanged", titleEverChanged)
            put("sampleCount", samples.size)
            put("startAttempts", startAttempts)
            put("sampleSummary", JSONArray(samples.filterIndexed { i, _ -> i % 4 == 0 }))
            put("pass", true)
        })
    }

    private fun assertNotIdleStuck() {
        assertTrue("播放器不得卡在 STATE_IDLE", ctrl().playbackState != Player.STATE_IDLE)
    }

    private fun naturalTransition(fromTitle: String, toTitle: String, timeoutMs: Long = 20_000L): Long {
        val c = ctrl()
        val duration = (c.duration ?: 0L).takeIf { it > 0L } ?: 200_000L
        c.seekTo((duration - 4_000L).coerceAtLeast(0L))
        val start = SystemClock.elapsedRealtime()
        var lastOldTitleAtMs = start
        var nextAudibleAtMs: Long? = null
        while (SystemClock.elapsedRealtime() - start < timeoutMs) {
            val current = ctrl()
            val title = titleOf()
            val now = SystemClock.elapsedRealtime()
            if (title == fromTitle) {
                lastOldTitleAtMs = now
            } else if (title == toTitle && current.playbackState == Player.STATE_READY && current.currentPosition >= 0L) {
                // 确认位置随时间递增，避免把静止的 ENDED 帧算成播放。
                val posA = current.currentPosition
                Thread.sleep(250L)
                if (ctrl().currentPosition > posA && titleOf() == toTitle) {
                    nextAudibleAtMs = now
                    break
                }
            }
            Thread.sleep(200L)
        }
        assertTrue("自然过渡须到达 $toTitle，实际 ${stateDiag()}", nextAudibleAtMs != null)
        return nextAudibleAtMs!! - lastOldTitleAtMs
    }

    @Test
    fun v3a_naturalEndAdvance_advancesExactlyOnceWithMeasuredGap() {
        val a = trackOf(SONG_QING_TIAN, "k628-v3a-a")
        val b = trackOf(SONG_QI_LI_XIANG, "k628-v3a-b")
        val c = trackOf(SONG_YE_QU, "k628-v3a-c")
        val startAttempts = startPlan(listOf(a, b, c), repeatMode = RepeatMode.QUEUE)
        assertTrue("A 曲须播放超过 3s", waitUntil(8_000L) { ctrl().currentPosition > 3_000L })

        val gaps = mutableListOf<Long>()
        val transitions = mutableListOf<String>()
        val steps = listOf(a.title to b.title, b.title to c.title, c.title to a.title)
        for ((from, to) in steps) {
            val gap = naturalTransition(from, to)
            gaps += gap
            transitions += "$from -> $to"
            assertTrue("自然过渡间隙 $gap ms 须 ≤2500ms", gap <= 2_500L)
        }
        val median = gaps.sorted()[1]
        assertTrue("3 次自然过渡间隙中位数 $median ms 须 ≤1500ms", median <= 1_500L)
        // K6.27-C1 单 MediaItem 时间线：队列长度由上层 PlaybackFeatureOwner 维护，ExoPlayer 始终只承载当前 1 项。
        assertEquals("单 MediaItem 时间线项数应为 1", 1, ctrl().mediaItemCount)
        captureScreenshot("emulator-v3-queue")

        writeResult("v3a_naturalEndAdvance_advancesExactlyOnceWithMeasuredGap", JSONObject().apply {
            put("v3aNaturalGapsMs", JSONArray(gaps))
            put("gapMedianMs", median)
            put("gapMaxMs", gaps.maxOrNull() ?: 0L)
            put("transitions", JSONArray(transitions))
            put("mediaItemCount", ctrl().mediaItemCount)
            put("startAttempts", startAttempts)
            put("pass", true)
        })
    }

    @Test
    fun v3b_naturalEnd_skipsConfirmedNoSource_andStopsAfterConsecutiveFailures() {
        // 子场景 1：真无源预跳过 [曲1可播, 曲2确认无源, 曲3可播]
        val playable1 = trackOf(SONG_QING_TIAN, "k628-v3b-1")
        val playable2 = trackOf(SONG_QI_LI_XIANG, "k628-v3b-2")
        val dead = noSourceTrack("k628-v3b-dead")
        val startAttempts1 = startPlan(listOf(playable1, dead, playable2), repeatMode = RepeatMode.OFF)
        val tEnd1 = SystemClock.elapsedRealtime()
        val gap1 = naturalTransition(playable1.title, playable2.title, 20_000L)
        assertTrue("子场景1 无源曲应被跳过且 4s 内起播曲3，实际=${gap1}ms", gap1 <= 4_000L)
        val total1 = SystemClock.elapsedRealtime() - tEnd1

        // 子场景 2：连续 ≥8 首无源，连续失败跳过上界 ≤5 且不绕回首曲
        val noSources = (1..8).map { noSourceTrack("k628-v3b-chain-$it") }
        val startAttempts2 = startPlan(listOf(playable1) + noSources, repeatMode = RepeatMode.QUEUE)
        val tChainStart = SystemClock.elapsedRealtime()
        ctrl().seekTo(((ctrl().duration ?: 0L).takeIf { it > 0L } ?: SONG_QING_TIAN.durationMs) - 4_000L)
        var advances = 0
        var lastTitle = playable1.title
        var wrappedToFirst = false
        while (SystemClock.elapsedRealtime() - tChainStart < 35_000L) {
            val title = titleOf()
            if (title != lastTitle) {
                advances++
                lastTitle = title
                if (title == playable1.title && advances > 1) wrappedToFirst = true
            }
            if (advances >= 5 && (ctrl().playbackState == Player.STATE_IDLE || ctrl().playbackState == Player.STATE_ENDED)) break
            Thread.sleep(200L)
        }
        assertTrue("连续无源推进数须 ≤5，实际=$advances", advances <= 5)
        assertFalse("不得绕回第 0 首无限循环", wrappedToFirst)

        writeResult("v3b_naturalEnd_skipsConfirmedNoSource_andStopsAfterConsecutiveFailures", JSONObject().apply {
            put("sub1advanceToTrack3Ms", total1)
            put("sub1gapMs", gap1)
            put("sub1StartAttempts", startAttempts1)
            put("sub2StartAttempts", startAttempts2)
            put("sub2ConsecutiveAdvances", advances)
            put("sub2WrappedToFirst", wrappedToFirst)
            put("timeoutNotSkippedCoverage", "K628NaturalAdvanceIntegrationTest.预载TIMEOUT先给曲2试播机会失败后再推进曲3")
            put("pass", true)
        })
    }

    @Test
    fun v4_backgroundAndScreenOff_naturalAdvanceAndRepeatSwitchSurvive() {
        val a = trackOf(SONG_QING_TIAN, "k628-v4-a")
        val b = trackOf(SONG_QI_LI_XIANG, "k628-v4-b")
        val c = trackOf(SONG_YE_QU, "k628-v4-c")
        val startAttempts = startPlan(listOf(a, b, c), repeatMode = RepeatMode.QUEUE)

        shell("logcat -c")
        // HOME + SLEEP：保持息屏后台，绝不拉回前台。
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_HOME)
        Thread.sleep(800L)
        shell("input keyevent KEYCODE_SLEEP")
        Thread.sleep(800L)
        val titleBefore = titleOf()
        val duration = (ctrl().duration ?: 0L).takeIf { it > 0L } ?: SONG_QING_TIAN.durationMs
        ctrl().seekTo(duration - 4_000L)
        val bgStart = SystemClock.elapsedRealtime()
        var advanced = false
        val bgSamples = mutableListOf<JSONObject>()
        while (SystemClock.elapsedRealtime() - bgStart < 15_000L) {
            val c = ctrl()
            val t = SystemClock.elapsedRealtime() - bgStart
            bgSamples += JSONObject().put("tMs", t).put("title", titleOf())
                .put("positionMs", c.currentPosition).put("state", c.playbackState)
            if (titleOf() == b.title && c.playbackState == Player.STATE_READY && c.isPlaying && c.currentPosition > 0) {
                advanced = true
                break
            }
            Thread.sleep(400L)
        }
        val posA = ctrl().currentPosition
        Thread.sleep(600L)
        val posB = ctrl().currentPosition
        assertTrue("息屏后台应自然切到下一首并持续推进，实际 ${stateDiag()} posA=$posA posB=$posB", advanced && posB > posA)

        // 仍在后台经真实队列入口切单曲循环，并通过 A1 自定义命令通道更新 lookahead。
        setRepeatMode(RepeatMode.SINGLE)
        val activeGeneration = appOwner().playbackState.value.playbackGeneration
        sendCommand(
            FuoPlaybackService.ACTION_UPDATE_LOOKAHEAD,
            Bundle().apply {
                putString(
                    FuoPlaybackService.EXTRA_PLAN,
                    PlaybackPlan(activeGeneration, listOf(
                        PlaybackRequest(b), PlaybackRequest(c),
                    ), RepeatMode.SINGLE).toJson(),
                )
            },
        )
        assertTrue("后台切单曲循环须在 MediaController 生效", waitUntil(5_000L) {
            ctrl().repeatMode == Player.REPEAT_MODE_ONE
        })
        // 全部后台断言与 logcat 采集完成后再唤醒并拉前台截图，避免影响息屏后台判定。
        val logcat = shell("logcat -d -v brief")
        launchAppForeground()
        captureScreenshot("emulator-v4-after-bg")

        val pid = android.os.Process.myPid()
        // 应用进程/包名范围计数：SystemUI 的 SELinux HAL 探测异常属 AVD 系统噪声，
        // 单独记录 systemSecurityExceptionCount，不冒充应用自身后台异常。
        val appLog = logcat.lines().filter { "($pid)" in it || "org.feeluown.mobile" in it }
            .joinToString("\n")
        val fatal = Regex("FATAL EXCEPTION").findAll(logcat).count()
        val bgStartEx = Regex("BackgroundServiceStartNotAllowedException").findAll(appLog).count()
        val fgTimeout = Regex("ForegroundServiceDidNotStartInTimeException").findAll(appLog).count()
        val security = Regex("SecurityException").findAll(appLog).count()
        val systemSecurity = Regex("SecurityException").findAll(logcat).count()
        assertEquals("后台不得出现 FATAL EXCEPTION", 0, fatal)
        assertEquals("后台不得出现 BackgroundServiceStartNotAllowedException", 0, bgStartEx)
        assertEquals("后台不得出现 ForegroundServiceDidNotStartInTimeException", 0, fgTimeout)
        assertEquals("应用后台不得出现 SecurityException", 0, security)

        shell("input keyevent KEYCODE_WAKEUP")
        writeResult("v4_backgroundAndScreenOff_naturalAdvanceAndRepeatSwitchSurvive", JSONObject().apply {
            put("startAttempts", startAttempts)
            put("titleBefore", titleBefore)
            put("titleAfter", titleOf())
            put("positionBeforeCheckMs", posA)
            put("positionAfterCheckMs", posB)
            put("backgroundElapsedMs", SystemClock.elapsedRealtime() - bgStart)
            put("repeatModeAfter", ctrl().repeatMode)
            put("logcatFatalExceptionCount", fatal)
            put("logcatBackgroundStartNotAllowedCount", bgStartEx)
            put("logcatForegroundDidNotStartInTimeCount", fgTimeout)
            put("logcatSecurityExceptionCount", security)
            put("logcatSystemWideSecurityExceptionCount", systemSecurity)
            put("backgroundSamples", JSONArray(bgSamples.filterIndexed { i, _ -> i % 3 == 0 }))
            put("pass", true)
        })
    }
}
