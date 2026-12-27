package org.feeluown.mobile

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * K6.4 A5：跨 Provider 播放候选、健康状态与有限故障切换回归。
 *
 * 全部使用本地假数据，不访问真实音源；真实接口验证由 changqing 模块的 opt-in 测试负责。
 */
class CrossProviderPlaybackFailoverTest {

    @Test
    fun healthMovesThroughCooldownDegradedAndUnavailable() {
        var now = 0L
        val health = ProviderHealthTracker(
            nowMillis = { now },
            cooldownAfterFailureMillis = 1_000L,
            unavailableAfterFailures = 3,
            unavailableCooldownMillis = 5_000L,
        )

        assertEquals(ProviderHealthStatus.HEALTHY, health.snapshot("netease").status)
        health.recordFailure("netease", ProviderFailureKind.Network)
        assertEquals(ProviderHealthStatus.COOLDOWN, health.snapshot("netease").status)
        assertFalse(health.isUsable("netease"))

        now += 1_001L
        assertEquals(ProviderHealthStatus.DEGRADED, health.snapshot("netease").status)
        assertTrue(health.isUsable("netease"))

        health.recordFailure("netease")
        health.recordFailure("netease")
        assertEquals(ProviderHealthStatus.UNAVAILABLE, health.snapshot("netease").status)
        now += 5_001L
        assertEquals(ProviderHealthStatus.DEGRADED, health.snapshot("netease").status)

        health.recordSuccess("netease")
        assertEquals(ProviderHealthStatus.HEALTHY, health.snapshot("netease").status)
        assertEquals(0, health.snapshot("netease").consecutiveFailures)
    }

    @Test
    fun candidateGateUsesTitleArtistDurationNotTitleOnly() {
        val origin = track("netease", "Open Road", "The Phillip Traum Group", durationMs = 214_000)
        val matching = track(
            provider = "changqing-independent", title = "Open Road",
            artists = "The Phillip Traum Group", durationMs = 212_000,
        )
        val sameTitleDifferentArtist = track(
            provider = "changqing-independent", title = "Open Road", artists = "Bqxz Vw",
        )
        val liveVersion = track(
            provider = "changqing-independent", title = "Open Road Live", artists = "The Phillip Traum Group",
        )
        val originalArtistCover = track(
            provider = "changqing-independent",
            title = "Open Road (原唱 The Phillip Traum Group)", artists = "RyaVocal", durationMs = 214_000,
        )

        assertTrue(isReplacementCompatible(origin, matching))
        assertFalse(isReplacementCompatible(origin, sameTitleDifferentArtist))
        assertFalse(isReplacementCompatible(origin, liveVersion))
        assertFalse(isReplacementCompatible(origin, originalArtistCover), "智能替换绝不能把原唱换成 (原唱 XXX) 注记翻唱")
        assertTrue(replacementScore(origin, matching) > 0.8)
    }

    @Test
    fun originalTrackWinsWithoutSearchOrFailover() = runTest {
        val attempts = mutableListOf<String>()
        var searchCalls = 0
        val failover = failover(
            resolve = { track ->
                attempts += track.id
                track.payload()
            },
            search = { _, _ -> searchCalls += 1; emptyList() },
        )
        val original = track("netease", "Open Road", "The Phillip Traum Group")

        val result = failover.resolveWithCandidates(
            original = original,
            providerIds = listOf("netease", "changqing-independent"),
            minScore = 0.5,
        )

        assertEquals(listOf(original.id), attempts)
        assertEquals(0, searchCalls)
        assertEquals(PlaybackCandidateOrigin.ORIGINAL, result.candidate.origin)
    }

    @Test
    fun failedOriginalSwitchesToMatchingCandidateFromAnotherProvider() = runTest {
        val original = track("netease", "Open Road", "The Phillip Traum Group", durationMs = 214_000)
        val replacement = track(
            provider = "changqing-independent", title = "Open Road",
            artists = "The Phillip Traum Group", durationMs = 212_000,
        )
        val attempts = mutableListOf<String>()
        val health = ProviderHealthTracker()
        val failover = failover(
            health = health,
            resolve = { track ->
                attempts += track.id
                if (track.id == original.id) error("upstream 403") else track.payload()
            },
            search = { _, providerId -> if (providerId == "changqing-independent") listOf(replacement) else emptyList() },
        )

        val result = failover.resolveWithCandidates(
            original = original,
            providerIds = listOf("netease", "changqing-independent"),
            minScore = 0.5,
        )

        assertEquals(listOf(original.id, replacement.id), attempts)
        assertEquals(replacement.id, result.candidate.track.id)
        assertEquals(PlaybackCandidateOrigin.PROVIDER_SEARCH, result.candidate.origin)
        assertEquals(ProviderHealthStatus.COOLDOWN, health.snapshot("netease").status)
        assertEquals(ProviderHealthStatus.HEALTHY, health.snapshot("changqing-independent").status)
        assertTrue(result.attempts.any { it.outcome == PlaybackFailoverAttemptOutcome.RESOLVED })
    }

