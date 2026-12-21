package org.feeluown.mobile

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RecordingIdentityMatcherTest {
    private data class Base(
        val title: String,
        val artist: String,
        val album: String,
        val date: String,
        val durationMs: Long,
    )

    private data class Sample(
        val base: Base,
        val title: String,
        val artist: String,
        val album: String,
        val date: String,
        val durationMs: Long,
        val expected: RecordingMatchStatus,
        val isrc: String? = null,
        val baseIsrc: String? = null,
        val fingerprint: String? = null,
        val baseFingerprint: String? = null,
    )

    private fun pair(
        base: Base,
        expected: RecordingMatchStatus,
        title: String = base.title,
        artist: String = base.artist,
        album: String = base.album,
        date: String = base.date,
        durationMs: Long = base.durationMs,
        isrc: String? = null,
        baseIsrc: String? = null,
        fingerprint: String? = null,
        baseFingerprint: String? = null,
    ): Sample = Sample(base, title, artist, album, date, durationMs, expected, isrc, baseIsrc, fingerprint, baseFingerprint)

    @Test
    fun fiftyRecordingVersionSamples() {
        val studio = Base("晴天", "周杰伦", "叶惠美", "2003-07-31", 269_000)
        val live = Base("晴天 Live", "周杰伦", "演唱会", "2004-10-01", 270_000)
        val cover = Base("晴天 翻唱", "某翻唱歌手", "翻唱专辑", "2020-01-01", 250_000)
        val instrumental = Base("晴天 伴奏", "周杰伦", "叶惠美", "2003-07-31", 269_000)
        val remix = Base("晴天 混音", "周杰伦", "叶惠美", "2003-07-31", 260_000)
        val acoustic = Base("晴天 不插电", "周杰伦", "叶惠美", "2003-07-31", 260_000)
        val demo = Base("晴天 小样", "周杰伦", "叶惠美", "2003-07-31", 260_000)
        val nocturne = Base("夜曲", "周杰伦", "十一月的萧邦", "2005-11-01", 226_000)
        val nocturneLive = Base("夜曲 (Live)", "周杰伦", "世界巡回演唱会", "2007-01-01", 235_000)
        val rice = Base("稻香", "周杰伦", "魔杰座", "2008-10-15", 223_000)
        val riceRemaster = Base("稻香 重制", "周杰伦", "精选集", "2011-01-01", 223_000)
        val qilixiang = Base("七里香", "周杰伦", "七里香", "2004-08-03", 299_000)
        val porcelain = Base("青花瓷", "周杰伦", "我很忙", "2007-11-02", 239_000)
        val porcelainLive = Base("青花瓷 (Live)", "周杰伦", "演唱会", "2008-01-01", 245_000)
        val balloon = Base("告白气球", "周杰伦", "周杰伦的床边故事", "2016-06-24", 215_000)
        val balloonCover = Base("告白气球 翻唱", "某歌手", "翻唱集", "2018-01-01", 210_000)
        val simpleLove = Base("简单爱", "周杰伦", "范特西", "2001-09-14", 270_000)

        val samples = buildList {
            // 1-10: same studio recording and normalization
            add(pair(studio, RecordingMatchStatus.SAME_RECORDING))
            add(pair(studio, RecordingMatchStatus.SAME_RECORDING, artist = "周杰倫", album = "葉惠美"))
            add(pair(studio, RecordingMatchStatus.SAME_RECORDING, title = "晴天 (feat. 某人)"))
            add(pair(studio, RecordingMatchStatus.SAME_RECORDING, title = "晴天（晴天）", durationMs = 270_000))
            add(pair(studio, RecordingMatchStatus.SAME_RECORDING, album = "叶惠美", isrc = "CN-A01-03-00001"))
            add(pair(studio, RecordingMatchStatus.SAME_RECORDING, baseIsrc = "CN-A01-03-00001", isrc = "CNA010300001"))
            add(pair(studio, RecordingMatchStatus.SAME_RECORDING, baseFingerprint = "fp-1", fingerprint = "fp-1"))
            add(pair(studio, RecordingMatchStatus.LIKELY_SAME_RECORDING, album = "其他专辑"))
            add(pair(studio, RecordingMatchStatus.DIFFERENT_RECORDING, title = "七里香"))
            add(pair(studio, RecordingMatchStatus.DIFFERENT_RECORDING, artist = "某歌手"))

            // 11-20: live, cover, instrumental, remix, acoustic
            add(pair(studio, RecordingMatchStatus.UNCERTAIN, title = "晴天（Ｌｉｖｅ）"))
            add(pair(studio, RecordingMatchStatus.UNCERTAIN, title = "晴天 Live"))
            add(pair(live, RecordingMatchStatus.SAME_RECORDING, title = "晴天 现场版"))
            add(pair(studio, RecordingMatchStatus.UNCERTAIN, title = "晴天 翻唱", artist = "某翻唱歌手"))
            add(pair(cover, RecordingMatchStatus.SAME_RECORDING, title = "晴天 Cover"))
            add(pair(studio, RecordingMatchStatus.UNCERTAIN, title = "晴天 翻唱"))
            add(pair(studio, RecordingMatchStatus.UNCERTAIN, title = "晴天 伴奏"))
            add(pair(instrumental, RecordingMatchStatus.SAME_RECORDING, title = "晴天 Instrumental"))
            add(pair(studio, RecordingMatchStatus.UNCERTAIN, title = "晴天 混音", durationMs = 260_000))
            add(pair(remix, RecordingMatchStatus.SAME_RECORDING, title = "晴天 Remix"))

            // 21-30: acoustic, demo, karaoke, speed, remaster
            add(pair(studio, RecordingMatchStatus.UNCERTAIN, title = "晴天 不插电", durationMs = 260_000))
            add(pair(acoustic, RecordingMatchStatus.SAME_RECORDING, title = "晴天 Acoustic"))
            add(pair(studio, RecordingMatchStatus.UNCERTAIN, title = "晴天 小样", durationMs = 260_000))
            add(pair(demo, RecordingMatchStatus.SAME_RECORDING, title = "晴天 Demo"))
            add(pair(studio, RecordingMatchStatus.UNCERTAIN, title = "晴天 Karaoke"))
            add(pair(studio, RecordingMatchStatus.UNCERTAIN, title = "晴天 加速版", durationMs = 200_000))
            add(pair(studio, RecordingMatchStatus.UNCERTAIN, title = "晴天 重制版"))
            add(pair(nocturne, RecordingMatchStatus.SAME_RECORDING))
            add(pair(nocturne, RecordingMatchStatus.UNCERTAIN, title = "夜曲 (Live)", album = "世界巡回演唱会", date = "2007-01-01", durationMs = 235_000))
            add(pair(nocturneLive, RecordingMatchStatus.SAME_RECORDING, title = "夜曲 现场版"))

            // 31-40: more Chinese songs and conflicts
            add(pair(nocturne, RecordingMatchStatus.UNCERTAIN, title = "夜曲 翻唱", artist = "某歌手", album = "翻唱集", date = "2021-01-01", durationMs = 220_000))
            add(pair(rice, RecordingMatchStatus.SAME_RECORDING))
            add(pair(rice, RecordingMatchStatus.UNCERTAIN, title = "稻香 现场", album = "演唱会", date = "2009-01-01", durationMs = 230_000))
            add(pair(rice, RecordingMatchStatus.UNCERTAIN, title = "稻香 重制", album = "精选集", date = "2011-01-01"))
            add(pair(riceRemaster, RecordingMatchStatus.SAME_RECORDING, title = "稻香 Remaster"))
            add(pair(qilixiang, RecordingMatchStatus.SAME_RECORDING))
            add(pair(qilixiang, RecordingMatchStatus.SAME_RECORDING, durationMs = 300_000))
            add(pair(porcelain, RecordingMatchStatus.SAME_RECORDING))
            add(pair(porcelain, RecordingMatchStatus.UNCERTAIN, title = "青花瓷 (Live)", album = "演唱会", date = "2008-01-01", durationMs = 245_000))
            add(pair(porcelainLive, RecordingMatchStatus.SAME_RECORDING, title = "青花瓷 现场版"))

            // 41-50: cover pairs, missing fields, duration conflict, ISRC/fingerprint conflicts
            add(pair(balloon, RecordingMatchStatus.SAME_RECORDING))
            add(pair(balloon, RecordingMatchStatus.UNCERTAIN, title = "告白气球 翻唱", artist = "某歌手", album = "翻唱集", date = "2018-01-01", durationMs = 210_000))
            add(pair(balloonCover, RecordingMatchStatus.SAME_RECORDING, title = "告白气球 Cover"))
            add(pair(simpleLove, RecordingMatchStatus.SAME_RECORDING))
            add(pair(simpleLove, RecordingMatchStatus.UNCERTAIN, title = "简单爱 现场版", album = "演唱会", date = "2002-01-01", durationMs = 280_000))
            add(pair(studio, RecordingMatchStatus.UNCERTAIN, artist = ""))
            add(pair(studio, RecordingMatchStatus.UNCERTAIN, durationMs = 330_000))
            add(pair(studio, RecordingMatchStatus.UNCERTAIN, baseIsrc = "CN-A01-03-00001", isrc = "CN-A01-03-00002"))
            add(pair(studio, RecordingMatchStatus.SAME_RECORDING, baseFingerprint = "fp-2", fingerprint = "fp-2"))
            add(pair(studio, RecordingMatchStatus.DIFFERENT_RECORDING, baseFingerprint = "fp-1", fingerprint = "fp-2"))
        }
        assertEquals(50, samples.size)
        samples.forEachIndexed { index, sample ->
            val left = candidate(
                title = sample.base.title,
                artist = sample.base.artist,
                album = sample.base.album,
                durationMs = sample.base.durationMs,
                releaseDate = sample.base.date,
                isrc = sample.baseIsrc,
                fingerprint = sample.baseFingerprint,
                providerId = "provider-a",
                trackId = "a-$index",
            )
            val right = candidate(
                title = sample.title,
                artist = sample.artist,
                album = sample.album,
                durationMs = sample.durationMs,
                releaseDate = sample.date,
                isrc = sample.isrc,
                fingerprint = sample.fingerprint,
                providerId = "provider-b",
                trackId = "b-$index",
            )
            val match = RecordingIdentityMatcher.compare(left, right)
            assertEquals(sample.expected, match.status, "sample ${index + 1}: ${sample.title} vs ${sample.base.title}")
        }
    }

    @Test
    fun titleOnlyMatchNeverMergesDifferentArtist() {
        val left = candidate("晴天", "周杰伦", "叶惠美", 269_000, providerId = "a", trackId = "1")
        val right = candidate("晴天", "翻唱歌手", "某专辑", 269_000, providerId = "b", trackId = "2")
        val match = RecordingIdentityMatcher.compare(left, right)
        assertEquals(RecordingMatchStatus.DIFFERENT_RECORDING, match.status)
        assertTrue(match.confidence < 0.2)
    }

    @Test
    fun sameRecordingDifferentCodecStillMerges() {
        val lossy = candidate("晴天", "周杰伦", "叶惠美", 269_000, providerId = "a", trackId = "1")
        val lossless = candidate("晴天", "周杰伦", "叶惠美", 269_000, providerId = "b", trackId = "2")
            .copy(quality = QualityEvidence(codec = "FLAC", container = "FLAC", bitDepth = 24, sampleRateHz = 96_000))
        val match = RecordingIdentityMatcher.compare(lossy, lossless)
        assertEquals(RecordingMatchStatus.SAME_RECORDING, match.status)
    }

    @Test
    fun liveStudioCoverAndRemasterAreNotMerged() {
        val studio = candidate("晴天", "周杰伦", "叶惠美", 269_000, providerId = "a", trackId = "1")
        listOf("晴天 Live", "晴天 翻唱", "晴天 重制版", "晴天 伴奏", "晴天 Remix").forEach { title ->
            val other = candidate(title, "周杰伦", "叶惠美", 269_000, providerId = "b", trackId = "2")
            val match = RecordingIdentityMatcher.compare(studio, other)
            assertFalse(
                match.status == RecordingMatchStatus.SAME_RECORDING ||
                    match.status == RecordingMatchStatus.LIKELY_SAME_RECORDING,
                title,
            )
        }
    }

    @Test
    fun normalizationKeepsRawDisplayValuesUnchanged() {
        val left = candidate("晴天（feat. 某人）", "周杰倫", "葉惠美", 269_000, providerId = "a", trackId = "1")
        val right = candidate("晴天", "周杰伦", "叶惠美", 269_000, providerId = "b", trackId = "2")
        assertEquals(RecordingMatchStatus.SAME_RECORDING, RecordingIdentityMatcher.compare(left, right).status)
        assertEquals("晴天（feat. 某人）", left.title)
        assertEquals("周杰倫", left.artists.first().name)
    }

    private fun candidate(
        title: String,
        artist: String,
        album: String,
        durationMs: Long,
        releaseDate: String = "2003-07-31",
        isrc: String? = null,
        fingerprint: String? = null,
        providerId: String,
        trackId: String,
    ): CatalogTrackCandidate = CatalogTrackCandidate(
        title = title,
        artists = if (artist.isBlank()) emptyList() else listOf(ArtistRef(name = artist)),
        album = album,
        releaseDate = releaseDate,
        durationMs = durationMs,
        isrc = isrc,
        audioFingerprint = fingerprint,
        source = SourceTrackRef(providerId = providerId, trackId = trackId),
        capability = SourceCapabilityDeclaration(
            providerId = providerId,
            canSearch = true,
            canProvideMetadata = true,
            canResolvePlayback = true,
            canProvideFullTrack = true,
            healthStatus = SourceHealthStatus.HEALTHY,
        ),
    )
}
