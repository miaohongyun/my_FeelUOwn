package org.feeluown.mobile

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** K6.22-C：歌单统一身份、连字符 providerId、路径穿越防护与来源失效严格重搜测试。 */
class LocalPlaylistIdentitySupportTest {
    private fun track(
        id: String,
        provider: String = "publicweb",
        title: String = "平凡之路",
        artists: String = "朴树",
        album: String = "猎户星座",
        durationMs: Long? = 302_000L,
    ) = MusicTrack(
        id = id,
        title = title,
        artists = artists,
        album = album,
        source = provider,
        sourceType = TrackSourceType.Provider,
        providerId = provider,
        durationMs = durationMs,
    )

    private fun item(
        provider: String = "publicweb",
        identifier: String = "song-1",
        title: String = "平凡之路",
        artists: String = "朴树",
        album: String = "猎户星座",
    ) = LocalPlaylistTrack(
        uri = LocalPlaylistFileCodec.normalizeSongUri(provider, identifier),
        providerId = provider,
        identifier = identifier,
        title = title,
        artists = artists,
        album = album,
    )

    @Test
    fun hyphenProviderIdsRoundTripThroughCodecAndShareLinks() {
        val providers = listOf("publicweb", "stellarwave-aggregate", "xinghai-aggregate", "music-downloader-v6-legal")
        val playlist = LocalPlaylist(
            id = "hyphen.fuo",
            fileName = "hyphen.fuo",
            title = "连字符来源歌单",
            tracks = providers.mapIndexed { index, provider ->
                item(provider = provider, identifier = "track-$index").copy(
                    recordingKey = LibraryTrackIdentityResolver.recordingKeyFor("平凡之路", "朴树", "猎户星座"),
                )
            },
        )
        val decoded = LocalPlaylistFileCodec.decode("hyphen.fuo", LocalPlaylistFileCodec.encode(playlist))
        assertEquals(0, decoded.skippedLineCount)
        assertEquals(playlist.tracks.map { it.uri }, decoded.tracks.map { it.uri })
        assertEquals(playlist.tracks.map { it.recordingKey }, decoded.tracks.map { it.recordingKey })
        assertEquals(providers, decoded.tracks.map { it.providerId })

        val shared = parseSharedResource("fuo://stellarwave-aggregate/songs/track-1")
        assertNotNull(shared)
        assertEquals("stellarwave-aggregate", shared.providerId)
        assertEquals("track-1", shared.identifier)
    }

    @Test
    fun pathTraversalAndInjectionAreRejectedWhileLegacyLinesStillDecode() {
        assertFalse(LocalPlaylistFileCodec.decode("bad.fuo", "fuo://../songs/evil\n").tracks.isNotEmpty())
        assertEquals(1, LocalPlaylistFileCodec.decode("bad.fuo", "fuo://../songs/evil\n").skippedLineCount)
        assertEquals(1, LocalPlaylistFileCodec.decode("bad.fuo", "fuo://a..b/songs/evil\n").skippedLineCount)
        assertFalse(runCatching { LocalPlaylistFileCodec.normalizeSongUri("a/b", "1") }.isSuccess)
        assertFalse(runCatching { LocalPlaylistFileCodec.normalizeSongUri("netease", "1\nfuo://evil/songs/2") }.isSuccess)

        val legacy = LocalPlaylistFileCodec.decode(
            "legacy.fuo",
            "+++\ntitle = \"旧歌单\"\n+++\nfuo://netease/songs/1\t# 平凡之路 - 朴树 - 猎户星座 - 05:02\n",
        )
        assertEquals(1, legacy.tracks.size)
        assertNull(legacy.tracks.single().recordingKey)
        assertFalse(legacy.tracks.single().isPreview)
        val enriched = LocalPlaylistIdentitySupport.enrichTrack(legacy.tracks.single())
        assertEquals(LibraryTrackIdentityResolver.recordingKeyFor("平凡之路", "朴树", "猎户星座"), enriched.recordingKey)
    }