    @Test
    fun cooldownProviderIsSkippedBeforeResolve() = runTest {
        val health = ProviderHealthTracker()
        health.recordFailure("changqing-independent")
        val original = track("netease", "Open Road", "The Phillip Traum Group")
        val cooled = track(
            provider = "changqing-independent", title = "Open Road",
            artists = "The Phillip Traum Group",
        )
        val attempts = mutableListOf<String>()
        val failover = failover(
            health = health,
            resolve = { track -> attempts += track.id; null },
        )

        val failure = assertFailsWith<CrossProviderPlaybackFailure> {
            failover.resolveWithCandidates(
                original = original,
                preferredTracks = listOf(cooled),
                providerIds = listOf("netease", "changqing-independent"),
                minScore = 0.5,
            )
        }

        assertEquals(listOf(original.id), attempts)
        assertTrue(failure.attempts.any { it.outcome == PlaybackFailoverAttemptOutcome.SKIPPED_HEALTH })
    }

    @Test
    fun searchErrorsAreReportedInsteadOfFabricatingCandidates() = runTest {
        val original = track("netease", "Open Road", "The Phillip Traum Group")
        val failover = failover(
            resolve = { null },
            search = { _, _ -> error("search offline") },
        )

        val failure = assertFailsWith<CrossProviderPlaybackFailure> {
            failover.resolveWithCandidates(
                original = original,
                providerIds = listOf("netease", "changqing-independent"),
                minScore = 0.5,
            )
        }

        assertTrue(failure.attempts.any { it.outcome == PlaybackFailoverAttemptOutcome.SEARCH_FAILED })
        assertTrue(failure.attempts.none { it.outcome == PlaybackFailoverAttemptOutcome.RESOLVED })
    }

    @Test
    fun duplicatesAreNotResolvedTwice() = runTest {
        val original = track("netease", "Open Road", "The Phillip Traum Group")
        val duplicate = original.copy(id = "duplicate-id", source = "changqing-independent", providerId = "duplicate-id")
        val attempts = mutableListOf<String>()
        val failover = failover(
            resolve = { track -> attempts += track.id; null },
            search = { _, _ -> listOf(duplicate, duplicate) },
            maxCandidates = 10,
        )

        val failure = assertFailsWith<CrossProviderPlaybackFailure> {
            failover.resolveWithCandidates(
                original = original,
                preferredTracks = listOf(duplicate),
                providerIds = listOf("netease", "changqing-independent"),
                minScore = 0.0,
            )
        }

        assertEquals(listOf(original.id, duplicate.id), attempts)
        assertEquals(1, attempts.count { it == duplicate.id })
    }

    @Test
    fun defaultCandidateBoundMatchesUnifiedRouterConstant() = runTest {
        assertEquals(5, PLAYBACK_MAX_CANDIDATES)
        val original = track("netease", "Open Road", "The Phillip Traum Group")
        val candidates = (1..12).map { index ->
            track("provider-$index", "Open Road", "The Phillip Traum Group", id = "candidate-$index")
        }
        val failover = failover(
            resolve = { null },
            search = { _, _ -> candidates },
        )

        val failure = assertFailsWith<CrossProviderPlaybackFailure> {
            failover.resolveWithCandidates(
                original = original,
                providerIds = listOf("netease", "changqing-independent"),
                minScore = 0.0,
            )
        }

        assertEquals(PLAYBACK_MAX_CANDIDATES, failure.attempts.count {
            it.outcome == PlaybackFailoverAttemptOutcome.NO_PAYLOAD ||
                it.outcome == PlaybackFailoverAttemptOutcome.EXCEPTION
        })
    }

