package org.feeluown.mobile

/**
 * A playable audio stream a renderer can pull from the local proxy.
 *
 * [headers] carries the provider credentials (cookies, signatures) the renderer cannot send on
 * its own; the local proxy adds them when it fetches [url] upstream.
 */
data class CastStreamSource(
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val mimeType: String = "audio/mpeg",
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val durationMs: Long? = null,
)

/** Finds renderers on the local network. */
interface CastDiscoveryPort {
    suspend fun discover(): List<CastDevice>
}

/**
 * What a renderer reports about itself.
 *
 * A renderer only knows the one URI it was given, so the cast session has to notice on its own
 * that the track ran out. [transportState] is always available; the position fields are filled in
 * when the device answers `GetPositionInfo`, which most TVs do. [transportStatus] carries the
 * optional `CurrentTransportStatus` value (for example `OK` or an `ERROR...` signal).
 */
data class CastTransportSnapshot(
    val transportState: String,
    val positionMs: Long? = null,
    val durationMs: Long? = null,
    val transportStatus: String? = null,
) {
    private val normalized: String = transportState.trim().uppercase()

    val isStopped: Boolean
        get() = normalized.contains("STOPPED") || normalized.contains("NO_MEDIA")

    val isPaused: Boolean
        get() = normalized.contains("PAUSED")

    val isRunning: Boolean
        get() = normalized.contains("PLAYING") || normalized.contains("TRANSITIONING")

    /**
     * True when a running renderer has run near the end of the track.
     *
     * Bare `STOPPED`/`NO_MEDIA` 的历史行为仅为兼容保留；控制器对非运行态一律改用
     * [classifyStopReason] 区分正常播完与播放失败，避免把中途停止误判为播完。
     */
    fun indicatesEndOfTrack(toleranceMs: Long = 2_000L): Boolean {
        if (isStopped) return true
        if (!isRunning) return false
        val duration = durationMs?.takeIf { it > 0 } ?: return false
        val position = positionMs ?: return false
        return position >= (duration - toleranceMs).coerceAtLeast(0L) ||
            position.toDouble() / duration.toDouble() >= 0.98
    }

    /** 纯逻辑分类当前停止状态的原因；只有 [CastStopReason.PlaybackCompleted] 代表正常播完。 */
    fun classifyStopReason(
        explicitlyStoppedByUser: Boolean = false,
        toleranceMs: Long = 2_000L,
    ): CastStopReason = CastStopClassifier.classify(this, explicitlyStoppedByUser, toleranceMs)
}

/** 渲染器停止或非运行状态的原因分类。 */
enum class CastStopReason {
    /** 正常播放完成。 */
    PlaybackCompleted,

    /** 用户主动停止。 */
    StoppedByUser,

    /** 渲染器未装载媒体（NO_MEDIA）。 */
    NoMediaLoaded,

    /** 媒体格式不受设备支持。 */
    FormatUnsupported,

    /** 媒体地址读取失败。 */
    UriFailed,

    /** 媒体解码失败。 */
    DecodeFailed,

    /** 网络连接中断或拉流超时。 */
    NetworkInterrupted,

    /** 原因不明的停止，不能视为正常播完。 */
    UnknownStopped,
}

