package org.feeluown.mobile

import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CatalogIdentityHardeningTest {
    private fun candidate(
        providerId: String,
        trackId: String,
        title: String = "晴天",
        artist: String = "周杰伦",
        version: RecordingVersion = RecordingVersion(),
        isrc: String? = null,
        fingerprint: String? = null,
        releaseDate: String? = null,
        durationMs: Long? = 269_000L,
    ): CatalogTrackCandidate = CatalogTrackCandidate(
        title = title,
        artists = listOf(ArtistRef(name = artist)),
        album = "叶惠美",
        releaseDate = releaseDate,
        durationMs = durationMs,
        version = version,
        isrc = isrc,
        audioFingerprint = fingerprint,
        source = SourceTrackRef(providerId = providerId, trackId = trackId, isFullTrack = true),
        capability = SourceCapabilityDeclaration(
            providerId = providerId,
            canSearch = true,
            canResolvePlayback = true,
            canProvideFullTrack = true,
            healthStatus = SourceHealthStatus.HEALTHY,
        ),
    )

    @Test
    fun isrcGivesStableRecordingIdAcrossProviders() {
        val first = StableCatalogIdentityResolver.resolve(
            listOf(candidate("provider-a", "a1", title = "晴天", isrc = "TWA000300001")),
        )
        val second = StableCatalogIdentityResolver.resolve(
            listOf(candidate("provider-b", "b1", title = "晴天（国語）", isrc = "TWA000300001")),
        )
        assertEquals(first.id, second.id)
        assertTrue(first.id.startsWith("rec-isrc-"))
        assertFalse(first.provisional)
        assertEquals(CatalogIdentityKind.RECORDING, first.kind)
    }

    @Test
    fun fingerprintGivesStableIdWithoutIsrc() {
        val first = StableCatalogIdentityResolver.resolve(listOf(candidate("a", "1", fingerprint = "fp-123")))
        val second = StableCatalogIdentityResolver.resolve(listOf(candidate("b", "2", fingerprint = "fp-123")))
        assertEquals(first.id, second.id)
        assertTrue(first.id.startsWith("rec-fp-"))
    }

    @Test
    fun differentVersionsNeverShareRecordingId() {
        val studio = StableCatalogIdentityResolver.resolve(
            listOf(candidate("a", "1", version = RecordingVersion())),
        )
        val live = StableCatalogIdentityResolver.resolve(
            listOf(candidate("a", "2", version = RecordingVersion(setOf(SongVersionKind.LIVE)))),
        )
        val cover = StableCatalogIdentityResolver.resolve(
            listOf(candidate("a", "3", artist = "翻唱歌手", version = RecordingVersion(setOf(SongVersionKind.COVER)))),
        )
        assertEquals(3, setOf(studio.id, live.id, cover.id).size)
        assertTrue(studio.provisional)
    }

    @Test
    fun unspecifiedIdentityUsesSourceLevelIdAndIsProvisional() {
        val identity = StableCatalogIdentityResolver.resolve(
            listOf(candidate("provider-a", "track-1", releaseDate = null, durationMs = null)),
        )
        assertEquals(CatalogIdentityKind.SOURCE_TRACK, identity.kind)
        assertTrue(identity.provisional)
        assertTrue(identity.id.startsWith("src-"))
    }

    @Test
    fun multiSourceEvidenceIsProvisionalAndNotPermanent() {
        val identity = StableCatalogIdentityResolver.resolve(
            listOf(
                candidate("a", "1", isrc = null),
                candidate("b", "2", isrc = null),
            ),
            matchStatus = RecordingMatchStatus.LIKELY_SAME_RECORDING,
            matchConfidence = 0.85,
        )
        assertTrue(identity.id.startsWith("rec-ev-"))
        assertTrue(identity.provisional)
        assertTrue(identity.confidence < 0.9)
    }

    @Test
    fun compositionAndReleaseIdsHaveDifferentSemantics() {
        val artists = listOf(ArtistRef(name = "周杰伦"))
        val composition = StableCatalogIdentityResolver.compositionId("晴天", artists)
        val release = assertNotNull(
            StableCatalogIdentityResolver.releaseId("叶惠美", "2003-07-31", RecordingVersion()),
        )
        assertFalse(composition == release)
        assertNull(StableCatalogIdentityResolver.releaseId(null, null, RecordingVersion()))
        assertFalse(composition.contains("LIVE"))
    }

    @Test
    fun legacyIdMigratesToV2WithoutLosingOldId() {
        val identity = StableCatalogIdentityResolver.resolve(
            listOf(candidate("a", "1", isrc = "TWA000300002")),
        )
        val migration = StableCatalogIdentityResolver.migrate(identity.legacyId, identity)
        assertEquals(CatalogModelVersion.V2, migration.identityVersion)
        assertEquals(identity.id, migration.newCanonicalId)
        assertEquals(identity.legacyId, migration.legacyCanonicalId)
    }

    @Test
    fun v1SerializedTrackKeepsNewFieldsAtConservativeDefaults() {
        val json = """{"canonicalTrackId":"ct-old","title":"晴天","artists":[],"sources":[]}"""
        val parsed = assertNotNull(runCatching { Json.decodeFromString<MergedCatalogTrack>(json) }.getOrNull())
        assertEquals(CatalogModelVersion.V1, parsed.identityVersion)
        assertEquals(CatalogIdentityKind.RECORDING, parsed.identityKind)
        assertEquals(0.0, parsed.identityConfidence)
        assertTrue(parsed.identityProvisional)
        assertNull(parsed.legacyCanonicalId)

        val migrated = StableCatalogIdentityResolver.migrate(parsed)
        assertEquals(CatalogModelVersion.V2, migrated.identityVersion)
        assertEquals("ct-old", migrated.legacyCanonicalId)
        assertEquals("ct-old", migrated.canonicalTrackId)
        assertTrue(migrated.identityProvisional)
        assertTrue(Json.encodeToString(migrated).contains("V2"))
    }

    @Test
    fun legacyJsonWithSourcesIsReidentifiedAndKeepsOldId() {
        val json = """
            {"canonicalTrackId":"ct-old","title":"晴天","artists":[],"sources":[
              {"title":"晴天","artists":[],"isrc":"TWA000300009","source":{"providerId":"p","trackId":"t"},"capability":{"providerId":"p"}}
            ],"matchStatus":"SAME_RECORDING","matchConfidence":0.95}
        """.trimIndent()
        val parsed = assertNotNull(runCatching { Json.decodeFromString<MergedCatalogTrack>(json) }.getOrNull())
        val migrated = StableCatalogIdentityResolver.migrate(parsed)
        assertEquals(CatalogModelVersion.V2, migrated.identityVersion)
        assertEquals("ct-old", migrated.legacyCanonicalId)
        assertTrue(migrated.canonicalTrackId.startsWith("rec-isrc-"))
        assertFalse(migrated.identityProvisional)
        assertEquals(0.99, migrated.identityConfidence, 0.000001)
    }

    @Test
    fun thirtyVersionConflictSamplesNeverMerge() {
        val versions = listOf(
            SongVersionKind.LIVE, SongVersionKind.COVER, SongVersionKind.REMIX,
            SongVersionKind.INSTRUMENTAL, SongVersionKind.ACOUSTIC, SongVersionKind.DEMO,
            SongVersionKind.KARAOKE, SongVersionKind.SOLO, SongVersionKind.SPEED_CHANGED,
            SongVersionKind.REMASTER, SongVersionKind.LANGUAGE_VARIANT,
        )
        var checked = 0
        versions.forEachIndexed { index, kind ->
            val plain = candidate("a", "plain-$index")
            val variant = candidate("b", "variant-$index", version = RecordingVersion(setOf(kind)))
            val match = RecordingIdentityMatcher.compare(plain, variant)
            assertFalse(match.status == RecordingMatchStatus.SAME_RECORDING, "version=$kind")
            val leftId = StableCatalogIdentityResolver.resolve(listOf(plain)).id
            val rightId = StableCatalogIdentityResolver.resolve(listOf(variant)).id
            assertFalse(leftId == rightId, "version=$kind")
            checked++
        }
        // 反向版本冲突（请求 Live，候选录音室）同样不合并
        repeat(19) { index ->
            val requested = candidate("a", "req-$index", version = RecordingVersion(setOf(SongVersionKind.LIVE)))
            val studio = candidate("b", "studio-$index")
            val match = RecordingIdentityMatcher.compare(requested, studio)
            assertFalse(match.status == RecordingMatchStatus.SAME_RECORDING)
            checked++
        }
        assertEquals(30, checked)
    }

    @Test
    fun languageVariantsAreRecognizedAsVersions() {
        val kinds = SongVersionMatcher.kindsOf("晴天（中文版）")
        assertTrue(SongVersionKind.LANGUAGE_VARIANT in kinds)
        val english = SongVersionMatcher.kindsOf("晴天 English Version")
        assertTrue(SongVersionKind.LANGUAGE_VARIANT in english)
    }
}