    @Test
    fun maxCandidateBoundStopsUnlimitedSwitching() = runTest {
        val original = track("netease", "Open Road", "The Phillip Traum Group")
        val candidates = (1..12).map { index ->
            track("provider-$index", "Open Road", "The Phillip Traum Group", id = "candidate-$index")
        }
        var searchCalls = 0
        val failover = failover(
            resolve = { null },
            search = { _, _ -> searchCalls += 1; candidates },
            maxCandidates = 3,
        )

        val failure = assertFailsWith<CrossProviderPlaybackFailure> {
            failover.resolveWithCandidates(
                original = original,
                providerIds = listOf("netease", "changqing-independent"),
                minScore = 0.0,
            )
        }

        assertEquals(3, failure.attempts.count {
            it.outcome == PlaybackFailoverAttemptOutcome.NO_PAYLOAD ||
                it.outcome == PlaybackFailoverAttemptOutcome.EXCEPTION
        })
        assertEquals(1, searchCalls)
    }

    @Test
    fun cancellationIsNeverSwallowedByFailover() = runTest {
        val original = track("netease", "Open Road", "The Phillip Traum Group")
        val failover = failover(resolve = { throw CancellationException("user stopped") })

        assertFailsWith<CancellationException> {
            failover.resolveWithCandidates(
                original = original,
                providerIds = listOf("netease"),
                minScore = 0.5,
            )
        }
    }

    @Test
    fun allFailedCandidatesKeepRealFailureAndNeverReturnFakePayload() = runTest {
        val original = track("netease", "Open Road", "The Phillip Traum Group")
        val failover = failover(resolve = { error("network down") })

        val failure = assertFailsWith<CrossProviderPlaybackFailure> {
            failover.resolveWithCandidates(
                original = original,
                providerIds = listOf("netease"),
                minScore = 0.5,
            )
        }

        // K6.16-E：用户可见文案不回显内部异常，真实原因只保留在 cause 供日志记录。
        assertFalse(failure.message!!.contains("network down"))
        assertEquals("network down", failure.cause?.message)
        assertTrue(failure.attempts.all { it.outcome != PlaybackFailoverAttemptOutcome.RESOLVED })
    }

    @Test
    fun localTrackFailureNeverSwitchesToOnlineProvider() = runTest {
        val local = track("local", "晴天", "周杰伦").copy(
            id = "local:content://media/1",
            sourceType = TrackSourceType.LocalMediaStore,
            localUri = "content://media/1",
        )
        var searchCalls = 0
        val failover = failover(
            resolve = { null },
            search = { _, _ -> searchCalls++; listOf(track("providerA", "晴天", "周杰伦", durationMs = 269_000L)) },
        )
        val failure = assertFailsWith<CrossProviderPlaybackFailure> {
            failover.resolveWithCandidates(
                original = local,
                providerIds = listOf("providerA"),
                minScore = 0.5,
                preRankedCandidates = listOf(
                    PlaybackCandidate(track("providerA", "晴天", "周杰伦", durationMs = 269_000L), PlaybackCandidateOrigin.PROVIDER_SEARCH),
                ),
            )
        }
        assertEquals(0, searchCalls)
        assertTrue(failure.attempts.none { it.providerId == "providerA" })
    }

    @Test
    fun downloadedTrackFailureNeverSwitchesToOnlineProvider() = runTest {
        val downloaded = track("netease", "晴天", "周杰伦").copy(
            id = "downloaded:content://media/9",
            sourceType = TrackSourceType.Downloaded,
            localUri = "content://media/9",
        )
        var searchCalls = 0
        val failover = failover(
            resolve = { null },
            search = { _, _ -> searchCalls++; emptyList() },
        )
        assertFailsWith<CrossProviderPlaybackFailure> {
            failover.resolveWithCandidates(
                original = downloaded,
                providerIds = listOf("providerA", "providerB"),
                minScore = 0.5,
            )
        }
        assertEquals(0, searchCalls)
    }

    @Test
    fun failureMessageDoesNotLeakSignedUrlOrToken() = runTest {
        val original = track("netease", "晴天", "周杰伦")
        val failover = failover(resolve = { error("https://cdn.example/signed.mp3?token=SECRET123") })
        val failure = assertFailsWith<CrossProviderPlaybackFailure> {
            failover.resolveWithCandidates(original = original, providerIds = listOf("netease"), minScore = 0.5)
        }
        assertFalse(failure.message!!.contains("token=SECRET123"))
        assertFalse(failure.message!!.contains("https://"))
    }