/** [CastStopReason] 的纯函数分类器。 */
object CastStopClassifier {
    fun classify(
        snapshot: CastTransportSnapshot,
        explicitlyStoppedByUser: Boolean = false,
        toleranceMs: Long = 2_000L,
    ): CastStopReason {
        if (explicitlyStoppedByUser) return CastStopReason.StoppedByUser
        val state = snapshot.transportState.trim().uppercase()
        val status = snapshot.transportStatus?.trim()?.uppercase().orEmpty()

        val statusHasError = status.contains("ERROR") ||
            status.contains("CANNOT_PLAY") ||
            status.contains("FAILED") ||
            state.contains("ERROR")
        if (statusHasError) {
            val detail = "$status ${snapshot.transportState}".lowercase()
            return when {
                FORMAT_SIGNALS.any { detail.contains(it) } -> CastStopReason.FormatUnsupported
                DECODE_SIGNALS.any { detail.contains(it) } -> CastStopReason.DecodeFailed
                URI_SIGNALS.any { detail.contains(it) } -> CastStopReason.UriFailed
                NETWORK_SIGNALS.any { detail.contains(it) } -> CastStopReason.NetworkInterrupted
                else -> CastStopReason.UnknownStopped
            }
        }

        if (state.contains("NO_MEDIA")) return CastStopReason.NoMediaLoaded

        val duration = snapshot.durationMs
        val position = snapshot.positionMs
        if (duration != null && duration > 0 && position != null) {
            val nearEnd = duration - position <= toleranceMs || position.toDouble() / duration.toDouble() >= 0.98
            if (nearEnd) return CastStopReason.PlaybackCompleted
        }

        if (state.contains("STOPPED")) return CastStopReason.UnknownStopped
        return CastStopReason.UnknownStopped
    }

    private val FORMAT_SIGNALS = listOf(
        "format", "mime", "codec", "unsupported", "cannot_play", "not supported", "support",
    )
    private val DECODE_SIGNALS = listOf("decode", "decoder", "demux", "corrupt")
    private val NETWORK_SIGNALS = listOf(
        "network", "timeout", "timed out", "socket", "connection", "unreachable", "http_",
    )
    private val URI_SIGNALS = listOf(
        "uri", "url", "resource", "not_found", "not found", "404", "403", "401", "access_denied", "location",
    )
}

/** Sends AVTransport commands to a renderer. */
interface CastTransportPort {
    /** Points the renderer at [uri] and hands it the DIDL-Lite [metadata]. */
    suspend fun setUri(device: CastDevice, uri: String, metadata: String)

    suspend fun play(device: CastDevice)

    suspend fun pause(device: CastDevice)

    suspend fun stop(device: CastDevice)

    /** Returns the renderer's transport state, for example `PLAYING` or `PAUSED_PLAYBACK`. */
    suspend fun transportState(device: CastDevice): String

    /**
     * Returns the state plus the playback position when the device supports it.
     *
     * The default keeps state-only transports working: the controller then relies on the
     * `PLAYING → STOPPED` transition alone to notice the end of a track.
     */
    suspend fun transportSnapshot(device: CastDevice): CastTransportSnapshot =
        CastTransportSnapshot(transportState = transportState(device))

    /**
     * Asks the renderer which media formats it accepts.
     *
     * Returns the raw `SinkProtocolInfo` from the device's ConnectionManager service, or `null`
     * when the device does not expose one. This is the only way to know whether a renderer will
     * take a video URI before anything is pushed to it, so a device that answers nothing keeps
     * the audio-only behaviour instead of failing a cast.
     */
    suspend fun sinkProtocolInfo(device: CastDevice): String? = null
}

/** Publishes a stream on the local network and hands back the URL a renderer should GET. */
interface CastStreamPort {
    /** Publishes [source] and returns the URL the renderer has to request. */
    suspend fun publish(source: CastStreamSource): String

    /** Revokes a previously published URL so it cannot be reused. */
    suspend fun release(url: String)
}

/**
 * Supplies the track that should be cast and resolves it into a playable stream.
 *
 * The app binds this to the running player, so the renderer keeps hearing what the phone plays.
 */
interface CastSourcePort {
    /** The track that is currently playing, if any. */
    fun currentTrack(): MusicTrack?

    /** Resolves [track] into a stream the local proxy can serve. */
    suspend fun resolveStream(track: MusicTrack): CastStreamSource?

    /**
     * Moves the local player to the next track so the renderer can follow along.
     *
     * Returns `true` when the local queue actually advanced.
     */
    fun playNext(): Boolean
}
