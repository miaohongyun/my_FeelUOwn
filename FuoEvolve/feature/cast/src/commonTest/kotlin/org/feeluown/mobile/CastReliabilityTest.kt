package org.feeluown.mobile

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CastReliabilityTest {
    @Test
    fun stopReasonClassifierSeparatesCompletionFromFailures() {
        fun reasonOf(
            state: String,
            status: String? = null,
            pos: Long? = null,
            dur: Long? = 269_000L,
            userStop: Boolean = false,
        ) = CastTransportSnapshot(state, pos, dur, status)
            .classifyStopReason(explicitlyStoppedByUser = userStop)

        assertEquals(CastStopReason.FormatUnsupported, reasonOf("STOPPED", "ERROR_CANNOT_PLAY_FORMAT", 20_000))
        assertEquals(CastStopReason.UriFailed, reasonOf("STOPPED", "ERROR_URI_FAILED", 10_000))
        assertEquals(CastStopReason.DecodeFailed, reasonOf("STOPPED", "ERROR_DECODE_FAILED", 10_000))
        assertEquals(CastStopReason.NetworkInterrupted, reasonOf("STOPPED", "ERROR_NETWORK_TIMEOUT", 10_000))
        assertEquals(CastStopReason.NoMediaLoaded, reasonOf("NO_MEDIA"))
        assertEquals(CastStopReason.NoMediaLoaded, reasonOf("NO_MEDIA", "OK"))
        assertEquals(CastStopReason.PlaybackCompleted, reasonOf("STOPPED", pos = 268_500))
        assertEquals(CastStopReason.PlaybackCompleted, reasonOf("STOPPED", pos = 264_000))
        assertEquals(CastStopReason.UnknownStopped, reasonOf("STOPPED", pos = 15_000))
        assertEquals(CastStopReason.UnknownStopped, reasonOf("STOPPED", pos = null))
        assertEquals(CastStopReason.StoppedByUser, reasonOf("STOPPED", pos = 269_000, userStop = true))
    }

    @Test
    fun discoveryTimeoutExposesStructuredErrorWithoutUrlSecrets() = runTest {
        val discovery = FakeDiscovery().apply {
            failure = RuntimeException("connect timed out http://192.168.1.5:8200/desc.xml?vkey=DISCOVERY_SECRET")
        }
        val controller = DefaultCastController(
            discovery = discovery,
            transport = FakeTransport(),
            stream = FakeStream(),
            source = FakeSource(),
            scope = this,
        )
        controller.discover()
        advanceUntilIdle()

        val state = controller.state.value
        assertEquals(CastStatus.Error, state.status)
        assertEquals(CastErrorCode.DISCOVERY_TIMEOUT, state.error?.code)
        assertTrue(state.error?.userMessage.orEmpty().isNotBlank())
        assertFalse(state.toSafeJson().contains("DISCOVERY_SECRET"))
        assertFalse(state.toSafeJson().contains("?"))
    }

    @Test
    fun connectionFailureAndSendingUriRejectionAreClassified() = runTest {
        val connectFailureTransport = FakeTransport().apply {
            setUriError = IllegalStateException("投屏设备返回 503 Service Unavailable")
        }
        val controller1 = DefaultCastController(
            discovery = FakeDiscovery(),
            transport = connectFailureTransport,
            stream = FakeStream(),
            source = FakeSource().apply {
                track = track()
                resolved = CastStreamSource(url = "https://cdn.example.com/song.mp3?token=UPSTREAM_TOKEN")
            },
            scope = this,
        )
        controller1.castTo(device())
        advanceUntilIdle()
        assertEquals(CastStatus.Error, controller1.state.value.status)
        assertEquals(CastErrorCode.NETWORK_FAILED, controller1.state.value.error?.code)
        assertEquals("网络连接失败", controller1.state.value.errorMessage)
        assertFalse(controller1.state.value.toSafeJson().contains("UPSTREAM_TOKEN"))
        assertFalse(controller1.state.value.toSafeJson().contains("?"))

        val uriRejectedTransport = FakeTransport().apply {
            setUriError = IllegalStateException("投屏设备返回 500 716 Resource not found")
        }
        val controller2 = DefaultCastController(
            discovery = FakeDiscovery(),
            transport = uriRejectedTransport,
            stream = FakeStream(),
            source = FakeSource().apply {
                track = track()
                resolved = CastStreamSource(url = "https://cdn.example.com/song.mp3")
            },
            scope = this,
        )
        controller2.castTo(device())
        advanceUntilIdle()
        assertEquals(CastErrorCode.URI_UNREACHABLE, controller2.state.value.error?.code)
        assertEquals("地址不可访问", controller2.state.value.errorMessage)

        val formatRejectedTransport = FakeTransport().apply {
            setUriError = IllegalStateException("投屏设备返回 500 717 Illegal MIME type")
        }
        val controller3 = DefaultCastController(
            discovery = FakeDiscovery(),
            transport = formatRejectedTransport,
            stream = FakeStream(),
            source = FakeSource().apply {
                track = track()
                resolved = CastStreamSource(url = "https://cdn.example.com/song.flac")
            },
            scope = this,
        )
        controller3.castTo(device())
        advanceUntilIdle()
        assertEquals(CastErrorCode.MEDIA_FORMAT_UNSUPPORTED, controller3.state.value.error?.code)
        assertEquals("设备不支持该媒体", controller3.state.value.errorMessage)
    }

    @Test
    fun formatUnsupportedMidTrackDoesNotSkipAndStopsAfterTwoRetries() = runTest {
        val transport = FakeTransport()
        val stream = FakeStream()
        val source = FakeSource().apply {
            track = track()
            resolved = CastStreamSource(url = "http://cdn/host/song.flac", mimeType = "audio/flac")
        }
        val ticker = MutableSharedFlow<Unit>(extraBufferCapacity = 16)
        val controller = watchedController(transport, stream, source, ticker)
        controller.castTo(device())
        advanceUntilIdle()

        // 首次播放已确认 PLAYING
        transport.snapshot = CastTransportSnapshot("PLAYING", positionMs = 10_000, durationMs = 269_000)
        ticker.tryEmit(Unit)
        advanceUntilIdle()

        val failure = CastTransportSnapshot(
            transportState = "STOPPED",
            positionMs = 12_000,
            durationMs = 269_000,
            transportStatus = "ERROR_CANNOT_PLAY_FORMAT",
        )
        repeat(2) { round ->
            transport.snapshot = failure
            ticker.tryEmit(Unit)
            advanceUntilIdle()

            assertEquals(0, source.advanceCalls, "格式失败不得切到下一首")
            assertEquals(round + 2, transport.setUriCount, "每次失败应重推当前曲一次")
            assertEquals("晴天", currentDidlTitle(transport.lastMetadata))

            // 重推后电视短暂恢复 PLAYING 再失败
            transport.snapshot = CastTransportSnapshot("PLAYING", positionMs = 1_000, durationMs = 269_000)
            ticker.tryEmit(Unit)
            advanceUntilIdle()
        }

        transport.snapshot = failure
        ticker.tryEmit(Unit)
        ticker.tryEmit(Unit)
        advanceUntilIdle()

        assertEquals(0, source.advanceCalls)
        assertEquals(3, transport.setUriCount, "超过 2 次重推上限后不得继续自动重推")
        assertEquals(CastStatus.Error, controller.state.value.status)
        assertEquals(CastErrorCode.MEDIA_FORMAT_UNSUPPORTED, controller.state.value.error?.code)
        assertEquals("设备不支持该媒体", controller.state.value.errorMessage)

        controller.stopCast()
        advanceUntilIdle()
    }

    @Test
    fun uriFailureAndBareMidTrackStoppedDoNotAdvanceQueue() = runTest {
        listOf<String?>("ERROR_URI_UNREACHABLE", null).forEach { statusText ->
            val transport = FakeTransport()
            val stream = FakeStream()
            val source = FakeSource().apply {
                track = track()
                resolved = CastStreamSource(url = "http://cdn/host/song.mp3")
            }
            val ticker = MutableSharedFlow<Unit>(extraBufferCapacity = 16)
            val controller = watchedController(transport, stream, source, ticker)
            controller.castTo(device())
            advanceUntilIdle()

            transport.snapshot = CastTransportSnapshot("PLAYING", positionMs = 10_000, durationMs = 269_000)
            ticker.tryEmit(Unit)
            advanceUntilIdle()

            repeat(3) {
                transport.snapshot = CastTransportSnapshot("STOPPED", 15_000, 269_000, statusText)
                ticker.tryEmit(Unit)
                advanceUntilIdle()
                transport.snapshot = CastTransportSnapshot("PLAYING", positionMs = 16_000, durationMs = 269_000)
                ticker.tryEmit(Unit)
                advanceUntilIdle()
            }

            assertEquals(0, source.advanceCalls)
            assertEquals(3, transport.setUriCount)
            assertEquals(CastStatus.Error, controller.state.value.status)
            val expectedCode = if (statusText == null) CastErrorCode.MEDIA_FORMAT_UNSUPPORTED else CastErrorCode.URI_UNREACHABLE
            assertEquals(expectedCode, controller.state.value.error?.code)

            controller.stopCast()
            advanceUntilIdle()
        }
    }

    @Test
    fun normalPlaybackCompletedStillAdvancesQueue() = runTest {
        val transport = FakeTransport()
        val stream = FakeStream()
        val source = FakeSource().apply {
            track = track()
            resolved = CastStreamSource(url = "http://cdn/host/song.mp3")
        }
        val ticker = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
        val controller = watchedController(transport, stream, source, ticker)
        controller.castTo(device())
        advanceUntilIdle()

        transport.snapshot = CastTransportSnapshot("PLAYING", 200_000, 269_000)
        ticker.tryEmit(Unit)
        advanceUntilIdle()
        transport.snapshot = CastTransportSnapshot("STOPPED", 268_800, 269_000)
        ticker.tryEmit(Unit)
        advanceUntilIdle()

        assertEquals(1, source.advanceCalls)
        assertEquals(2, transport.setUriCount)
        assertEquals("第二首", currentDidlTitle(transport.lastMetadata))
        assertEquals(CastStatus.Casting, controller.state.value.status)

        controller.stopCast()
        advanceUntilIdle()
    }

    @Test
    fun pausedRendererDoesNotAdvanceOrRetry() = runTest {
        val transport = FakeTransport()
        val stream = FakeStream()
        val source = FakeSource().apply {
            track = track()
            resolved = CastStreamSource(url = "http://cdn/host/song.mp3")
        }
        val ticker = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
        val controller = watchedController(transport, stream, source, ticker)
        controller.castTo(device())
        advanceUntilIdle()
        transport.snapshot = CastTransportSnapshot("PLAYING", 100_000, 269_000)
        ticker.tryEmit(Unit)
        advanceUntilIdle()

        transport.snapshot = CastTransportSnapshot("PAUSED_PLAYBACK", 100_000, 269_000)
        repeat(3) { ticker.tryEmit(Unit) }
        advanceUntilIdle()

        assertEquals(0, source.advanceCalls)
        assertEquals(1, transport.setUriCount)
        assertEquals(CastStage.Paused, controller.state.value.stage)

        controller.stopCast()
        advanceUntilIdle()
    }

    @Test
    fun repeatedPollFailuresReportDeviceDisconnectedWithoutQuery() = runTest {
        val transport = FakeTransport()
        val stream = FakeStream()
        val source = FakeSource().apply {
            track = track()
            resolved = CastStreamSource(url = "http://cdn/host/song.mp3")
        }
        val ticker = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
        val controller = watchedController(transport, stream, source, ticker)
        controller.castTo(device())
        advanceUntilIdle()
        ticker.tryEmit(Unit)
        advanceUntilIdle()

        transport.snapshotError = RuntimeException("connection reset http://192.168.1.5:8200/ctl?token=POLL_SECRET")
        repeat(3) { ticker.tryEmit(Unit) }
        advanceUntilIdle()

        val state = controller.state.value
        assertEquals(CastStatus.Error, state.status)
        assertEquals(CastErrorCode.DEVICE_DISCONNECTED, state.error?.code)
        assertEquals("投屏设备已断开", state.errorMessage)
        assertFalse(state.toSafeJson().contains("POLL_SECRET"))
        assertFalse(state.toSafeJson().contains("?"))
        assertTrue(state.error?.detail.orEmpty().contains("192.168.1.5"))

        controller.stopCast()
        advanceUntilIdle()
    }

    private fun currentDidlTitle(metadata: String): String =
        metadata.substringAfter("<dc:title>").substringBefore("</dc:title>")

    private fun TestScope.watchedController(
        transport: FakeTransport,
        stream: FakeStream,
        source: FakeSource,
        ticker: MutableSharedFlow<Unit>,
    ) = DefaultCastController(
        discovery = FakeDiscovery(),
        transport = transport,
        stream = stream,
        source = source,
        scope = this,
        ticker = ticker,
    )

    private fun track(): MusicTrack = MusicTrack(
        id = "track-1",
        title = "晴天",
        artists = "周杰伦",
        album = "叶惠美",
        source = "netease",
        sourceType = TrackSourceType.Provider,
    )

    private fun device(): CastDevice = CastDevice(
        id = "uuid:tcl",
        name = "TCL 电视",
        host = "192.168.1.5",
        port = 8200,
        controlUrl = "http://192.168.1.5:8200/AVTransport/Control",
    )

    private class FakeDiscovery(var devices: List<CastDevice> = emptyList()) : CastDiscoveryPort {
        var failure: Exception? = null

        override suspend fun discover(): List<CastDevice> {
            failure?.let { throw it }
            return devices
        }
    }

    private class FakeTransport : CastTransportPort {
        var snapshot: CastTransportSnapshot? = null
        var snapshotError: Exception? = null
        var setUriError: Exception? = null
        var lastMetadata = ""
        var setUriCount = 0

        override suspend fun setUri(device: CastDevice, uri: String, metadata: String) {
            setUriError?.let { throw it }
            setUriCount += 1
            lastMetadata = metadata
        }

        override suspend fun play(device: CastDevice) = Unit
        override suspend fun pause(device: CastDevice) = Unit
        override suspend fun stop(device: CastDevice) = Unit
        override suspend fun transportState(device: CastDevice): String = snapshot?.transportState ?: "PLAYING"

        override suspend fun transportSnapshot(device: CastDevice): CastTransportSnapshot {
            snapshotError?.let { throw it }
            return snapshot ?: CastTransportSnapshot("PLAYING")
        }
    }

    private class FakeStream : CastStreamPort {
        val published = mutableListOf<CastStreamSource>()

        override suspend fun publish(source: CastStreamSource): String {
            published += source
            return "http://192.168.1.2:8765/stream/token/sid${published.size}/audio.mp3"
        }

        override suspend fun release(url: String) = Unit
    }

    private class FakeSource : CastSourcePort {
        var track: MusicTrack? = null
        var resolved: CastStreamSource? = null
        var canAdvance = true
        var advanceCalls = 0

        override fun currentTrack(): MusicTrack? = track

        override suspend fun resolveStream(track: MusicTrack): CastStreamSource? = resolved

        override fun playNext(): Boolean {
            if (!canAdvance) return false
            advanceCalls += 1
            track = track?.copy(id = "track-2", title = "第二首")
            return true
        }
    }
}
