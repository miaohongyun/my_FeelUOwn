package org.feeluown.mobile

import android.content.Context
import android.content.Intent
import android.media.MediaCodecList
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheWriter
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray

/**
 * 单曲循环映射到 ExoPlayer REPEAT_MODE_ONE，其余模式为 REPEAT_MODE_OFF（纯函数便于 JVM 单测）。
 * player.repeatMode 赋值点：onCreate 初始同步、playPlan 装载成功时、ACTION_SET_REPEAT_MODE 与 publishPlaybackState。
 */
internal fun targetExoRepeatMode(repeatMode: RepeatMode): Int =
    if (repeatMode == RepeatMode.SINGLE) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF

@OptIn(UnstableApi::class)
class FuoPlaybackService : MediaSessionService() {
    private var player: ExoPlayer? = null
    private var mediaSession: MediaSession? = null
    private var headphoneDisconnectMonitor: AndroidHeadphoneDisconnectMonitor? = null
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var settingsJob: Job? = null
    private var loadJob: Job? = null
    private val preparedItems = mutableMapOf<String, PreparedPlayback>()
    // K6.27-C1：后台预载结果注册表（key = queueEntryId:partIndex），就绪媒体源绝不进 ExoPlayer 时间线。
    private val preloadRegistry = PlaybackPreloadRegistry<PreparedPlayback>(
        urlExpired = { prepared -> isPreloadUrlExpired(prepared.payload.url) },
    )
    private var activePlayback: PreparedPlayback? = null
    private var activePlaybackHasReachedReady = false
    private var lastPlayerErrorKind: PlaybackErrorKind? = null
    private var lastPlayerErrorMessage: String? = null
    /** K6.28-A3：每首每 generation 最多一次的 HTTP 401/403 过期签名 URL 强制重解析标记。 */
    private val expiredUrlRefreshGate = ExpiredUrlRefreshGate()
    private var expiredRefreshJob: Job? = null
    private var lastKnownPositionMs: Long = 0L
    private val nextTrackRecovery = NextTrackRecoveryPolicy()
    @Volatile
    private var activeRepeatMode: RepeatMode = RepeatMode.QUEUE
    @Volatile
    private var fullWindowRequests: List<PlaybackRequest> = emptyList()
    private val preloadController: PreloadWindowController<PreparedPlayback> by lazy {
        PreloadWindowController(
            scope = serviceScope,
            resolveAndPrepare = { request -> resolvePlayback(request) },
            onReady = { token, request, prepared ->
                // K6.29-A3：先登记注册表再异步字节预热，避免 0~2s 预热阻塞预载可见性。
                val warmupWindow = fullWindowRequests.take(2)
                withContext(Dispatchers.Main.immediate) {
                    // K6.27-C1：预载成果只进本地注册表，绝不 addMediaSource 进 ExoPlayer 时间线。
                    // 时间线始终只有当前正在播的一个 MediaItem，由单轨调度统一消费已预载项。
                    if (preloadRegistry.onReady(token, activeGeneration, request, prepared)) {
                        AppLogger.i(
                            TAG,
                            "preloaded key=${preloadKeyOf(request)} trackId=${request.track.id} generation=$token",
                        )
                        publishPlaybackState()
                    }
                }
                // K6.28-A4：仅对预载窗口前 2 首做短预算字节预热（1MB / 2s），预热失败不否定预载成功。
                if (warmupWindow.any { it.queueEntryId == request.queueEntryId }) {
                    warmupPreloadBytes(prepared)
                }
            },
            onPreloadFailed = { token, request, kind ->
                // K6.27-C1：预载失败记入注册表，供 Owner 自动推进跳过，绝不污染当前首状态。
                val key = preloadKeyOf(request)
                serviceScope.launch {
                    withContext(Dispatchers.Main.immediate) {
                        if (preloadRegistry.onPreloadFailed(token, activeGeneration, request, kind)) {
                            publishPlaybackState()
                        }
                    }
                }
                AppLogger.w(TAG, "preload failed key=$key trackId=${request.track.id} kind=${kind.name}")
            },
            requestKeyOf = { request -> preloadKeyOf(request) },
        )
    }

    /**
     * K6.27-C1：预载表键——队列项 ID 与分段序号组合，保证同一 track 的多个分段互不覆盖。
     * 无 queueEntryId 的兜底请求退回 track.id，避免键碰撞。
     */
    private fun preloadKeyOf(request: PlaybackRequest): String = preloadRegistry.keyOf(request)

    /** K6.27-C1：缓存预载是否可被本次请求直接消费（起播位置、替换选择与排除集合均需匹配）。 */
    private fun isPreloadUsableFor(prepared: PreparedPlayback, request: PlaybackRequest): Boolean =
        !isPreloadUrlExpired(prepared.payload.url) &&
            isPreloadReusableForRequest(
                request = request,
                backendId = prepared.payload.backendId,
                upstreamKey = prepared.payload.upstreamKey,
                lineAttemptKey = prepared.payload.lineAttemptKey,
                isSmartReplacement = prepared.payload.isSmartReplacement,
                replacementId = prepared.payload.replacementId,
            )
    private var stopAfterCurrentTrack = false
    private var holdAtCurrentEnd = false
    private var colorOsTranslationAvailable = false
    // Playback resolution completes asynchronously. A disconnect (or pause command) must stop
    // its eventual play() call, not just pause the currently prepared ExoPlayer instance.
    private var pauseRequestedDuringLoad = false
    @Volatile
    private var activeGeneration: Long = 0L
    private var itemSerial: Long = 0L