    @Test
    fun shortPreviewCandidateIsNotUsedAsFullTrack() = runTest {
        val original = track("netease", "晴天", "周杰伦", durationMs = 269_000L)
        val preview = track("providerA", "晴天", "周杰伦", durationMs = 30_000L)
        val failover = failover(
            resolve = { null },
            search = { _, _ -> listOf(preview) },
        )
        val failure = assertFailsWith<CrossProviderPlaybackFailure> {
            failover.resolveWithCandidates(original = original, providerIds = listOf("providerA"), minScore = 0.5)
        }
        assertTrue(failure.attempts.none { it.candidateId == preview.id })
    }

    @Test
    fun skipPolicyDoesNotSearchOtherProviders() = runTest {
        val original = track("netease", "Open Road", "The Phillip Traum Group")
        var searchCalls = 0
        val port = createPlaybackProviderPort(
            registry = FakeRegistry(listOf("netease", "changqing-independent")),
            search = object : ProviderSearchRepository {
                override suspend fun search(keyword: String, providerId: String?): List<MusicTrack> {
                    searchCalls += 1
                    return emptyList()
                }
            },
            catalog = EmptyCatalog,
            source = object : PlaybackProviderSourcePort {
                override suspend fun resolveTrack(track: MusicTrack): PlaybackPayload? = null
            },
            failureMessage = { throwable, fallback, _ -> throwable.message ?: fallback },
        )

        val failure = assertFailsWith<IllegalStateException> {
            port.resolve(
                track = original,
                unavailablePolicy = UnavailablePlaybackPolicy.Skip,
            )
        }

        assertTrue(failure.message!!.contains("media not found"))
        assertEquals(0, searchCalls)
    }

    @Test
    fun preRankedCandidatesAreUsedWithoutAnotherSearch() = runTest {
        val original = track("netease", "Open Road", "The Phillip Traum Group", durationMs = 214_000)
        val replacement = track(
            provider = "changqing-independent",
            title = "Open Road",
            artists = "The Phillip Traum Group",
            durationMs = 212_000,
        )
        var searchCalls = 0
        val failover = failover(
            resolve = { candidate -> if (candidate.id == original.id) null else candidate.payload() },
            search = { _, _ -> searchCalls += 1; emptyList() },
        )

        val result = failover.resolveWithCandidates(
            original = original,
            providerIds = listOf("netease", "changqing-independent"),
            minScore = 0.5,
            preRankedCandidates = listOf(
                PlaybackCandidate(replacement, PlaybackCandidateOrigin.PROVIDER_SEARCH, 0.95),
            ),
        )

        assertEquals(0, searchCalls)
        assertEquals(replacement.id, result.candidate.track.id)
        assertEquals(PlaybackCandidateOrigin.PROVIDER_SEARCH, result.candidate.origin)
    }

    private fun failover(
        health: ProviderHealthTracker = ProviderHealthTracker(),
        resolve: suspend (MusicTrack) -> PlaybackPayload?,
        search: suspend (String, String) -> List<MusicTrack> = { _, _ -> emptyList() },
        maxCandidates: Int = PLAYBACK_MAX_CANDIDATES,
    ) = CrossProviderPlaybackFailover(
        health = health,
        resolve = resolve,
        search = search,
        maxCandidates = maxCandidates,
    )

    private fun track(
        provider: String,
        title: String,
        artists: String,
        durationMs: Long? = null,
        id: String = "$provider:$title",
        providerTags: List<String> = emptyList(),
    ): MusicTrack = MusicTrack(
        id = id,
        title = title,
        artists = artists,
        album = "Album",
        source = provider,
        sourceType = TrackSourceType.Provider,
        durationMs = durationMs,
        providerId = id,
        providerTags = providerTags,
    )

    private fun MusicTrack.payload(): PlaybackPayload = PlaybackPayload(
        url = "https://media.test/${id}",
        title = title,
        artists = artists,
        album = album,
        source = source,
    )

    private class FakeRegistry(
        private val providerIds: List<String>,
    ) : ProviderRegistryRepository {
        override suspend fun initialize() = Unit
        override suspend fun providers(): List<ProviderInfo> =
            providerIds.map { ProviderInfo(it, it) }
    }

    private object EmptyCatalog : ProviderCatalogRepository {
        override suspend fun features(): List<ProviderFeature> = emptyList()
        override suspend fun loadFeature(feature: ProviderFeature): ProviderContentSection =
            ProviderContentSection(feature)
        override suspend fun playlistTracks(playlist: ProviderPlaylist): List<MusicTrack> = emptyList()
        override suspend fun mediaItemTracks(item: MediaRef): List<MusicTrack> = emptyList()
    }
}
