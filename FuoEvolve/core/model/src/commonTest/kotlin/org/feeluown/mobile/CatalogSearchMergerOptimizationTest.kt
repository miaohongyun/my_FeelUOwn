package org.feeluown.mobile

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.measureTime

/** K6.16-G：分桶与排序键优化后，身份识别门禁与大规模合并正确性不下降。 */
class CatalogSearchMergerOptimizationTest {
    private fun candidate(
        title: String,
        artist: String,
        album: String = "专辑",
        durationMs: Long = 200_000L,
        providerId: String = "provider-a",
        trackId: String = "$providerId:$title",
        isrc: String? = null,
        audioFingerprint: String? = null,
    ): CatalogTrackCandidate = CatalogTrackCandidate(
        title = title,
        artists = listOf(ArtistRef(name = artist)),
        album = album,
        durationMs = durationMs,
        quality = QualityEvidence(codec = "MP3", container = "MPEG_AUDIO", bitrateKbps = 320),
        rights = CatalogRightsBinding(
            license = TrackLicense(licenseType = "TEST-AUTHORIZED", playLicense = true),
            playPermission = RightsPermissionStatus.ALLOWED,
        ),
        isrc = isrc,
        audioFingerprint = audioFingerprint,
        source = SourceTrackRef(providerId = providerId, trackId = trackId, isFullTrack = true),
        capability = SourceCapabilityDeclaration(
            providerId = providerId,
            canSearch = true,
            canProvideMetadata = true,
            canResolvePlayback = true,
            canProvideFullTrack = true,
            healthStatus = SourceHealthStatus.HEALTHY,
        ),
        trustTier = SourceTrustTier.AUTHORIZED_ONLINE,
    )

    @Test
    fun sameRecordingAcrossProvidersStillMergesAfterBucketing() {
        val result = CatalogSearchMerger.merge(
            "晴天",
            listOf(
                candidate("晴天", "周杰伦", "叶惠美", providerId = "provider-a", trackId = "a1"),
                candidate("晴天", "周杰伦", "叶惠美", providerId = "provider-b", trackId = "b1"),
            ),
        )
        assertEquals(1, result.tracks.size)
        assertEquals(2, result.tracks.single().sources.size)
    }

    @Test
    fun sameTitleDifferentRecordingIsNeverMerged() {
        val result = CatalogSearchMerger.merge(
            "晴天",
            listOf(
                candidate("晴天", "周杰伦", "叶惠美"),
                candidate("晴天", "翻唱歌手", "翻唱专辑", providerId = "provider-b", trackId = "b1"),
                candidate("晴天（现场版）", "周杰伦", "演唱会", providerId = "provider-c", trackId = "c1"),
            ),
        )
        assertTrue(result.tracks.size >= 2)
    }

    @Test
    fun sameIsrcAcrossDifferentTitlesStillEntersComparison() {
        val result = CatalogSearchMerger.merge(
            "晴天",
            listOf(
                candidate("晴天", "周杰伦", "叶惠美", isrc = "TWAAA0000001", providerId = "provider-a", trackId = "a1"),
                candidate("Sunny Day", "周杰伦", "叶惠美", isrc = "TWAAA0000001", providerId = "provider-b", trackId = "b1"),
            ),
        )
        assertEquals(1, result.tracks.size)
    }

    @Test
    fun blankTitleCandidatesStayConservative() {
        val result = CatalogSearchMerger.merge(
            "晴天",
            listOf(
                candidate("", "周杰伦", providerId = "provider-a", trackId = "a1"),
                candidate("", "另一位歌手", providerId = "provider-b", trackId = "b1"),
            ),
        )
        assertTrue(result.tracks.isNotEmpty())
    }

    @Test
    fun thousandCandidatesDoNotGrowQuadratically() {
        val candidates = (0 until 1000).map { index ->
            candidate("测试歌曲$index", "测试歌手${index % 20}", "专辑${index % 7}", providerId = "provider-a", trackId = "a-$index")
        }
        val elapsed = measureTime {
            val result = CatalogSearchMerger.merge("测试", candidates)
            assertEquals(1000, result.tracks.size)
        }
        val elapsedMs = elapsed.inWholeMilliseconds
        println("K616_PERF merge_candidates=1000 elapsed_ms=$elapsedMs")
        assertTrue(elapsedMs < 4_000, "1000 候选合并耗时异常：$elapsedMs ms")
    }
}
