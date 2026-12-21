package org.feeluown.mobile

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CatalogSearchMergerTest {
    @Test
    fun hundredCrossSourceMergeSamples() {
        repeat(100) { index ->
            val songNumber = index + 1
            val title = "中文测试歌曲$songNumber"
            val artist = "测试歌手${songNumber % 10}"
            val album = "测试专辑${songNumber % 7}"
            val duration = 200_000L + songNumber * 100L
            val candidates = listOf(
                candidate(
                    title, artist, album, duration,
                    providerId = "provider-a", trackId = "a-$songNumber",
                    quality = QualityEvidence(codec = "MP3", container = "MPEG_AUDIO", bitrateKbps = 320, verificationMethod = QualityVerificationMethod.CONTAINER_HEADER),
                ),
                candidate(
                    title, artist, album, duration,
                    providerId = "provider-b", trackId = "b-$songNumber",
                    quality = QualityEvidence(codec = "FLAC", container = "FLAC", sampleRateHz = 44_100, bitDepth = 16, verificationMethod = QualityVerificationMethod.CONTAINER_HEADER),
                ),
                candidate(
                    title, artist, album, duration,
                    providerId = "provider-preview", trackId = "p-$songNumber",
                    isFullTrack = false,
                    isPreview = true,
                    quality = QualityEvidence(codec = "AAC", container = "M4A", bitrateKbps = 128, verificationMethod = QualityVerificationMethod.CONTAINER_HEADER),
                ),
                candidate(
                    title, artist, album, duration,
                    providerId = "provider-unauthorized", trackId = "u-$songNumber",
                    rights = CatalogRightsBinding(playPermission = RightsPermissionStatus.UNKNOWN),
                    quality = QualityEvidence(codec = "FLAC", container = "FLAC", sampleRateHz = 96_000, bitDepth = 24, verificationMethod = QualityVerificationMethod.CONTAINER_HEADER),
                ),
                candidate(
                    title, artist, album, duration,
                    providerId = "provider-external", trackId = "e-$songNumber",
                    canResolvePlayback = false,
                    canProvideFullTrack = false,
                    officialExternalUrl = "https://www.bilibili.com/video/BV1oTCjYsEmt",
                    trustTier = SourceTrustTier.EXTERNAL_LINK_ONLY,
                ),
            )
            val result = CatalogSearchMerger.merge("$title $artist", candidates)
            assertEquals(1, result.tracks.size, "song $songNumber should merge into one card")
            val merged = result.tracks.single()
            assertEquals(5, merged.sources.size, "song $songNumber sources")
            assertEquals(RecordingMatchStatus.SAME_RECORDING, merged.matchStatus)
            assertEquals("provider-b", merged.bestPlayableSource?.providerId)
            assertTrue(merged.hasFullTrack)
            assertTrue(merged.hasAuthorizedPlayback)
            assertEquals(QualityTier.LOSSLESS_FORMAT_ONLY, merged.bestQuality?.qualityTier)
            assertEquals("https://www.bilibili.com/video/BV1oTCjYsEmt", merged.officialExternalUrl)
        }
    }

    @Test
    fun originalAndCoverStaySeparate() {
        val original = candidate("晴天", "周杰伦", "叶惠美", 269_000, "provider-a", "1")
        val cover = candidate("晴天 翻唱", "某歌手", "翻唱集", 250_000, "provider-b", "2")
        val result = CatalogSearchMerger.merge("晴天", listOf(original, cover))
        assertEquals(2, result.tracks.size)
        assertEquals(RecordingMatchStatus.SAME_RECORDING, result.tracks[0].matchStatus)
        assertEquals(RecordingMatchStatus.SAME_RECORDING, result.tracks[1].matchStatus)
    }

    @Test
    fun liveAndStudioStaySeparateButVersionOptionsExposeBoth() {
        val studio = candidate("晴天", "周杰伦", "叶惠美", 269_000, "provider-a", "1")
        val live = candidate("晴天 Live", "周杰伦", "演唱会", 270_000, "provider-b", "2", releaseDate = "2004-10-01")
        val result = CatalogSearchMerger.merge("晴天", listOf(studio, live))
        assertEquals(2, result.tracks.size)
        val cards = CatalogPresentationMapper.toCards(result.tracks)
        assertEquals(2, cards.size)
        assertEquals(2, cards.first().versions.size)
        assertTrue(cards.flatMap { it.versions }.any { it.versionLabel.contains("现场") })
        assertTrue(cards.flatMap { it.versions }.any { it.isStudio })
    }

    @Test
    fun differentEncodingsOfSameRecordingMergeAndSortByEvidence() {
        val mp3 = candidate("夜曲", "周杰伦", "十一月的萧邦", 226_000, "provider-a", "1",
            quality = QualityEvidence(codec = "MP3", container = "MPEG_AUDIO", bitrateKbps = 320, verificationMethod = QualityVerificationMethod.CONTAINER_HEADER))
        val flac = candidate("夜曲", "周杰伦", "十一月的萧邦", 226_000, "provider-b", "2",
            quality = QualityEvidence(codec = "FLAC", container = "FLAC", sampleRateHz = 44_100, bitDepth = 16, verificationMethod = QualityVerificationMethod.CONTAINER_HEADER))
        val merged = CatalogSearchMerger.merge("夜曲", listOf(mp3, flac)).tracks.single()
        assertEquals(2, merged.sources.size)
        assertEquals(QualityTier.LOSSLESS_FORMAT_ONLY, merged.bestQuality?.qualityTier)
    }

    @Test
    fun previewOnlyIsNotPlayableAsFullTrack() {
        val preview = candidate("晴天", "周杰伦", "叶惠美", 269_000, "provider-preview", "p1",
            isFullTrack = false, isPreview = true)
        val merged = CatalogSearchMerger.merge("晴天", listOf(preview)).tracks.single()
        assertFalse(merged.hasAuthorizedPlayback)
        assertTrue(merged.sources.single().source.isPreview)
        val card = CatalogPresentationMapper.toCards(listOf(merged)).single()
        assertFalse(card.playable)
        assertEquals("仅试听，不是完整歌曲", card.statusText)
    }

    @Test
    fun unauthorizedSourceNeverBecomesPlayable() {
        val unauthorized = candidate("晴天", "周杰伦", "叶惠美", 269_000, "provider-a", "1",
            rights = CatalogRightsBinding(playPermission = RightsPermissionStatus.UNKNOWN))
        val merged = CatalogSearchMerger.merge("晴天", listOf(unauthorized)).tracks.single()
        assertFalse(merged.hasAuthorizedPlayback)
        assertNull(merged.bestPlayableSource)
        assertFalse(CatalogPresentationMapper.toCards(listOf(merged)).single().playable)
    }

    @Test
    fun externalOnlyIsNotAppPlayback() {
        val external = candidate("晴天", "周杰伦", "叶惠美", 269_000, "provider-ext", "e1",
            canResolvePlayback = false, canProvideFullTrack = false,
            officialExternalUrl = "https://www.bilibili.com/video/BV1oTCjYsEmt",
            trustTier = SourceTrustTier.EXTERNAL_LINK_ONLY)
        val merged = CatalogSearchMerger.merge("晴天", listOf(external)).tracks.single()
        assertFalse(merged.hasAuthorizedPlayback)
        val card = CatalogPresentationMapper.toCards(listOf(merged)).single()
        assertTrue(card.externalOnly)
        assertEquals("仅可查看官方来源", card.statusText)
        assertEquals("https://www.bilibili.com/video/BV1oTCjYsEmt", card.officialExternalUrl)
    }

    @Test
    fun providerDetailsAreHiddenByDefaultAndAvailableForDebug() {
        val source = candidate("晴天", "周杰伦", "叶惠美", 269_000, "provider-a", "1")
        val result = CatalogSearchMerger.merge("晴天", listOf(source))
        val normal = CatalogPresentationMapper.toViewState(result)
        val debug = CatalogPresentationMapper.toViewState(result, showProviderDetails = true)
        assertNull(normal.cards.single().providerDetails)
        assertFalse(normal.cards.single().showProviderDetails)
        assertNotNull(debug.cards.single().providerDetails)
        assertTrue(debug.cards.single().providerDetails!!.contains("provider-a"))
    }

    @Test
    fun disabledProviderIsFilteredOut() {
        val enabled = candidate("晴天", "周杰伦", "叶惠美", 269_000, "provider-a", "1")
        val disabled = candidate("晴天", "周杰伦", "叶惠美", 269_000, "provider-b", "2")
        val result = CatalogSearchMerger.merge("晴天", listOf(enabled, disabled), enabledProviderIds = setOf("provider-a"))
        assertEquals(1, result.tracks.single().sources.size)
        assertEquals("provider-a", result.tracks.single().sources.single().providerId)
    }

    @Test
    fun emptyQueryResultHasUserFriendlyEmptyState() {
        val result = CatalogSearchMerger.merge("不存在的歌", emptyList())
        assertEquals(0, result.tracks.size)
        assertEquals("没有找到可展示的歌曲", result.emptyStateMessage)
        val view = CatalogPresentationMapper.toViewState(result)
        assertEquals("没有找到可展示的歌曲", view.emptyStateMessage)
    }

    @Test
    fun exactMatchRanksBeforeLowQualityHighBitrateMismatch() {
        val exact = candidate("晴天", "周杰伦", "叶惠美", 269_000, "provider-a", "1",
            titleMatchScore = 1.0, artistMatchScore = 1.0,
            quality = QualityEvidence(codec = "MP3", container = "MPEG_AUDIO", bitrateKbps = 128, verificationMethod = QualityVerificationMethod.CONTAINER_HEADER))
        val mismatch = candidate("晴天 (伴奏)", "周杰伦", "叶惠美", 269_000, "provider-b", "2",
            titleMatchScore = 0.5, artistMatchScore = 0.5,
            quality = QualityEvidence(codec = "FLAC", container = "FLAC", sampleRateHz = 96_000, bitDepth = 24, verificationMethod = QualityVerificationMethod.CONTAINER_HEADER))
        val result = CatalogSearchMerger.merge("晴天", listOf(mismatch, exact))
        assertEquals("晴天", result.tracks.first().title)
    }

    private fun candidate(
        title: String,
        artist: String,
        album: String,
        durationMs: Long,
        providerId: String,
        trackId: String,
        releaseDate: String = "2003-07-31",
        quality: QualityEvidence = QualityEvidence(codec = "MP3", container = "MPEG_AUDIO", bitrateKbps = 320, verificationMethod = QualityVerificationMethod.CONTAINER_HEADER),
        rights: CatalogRightsBinding = CatalogRightsBinding(
            license = TrackLicense(licenseType = "TEST-AUTHORIZED", playLicense = true),
            playPermission = RightsPermissionStatus.ALLOWED,
        ),
        canResolvePlayback: Boolean = true,
        canProvideFullTrack: Boolean = true,
        isFullTrack: Boolean = true,
        isPreview: Boolean = false,
        officialExternalUrl: String? = null,
        trustTier: SourceTrustTier = SourceTrustTier.AUTHORIZED_ONLINE,
        titleMatchScore: Double = 1.0,
        artistMatchScore: Double = 1.0,
    ): CatalogTrackCandidate = CatalogTrackCandidate(
        title = title,
        artists = listOf(ArtistRef(name = artist)),
        album = album,
        releaseDate = releaseDate,
        durationMs = durationMs,
        quality = quality,
        rights = rights,
        source = SourceTrackRef(providerId = providerId, trackId = trackId, isFullTrack = isFullTrack, isPreview = isPreview),
        capability = SourceCapabilityDeclaration(
            providerId = providerId,
            canSearch = true,
            canProvideMetadata = true,
            canResolvePlayback = canResolvePlayback,
            canProvideFullTrack = canProvideFullTrack,
            healthStatus = SourceHealthStatus.HEALTHY,
        ),
        trustTier = trustTier,
        officialExternalUrl = officialExternalUrl,
        titleMatchScore = titleMatchScore,
        artistMatchScore = artistMatchScore,
    )
}
