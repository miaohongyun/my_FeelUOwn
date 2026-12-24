package org.feeluown.mobile

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UnifiedPlaybackTelemetryTest {
    private fun candidate(
        providerId: String = "provider-a",
        trackId: String = "t1",
        title: String = "晴天",
        artist: String = "周杰伦",
        isPreview: Boolean = false,
        isFullTrack: Boolean = true,
        canResolve: Boolean = true,
    ): PlaybackRouteCandidate {
        val cap = SourceCapabilityDeclaration(
            providerId = providerId,
            canSearch = true,
            canResolvePlayback = canResolve,
            canProvideFullTrack = true,
        )
        return PlaybackRouteCandidate(
            candidate = CatalogTrackCandidate(
                title = title,
                artists = listOf(ArtistRef(name = artist)),
                album = "叶惠美",
                durationMs = 269_000L,
                version = RecordingVersion(),
                source = SourceTrackRef(
                    providerId = providerId,
                    trackId = trackId,
                    isFullTrack = isFullTrack,
                    isPreview = isPreview,
                ),
                capability = cap,
            ),
        )
    }

    private fun target(): RecordingIdentity = RecordingIdentity(
        normalizedTitle = CatalogTextNormalizer.normalizeTitle("晴天"),
        normalizedArtists = setOf(CatalogTextNormalizer.normalizeArtist("周杰伦")),
        album = "叶惠美",
        durationMs = 269_000L,
        version = RecordingVersion(),
        confidence = 0.95,
        status = RecordingMatchStatus.SAME_RECORDING,
    )

    @Test
    fun tenUnifiedStagesAndFourteenErrorCodesExistWithUserSafeMessages() {
        assertEquals(
            listOf(
                "IDLE", "SEARCHING", "RESOLVING", "PREPARING", "BUFFERING",
                "PLAYING", "PAUSED", "COMPLETED", "FAILED", "STOPPED",
            ),
            UnifiedPlaybackStage.entries.map { it.name },
        )
        val expectedErrors = setOf(
            "SEARCH_EMPTY", "IDENTITY_MISMATCH", "LICENSE_REJECTED", "URL_RESOLVE_FAILED",
            "HTTP_FORBIDDEN", "HTTP_NOT_FOUND", "HTTP_RATE_LIMITED", "NETWORK_TIMEOUT",
            "NETWORK_UNAVAILABLE", "INVALID_MEDIA", "DECODER_ERROR", "PLAYER_ERROR",
            "OUTPUT_UNAVAILABLE", "USER_CANCELLED",
        )
        assertEquals(14, PlaybackErrorCode.entries.size)
        assertEquals(expectedErrors, PlaybackErrorCode.entries.map { it.name }.toSet())
        PlaybackErrorCode.entries.forEach { code ->
            assertTrue(code.userMessage.isNotBlank())
            assertFalse(code.userMessage.contains("http://"))
            assertFalse(code.userMessage.contains("token="))
            assertEquals(code.name, code.diagnosticCode)
        }
    }

    @Test
    fun searchToPlaybackLifecycleDoesNotTreatResolvedUrlAsPlaying() {
        var now = 1_000L
        val telemetry = UnifiedPlaybackTelemetry(clock = { now++ })
        telemetry.onSearchStarted()
        assertEquals(UnifiedPlaybackStage.SEARCHING, telemetry.snapshot().stage)
        telemetry.onSearchCompleted(hasCandidates = true)
        assertEquals(UnifiedPlaybackStage.RESOLVING, telemetry.snapshot().stage)
        telemetry.onUrlResolved()
        assertEquals(UnifiedPlaybackStage.PREPARING, telemetry.snapshot().stage)
        telemetry.onBuffering()
        assertEquals(UnifiedPlaybackStage.BUFFERING, telemetry.snapshot().stage)
        telemetry.onPlayerStatus(PlayerStatus.Playing)
        assertEquals(UnifiedPlaybackStage.PLAYING, telemetry.snapshot().stage)
        telemetry.onPlayerStatus(PlayerStatus.Paused)
        assertEquals(UnifiedPlaybackStage.PAUSED, telemetry.snapshot().stage)
        telemetry.onPlayerStatus(PlayerStatus.Playing)
        telemetry.onPlayerStatus(PlayerStatus.Ended)
        assertEquals(UnifiedPlaybackStage.COMPLETED, telemetry.snapshot().stage)
        assertNull(telemetry.snapshot().lastError)
        assertTrue(telemetry.snapshot().transitions.size >= 7)
    }

    @Test
    fun emptySearchAndHttpFailuresMapToStructuredErrors() {
        val empty = UnifiedPlaybackTelemetry()
        empty.onSearchCompleted(hasCandidates = false)
        assertEquals(UnifiedPlaybackStage.FAILED, empty.snapshot().stage)
        assertEquals(PlaybackErrorCode.SEARCH_EMPTY, empty.snapshot().lastError?.code)

        val http = UnifiedPlaybackTelemetry()
        http.failHttp(403)
        assertEquals(PlaybackErrorCode.HTTP_FORBIDDEN, http.snapshot().lastError?.code)
        http.failHttp(404)
        assertEquals(PlaybackErrorCode.HTTP_NOT_FOUND, http.snapshot().lastError?.code)
        http.failHttp(429)
        assertEquals(PlaybackErrorCode.HTTP_RATE_LIMITED, http.snapshot().lastError?.code)
        http.failHttp(200)
        // 拿到 HTTP 200 也不映射为播放成功
        assertEquals(PlaybackErrorCode.URL_RESOLVE_FAILED, http.snapshot().lastError?.code)
        assertEquals(UnifiedPlaybackStage.FAILED, http.snapshot().stage)

        PlaybackRouteFailureKind.entries.forEach { kind ->
            val mapped = kind.toPlaybackErrorCode()
            assertTrue(mapped.userMessage.isNotBlank())
        }

        val stopped = UnifiedPlaybackTelemetry()
        stopped.stopByUser()
        assertEquals(UnifiedPlaybackStage.STOPPED, stopped.snapshot().stage)
        assertEquals(PlaybackErrorCode.USER_CANCELLED, stopped.snapshot().lastError?.code)
    }

    @Test
    fun routeSwitchGuardEnforcesOrderAndUserDisabledNeverReenabled() {
        val req = PlaybackRouteRequest(
            target = target(),
            candidates = listOf(candidate()),
            enabledProviderIds = setOf("provider-a"),
        )
        val enabledCandidate = candidate(providerId = "provider-a")

        // 首次选路允许；健康通过但非首次且无失败则拒绝切换
        assertNull(
            PlaybackRouteSwitchGuard.checkCandidate(enabledCandidate, req, true, false, isSourceHealthy = true),
        )
        assertEquals(
            PlaybackRouteGuardBlock.CURRENT_ROUTE_NOT_FAILED_YET,
            PlaybackRouteSwitchGuard.checkCandidate(enabledCandidate, req, false, false, isSourceHealthy = true),
        )

        // 用户关闭的来源即使健康也不允许复活
        assertEquals(
            PlaybackRouteGuardBlock.PROVIDER_DISABLED_BY_USER,
            PlaybackRouteSwitchGuard.checkCandidate(
                candidate(providerId = "provider-b"), req, false, true, isSourceHealthy = true,
            ),
        )

        // 许可拒绝即使健康检查通过也拦截
        assertEquals(
            PlaybackRouteGuardBlock.LICENSE_OR_RIGHTS_REJECTED,
            PlaybackRouteSwitchGuard.checkCandidate(
                enabledCandidate, req, false, true, licenseAllowed = false, isSourceHealthy = true,
            ),
        )
        assertEquals(
            PlaybackRouteGuardBlock.LICENSE_OR_RIGHTS_REJECTED,
            PlaybackRouteSwitchGuard.checkCandidate(
                enabledCandidate.copy(loginSatisfied = false), req, true, false, isSourceHealthy = true,
            ),
        )

        // 版本不一致或试听片段即使健康也拦截
        assertEquals(
            PlaybackRouteGuardBlock.IDENTITY_MISMATCH,
            PlaybackRouteSwitchGuard.checkCandidate(
                candidate(title = "晴天", artist = "林俊杰"), req, false, true, isSourceHealthy = true,
            ),
        )
        assertEquals(
            PlaybackRouteGuardBlock.IDENTITY_MISMATCH,
            PlaybackRouteSwitchGuard.checkCandidate(
                candidate(title = "晴天 Live"), req, false, true, isSourceHealthy = true,
            ),
        )
        assertEquals(
            PlaybackRouteGuardBlock.PREVIEW_NOT_FULL_TRACK,
            PlaybackRouteSwitchGuard.checkCandidate(
                candidate(isPreview = true, isFullTrack = false), req, false, true, isSourceHealthy = true,
            ),
        )

        assertEquals(
            PlaybackRouteGuardBlock.SOURCE_UNHEALTHY,
            PlaybackRouteSwitchGuard.checkCandidate(enabledCandidate, req, false, true, isSourceHealthy = false),
        )
        assertNull(
            PlaybackRouteSwitchGuard.checkCandidate(enabledCandidate, req, false, true, isSourceHealthy = true),
        )
    }

    @Test
    fun playbackSuccessRequiresPlayingBytesDurationAndSeparatesDeviceOutput() {
        // 仅有 URL / 未读字节 / 未达阈值 / 立即解码失败 都不算播放器验证通过
        assertEquals(
            PlaybackSuccessLevel.UNVERIFIED,
            PlaybackSuccessEvaluator.evaluate(PlaybackSuccessSignals(false, true, 10_000)).level,
        )
        assertEquals(
            PlaybackSuccessLevel.UNVERIFIED,
            PlaybackSuccessEvaluator.evaluate(PlaybackSuccessSignals(true, false, 10_000)).level,
        )
        assertEquals(
            PlaybackSuccessLevel.UNVERIFIED,
            PlaybackSuccessEvaluator.evaluate(PlaybackSuccessSignals(true, true, 2_000)).level,
        )
        assertEquals(
            PlaybackSuccessLevel.UNVERIFIED,
            PlaybackSuccessEvaluator.evaluate(
                PlaybackSuccessSignals(true, true, 10_000, decoderOrPlayerFailedImmediately = true),
            ).level,
        )

        // 播放器持续播放验证通过但无设备出声证据 → 只能标 PLAYER_PLAYBACK_VERIFIED
        val playerOnly = PlaybackSuccessEvaluator.evaluate(
            PlaybackSuccessSignals(true, true, 5_000, deviceAudioOutputConfirmed = false),
        )
        assertTrue(playerOnly.isPlayerPlaybackVerified)
        assertFalse(playerOnly.isDeviceOutputVerified)
        assertEquals(PlaybackSuccessLevel.PLAYER_PLAYBACK_VERIFIED, playerOnly.level)

        val deviceOut = PlaybackSuccessEvaluator.evaluate(
            PlaybackSuccessSignals(true, true, 5_000, deviceAudioOutputConfirmed = true),
        )
        assertTrue(deviceOut.isDeviceOutputVerified)
        assertEquals(PlaybackSuccessLevel.DEVICE_OUTPUT_VERIFIED, deviceOut.level)
    }
}
