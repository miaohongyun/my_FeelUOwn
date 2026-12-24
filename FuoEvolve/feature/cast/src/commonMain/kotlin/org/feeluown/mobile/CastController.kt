package org.feeluown.mobile

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Drives a DLNA renderer.
 *
 * The controller owns the conversation, not the transport: discovery, the SOAP calls and the
 * local proxy stream are separate ports so the app can plug in the platform implementations.
 *
 * A renderer only knows the single URI it was handed, so two things keep a queue playing:
 * [castTo]/[castTrack] push whatever the local player moved on to, and the renderer watch below
 * pushes the next track when the device reports it ran out — which is the only signal available
 * when the phone itself is paused.
 */
class DefaultCastController(
    private val discovery: CastDiscoveryPort,
    private val transport: CastTransportPort,
    private val stream: CastStreamPort,
    private val source: CastSourcePort,
    private val scope: CoroutineScope,
    /**
     * Wakes the renderer watch up. Defaults to "never", which leaves the controller purely
     * player-driven; the app passes [castPollTicker] so a finished track always moves the queue on.
     */
    private val ticker: Flow<Unit> = emptyFlow(),
    /** 单曲因异常停止时允许的最大自动重推次数（重推当前曲而非切下一首）。 */
    private val maxAutoRetries: Int = DEFAULT_MAX_AUTO_RETRIES,
    /** 连续多少次轮询渲染器状态失败判定为设备已断开。 */
    private val maxPollFailures: Int = DEFAULT_MAX_POLL_FAILURES,
) : CastControllerPort {

    private val mutableState = MutableStateFlow(CastState())
    override val state: StateFlow<CastState> = mutableState.asStateFlow()

    /** The proxy URL that is currently live, so it can be revoked when the track changes. */
    private var publishedUrl: String? = null

    /** The device and track that were pushed last, so the same pair is never pushed twice. */
    private var pushedKey: String? = null

    /** The track the renderer is holding, used to tell "renderer finished" from "phone moved on". */
    private var pushedTrackId: String? = null

    /** True once the renderer has been seen playing the pushed track, so a stray STOPPED is ignored. */
    private var rendererStarted = false

    /** The last position the renderer reported, so a frozen position at the end is visible. */
    private var lastObservedPositionMs: Long? = null

    /** Guards against two end-of-track signals arriving for the same URI. */
    private var advancing = false

    /** True when the user paused the renderer, so a later track does not silently resume it. */
    private var remotePaused = false

    /** 当前已推送给渲染器的曲目，用于失败重推同一首。 */
    private var pushedTrack: MusicTrack? = null

    /** 当前曲目已经自动重推的次数。 */
    private var autoRetryCount = 0

    /** 当前 STOPPED 片段是否已经处理过，避免轮询重复触发。 */
    private var lastStoppedHandled = false

    /** 重推耗尽后停止一切自动动作，直到下一次显式推送或停止投屏。 */
    private var recoveryExhausted = false

    /** 连续轮询快照失败的次数。 */
    private var consecutivePollFailures = 0

    /** 是否由用户主动调用了停止。 */
    private var userStopRequested = false

    private var watchJob: Job? = null
    private var watchedDeviceId: String? = null

    /** Serialises pushes: the queue follower and the renderer watch can fire at the same time. */
    private val pushMutex = Mutex()

    override fun discover() {
        scope.launch {
            mutableState.update {
                it.copy(
                    discovering = true,
                    status = if (it.activeDevice != null) CastStatus.Casting else CastStatus.Discovering,
                    stage = if (it.activeDevice != null) it.stage else CastStage.SearchingDevices,
                    errorMessage = null,
                    error = null,
                )
            }
            val devices = try {
                discovery.discover()
            } catch (error: Exception) {
                fail(
                    CastErrorMapper.fromException(
                        error,
                        context = CastErrorContext.Discovery,
                    ),
                    discovering = false,
                )
                return@launch
            }
            mutableState.update {
                it.copy(
                    devices = devices,
                    discovering = false,
                    status = if (it.activeDevice != null) CastStatus.Casting else CastStatus.Idle,
                    stage = when {
                        it.activeDevice != null -> it.stage
                        devices.isNotEmpty() -> CastStage.DeviceFound
                        else -> CastStage.Idle
                    },
                )
            }
            probeCapabilities(devices)
        }
    }

    /**
     * Asks every discovered renderer which formats it accepts.
     *
     * The answer is what decides whether a lyric video can be pushed to a device, so it is
     * fetched as soon as the list is known instead of on the first cast. Probes run one coroutine
     * per device and every failure is silent: a renderer without ConnectionManager simply keeps
     * the audio-only behaviour.
     */
    private fun probeCapabilities(devices: List<CastDevice>) {
        devices.forEach { device ->
            if (device.connectionManagerUrl.isBlank()) return@forEach
            scope.launch {
                val info = runCatching { transport.sinkProtocolInfo(device) }.getOrNull()
                if (info.isNullOrBlank()) return@launch
                mutableState.update { state ->
                    state.copy(capabilities = state.capabilities + (device.id to info))
                }
            }
        }
    }

    override fun castTo(device: CastDevice) {
        scope.launch {
            val track = source.currentTrack()
            if (track == null) {
                fail("当前没有正在播放的歌曲")
                return@launch
            }
            pushTrack(device, track)
        }
    }

    override fun castTrack(device: CastDevice, track: MusicTrack) {
        scope.launch {
            pushTrack(device, track)
        }
    }

    override fun stopCast() {
        scope.launch {
            userStopRequested = true
            try {
                val device = mutableState.value.activeDevice
                if (device != null) {
                    runCatching { transport.stop(device) }
                }
                releasePublished()
                stopWatching()
                pushedKey = null
                pushedTrackId = null
                pushedTrack = null
                autoRetryCount = 0
                lastStoppedHandled = false
                recoveryExhausted = false
                remotePaused = false
                mutableState.update {
                    it.copy(
                        activeDevice = null,
                        status = CastStatus.Idle,
                        stage = CastStage.Idle,
                        errorMessage = null,
                        error = null,
                    )
                }
            } finally {
                userStopRequested = false
            }
        }
    }

    override fun togglePlayPause() {
        scope.launch {
            val device = mutableState.value.activeDevice ?: return@launch
            try {
                val state = transport.transportState(device)
                if (state.contains("PAUSED", ignoreCase = true)) {
                    remotePaused = false
                    transport.play(device)
                    mutableState.update { it.copy(stage = CastStage.Playing) }
                } else {
                    remotePaused = true
                    transport.pause(device)
                    mutableState.update { it.copy(stage = CastStage.Paused) }
                }
            } catch (error: Exception) {
                fail(CastErrorMapper.fromException(error, context = CastErrorContext.PushUri))
            }
        }
    }

    override fun next() {
        scope.launch {
            val device = mutableState.value.activeDevice ?: return@launch
            val previousId = source.currentTrack()?.id
            if (!source.playNext()) {
                fail("没有下一首了")
                return@launch
            }
            val track = awaitTrack(previousId)
            if (track == null) {
                fail("没有下一首了")
                return@launch
            }
            pushTrack(device, track)
        }
    }

    /**
     * Resolves [track], publishes it on the local network and hands the URL to the renderer.
     *
     * The old stream is only revoked once the renderer accepted the new one, so a failure never
     * leaves the device without a playable source. [force] re-pushes the same track, which is what
     * a repeat-one queue needs when the renderer reaches the end.
     */
    private suspend fun pushTrack(
        device: CastDevice,
        track: MusicTrack,
        force: Boolean = false,
        isRetry: Boolean = false,
    ) {
        pushMutex.withLock { pushTrackLocked(device, track, force, isRetry) }
    }

    private suspend fun pushTrackLocked(
        device: CastDevice,
        track: MusicTrack,
        force: Boolean,
        isRetry: Boolean,
    ) {
        val key = "${device.id}|${track.id}"
        if (!force && key == pushedKey) return
        mutableState.update { it.copy(stage = CastStage.Connecting) }
        val streamSource = source.resolveStream(track)
        if (streamSource == null) {
            fail("无法解析这首歌的播放地址")
            return
        }
        val url = try {
            stream.publish(streamSource)
        } catch (error: Exception) {
            fail(CastErrorMapper.fromException(error, context = CastErrorContext.Playback))
            return
        }
        val metadata = DlnaProtocol.buildDidlItem(
            url = url,
            title = streamSource.title.ifBlank { track.title },
            artist = streamSource.artist.ifBlank { track.artists },
            album = streamSource.album.ifBlank { track.album },
            durationMs = streamSource.durationMs ?: track.durationMs,
            mimeType = streamSource.mimeType,
        )
        mutableState.update { it.copy(stage = CastStage.SendingPlayUrl) }
        try {
            transport.setUri(device, url, metadata)
            // The user may have paused the cast; a new track must not start playing behind
            // their back just because the queue moved on.
            if (remotePaused) transport.pause(device) else transport.play(device)
        } catch (error: Exception) {
            runCatching { stream.release(url) }
            fail(CastErrorMapper.fromException(error, context = CastErrorContext.PushUri))
            return
        }
        releasePublished()
        publishedUrl = url
        pushedKey = key
        pushedTrackId = track.id
        pushedTrack = track
        if (!isRetry) autoRetryCount = 0
        lastStoppedHandled = false
        recoveryExhausted = false
        rendererStarted = false
        lastObservedPositionMs = null
        consecutivePollFailures = 0
        mutableState.update {
            it.copy(
                activeDevice = device,
                status = CastStatus.Casting,
                stage = if (remotePaused) CastStage.Paused else CastStage.Playing,
                errorMessage = null,
                error = null,
            )
        }
        startWatching(device)
    }

    /**
     * Watches the renderer so a finished track moves the queue on.
     *
     * This is the case the local player cannot cover: when the phone is paused — the usual state
     * while the TV is the speaker — nothing on this side ever moves to the next track, so the
     * renderer would simply stop after one song.
     */
    private fun startWatching(device: CastDevice) {
        if (watchJob?.isActive == true && watchedDeviceId == device.id) return
        stopWatching()
        watchedDeviceId = device.id
        watchJob = scope.launch {
            ticker.collect {
                if (mutableState.value.activeDevice?.id != device.id) return@collect
                inspectRenderer(device)
            }
        }
    }

    private fun stopWatching() {
        watchJob?.cancel()
        watchJob = null
        watchedDeviceId = null
        rendererStarted = false
        lastObservedPositionMs = null
    }

    private suspend fun inspectRenderer(device: CastDevice) {
        if (recoveryExhausted) return
        if (mutableState.value.activeDevice?.id != device.id) return
        val snapshot = try {
            transport.transportSnapshot(device)
        } catch (error: Exception) {
            handlePollFailure(error)
            return
        }
        consecutivePollFailures = 0
        if (snapshot.transportState.isBlank()) return
        if (snapshot.isRunning) {
            // A STOPPED answer right after SetAVTransportURI is normal, so the end of a track is
            // only trusted once the renderer has actually been seen playing it.
            rendererStarted = true
            lastStoppedHandled = false
            val position = snapshot.positionMs
            // Some renderers keep saying PLAYING once the file runs out. They give themselves
            // away by parking the position at the end, which is only an end if it stops moving.
            val stuckAtEnd = snapshot.indicatesEndOfTrack() &&
                position != null &&
                position == lastObservedPositionMs
            lastObservedPositionMs = position
            if (!remotePaused && mutableState.value.stage != CastStage.Playing) {
                mutableState.update { it.copy(stage = CastStage.Playing, error = null) }
            }
            if (stuckAtEnd) moveToTheNextTrack(device)
            return
        }
        lastObservedPositionMs = null
        if (snapshot.isPaused || remotePaused) {
            if (snapshot.isPaused && mutableState.value.stage != CastStage.Paused) {
                mutableState.update { it.copy(stage = CastStage.Paused) }
            }
            return
        }
        if (!rendererStarted) return
        if (!snapshot.isStopped || lastStoppedHandled) return

        // If the phone has already moved on to another track, syncing the renderer to the
        // phone's track never advances the queue.
        val current = source.currentTrack()
        if (current != null && current.id != pushedTrackId) {
            lastStoppedHandled = true
            pushTrack(device, current)
            return
        }

        when (val reason = snapshot.classifyStopReason(explicitlyStoppedByUser = userStopRequested)) {
            CastStopReason.PlaybackCompleted -> {
                lastStoppedHandled = true
                moveToTheNextTrack(device)
            }
            CastStopReason.StoppedByUser,
            CastStopReason.NoMediaLoaded -> {
                // 用户停止、暂停与 NO_MEDIA 均不切歌也不重推。
                lastStoppedHandled = true
            }
            CastStopReason.UnknownStopped,
            CastStopReason.FormatUnsupported,
            CastStopReason.UriFailed,
            CastStopReason.DecodeFailed,
            CastStopReason.NetworkInterrupted -> {
                recoverFailedTrack(device, reason)
            }
        }
    }

    /** 对非播完异常停止进行有限次数的同曲重推；超过上限后停止自动动作并暴露可读错误。 */
    private suspend fun recoverFailedTrack(device: CastDevice, reason: CastStopReason) {
        lastStoppedHandled = true
        val track = pushedTrack ?: source.currentTrack()?.takeIf { it.id == pushedTrackId }
        if (track == null || autoRetryCount >= maxAutoRetries) {
            recoveryExhausted = true
            val castError = CastErrorMapper.forStopReason(reason)
            mutableState.update {
                it.copy(
                    status = CastStatus.Error,
                    stage = CastStage.Stopped,
                    errorMessage = castError.userMessage,
                    error = castError,
                )
            }
            return
        }
        autoRetryCount += 1
        pushTrack(device, track, force = true, isRetry = true)
    }

    private fun handlePollFailure(error: Exception) {
        consecutivePollFailures += 1
        if (consecutivePollFailures < maxPollFailures) return
        recoveryExhausted = true
        val castError = CastError(
            code = CastErrorCode.DEVICE_DISCONNECTED,
            detail = CastErrorMapper.redactSensitiveText(error.message),
        )
        mutableState.update {
            it.copy(
                status = CastStatus.Error,
                stage = CastStage.Stopped,
                errorMessage = castError.userMessage,
                error = castError,
            )
        }
    }

    /**
     * Picks the track that should follow on the renderer.
     *
     * If the phone already moved on, that track is the answer and the queue must not be advanced
     * twice. Otherwise the renderer is ahead of the phone, so the queue is advanced here.
     */
    private suspend fun moveToTheNextTrack(device: CastDevice) {
        if (advancing) return
        advancing = true
        try {
            val pushed = pushedTrackId
            val current = source.currentTrack()
            if (current != null && current.id != pushed) {
                pushTrack(device, current)
                return
            }
            if (!source.playNext()) {
                finishQueue()
                return
            }
            val next = awaitTrack(current?.id)
            if (next == null) {
                finishQueue()
                return
            }
            // Repeat-one hands back the same track, which still has to be pushed again.
            pushTrack(device, next, force = next.id == pushed)
        } finally {
            advancing = false
        }
    }

    /** Ends the session when the queue runs out, instead of leaving a dead cast behind. */
    private suspend fun finishQueue() {
        releasePublished()
        stopWatching()
        pushedKey = null
        pushedTrackId = null
        pushedTrack = null
        autoRetryCount = 0
        lastStoppedHandled = false
        remotePaused = false
        mutableState.update {
            it.copy(
                activeDevice = null,
                status = CastStatus.Idle,
                stage = CastStage.Idle,
                errorMessage = "队列已经播完了",
                error = null,
            )
        }
    }

    /** Waits for the player to move on to another track. */
    private suspend fun awaitTrack(previousId: String?): MusicTrack? {
        repeat(TRACK_ADVANCE_ATTEMPTS) {
            val track = source.currentTrack()
            if (track != null && track.id != previousId) return track
            delay(TRACK_ADVANCE_INTERVAL_MS)
        }
        return null
    }

    private suspend fun releasePublished() {
        val url = publishedUrl ?: return
        publishedUrl = null
        runCatching { stream.release(url) }
    }

    private fun fail(message: String) {
        mutableState.update {
            it.copy(
                status = CastStatus.Error,
                stage = if (it.activeDevice != null) CastStage.Stopped else it.stage,
                errorMessage = message,
                error = null,
            )
        }
    }

    private fun fail(error: CastError, discovering: Boolean? = null) {
        mutableState.update {
            it.copy(
                discovering = discovering ?: it.discovering,
                status = CastStatus.Error,
                stage = if (it.activeDevice != null) CastStage.Stopped else it.stage,
                errorMessage = error.userMessage,
                error = error,
            )
        }
    }

    private companion object {
        const val TRACK_ADVANCE_ATTEMPTS = 60
        const val TRACK_ADVANCE_INTERVAL_MS = 50L
        const val DEFAULT_MAX_AUTO_RETRIES = 2
        const val DEFAULT_MAX_POLL_FAILURES = 3
    }
}

/**
 * A ticker that wakes the controller up so it can look at the renderer.
 *
 * Two seconds is a compromise: a finished TV usually reports `STOPPED` within one poll, and the
 * SOAP round trip is cheap enough that it does not disturb playback.
 */
fun castPollTicker(intervalMs: Long = 2_000L): Flow<Unit> = flow {
    while (true) {
        delay(intervalMs)
        emit(Unit)
    }
}

