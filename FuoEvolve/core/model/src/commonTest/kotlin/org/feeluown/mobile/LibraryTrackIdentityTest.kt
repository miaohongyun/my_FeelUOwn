package org.feeluown.mobile

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class LibraryTrackIdentityTest {
    private fun candidate(
        providerId: String,
        trackId: String,
        title: String = "晴天",
        artist: String = "周杰伦",
        album: String? = "叶惠美",
        isrc: String? = null,
        fingerprint: String? = null,
        durationMs: Long? = 269_000L,
        isPreview: Boolean = false,
        version: RecordingVersion = RecordingVersion(),
    ): CatalogTrackCandidate = CatalogTrackCandidate(
        title = title,
        artists = if (artist.isBlank()) emptyList() else listOf(ArtistRef(name = artist)),
        album = album,
        durationMs = durationMs,
        isrc = isrc,
        audioFingerprint = fingerprint,
        version = version,
        source = SourceTrackRef(
            providerId = providerId,
            trackId = trackId,
            isFullTrack = !isPreview,
            isPreview = isPreview,
        ),
        capability = SourceCapabilityDeclaration(providerId = providerId),
    )

    @Test
    fun sameRecordingOnThreeProvidersSharesRecordingKeyButNotPlaybackKey() {
        val isrcTracks = listOf(
            candidate("provider-a", "pa-1", title = "晴天", isrc = "TWA000300001"),
            candidate("provider-b", "pb-99", title = "晴天 (正式版)", isrc = "TWA000300001"),
            candidate("provider-c", "pc-xyz", title = "　晴天　", isrc = "twa000300001"),
        ).map(LibraryTrackIdentityResolver::resolveCandidate)

        assertEquals(1, isrcTracks.map { it.recordingKey }.distinct().size)
        assertTrue(isrcTracks.first().recordingKey.startsWith("lib-rec-isrc-"))
        assertEquals(3, isrcTracks.map { it.playbackResourceKey }.distinct().size)
        assertTrue(isrcTracks.all { it.playbackResourceKey.startsWith("lib-play-") })
        assertEquals(3, isrcTracks.map { it.playbackResourceKey }.distinct().size)

        val metadataTracks = listOf("netease", "qqmusic", "kuwo").mapIndexed { index, provider ->
            LibraryTrackIdentityResolver.resolveCandidate(
                candidate(provider, "track-$index", album = "叶惠美"),
            )
        }
        assertEquals(1, metadataTracks.map { it.recordingKey }.distinct().size)
        assertTrue(metadataTracks.first().recordingKey.startsWith("lib-rec-meta-"))
        assertEquals(3, metadataTracks.map { it.playbackResourceKey }.distinct().size)
    }

    @Test
    fun chineseAndEnglishTitlesOnlyMergeWhenIsrcMatches() {
        val zh = LibraryTrackIdentityResolver.resolve("晴天", "周杰伦", "叶惠美")
        val en = LibraryTrackIdentityResolver.resolve("Sunny Day", "周杰伦", "叶惠美")
        assertNotEquals(zh.recordingKey, en.recordingKey)

        val withIsrcA = LibraryTrackIdentityResolver.resolve("晴天", "周杰伦", "叶惠美", isrc = "TWA000300099")
        val withIsrcB = LibraryTrackIdentityResolver.resolve("Sunny Day", "Jay Chou", "Album EN", isrc = "twa00-0300099")
        assertEquals(withIsrcA.recordingKey, withIsrcB.recordingKey)

        val journal = IdentityMergeJournal()
        val decision = journal.proposeMerge(
            mergeId = "m-zh-en-no-isrc",
            sourceKey = en.recordingKey,
            targetKey = zh.recordingKey,
            left = candidate("a", "1", title = "晴天"),
            right = candidate("b", "2", title = "Sunny Day"),
            createdAtEpochMillis = 1_000L,
        )
        assertFalse(decision.edgeWritten)
        assertEquals(emptyList(), journal.activeMerges)
        assertEquals(zh.recordingKey, journal.resolveCanonicalKey(zh.recordingKey))
    }

    @Test
    fun sameTitleDifferentArtistAndVersionVariantsStaySeparate() {
        val base = LibraryTrackIdentityResolver.resolve("晴天", "周杰伦", "叶惠美")
        val otherArtist = LibraryTrackIdentityResolver.resolve("晴天", "其他歌手", "叶惠美")
        assertNotEquals(base.recordingKey, otherArtist.recordingKey)

        val variants = listOf(
            "晴天 (Live)",
            "晴天 (翻唱)",
            "晴天 (Remix)",
            "晴天 (伴奏)",
            "晴天 不插电",
        ).map { title -> LibraryTrackIdentityResolver.resolve(title, "周杰伦", "叶惠美") }
        assertTrue(variants.all { it.recordingKey != base.recordingKey })
        assertEquals(variants.size, variants.map { it.recordingKey }.distinct().size)

        val dj = LibraryTrackIdentityResolver.resolve("晴天 DJ版", "周杰伦", "叶惠美")
        assertEquals(setOf(SongVersionKind.REMIX), dj.versionKinds)
        assertNotEquals(base.recordingKey, dj.recordingKey)
        assertEquals(dj.versionKinds, LibraryTrackIdentityResolver.resolve("晴天 Remix", "周杰伦", "叶惠美").versionKinds)
        assertEquals(
            LibraryTrackIdentityResolver.resolve("晴天 dj版", "周杰伦", "叶惠美").recordingKey,
            LibraryTrackIdentityResolver.resolve("晴天 Remix", "周杰伦", "叶惠美").recordingKey,
        )

        val structuredLive = LibraryTrackIdentityResolver.resolveCandidate(
            candidate("p", "t", title = "晴天", version = RecordingVersion(setOf(SongVersionKind.LIVE))),
        )
        assertTrue(SongVersionKind.LIVE in structuredLive.versionKinds)
        assertNotEquals(base.recordingKey, structuredLive.recordingKey)
    }

    @Test
    fun previewAndFullTrackShareRecordingKeyButNeverInterchangeAsSameResource() {
        val fullCandidate = candidate("p1", "t1", isrc = "TWA000300001", isPreview = false)
        val previewCandidate = candidate("p1", "t1", isrc = "TWA000300001", isPreview = true)
        val full = LibraryTrackIdentityResolver.resolveCandidate(fullCandidate)
        val preview = LibraryTrackIdentityResolver.resolveCandidate(previewCandidate)

        assertEquals(full.recordingKey, preview.recordingKey)
        assertNotEquals(full.playbackResourceKey, preview.playbackResourceKey)
        assertTrue(fullCandidate.source.isFullTrack && !fullCandidate.source.isPreview)
        assertFalse(previewCandidate.source.isFullTrack && !previewCandidate.source.isPreview)
        assertFalse(LibraryTrackIdentityResolver.canInterchangePlayback(preview, full))
        assertFalse(LibraryTrackIdentityResolver.canInterchangePlayback(full, preview))
        assertTrue(LibraryTrackIdentityResolver.canInterchangePlayback(full, full.copy()))
        assertTrue(LibraryTrackIdentityResolver.canInterchangePlayback(preview, preview.copy()))

        val anotherFull = LibraryTrackIdentityResolver.resolveCandidate(
            candidate("p2", "t2", isrc = "TWA000300001", isPreview = false),
        )
        assertTrue(LibraryTrackIdentityResolver.canInterchangePlayback(full, anotherFull))

        val metaFull = LibraryTrackIdentityResolver.resolve("晴天", "周杰伦", "叶惠美", isPreview = false)
        val metaPreview = LibraryTrackIdentityResolver.resolve("晴天", "周杰伦", "叶惠美", isPreview = true)
        assertEquals(metaFull.recordingKey, metaPreview.recordingKey)
        assertNotEquals(metaFull.playbackResourceKey, metaPreview.playbackResourceKey)
    }

    @Test
    fun isrcIgnoresFormattingAndPromoSuffixesWhileMissingIsrcUsesStrictMetadata() {
        val promoTitles = listOf(
            "晴天",
            "晴天 (正式版)",
            "晴天（完整版）",
            "晴天【官方版】",
            "晴天 (高音质)",
        )
        val metaKeys = promoTitles.map { LibraryTrackIdentityResolver.resolve(it, "周杰伦", "叶惠美") }
        assertEquals(1, metaKeys.map { it.recordingKey }.distinct().size)
        assertEquals(LibraryIdentityEvidenceLevel.NORMALIZED_METADATA, metaKeys.first().evidenceLevel)
        assertTrue(metaKeys.first().recordingKey.startsWith("lib-rec-meta-"))

        val latinFormat = LibraryTrackIdentityResolver.resolve("Ｓｏｎｇ Ａ (官方版)", "Artist", isrc = null)
        val latinPlain = LibraryTrackIdentityResolver.resolve("song a", "artist", isrc = null)
        assertEquals(latinPlain.recordingKey, latinFormat.recordingKey)

        val withIsrc1 = LibraryTrackIdentityResolver.resolve("Numb (官方版)", "Linkin Park", isrc = "USWB10200001")
        val withIsrc2 = LibraryTrackIdentityResolver.resolve("numb", "linkin park", isrc = "uswb-102-00001")
        assertEquals(withIsrc1.recordingKey, withIsrc2.recordingKey)

        val albumMissing = LibraryTrackIdentityResolver.resolve("晴天", "周杰伦", album = null)
        assertEquals(metaKeys.first().recordingKey, albumMissing.recordingKey)
        assertEquals(LibraryIdentityEvidenceLevel.NORMALIZED_METADATA, albumMissing.evidenceLevel)
    }

    @Test
    fun languageVariantsAreNotSwallowedByPromotionalSuffixCleanup() {
        val plain = LibraryTrackIdentityResolver.resolve("晴天", "周杰伦", "叶惠美")
        val mandarin = LibraryTrackIdentityResolver.resolve("晴天（国语版）(正式版)", "周杰伦", "叶惠美")
        val cantonese = LibraryTrackIdentityResolver.resolve("晴天（粤语版）(完整版)", "周杰伦", "叶惠美")
        val english = LibraryTrackIdentityResolver.resolve("晴天 (English Version) 官方版", "周杰伦", "叶惠美")

        listOf(mandarin, cantonese, english).forEach { variant ->
            assertTrue(SongVersionKind.LANGUAGE_VARIANT in variant.versionKinds)
            assertNotEquals(plain.recordingKey, variant.recordingKey)
        }
        // 三种语言变体均保留 LANGUAGE_VARIANT 版本标记（不与无版本录音室版合并），宣传后缀未吞掉版本
        assertEquals(2, setOf(plain, mandarin, cantonese, english).map { it.recordingKey }.distinct().size)
        assertEquals("晴天", LibraryTrackIdentityResolver.stripPromotionalSuffixes("晴天 (正式版)"))
        assertEquals("晴天（国语版）", LibraryTrackIdentityResolver.stripPromotionalSuffixes("晴天（国语版）(正式版)"))
    }

    @Test
    fun providerTrackIdIsOnlySourceScopedAndOfficialReleaseRequiresEvidence() {
        val a = LibraryTrackIdentityResolver.resolve("", "", providerId = "pa", trackId = "123456")
        val b = LibraryTrackIdentityResolver.resolve("", "", providerId = "pb", trackId = "123456")
        assertEquals(LibraryIdentityEvidenceLevel.SOURCE_SCOPED_FALLBACK, a.evidenceLevel)
        assertNotEquals(a.recordingKey, b.recordingKey)
        assertFalse(a.recordingKey.contains("123456"))

        val relA = LibraryTrackIdentityResolver.resolve(
            title = "夜曲", artists = "周杰伦", providerId = "pa", trackId = "1",
            officialReleaseId = "REL-2026-001", officialReleaseEvidenceVerified = true,
        )
        val relB = LibraryTrackIdentityResolver.resolve(
            title = "夜曲", artists = "周杰伦", providerId = "pb", trackId = "2",
            officialReleaseId = "REL-2026-001", officialReleaseEvidenceVerified = true,
        )
        assertEquals(LibraryIdentityEvidenceLevel.OFFICIAL_RELEASE_ID, relA.evidenceLevel)
        assertEquals(relA.recordingKey, relB.recordingKey)
        assertNotEquals(relA.playbackResourceKey, relB.playbackResourceKey)
        assertTrue(relA.evidence.any { it == "official_release_evidence=verified" })

        val unverified = LibraryTrackIdentityResolver.resolve(
            title = "夜曲", artists = "周杰伦", providerId = "pa", trackId = "1",
            officialReleaseId = "REL-2026-001", officialReleaseEvidenceVerified = false,
        )
        assertEquals(LibraryIdentityEvidenceLevel.NORMALIZED_METADATA, unverified.evidenceLevel)
        assertTrue(unverified.evidence.contains("official_release_evidence_unverified_ignored"))
    }
}
