package org.feeluown.mobile

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UnifiedPlaybackRouterTest {
    @Test
    fun thirtyRoutePrioritySamples() = runTest {
        repeat(30) { index ->
            val bitrate = 128 + index * 4
            val router = UnifiedPlaybackRouter()
            val targetCandidate = candidate(
                providerId = "provider-a-$index",
                trackId = "a-$index",
                trustTier = SourceTrustTier.AUTHORIZED_ONLINE,
                quality = quality("MP3", bitrate),
            )
            val target = RecordingIdentityMatcher.identityOf(targetCandidate)
            val partner = candidate(
                providerId = "provider-b-$index",
                trackId = "b-$index",
                trustTier = SourceTrustTier.OFFICIAL_PARTNER,
                quality = quality("MP3", 320),
            )
            val other = candidate(
                providerId = "provider-c-$index",
                trackId = "c-$index",
                trustTier = SourceTrustTier.OTHER_AUTHORIZED,
                quality = quality("FLAC", null),
            )
            val plan = router.plan(
                PlaybackRouteRequest(
                    target = target,
                    candidates = listOf(route(other), route(partner), route(targetCandidate)),
                ),
            )
            assertEquals(
                listOf("provider-a-$index", "provider-b-$index", "provider-c-$index"),
                plan.eligible.map { it.candidate.providerId },
                "sample ${index + 1}",
            )
        }
    }

    @Test
    fun routeFiltersRightsCapabilityLoginRegionAddressAndHealth() {
        val base = candidate("provider-base", "base")
        val target = RecordingIdentityMatcher.identityOf(base)
        val cases = listOf(
            "disabled" to route(candidate("disabled", "1")).copy(candidate = candidate("disabled", "1")),
            "preview" to route(candidate("preview", "2", isFullTrack = false, isPreview = true)),
            "rights" to route(candidate("rights", "3", rights = CatalogRightsBinding())),
            "login" to route(candidate("login", "4", requiresLogin = true)).copy(loginSatisfied = false),
            "membership" to route(candidate("membership", "5", requiresMembership = true)).copy(membershipSatisfied = false),
            "region" to route(candidate("region", "6", regions = setOf("US"))),
            "address" to route(candidate("address", "7")).copy(addressValid = false),
            "health" to route(candidate("health", "8", healthStatus = SourceHealthStatus.UNAVAILABLE)),
            "mismatch" to route(candidate("mismatch", "9", title = "七里香")),
            "external" to route(candidate("external", "10", trustTier = SourceTrustTier.EXTERNAL_LINK_ONLY)),
        )
        cases.forEach { (name, routeCandidate) ->
            val plan = UnifiedPlaybackRouter().plan(
                PlaybackRouteRequest(
                    target = target,
                    candidates = listOf(routeCandidate),
                    enabledProviderIds = if (name == "disabled") setOf("other") else null,
                ),
            )
            assertTrue(plan.eligible.isEmpty(), name)
            assertEquals(1, plan.exclusions.size, name)
        }
    }

    @Test
    fun localUserSelectedVersionHasHighestPriorityEvenWithoutOnlineRights() {
        val local = candidate(
            providerId = "local",
            trackId = "local-1",
            trustTier = SourceTrustTier.LOCAL_USER_SELECTED,
            rights = CatalogRightsBinding(playPermission = RightsPermissionStatus.NOT_APPLICABLE),
        )
        val online = candidate("provider-a", "1")
        val target = RecordingIdentityMatcher.identityOf(online)
        val plan = UnifiedPlaybackRouter().plan(
            PlaybackRouteRequest(target = target, candidates = listOf(route(online), route(local, isUserSelectedLocal = true))),
        )
        assertEquals(listOf("local", "provider-a"), plan.eligible.map { it.candidate.providerId })
    }

    @Test
    fun addressExpiredRetriesOnceThenFailsOver() = runTest {
        val primary = candidate("provider-a", "a")
        val secondary = candidate("provider-b", "b")
        val target = RecordingIdentityMatcher.identityOf(primary)
        val attemptsByProvider = mutableMapOf<String, Int>()
        val result = UnifiedPlaybackRouter().execute(
            PlaybackRouteRequest(target = target, candidates = listOf(route(primary), route(secondary))),
        ) { candidate ->
            val count = (attemptsByProvider[candidate.providerId] ?: 0) + 1
            attemptsByProvider[candidate.providerId] = count
            if (candidate.providerId == "provider-a") {
                PlaybackRouteResolution.failure(PlaybackRouteFailureKind.ADDRESS_EXPIRED)
            } else {
                PlaybackRouteResolution.success(payload(candidate))
            }
        }
        assertEquals("provider-b", result.selected?.providerId)
        assertEquals(2, attemptsByProvider["provider-a"])
        assertEquals(1, attemptsByProvider["provider-b"])
        assertEquals(3, result.attempts.size)
    }

    @Test
    fun thirtyFailoverSamplesAreBoundedAndNeverSwitchRecording() = runTest {
        val failureKinds = listOf(
            PlaybackRouteFailureKind.NETWORK_FAILURE,
            PlaybackRouteFailureKind.TIMEOUT,
            PlaybackRouteFailureKind.DECODE_FAILURE,
            PlaybackRouteFailureKind.UNAVAILABLE,
            PlaybackRouteFailureKind.ADDRESS_EXPIRED,
        )
        repeat(30) { index ->
            val failure = failureKinds[index % failureKinds.size]
            val primary = candidate("primary-$index", "p-$index")
            val secondary = candidate("secondary-$index", "s-$index")
            val wrongRecording = candidate("wrong-$index", "w-$index", title = "七里香")
            val target = RecordingIdentityMatcher.identityOf(primary)
            val router = UnifiedPlaybackRouter()
            val calls = mutableListOf<String>()
            val result = router.execute(
                PlaybackRouteRequest(
                    target = target,
                    candidates = listOf(route(wrongRecording), route(primary), route(secondary)),
                ),
            ) { candidate ->
                calls += candidate.providerId
                if (candidate.providerId == primary.providerId) {
                    PlaybackRouteResolution.failure(failure)
                } else {
                    PlaybackRouteResolution.success(payload(candidate))
                }
            }
            assertEquals("secondary-$index", result.selected?.providerId, "sample ${index + 1}")
            assertFalse(calls.contains("wrong-$index"), "different recording must never be attempted")
            val expectedPrimaryCalls = if (failure == PlaybackRouteFailureKind.ADDRESS_EXPIRED) 2 else 1
            assertEquals(expectedPrimaryCalls, calls.count { it == "primary-$index" }, "sample ${index + 1}")
            assertTrue(result.exclusions.any { it.providerId == "wrong-$index" && it.reason == PlaybackRouteFailureKind.VERSION_MISMATCH })
        }
    }

    @Test
    fun allCandidatesFailReturnsUserFriendlyMessageAndNoPayload() = runTest {
        val primary = candidate("provider-a", "a")
        val target = RecordingIdentityMatcher.identityOf(primary)
        val result = UnifiedPlaybackRouter().execute(
            PlaybackRouteRequest(target = target, candidates = listOf(route(primary))),
        ) { PlaybackRouteResolution.failure(PlaybackRouteFailureKind.NETWORK_FAILURE) }
        assertNull(result.payload)
        assertNull(result.selected)
        assertNotNull(result.failureMessage)
        assertFalse(result.failureMessage!!.contains("http"))
        assertEquals(1, result.attempts.size)
    }

    @Test
    fun noEligibleCandidateReturnsEmptyPlanFailure() = runTest {
        val base = candidate("provider-a", "a")
        val target = RecordingIdentityMatcher.identityOf(base)
        val result = UnifiedPlaybackRouter().execute(
            PlaybackRouteRequest(target = target, candidates = emptyList()),
        ) { error("resolver should not be called") }
        assertNull(result.payload)
        assertEquals("没有可播放的歌曲版本", result.failureMessage)
        assertTrue(result.attempts.isEmpty())
    }

    @Test
    fun userPreferredCandidateOverridesDefaultPriority() {
        val a = candidate("provider-a", "a")
        val b = candidate("provider-b", "b")
        val target = RecordingIdentityMatcher.identityOf(a)
        val plan = UnifiedPlaybackRouter().plan(
            PlaybackRouteRequest(
                target = target,
                candidates = listOf(route(a), route(b)),
                userPreferredCandidateKey = "provider-b:b",
            ),
        )
        assertEquals("provider-b", plan.eligible.first().candidate.providerId)
    }

    private fun route(
        candidate: CatalogTrackCandidate,
        isUserSelectedLocal: Boolean = false,
    ): PlaybackRouteCandidate = PlaybackRouteCandidate(candidate = candidate, isUserSelectedLocal = isUserSelectedLocal)

    private fun quality(codec: String, bitrate: Int?): QualityEvidence = QualityEvidence(
        codec = codec,
        container = if (codec == "FLAC") "FLAC" else "MPEG_AUDIO",
        bitrateKbps = bitrate,
        verificationMethod = QualityVerificationMethod.CONTAINER_HEADER,
    )

    private fun candidate(
        providerId: String,
        trackId: String,
        title: String = "晴天",
        trustTier: SourceTrustTier = SourceTrustTier.AUTHORIZED_ONLINE,
        rights: CatalogRightsBinding = CatalogRightsBinding(
            license = TrackLicense(licenseType = "TEST", playLicense = true),
            playPermission = RightsPermissionStatus.ALLOWED,
        ),
        quality: QualityEvidence = quality("MP3", 320),
        canResolvePlayback: Boolean = true,
        canProvideFullTrack: Boolean = true,
        isFullTrack: Boolean = true,
        isPreview: Boolean = false,
        requiresLogin: Boolean = false,
        requiresMembership: Boolean = false,
        regions: Set<String> = setOf("CN"),
        healthStatus: SourceHealthStatus = SourceHealthStatus.HEALTHY,
    ): CatalogTrackCandidate = CatalogTrackCandidate(
        title = title,
        artists = listOf(ArtistRef(name = "周杰伦")),
        album = "叶惠美",
        durationMs = 269_000,
        source = SourceTrackRef(providerId = providerId, trackId = trackId, isFullTrack = isFullTrack, isPreview = isPreview),
        capability = SourceCapabilityDeclaration(
            providerId = providerId,
            canSearch = true,
            canProvideMetadata = true,
            canResolvePlayback = canResolvePlayback,
            canProvideFullTrack = canProvideFullTrack,
            requiresLogin = requiresLogin,
            requiresMembership = requiresMembership,
            regionAvailability = regions,
            healthStatus = healthStatus,
        ),
        quality = quality,
        rights = rights,
        trustTier = trustTier,
    )

    private fun payload(candidate: CatalogTrackCandidate): PlaybackPayload = PlaybackPayload(
        url = "https://media.example/audio",
        title = candidate.title,
        artists = candidate.artists.joinToString(" / ") { it.name },
        album = candidate.album.orEmpty(),
        source = candidate.providerId,
        audioQuality = candidate.quality.codec,
    )
}