    @OptIn(UnstableApi::class)
    override fun onCreate() {
        super.onCreate()
        val renderersFactory = DefaultRenderersFactory(this)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
            .setEnableDecoderFallback(true)
        // K6.28-A4：起播缓冲 600ms / 重缓冲 1000ms，配合预载 1MB 字节预热压缩自然切歌间隙。
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                10_000,
                30_000,
                600,
                1_000,
            )
            .build()
        val exoPlayer = ExoPlayer.Builder(this)
            .setRenderersFactory(renderersFactory)
            .setLoadControl(loadControl)
            .setAudioAttributes(MEDIA_AUDIO_ATTRIBUTES, DEFAULT_PAUSE_ON_OTHER_APP_PLAYBACK)
            .build()
            .also { player ->
                player.addAnalyticsListener(object : AnalyticsListener {
                    override fun onAudioInputFormatChanged(
                        eventTime: AnalyticsListener.EventTime,
                        format: Format,
                        decoderReuseEvaluation: DecoderReuseEvaluation?,
                    ) {
                        mutableAudioFormatInfo.value = format.toAudioFormatInfo()
                    }

                    override fun onAudioDecoderInitialized(
                        eventTime: AnalyticsListener.EventTime,
                        decoderName: String,
                        initializedTimestampMs: Long,
                        initializationDurationMs: Long,
                    ) {
                        mutableAudioDecoderInfo.value = AudioDecoderInfo(
                            type = decoderName.toAudioDecoderType(),
                            name = decoderName,
                        )
                    }
                })
                player.addListener(object : Player.Listener {
                    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                        val prepared = mediaItem?.mediaId?.let(preparedItems::get) ?: return
                        if (activePlayback?.mediaItem?.mediaId != prepared.mediaItem.mediaId) {
                            holdAtCurrentEnd = false
                        }
                        activePlayback = prepared
                        activePlaybackHasReachedReady = player.playbackState == Player.STATE_READY
                        updateColorOsTranslationAvailability(
                            toPlatformTimedLyrics(prepared.payload.lyrics)?.translationLyric != null,
                        )
                        enqueueRemainingParts(prepared)
                        applyStopAfterCurrentTrackGate()
                        publishPlaybackState()
                    }

                    override fun onPlaybackStateChanged(playbackState: Int) {
                        if (playbackState == Player.STATE_READY) {
                            activePlaybackHasReachedReady = true
                        }
                        // K6.26-A：Service 不自行跳歌或重解析，播完只幂等发布一次 Ended 交上层裁决。
                        publishPlaybackState()
                    }

                    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                        // 系统媒体控件/耳机恢复播放时同步清掉“加载期间暂停”标记，避免状态与真实播放器不一致。
                        if (playWhenReady) pauseRequestedDuringLoad = false
                        publishPlaybackState()
                    }

                    override fun onPlaybackSuppressionReasonChanged(playbackSuppressionReason: Int) {
                        publishPlaybackState()
                    }

                    override fun onIsPlayingChanged(isPlaying: Boolean) {
                        publishPlaybackState()
                    }

                    override fun onPositionDiscontinuity(
                        oldPosition: Player.PositionInfo,
                        newPosition: Player.PositionInfo,
                        reason: Int,
                    ) {
                        publishPlaybackState()
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        val item = player.currentMediaItem
                        AppLogger.e(
                            TAG,
                            "exo playback error trackId=${item?.mediaId.orEmpty()} " +
                                "source=${item?.mediaMetadata?.extras?.getString("source").orEmpty()} " +
                                "url=${item?.localConfiguration?.uri?.toString()?.summarizePlaybackUrl().orEmpty()} " +
                                "code=${error.errorCodeName} state=${player.playbackState}",
                            error,
                        )
                        // K6.24-E：结构化错误分类与失败线路标识统一由 publishPlaybackState 派生，
                        // 避免后续 publish 用旧字段覆盖 errorKind 或丢失失败线路 backendId。
                        val (kind, statusCode) = classifyPlaybackException(error)
                        lastPlayerErrorKind = kind
                        lastPlayerErrorMessage = playbackErrorMessage(error)
                        AppLogger.i(TAG, "exo playback error classified kind=${kind.name} httpStatus=$statusCode")
                        if (!triggerExpiredUrlRefresh(kind, statusCode ?: 0)) {
                            publishPlaybackState()
                        }
                    }
                })
            }
        exoPlayer.repeatMode = targetExoRepeatMode(activeRepeatMode)
        player = exoPlayer
        headphoneDisconnectMonitor = AndroidHeadphoneDisconnectMonitor(this, ::pauseOnHeadphoneDisconnect)
        settingsJob = (application as? FuoEvolveApplication)?.settingsRepository?.let { settingsRepository ->
            serviceScope.launch {
                settingsRepository.state.collect { settingsState ->
                    if (!settingsState.isLoaded) return@collect
                    withContext(Dispatchers.Main.immediate) {
                        player?.setAudioAttributes(
                            MEDIA_AUDIO_ATTRIBUTES,
                            settingsState.settings.pauseOnOtherAppPlayback,
                        )
                    }
                }
            }
        }
        val sessionPlayer = QueueCommandPlayer(exoPlayer)
        mediaSession = MediaSession.Builder(this, sessionPlayer)
            .setCallback(object : MediaSession.Callback {
                override fun onConnect(
                    session: MediaSession,
                    controller: MediaSession.ControllerInfo,
                ): MediaSession.ConnectionResult {
                    val sessionCommands = MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS
                        .buildUpon()
                        .add(COLOR_OS_TRANSLATION_COMMAND)
                        .addSessionCommands(CONTROL_SESSION_COMMANDS)
                        .build()
                    return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                        .setAvailableSessionCommands(sessionCommands)
                        .setAvailablePlayerCommands(sessionPlayer.getAvailableCommands())
                        .build()
                }

                override fun onCustomCommand(
                    session: MediaSession,
                    controller: MediaSession.ControllerInfo,
                    customCommand: SessionCommand,
                    args: Bundle,
                ): ListenableFuture<SessionResult> {
                    if (customCommand.customAction == COLOR_OS_TOGGLE_TRANSLATION_ACTION) {
                        // Bridge/SystemUI owns the visual translation toggle. The player only needs
                        // to keep this public action present in the platform PlaybackState.
                        return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                    }
                    if (CONTROL_SESSION_COMMANDS.any { it.customAction == customCommand.customAction }) {
                        // K6.28-A1：在 Service 主线程分发控制指令，立即返回成功，不把长 resolve 挂进 future。
                        android.os.Handler(android.os.Looper.getMainLooper()).post {
                            handleControlIntent(Intent().setAction(customCommand.customAction).putExtras(args))
                        }
                        return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                    }
                    return super.onCustomCommand(session, controller, customCommand, args)
                }

                override fun onMediaButtonEvent(
                    session: MediaSession,
                    controllerInfo: MediaSession.ControllerInfo,
                    intent: Intent,
                ): Boolean {
                    return handleMediaButtonEvent(intent)
                }
            })
            .setMediaButtonPreferences(mediaButtonPreferences(colorOsTranslationAvailable))
            .build()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? {
        return mediaSession
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        // K6.28-A1：仅保留系统/通知恢复入口，播放控制全部走 onCustomCommand（MediaController 通道）。
        return START_STICKY
    }

    /** K6.28-A1：MediaSession.Callback.onCustomCommand 的主线程分发入口，复用原控制逻辑与 generation 守卫。 */
    private fun handleControlIntent(intent: Intent?) {
        when (intent?.action) {
            ACTION_PLAY -> runCatching {
                val rawPlan = intent.getStringExtra(EXTRA_PLAN) ?: error("Missing playback plan")
                playPlan(rawPlan.toPlaybackPlan())
            }.onFailure { throwable ->
                AppLogger.e(TAG, "play plan failed", throwable)
                player?.stop()
                mutablePlaybackState.value = PlaybackState(
                    status = PlayerStatus.Error,
                    errorMessage = "播放计划无效，请重试",
                )
            }
            ACTION_PAUSE -> {
                pauseRequestedDuringLoad = true
                player?.pause()
                publishPendingLoadPause()
            }
            ACTION_RESUME -> {
                pauseRequestedDuringLoad = false
                if (activePlayback == null) {
                    val current = mutablePlaybackState.value
                    if (current.status == PlayerStatus.Paused && current.currentTrack != null) {
                        mutablePlaybackState.value = current.copy(status = PlayerStatus.Loading)
                    }
                } else {
                    player?.play()
                }
            }
            ACTION_SET_STOP_AFTER_CURRENT -> {
                val enabled = intent.getBooleanExtra(EXTRA_STOP_AFTER_CURRENT, false)
                val wasEnabled = stopAfterCurrentTrack
                if (enabled) {
                    holdAtCurrentEnd = false
                } else if (
                    wasEnabled &&
                    isAtCurrentPlaybackEnd() &&
                    isFinalPlaybackPart(activePlayback)
                ) {
                    holdAtCurrentEnd = true
                }
                stopAfterCurrentTrack = enabled
                applyStopAfterCurrentTrackGate()
                publishPlaybackState()
            }
            ACTION_SET_COLOROS_TRANSLATION_AVAILABLE -> {
                updateColorOsTranslationAvailability(
                    intent.getBooleanExtra(EXTRA_COLOROS_TRANSLATION_AVAILABLE, false),
                )
            }
            ACTION_UPDATE_LOOKAHEAD -> {
                runCatching {
                    val plan = (intent.getStringExtra(EXTRA_PLAN) ?: return@runCatching).toPlaybackPlan()
                    if (plan.generation == activeGeneration && shouldPreloadIntoTimeline(activeRepeatMode)) {
                        fullWindowRequests = plan.requests.drop(1)
                        preloadRegistry.registerWindow(plan.generation, plan.requests.drop(1))
                        preloadRegistry.retainWindow(plan)
                        // K6.27-C1：滚动更新窗口保留尝试次数与失败记录，只替换待预载队列。
                        val pending = plan.requests.drop(1).filterNot { request ->
                            preloadRegistry.peekUsable(request, ::isPreloadUsableFor)
                        }
                        preloadController.updateWindowPreservingStats(plan.generation, pending)
                        publishPlaybackState()
                    }
                }.onFailure { throwable -> AppLogger.w(TAG, "updateLookahead rejected: ${throwable.javaClass.simpleName}") }
            }
            ACTION_SET_REPEAT_MODE -> {
                val mode = runCatching {
                    RepeatMode.valueOf(intent.getStringExtra(EXTRA_REPEAT_MODE).orEmpty())
                }.getOrNull()
                if (mode != null) applyRepeatModeChange(mode)
            }
            ACTION_STOP -> {
                pauseRequestedDuringLoad = false
                stopAfterCurrentTrack = false
                holdAtCurrentEnd = false
                preloadController.stop()
                fullWindowRequests = emptyList()
                preloadRegistry.clear()
                updateColorOsTranslationAvailability(false)
                loadJob?.cancel()
                loadJob = null
                preparedItems.clear()
                activePlayback = null
                activePlaybackHasReachedReady = false
                // 让仍在收尾的旧加载协程失效，避免停止后又被异步解析结果重新播放。
                activeGeneration = Long.MIN_VALUE
                player?.stop()
                mutableAudioDecoderInfo.value = null
                mutableAudioFormatInfo.value = null
                mutablePlaybackState.value = PlaybackState()
                stopSelf()
            }
        }
    }

    /** The receiver runs on the service main thread, where all ExoPlayer and load-gate updates live. */
    private fun pauseOnHeadphoneDisconnect() {
        val status = mutablePlaybackState.value.status
        if (status != PlayerStatus.Playing && status != PlayerStatus.Loading) return
        if (activePlayback != null && player?.playWhenReady != true) return
        pauseRequestedDuringLoad = true
        player?.pause()
        publishPendingLoadPause()
        AppLogger.i(TAG, "headphones disconnected; paused playback generation=$activeGeneration")
    }

    private fun publishPendingLoadPause() {
        if (activePlayback != null) return
        val state = mutablePlaybackState.value
        if (state.status == PlayerStatus.Loading) {
            mutablePlaybackState.value = state.copy(status = PlayerStatus.Paused)
        }
    }

    private fun updateColorOsTranslationAvailability(available: Boolean) {
        if (colorOsTranslationAvailable == available) return
        colorOsTranslationAvailable = available
        mediaSession?.setMediaButtonPreferences(mediaButtonPreferences(available))
    }

    override fun onDestroy() {
        headphoneDisconnectMonitor?.close()
        headphoneDisconnectMonitor = null
        settingsJob?.cancel()
        settingsJob = null
        loadJob?.cancel()
        preloadController.stop()
        serviceScope.cancel()
        mediaSession?.run {
            player.release()
            release()
        }
        mediaSession = null
        player = null
        mutableAudioDecoderInfo.value = null
        mutableAudioFormatInfo.value = null
        mutablePlaybackState.value = PlaybackState()
        super.onDestroy()
    }

    private fun applyRepeatModeChange(mode: RepeatMode) {
        activeRepeatMode = mode
        player?.repeatMode = targetExoRepeatMode(mode)
        if (shouldPreloadIntoTimeline(mode)) {
            // K6.27-C1：切回列表循环只恢复窗口预载，保留尝试次数与失败记录，杜绝无源项无限重试。
            val window = fullWindowRequests.filterNot { request ->
                preloadRegistry.peekUsable(request, ::isPreloadUsableFor)
            }
            preloadRegistry.registerWindow(activeGeneration, window)
            preloadController.updateWindowPreservingStats(activeGeneration, window)
        } else {
            preloadController.clearWindowAndCancelInFlight()
            // 单 MediaItem 时间线本应只有当前 1 项；此处仅作防御性清理，不依赖它切换歌曲。
            val currentPlayer = player
            val currentIndex = currentPlayer?.currentMediaItemIndex ?: -1
            if (currentPlayer != null && currentIndex >= 0 && currentPlayer.mediaItemCount > currentIndex + 1) {
                currentPlayer.removeMediaItems(currentIndex + 1, currentPlayer.mediaItemCount)
            }
        }
        publishPlaybackState()
    }

    @OptIn(UnstableApi::class)
    private fun playPlan(plan: PlaybackPlan) {
        val first = plan.requests.firstOrNull() ?: error("Playback plan is empty")
        val firstKey = preloadKeyOf(first)
        loadJob?.cancel()
        // K6.27-C1：先接管同一项可能正在进行的后台预载 Deferred，再停掉旧窗口，避免重复请求上游。
        val sharedInFlight = if (first.startPositionMs <= 0L && !first.resolveOnlySelectedReplacement) {
            preloadController.takeInFlight(firstKey)
        } else {
            null
        }
        preloadController.stop()
        activeRepeatMode = plan.repeatMode
        fullWindowRequests = plan.requests.drop(1)
        nextTrackRecovery.resetOnManualPlay()
        preparedItems.clear()
        activePlayback = null
        activePlaybackHasReachedReady = false
        lastPlayerErrorKind = null
        lastPlayerErrorMessage = null
        // K6.29-A3：仅开启新播放会话（新 generation）才放行刷新门；同 generation 重入只清理旧代际记录，
        // 杜绝 401/403 在同一首上无限重解析。
        if (plan.generation != activeGeneration) {
            expiredUrlRefreshGate.reset()
        } else {
            expiredUrlRefreshGate.pruneForActiveGeneration(plan.generation)
        }
        expiredRefreshJob?.cancel()
        expiredRefreshJob = null
        lastKnownPositionMs = 0L
        holdAtCurrentEnd = false
        pauseRequestedDuringLoad = false
        activeGeneration = plan.generation
        player?.repeatMode = targetExoRepeatMode(activeRepeatMode)
        preloadRegistry.retainWindow(plan)
        // K6.27-C1：命中后台已就绪的预载直接消费，不再重新解析 URL；不匹配则丢弃并走正常解析。
        val cachedFirst = preloadRegistry.consume(first, ::isPreloadUsableFor)
        val preloadWindow = if (shouldPreloadIntoTimeline(activeRepeatMode)) {
            plan.requests.drop(1)
        } else {
            emptyList()
        }
        preloadRegistry.registerWindow(plan.generation, preloadWindow)
        // 已就绪且可用的窗口项不重复入队，避免 reset 后重复解析。
        val pendingPreloadWindow = preloadWindow.filterNot { request ->
            preloadRegistry.peekUsable(request, ::isPreloadUsableFor)
        }
        // K6.28-A2：重新入队的待预载项清掉旧失败标记，与控制器真实待重试队列保持一致。
        pendingPreloadWindow.forEach(preloadRegistry::clearFailedForRetry)
        preloadController.reset(
            token = plan.generation,
            requests = pendingPreloadWindow,
            autoStart = false,
        )
        updateColorOsTranslationAvailability(false)
        mutableAudioFormatInfo.value = null
        mutablePlaybackState.value = PlaybackState(
            status = PlayerStatus.Loading,
            currentTrack = first.track,
            durationMs = first.track.durationMs ?: 0L,
            lyrics = first.track.lyrics,
            playbackGeneration = plan.generation,
            playbackQueueEntryId = first.queueEntryId,
            playMode = if (activeRepeatMode == RepeatMode.SINGLE) PlayMode.SingleLoop else PlayMode.ListLoop,
            preloadReadyEntryIds = preloadRegistry.readyEntryIds(),
            preloadFailedEntryIds = preloadRegistry.failedEntryIds(),
            preloadSkippableEntryIds = preloadRegistry.skippablePreloadFailedEntryIds(),
        )
        loadJob = serviceScope.launch {
            var ownedInFlight: Deferred<PreparedPlayback>? = null
            try {
                val prepared = when {
                    cachedFirst != null -> cachedFirst
                    sharedInFlight != null -> {
                        ownedInFlight = sharedInFlight
                        val budgetMs = (first.resolveBudgetMs ?: PLAYBACK_RESOLVE_TIMEOUT_MS)
                            .coerceIn(1_000L, PLAYBACK_RESOLVE_TIMEOUT_MS)
                        val awaited = withTimeoutOrNull(budgetMs) { sharedInFlight.await() }
                        ownedInFlight = null
                        if (awaited != null && isPreloadUsableFor(awaited, first)) {
                            awaited
                        } else {
                            if (awaited == null) sharedInFlight.cancel()
                            resolvePlayback(first)
                        }
                    }
                    else -> resolvePlayback(first)
                }
                if (activeGeneration != plan.generation) return@launch
                withContext(Dispatchers.Main) {
                    if (activeGeneration != plan.generation) return@withContext
                    activePlayback = prepared
                    preparedItems[prepared.mediaItem.mediaId] = prepared
                    updateColorOsTranslationAvailability(
                        toPlatformTimedLyrics(prepared.payload.lyrics)?.translationLyric != null,
                    )
                    player?.run {
                        repeatMode = targetExoRepeatMode(activeRepeatMode)
                        applyStopAfterCurrentTrackGate()
                        setMediaSource(
                            prepared.mediaSource,
                            prepared.payload.startPositionMs?.takeIf { it > 0L } ?: C.TIME_UNSET,
                        )
                        prepare()
                        if (!pauseRequestedDuringLoad) play()
                    }
                    publishPlaybackState()
                    preloadController.start()
                }
            } catch (cancelled: CancellationException) {
                ownedInFlight?.cancel()
                throw cancelled
            } catch (throwable: Throwable) {
                if (activeGeneration != plan.generation) return@launch
                AppLogger.e(TAG, "resolve failed trackId=${first.track.id} generation=${plan.generation}", throwable)
                // K6.29-A3：与 onReady/onPreloadFailed 保持一致，状态发布统一切回 Main.immediate；
                // 预载注册表内部虽已加锁，但状态快照读写保持主线程单一入口，消除跨线程裸读写竞争。
                withContext(Dispatchers.Main.immediate) {
                    if (activeGeneration != plan.generation) return@withContext
                    // 解析失败 state 明确属于本次 first.track，线路 ID 为空绝不串上一首后端。
                    mutablePlaybackState.value = PlaybackState(
                        status = PlayerStatus.Error,
                        currentTrack = first.track,
                        playbackGeneration = plan.generation,
                        playbackQueueEntryId = first.queueEntryId,
                        playMode = if (activeRepeatMode == RepeatMode.SINGLE) PlayMode.SingleLoop else PlayMode.ListLoop,
                        errorMessage = nextTrackRecovery.userFacingResolveError(throwable),
                        errorKind = nextTrackRecovery.classifyResolveFailure(throwable),
                        errorBackendId = null,
                        errorUpstreamKey = null,
                        errorLineAttemptKey = null,
                        preloadReadyEntryIds = preloadRegistry.readyEntryIds(),
                        preloadFailedEntryIds = preloadRegistry.failedEntryIds(),
                        preloadSkippableEntryIds = preloadRegistry.skippablePreloadFailedEntryIds(),
                    )
                }
            }
        }
    }

    private fun enqueueRemainingParts(prepared: PreparedPlayback) {
        val currentPartIndex = prepared.payload.currentPartIndex
            .takeIf { it in prepared.payload.parts.indices }
            ?: prepared.request.requestedPartIndex?.takeIf { it in prepared.payload.parts.indices }
            ?: -1
        if (currentPartIndex < 0 || currentPartIndex >= prepared.payload.parts.lastIndex) return
        val parts = prepared.payload.parts.drop(currentPartIndex + 1).map { part ->
            prepared.request.copy(
                resolveTrack = part.toTrack(prepared.request.track),
                requestedPartIndex = prepared.payload.parts.indexOf(part),
            )
        }
        // K6.27-C1：后续分段只进预载队列预解析，不进 ExoPlayer 时间线；
        // 当前 part 播完由 Owner 统一发起下一 part 起播，Service 直接消费对应预载键。
        preloadRegistry.registerWindow(activeGeneration, parts)
        preloadController.enqueueFront(parts)
    }

    private suspend fun resolvePlayback(request: PlaybackRequest): PreparedPlayback {
        // K6.26-A：当前曲默认 8s，同曲换线时服从上层 20s episode 下发的剩余 resolveBudgetMs。
        val timeoutMs = (request.resolveBudgetMs ?: PLAYBACK_RESOLVE_TIMEOUT_MS)
            .coerceIn(1_000L, PLAYBACK_RESOLVE_TIMEOUT_MS)
        val payload = withTimeoutOrNull(timeoutMs) {
            resolvePlaybackPayload(request)
        } ?: throw PlaybackResolveTimeoutException("音频资源加载超时，请检查网络后重试")
        val parts = payload.parts
        val currentPartIndex = when {
            parts.isEmpty() -> -1
            payload.currentPartIndex in parts.indices -> payload.currentPartIndex
            request.requestedPartIndex?.let { it in parts.indices } == true -> request.requestedPartIndex ?: -1
            else -> -1
        }
        val isSmartReplacementPlayback = payload.isSmartReplacement || request.resolveOnlySelectedReplacement
        val track = request.track.copy(
            title = if (parts.isEmpty()) payload.title.ifBlank { request.track.title } else request.track.title,
            artists = payload.artists.ifBlank { request.track.artists },
            album = payload.album.ifBlank { request.track.album },
            source = if (isSmartReplacementPlayback) {
                payload.originalSource?.takeIf { it.isNotBlank() } ?: request.track.source
            } else {
                payload.source.ifBlank { request.track.source }
            },
            coverUrl = payload.coverUrl ?: request.track.coverUrl,
            durationMs = if (parts.isEmpty()) payload.durationMs ?: request.track.durationMs else request.track.durationMs,
            providerId = if (isSmartReplacementPlayback) {
                payload.originalId ?: request.track.providerId
            } else {
                request.track.providerId
            },
            providerName = if (isSmartReplacementPlayback) {
                payload.providerName ?: payload.replacementProviderName ?: request.track.providerName
            } else {
                payload.providerName ?: request.track.providerName
            },
            isSmartReplacement = isSmartReplacementPlayback,
            originalId = payload.originalId.takeIf { isSmartReplacementPlayback }
                ?: request.track.originalId.takeIf { isSmartReplacementPlayback },
            originalTitle = payload.originalTitle.takeIf { isSmartReplacementPlayback }
                ?: request.track.originalTitle.takeIf { isSmartReplacementPlayback },
            originalArtists = payload.originalArtists.takeIf { isSmartReplacementPlayback }
                ?: request.track.originalArtists.takeIf { isSmartReplacementPlayback },
            originalAlbum = payload.originalAlbum.takeIf { isSmartReplacementPlayback }
                ?: request.track.originalAlbum.takeIf { isSmartReplacementPlayback },
            originalSource = payload.originalSource.takeIf { isSmartReplacementPlayback }
                ?: request.track.originalSource.takeIf { isSmartReplacementPlayback },
            originalProviderName = payload.originalProviderName.takeIf { isSmartReplacementPlayback }
                ?: request.track.originalProviderName.takeIf { isSmartReplacementPlayback },
            originalCoverUrl = payload.originalCoverUrl.takeIf { isSmartReplacementPlayback }
                ?: request.track.originalCoverUrl.takeIf { isSmartReplacementPlayback },
            replacementId = payload.replacementId.takeIf { isSmartReplacementPlayback }
                ?: request.track.replacementId.takeIf { isSmartReplacementPlayback },
            replacementTitle = payload.replacementTitle.takeIf { isSmartReplacementPlayback }
                ?: request.track.replacementTitle.takeIf { isSmartReplacementPlayback },
            replacementArtists = payload.replacementArtists.takeIf { isSmartReplacementPlayback }
                ?: request.track.replacementArtists.takeIf { isSmartReplacementPlayback },
            replacementAlbum = payload.replacementAlbum.takeIf { isSmartReplacementPlayback }
                ?: request.track.replacementAlbum.takeIf { isSmartReplacementPlayback },
            replacementSource = payload.replacementSource.takeIf { isSmartReplacementPlayback }
                ?: request.track.replacementSource.takeIf { isSmartReplacementPlayback },
            replacementProviderName = payload.replacementProviderName.takeIf { isSmartReplacementPlayback }
                ?: request.track.replacementProviderName.takeIf { isSmartReplacementPlayback },
            replacementCoverUrl = payload.replacementCoverUrl.takeIf { isSmartReplacementPlayback }
                ?: request.track.replacementCoverUrl.takeIf { isSmartReplacementPlayback },
            replacementStrategy = payload.replacementStrategy.takeIf { isSmartReplacementPlayback }
                ?: request.track.replacementStrategy.takeIf { isSmartReplacementPlayback },
            replacementScore = payload.replacementScore.takeIf { isSmartReplacementPlayback }
                ?: request.track.replacementScore.takeIf { isSmartReplacementPlayback },
            isUnavailable = false,
        )
        val mediaItem = createMediaItem(track, payload, parts, currentPartIndex)
        return PreparedPlayback(
            request = request,
            track = track,
            payload = payload.copy(currentPartIndex = currentPartIndex),
            mediaItem = mediaItem,
            mediaSource = createMediaSource(mediaItem, payload.headers),
        )
    }

    private suspend fun resolvePlaybackPayload(request: PlaybackRequest): PlaybackPayload {
        val startPositionMs = request.startPositionMs.takeIf { it > 0L }
        return request.resolveTrack.localUri?.let { uri ->
            request.resolveTrack.toLocalPayload(uri).copy(startPositionMs = startPositionMs)
        }
            ?: if (request.resolveOnlySelectedReplacement) {
                (application as FuoEvolveApplication).providerRepository.resolveSelectedReplacement(
                    request.resolveTrack,
                    request.smartReplacementUseOriginalMetadata,
                    request.smartReplacementUseOriginalLyrics,
                    request.smartReplacementProviderIds,
                ).copy(startPositionMs = startPositionMs)
            } else {
                // K6.24-E：把线路排除集合与断点续播位置下发到聚合后端池与主播放端口。
                (application as FuoEvolveApplication).providerRepository.resolveExcluding(
                    request.resolveTrack,
                    request.unavailablePolicy,
                    request.smartReplacementProviderIds,
                    request.smartReplacementMinScore,
                    request.smartReplacementUseOriginalMetadata,
                    request.smartReplacementUseOriginalLyrics,
                    excludedBackendKeys = request.excludedBackendKeys,
                    excludedCandidateTrackIds = request.excludedCandidateTrackIds,
                    startPositionMs = request.startPositionMs,
                ).copy(startPositionMs = startPositionMs)
            }
    }

    private fun createMediaItem(
        track: MusicTrack,
        payload: PlaybackPayload,
        parts: List<PlaybackPart>,
        currentPartIndex: Int,
    ): MediaItem {
        val url = payload.url
        require(url.isNotBlank()) { "Playback URL is blank" }
        val platformLyrics = toPlatformTimedLyrics(payload.lyrics)
        val mediaSerial = ++itemSerial
        val extras = Bundle().apply {
            putString("source", track.source)
            putString("source_type", track.sourceType.name)
            putString("local_uri", track.localUri.orEmpty())
            putString("provider_id", track.providerId.orEmpty())
            putString("provider_name", track.providerName.orEmpty())
            putBoolean("smart_replacement", track.isSmartReplacement)
            putString("original_id", track.originalId.orEmpty())
            putString("original_title", track.originalTitle.orEmpty())
            putString("original_artists", track.originalArtists.orEmpty())
            putString("original_album", track.originalAlbum.orEmpty())
            putString("original_source", track.originalSource.orEmpty())
            putString("original_provider_name", track.originalProviderName.orEmpty())
            putString("original_cover_url", track.originalCoverUrl.orEmpty())
            putString("replacement_id", track.replacementId.orEmpty())
            putString("replacement_title", track.replacementTitle.orEmpty())
            putString("replacement_artists", track.replacementArtists.orEmpty())
            putString("replacement_album", track.replacementAlbum.orEmpty())
            putString("replacement_source", track.replacementSource.orEmpty())
            putString("replacement_provider_name", track.replacementProviderName.orEmpty())
            putString("replacement_cover_url", track.replacementCoverUrl.orEmpty())
            putString("replacement_strategy", track.replacementStrategy.orEmpty())
            putDouble("replacement_score", track.replacementScore ?: 0.0)
            putString("lyrics", payload.lyrics.orEmpty())
            putString("audio_quality", payload.audioQuality.orEmpty())
            putString("playback_parts", JSONArray().apply {
                parts.forEach { part -> put(org.json.JSONObject().put("id", part.id).put("title", part.title).put("duration_ms", part.durationMs)) }
            }.toString())
            putInt("current_part_index", currentPartIndex)
            putLong("playback_generation", activeGeneration)
            putLong("coloros_session_generation", mediaSerial)
        }
        val metadata = MediaMetadata.Builder()
            .setTitle(track.title)
            .setArtist(track.artists)
            .setAlbumTitle(track.album)
            .setArtworkUri(track.coverUrl?.let(Uri::parse))
            .setExtras(extras)
            .build()
        val metadataWithLyrics = platformLyrics?.let { lyrics ->
            val lyricInfo = buildColorOsLyricInfo(
                packageName = packageName,
                track = track,
                lyrics = lyrics,
                generation = mediaSerial,
            )
            metadata.buildUpon()
                .setExtras(Bundle(extras).apply { putString(COLOR_OS_LYRIC_INFO_KEY, lyricInfo) })
                .build()
        }
        val selectedMetadata = if (metadataWithLyrics == null || isColorOsMetadataWithinLimit(metadataWithLyrics)) {
            metadataWithLyrics ?: metadata
        } else {
            AppLogger.w(TAG, "initial ColorOS metadata too large; skipped trackId=${track.id}")
            metadata
        }
        return MediaItem.Builder()
            .setMediaId("$activeGeneration:$mediaSerial:${track.id}")
            .setUri(url)
            // K6.25-C：稳定缓存键，不含自增 lineAttemptKey 与签名 query；lineAttemptKey 仅用于回调归属。
            .setCustomCacheKey(mediaCacheKey(track.id, payload.backendId, url))
            .setMediaMetadata(selectedMetadata)
            .build()
    }

    private fun createMediaSource(mediaItem: MediaItem, headers: Map<String, String>): MediaSource {
        val url = mediaItem.localConfiguration?.uri?.toString().orEmpty()
        AppLogger.i(
            TAG,
            "play source trackId=${mediaItem.mediaId} " +
                "source=${mediaItem.mediaMetadata.extras?.getString("source").orEmpty()} url=${mediaItem.localConfiguration?.uri.toString().summarizePlaybackUrl()} " +
                "headerKeys=${headers.keys.joinToString(prefix = "[", postfix = "]")}",
        )
        // K6.24-E：传给播放器/音频 CDN 的请求头只保留 Referer 与 User-Agent，
        // 绝不把 Cookie/Authorization 等凭据下发到第三方 CDN；connect 8s / read 10s 快速暴露死链。
        val safeCdnHeaders = sanitizeCdnHeadersForPlayer(headers)
        val httpFactory = DefaultHttpDataSource.Factory()
            .setDefaultRequestProperties(safeCdnHeaders)
            .setConnectTimeoutMs(8_000)
            .setReadTimeoutMs(10_000)
            // K6.10：Internet Archive 地址已在受控网络层固定最终地址，禁止播放器再做跨协议降级跳转。
            .setAllowCrossProtocolRedirects(false)
        val upstreamFactory = DefaultDataSource.Factory(this, httpFactory)
        val sourceFactory = if (url.isRemoteUrl()) {
            CacheDataSource.Factory()
                .setCache(AndroidResourceCache.audioCache(this))
                .setUpstreamDataSourceFactory(upstreamFactory)
        } else {
            upstreamFactory
        }
        return if (isHlsPlaybackUrl(url)) {
            HlsMediaSource.Factory(sourceFactory).createMediaSource(mediaItem)
        } else {
            ProgressiveMediaSource.Factory(sourceFactory).createMediaSource(mediaItem)
        }
    }

    /**
     * K6.28-A3：播放期 HTTP 401/403 先强制重解析一次再报 Error，避免预载 URL 过期导致误跳歌。
     *
     * 每首每 generation 最多 1 次；排除刚 403 的 backendId，保留当前播放 position。
     * 返回 true 表示已进入异步刷新流程（状态暂转 Loading），由刷新协程最终发布结果。
     */
    private fun triggerExpiredUrlRefresh(kind: PlaybackErrorKind, statusCode: Int): Boolean {
        val prepared = activePlayback
        if (prepared == null || player == null) return false
        if (!expiredUrlRefreshGate.shouldRefresh(activeGeneration, kind, statusCode)) return false
        val generation = activeGeneration
        val positionMs = player?.currentPosition?.coerceAtLeast(0L) ?: lastKnownPositionMs
        val failedBackendId = prepared.payload.backendId
        val excluded = buildSet {
            addAll(prepared.request.excludedBackendKeys)
            if (!failedBackendId.isNullOrBlank()) add(failedBackendId)
        }
        val refreshedRequest = prepared.request.copy(
            excludedBackendKeys = excluded,
            startPositionMs = 0L,
        )
        lastPlayerErrorKind = null
        lastPlayerErrorMessage = null
        mutablePlaybackState.value = mutablePlaybackState.value.copy(
            status = PlayerStatus.Loading,
            errorMessage = null,
            errorKind = null,
            errorBackendId = null,
            errorUpstreamKey = null,
            errorLineAttemptKey = null,
        )
        AppLogger.i(
            TAG,
            "expired url refresh generation=$generation trackId=${prepared.track.id} " +
                "status=$statusCode excludedBackend=$failedBackendId position=$positionMs",
        )
        expiredRefreshJob?.cancel()
        expiredRefreshJob = serviceScope.launch {
            try {
                val refreshed = resolvePlayback(refreshedRequest)
                withContext(Dispatchers.Main.immediate) {
                    if (activeGeneration != generation) return@withContext
                    preloadRegistry.clearFailedForRetry(prepared.request)
                    activePlayback = refreshed
                    preparedItems[refreshed.mediaItem.mediaId] = refreshed
                    player?.run {
                        setMediaSource(
                            refreshed.mediaSource,
                            positionMs.takeIf { it > 0L } ?: C.TIME_UNSET,
                        )
                        prepare()
                        if (!pauseRequestedDuringLoad) play()
                    }
                    publishPlaybackState()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (throwable: Throwable) {
                AppLogger.w(TAG, "expired url refresh failed: ${throwable.javaClass.simpleName}")
                withContext(Dispatchers.Main.immediate) {
                    if (activeGeneration != generation) return@withContext
                    lastPlayerErrorKind = kind
                    lastPlayerErrorMessage = throwable.message?.take(120) ?: "音频资源暂时无法访问，请稍后重试"
                    publishPlaybackState()
                }
            }
        }
        return true
    }

    /**
     * K6.28-A4：把预载曲目前 1MB（或 2s 预算内）音频头预热进 ExoPlayer Cache，
     * 与 [createMediaItem] 使用同一 [mediaCacheKey]，下一首起播直接命中本地缓冲。
     * 只带清洗后的 CDN 头，不新增跨域 Cookie/Authorization 透传。
     */
    private suspend fun warmupPreloadBytes(prepared: PreparedPlayback) {
        val url = prepared.payload.url
        if (!url.isRemoteUrl() || isHlsPlaybackUrl(url)) return
        val cache = AndroidResourceCache.audioCache(this)
        val key = mediaCacheKey(prepared.track.id, prepared.payload.backendId, url)
        val dataSpec = DataSpec.Builder()
            .setUri(url)
            .setKey(key)
            .setPosition(0L)
            .setLength(PRELOAD_WARMUP_BYTES)
            .build()
        val upstreamFactory = DefaultHttpDataSource.Factory()
            .setConnectTimeoutMs(8_000)
            .setReadTimeoutMs(10_000)
            .setAllowCrossProtocolRedirects(false)
            .setDefaultRequestProperties(sanitizeCdnHeadersForPlayer(prepared.payload.headers))
        // K6.28-A4：CacheWriter 需要包装了同一 Cache 与清洗头 upstream 的 CacheDataSource；
        // DataSpec.key 已设 mediaCacheKey，默认 CacheKeyFactory 直接复用该 key，起播命中同一缓存条目。
        withTimeoutOrNull(PRELOAD_WARMUP_TIMEOUT_MS) {
            // K6.29-A3：CacheWriter.cache() 是阻塞 IO，普通协程取消不会打断阻塞中的读；
            // 必须用 runInterruptible 包裹，2s 预算超时或任务取消时通过线程中断真正终止底层读取。
            try {
                runInterruptible(Dispatchers.IO) {
                    val cacheDataSource = CacheDataSource.Factory()
                        .setCache(cache)
                        .setUpstreamDataSourceFactory(upstreamFactory)
                        .createDataSource()
                    try {
                        CacheWriter(cacheDataSource, dataSpec, ByteArray(64 * 1024), null).cache()
                    } finally {
                        runCatching { cacheDataSource.close() }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // 预热失败不否定预载成功，只少命中缓存。
            }
        }
    }

    private fun publishPlaybackState() {
        val currentPlayer = player ?: return
        val prepared = activePlayback
        if (prepared == null) {
            // K6.25-C：无活动曲目时收到 Ended/idle 也发布清晰 Ended 态，不静默 return 留死状态。
            val current = mutablePlaybackState.value
            val ended = currentPlayer.playbackState == Player.STATE_ENDED &&
                current.status != PlayerStatus.Idle
            val next = current.copy(
                status = if (ended) PlayerStatus.Ended else current.status,
                preloadReadyEntryIds = preloadRegistry.readyEntryIds(),
                preloadFailedEntryIds = preloadRegistry.failedEntryIds(),
                preloadSkippableEntryIds = preloadRegistry.skippablePreloadFailedEntryIds(),
            )
            if (next != current) mutablePlaybackState.value = next
            return
        }
        val shouldHold = shouldHoldAtCurrentEnd()
        val heldAtEnd = shouldHold && isAtCurrentPlaybackEnd()
        val currentPositionMs = currentPlayer.currentPosition.coerceAtLeast(0L)
        val playerError = currentPlayer.playerError
        val status = when {
            playerError != null || lastPlayerErrorKind != null -> PlayerStatus.Error
            currentPlayer.playbackState == Player.STATE_ENDED || heldAtEnd -> PlayerStatus.Ended
            currentPlayer.isPlaying -> PlayerStatus.Playing
            pauseRequestedDuringLoad && !currentPlayer.playWhenReady -> PlayerStatus.Paused
            currentPlayer.playbackState == Player.STATE_BUFFERING &&
                currentPlayer.playWhenReady &&
                currentPlayer.playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_NONE -> PlayerStatus.Loading
            currentPlayer.playbackState == Player.STATE_READY -> PlayerStatus.Paused
            currentPlayer.playbackState == Player.STATE_BUFFERING && activePlaybackHasReachedReady -> PlayerStatus.Paused
            currentPlayer.playbackState == Player.STATE_BUFFERING -> PlayerStatus.Loading
            else -> PlayerStatus.Idle
        }
        if (status != PlayerStatus.Error) lastKnownPositionMs = currentPositionMs
        val isError = status == PlayerStatus.Error
        val repeatMode = activeRepeatMode
        if (currentPlayer.repeatMode != targetExoRepeatMode(repeatMode)) {
            currentPlayer.repeatMode = targetExoRepeatMode(repeatMode)
        }
        val preloadReadyIds = preloadRegistry.readyEntryIds()
        val preloadFailedIds = preloadRegistry.failedEntryIds()
        mutablePlaybackState.value = PlaybackState(
            status = status,
            currentTrack = prepared.track,
            positionMs = if (isError) maxOf(currentPositionMs, lastKnownPositionMs) else currentPositionMs,
            durationMs = currentPlayer.duration.takeIf { it > 0L } ?: prepared.payload.durationMs ?: 0L,
            bufferedMs = currentPlayer.bufferedPosition.coerceAtLeast(0L),
            playMode = if (repeatMode == RepeatMode.SINGLE) PlayMode.SingleLoop else PlayMode.ListLoop,
            lyrics = prepared.payload.lyrics,
            audioQuality = prepared.payload.audioQuality,
            playbackParts = prepared.payload.parts,
            currentPartIndex = prepared.payload.currentPartIndex,
            playbackGeneration = activeGeneration,
            playbackQueueEntryId = prepared.request.queueEntryId,
            errorMessage = lastPlayerErrorMessage,
            // K6.25-C：仅 Error 时写错误线路字段，非 Error 一律置 null，避免陈旧错误归属误导换线。
            errorKind = if (isError) lastPlayerErrorKind else null,
            errorBackendId = if (isError) prepared.payload.backendId else null,
            errorUpstreamKey = if (isError) prepared.payload.upstreamKey else null,
            errorLineAttemptKey = if (isError) prepared.payload.lineAttemptKey else null,
            activeLineAttemptKey = prepared.payload.lineAttemptKey,
            activeBackendId = prepared.payload.backendId,
            endedQueueEntryId = if (status == PlayerStatus.Ended) prepared.request.queueEntryId else null,
            preloadReadyEntryIds = preloadReadyIds,
            preloadFailedEntryIds = preloadFailedIds,
            preloadSkippableEntryIds = preloadRegistry.skippablePreloadFailedEntryIds(),
        )
    }

    private fun applyStopAfterCurrentTrackGate() {
        player?.setPauseAtEndOfMediaItems(
            stopAfterCurrentTrack && isFinalPlaybackPart(activePlayback),
        )
    }

    private fun shouldHoldAtCurrentEnd(): Boolean =
        holdAtCurrentEnd || (stopAfterCurrentTrack && isFinalPlaybackPart(activePlayback))

    private fun isAtCurrentPlaybackEnd(): Boolean {
        val currentPlayer = player ?: return false
        if (currentPlayer.playbackState == Player.STATE_ENDED) return true
        val duration = currentPlayer.duration
        return duration > 0L && currentPlayer.currentPosition >= duration
    }

    private fun isFinalPlaybackPart(prepared: PreparedPlayback?): Boolean {
        val payload = prepared?.payload ?: return false
        if (payload.parts.isEmpty()) return true
        val partIndex = payload.currentPartIndex
        return partIndex !in payload.parts.indices || partIndex >= payload.parts.lastIndex
    }

    private fun PlaybackPart.toTrack(parent: MusicTrack): MusicTrack = parent.copy(
        id = id,
        title = title.ifBlank { parent.title },
        durationMs = durationMs ?: parent.durationMs,
        providerId = id,
    )

    private fun MusicTrack.toLocalPayload(uri: String): PlaybackPayload = PlaybackPayload(
        url = uri,
        title = title,
        artists = artists,
        album = album,
        source = source,
        coverUrl = coverUrl,
        durationMs = durationMs,
        lyrics = lyrics,
        audioQuality = LocalPlaybackQuality.label(quality),
        qualityProfile = LocalPlaybackQuality.profile(quality),
        providerName = providerName,
        isSmartReplacement = isSmartReplacement,
        originalId = originalId,
        originalTitle = originalTitle,
        originalArtists = originalArtists,
        originalAlbum = originalAlbum,
        originalSource = originalSource,
        originalProviderName = originalProviderName,
        originalCoverUrl = originalCoverUrl,
        replacementId = replacementId,
        replacementTitle = replacementTitle,
        replacementArtists = replacementArtists,
        replacementAlbum = replacementAlbum,
        replacementSource = replacementSource,
        replacementProviderName = replacementProviderName,
        replacementCoverUrl = replacementCoverUrl,
        replacementStrategy = replacementStrategy,
        replacementScore = replacementScore,
    )

    private fun playbackErrorMessage(error: PlaybackException): String {
        val code = error.errorCodeName
        return when {
            code.contains("TIMEOUT", ignoreCase = true) -> "音频加载超时，请稍后重试"
            code.contains("NETWORK", ignoreCase = true) || code.contains("IO", ignoreCase = true) ->
                "网络连接失败，请检查网络后重试"
            code.contains("HTTP", ignoreCase = true) -> "音频资源暂时无法访问，请稍后重试"
            code.contains("DECOD", ignoreCase = true) || code.contains("PARSING", ignoreCase = true) ->
                "音频格式暂时无法播放"
            else -> "播放失败，请稍后重试"
        }
    }

    /** 普通用户可见的播放错误，不暴露异常类名、内部路径或 URL。 */
    private fun userFacingPlaybackMessage(throwable: Throwable): String {
        var current: Throwable? = throwable
        while (current != null) {
            val message = current.message.orEmpty()
            if (message.contains("超时", ignoreCase = true) || message.contains("timeout", ignoreCase = true)) {
                return "音频加载超时，请检查网络后重试"
            }
            if (
                message.contains("media not found", ignoreCase = true) ||
                message.contains("MediaNotFound", ignoreCase = true) ||
                message.contains("候选全部失败") ||
                message.contains("没有可播放的来源") ||
                message.contains("unavailable", ignoreCase = true)
            ) {
                return "当前歌曲暂时没有可播放的来源"
            }
            current = current.cause
        }
        return "音频资源加载失败，请稍后重试"
    }

    private data class PreparedPlayback(
        val request: PlaybackRequest,
        val track: MusicTrack,
        val payload: PlaybackPayload,
        val mediaItem: MediaItem,
        val mediaSource: MediaSource,
    )

    private fun String.isRemoteUrl(): Boolean {
        val scheme = Uri.parse(this).scheme
        return scheme == "http" || scheme == "https"
    }

    private fun String.toAudioDecoderType(): AudioDecoderType {
        val codecInfo = MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos
            .firstOrNull { it.name.equals(this, ignoreCase = true) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && codecInfo != null) {
            return if (codecInfo.isHardwareAccelerated) {
                AudioDecoderType.Hardware
            } else {
                AudioDecoderType.Software
            }
        }
        return if (
            startsWith("ffmpeg", ignoreCase = true) ||
            startsWith("omx.google.", ignoreCase = true) ||
            startsWith("c2.android.", ignoreCase = true)
        ) {
            AudioDecoderType.Software
        } else {
            AudioDecoderType.Hardware
        }
    }

    private fun Format.toAudioFormatInfo(): AudioFormatInfo {
        val average = averageBitrate.takeIf { it > 0 }?.toLong()
        val peak = peakBitrate.takeIf { it > 0 }?.toLong()
        return AudioFormatInfo(
            format = sampleMimeType ?: containerMimeType,
            codec = codecs,
            averageBitrate = average,
            peakBitrate = peak,
            // Media3 reports decoder output parameters. Sample rate and channel count are
            // authoritative; bit depth is not exposed reliably, so it stays null instead of
            // being guessed from the PCM encoding.
            sampleRateHz = sampleRate.takeIf { it > 0 },
            channelCount = channelCount.takeIf { it > 0 },
        )
    }

    private fun String.summarizePlaybackUrl(): String {
        val uri = runCatching { Uri.parse(this) }.getOrNull() ?: return "<invalid>"
        val scheme = uri.scheme.orEmpty()
        val host = uri.host.orEmpty()
        val path = uri.path.orEmpty()
        return if (host.isBlank()) {
            "$scheme:$path"
        } else {
            "$scheme://$host$path"
        }
    }

    @OptIn(UnstableApi::class)
    private class QueueCommandPlayer(player: Player) : ForwardingPlayer(player) {
        override fun getAvailableCommands(): Player.Commands {
            return queuePlayerCommands(super.getAvailableCommands())
        }

        override fun isCommandAvailable(command: Int): Boolean {
            return command in forcedPlayerCommands || super.isCommandAvailable(command)
        }

        @Suppress("DEPRECATION")
        @Deprecated("Deprecated in Java")
        override fun next() {
            transportControls?.next()
        }

        override fun seekToNext() {
            transportControls?.next()
        }

        override fun seekToNextMediaItem() {
            transportControls?.next()
        }

        override fun seekToPrevious() {
            transportControls?.previous()
        }

        override fun seekToPreviousMediaItem() {
            transportControls?.previous()
        }
    }

    companion object {
        internal const val ACTION_PLAY = "org.feeluown.mobile.action.PLAY"
        internal const val ACTION_PAUSE = "org.feeluown.mobile.action.PAUSE"
        internal const val ACTION_RESUME = "org.feeluown.mobile.action.RESUME"
        internal const val ACTION_SET_STOP_AFTER_CURRENT = "org.feeluown.mobile.action.SET_STOP_AFTER_CURRENT"
        internal const val ACTION_SET_COLOROS_TRANSLATION_AVAILABLE =
            "org.feeluown.mobile.action.SET_COLOROS_TRANSLATION_AVAILABLE"
        internal const val ACTION_STOP = "org.feeluown.mobile.action.STOP"
        internal const val ACTION_UPDATE_LOOKAHEAD = "org.feeluown.mobile.action.UPDATE_LOOKAHEAD"
        internal const val ACTION_SET_REPEAT_MODE = "org.feeluown.mobile.action.SET_REPEAT_MODE"
        internal const val EXTRA_PLAN = "plan"
        internal const val EXTRA_REPEAT_MODE = "repeat_mode"
        internal const val EXTRA_STOP_AFTER_CURRENT = "stop_after_current"
        internal const val EXTRA_COLOROS_TRANSLATION_AVAILABLE = "coloros_translation_available"
        /** K6.26-A：单次当前曲解析默认预算 8s（同曲换线可经 resolveBudgetMs 收紧，不超过该上限）。 */
        internal const val PLAYBACK_RESOLVE_TIMEOUT_MS = 8_000L
        /** K6.28-A4：预载字节预热上限与超时，失败不否定预载成功。 */
        internal const val PRELOAD_WARMUP_BYTES: Long = 1_048_576L
        internal const val PRELOAD_WARMUP_TIMEOUT_MS: Long = 2_000L
        private const val TAG = "FuoPlaybackService"
        private val COLOR_OS_TRANSLATION_COMMAND = SessionCommand(
            COLOR_OS_TOGGLE_TRANSLATION_ACTION,
            Bundle.EMPTY,
        )
        /**
         * K6.28-A1：所有播放控制统一走 MediaController.sendCustomCommand 的 Session Command 通道，
         * 不再依赖后台裸 startService（Android 8+ 后台启动限制会导致锁屏/后台切歌失败）。
         */
        internal val CONTROL_SESSION_COMMANDS: List<SessionCommand> = listOf(
            ACTION_PLAY,
            ACTION_PAUSE,
            ACTION_RESUME,
            ACTION_SET_STOP_AFTER_CURRENT,
            ACTION_SET_COLOROS_TRANSLATION_AVAILABLE,
            ACTION_STOP,
            ACTION_UPDATE_LOOKAHEAD,
            ACTION_SET_REPEAT_MODE,
        ).map { SessionCommand(it, Bundle.EMPTY) }
        private val MEDIA_AUDIO_ATTRIBUTES = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()
        private val queueNavigationCommands = setOf(
            Player.COMMAND_SEEK_TO_PREVIOUS,
            Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
            Player.COMMAND_SEEK_TO_NEXT,
            Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
        )
        private val seekCommands = setOf(
            Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
            Player.COMMAND_SEEK_BACK,
            Player.COMMAND_SEEK_FORWARD,
        )
        private val forcedPlayerCommands = queueNavigationCommands + seekCommands

        @Volatile
        var transportControls: TransportControls? = null

        private val mutableAudioDecoderInfo = MutableStateFlow<AudioDecoderInfo?>(null)
        val audioDecoderInfo: StateFlow<AudioDecoderInfo?> = mutableAudioDecoderInfo.asStateFlow()

        private val mutableAudioFormatInfo = MutableStateFlow<AudioFormatInfo?>(null)
        val audioFormatInfo: StateFlow<AudioFormatInfo?> = mutableAudioFormatInfo.asStateFlow()

        private val mutablePlaybackState = MutableStateFlow(PlaybackState())
        val playbackState: StateFlow<PlaybackState> = mutablePlaybackState.asStateFlow()

        @OptIn(UnstableApi::class)
        private fun mediaButtonPreferences(includeTranslation: Boolean): List<CommandButton> = buildList {
            if (includeTranslation) {
                add(
                    CommandButton.Builder(CommandButton.ICON_CLOSED_CAPTIONS)
                        .setSessionCommand(COLOR_OS_TRANSLATION_COMMAND)
                        .setDisplayName("翻译")
                        .build(),
                )
            }
            add(
                CommandButton.Builder(CommandButton.ICON_PREVIOUS)
                    .setPlayerCommand(Player.COMMAND_SEEK_TO_PREVIOUS)
                    .setDisplayName("上一首")
                    .setSlots(CommandButton.SLOT_BACK)
                    .build(),
            )
            add(
                CommandButton.Builder(CommandButton.ICON_NEXT)
                    .setPlayerCommand(Player.COMMAND_SEEK_TO_NEXT)
                    .setDisplayName("下一首")
                    .setSlots(CommandButton.SLOT_FORWARD)
                    .build(),
            )
        }

        @OptIn(UnstableApi::class)
        @Suppress("WrongConstant")
        private fun queuePlayerCommands(commands: Player.Commands): Player.Commands {
            return Player.Commands.Builder()
                .addAll(commands)
                .addAll(*forcedPlayerCommands.toIntArray())
                .build()
        }

        @Suppress("DEPRECATION")
        private fun handleMediaButtonEvent(intent: Intent): Boolean {
            if (intent.action != Intent.ACTION_MEDIA_BUTTON) return false
            val event = intent.getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT) ?: return false
            return when (event.keyCode) {
                KeyEvent.KEYCODE_MEDIA_NEXT -> {
                    if (event.action == KeyEvent.ACTION_DOWN) {
                        transportControls?.next()
                    }
                    true
                }
                KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                    if (event.action == KeyEvent.ACTION_DOWN) {
                        transportControls?.previous()
                    }
                    true
                }
                else -> false
            }
        }
    }

    interface TransportControls {
        fun toggle()
        fun play()
        fun pause()
        fun previous()
        fun next()
    }
}