    @Test
    fun previewAndFullTrackAreDistinguishedInCodec() {
        val preview = item(identifier = "p-1").copy(
            isPreview = true,
            recordingKey = LibraryTrackIdentityResolver.recordingKeyFor("平凡之路", "朴树", "猎户星座"),
        )
        val full = item(identifier = "f-1").copy(
            isPreview = false,
            recordingKey = preview.recordingKey,
        )
        val decoded = LocalPlaylistFileCodec.decode(
            "mix.fuo",
            LocalPlaylistFileCodec.encode(
                LocalPlaylist("mix.fuo", "mix.fuo", "试听与完整", tracks = listOf(preview, full)),
            ),
        )
        assertEquals(2, decoded.tracks.size)
        assertTrue(decoded.tracks[0].isPreview)
        assertFalse(decoded.tracks[1].isPreview)
        assertEquals(preview.recordingKey, decoded.tracks[0].recordingKey)
        assertTrue(decoded.tracks[0].playbackResourceKeyIfBuilt() != decoded.tracks[1].playbackResourceKeyIfBuilt())
    }

    @Test
    fun missingProviderKeepsItemAndStrictRecoveryAvoidsVersionConfusion() {
        val entry = item(provider = "publicweb", identifier = "gone-1").copy(
            recordingKey = LibraryTrackIdentityResolver.recordingKeyFor("平凡之路", "朴树", "猎户星座"),
        )
        val candidates = listOf(
            track("wrong-song", provider = "publicweb", title = "晴天", artists = "周杰伦"),
            track("preview", provider = "publicweb", durationMs = 30_000L).copy(title = "平凡之路 (试听)"),
            track("live", provider = "publicweb", title = "平凡之路 (Live)"),
        )
        val unavailable = LocalPlaylistIdentitySupport.resolveMissingSourceCandidate(
            item = entry,
            sourceStillAvailable = false,
            enabledProviderIds = setOf("publicweb"),
            candidates = candidates,
        )
        assertIs<LocalPlaylistSourceResolution.TemporarilyUnplayable>(unavailable)
        assertTrue(unavailable.reason.contains("已保留在歌单中"))

        val recovered = LocalPlaylistIdentitySupport.resolveMissingSourceCandidate(
            item = entry,
            sourceStillAvailable = false,
            enabledProviderIds = setOf("publicweb"),
            candidates = candidates + track("strict-full", provider = "publicweb"),
        )
        assertIs<LocalPlaylistSourceResolution.StrictCandidate>(recovered)
        assertEquals("strict-full", recovered.track.id)

        val original = LocalPlaylistIdentitySupport.resolveMissingSourceCandidate(
            item = entry,
            sourceStillAvailable = true,
            enabledProviderIds = emptySet(),
            candidates = emptyList(),
        )
        assertIs<LocalPlaylistSourceResolution.OriginalAvailable>(original)
    }

    @Test
    fun mixedLocalAndProviderCanAddTrackRespectsUserEnabledProviders() {
        val enabled = setOf("publicweb")
        assertTrue(LocalPlaylistIdentitySupport.canAddTrack(track("1"), enabled))
        assertFalse(LocalPlaylistIdentitySupport.canAddTrack(track("2", provider = "disabled-source"), enabled))
        val local = track("3", provider = "local").copy(sourceType = TrackSourceType.LocalMediaStore)
        assertTrue(LocalPlaylistIdentitySupport.canAddTrack(local, emptySet()))
        val downloaded = track("4").copy(sourceType = TrackSourceType.Downloaded)
        assertTrue(LocalPlaylistIdentitySupport.canAddTrack(downloaded, emptySet()))
    }

    private fun LocalPlaylistTrack.playbackResourceKeyIfBuilt(): String =
        LibraryTrackIdentityResolver.playbackResourceKeyFor(providerId, identifier, isPreview)
}
