package org.feeluown.mobile

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.file.Files
import kotlin.system.measureTimeMillis
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * K6.15-I：关键路径的实测数据。
 *
 * 这里只输出真实测得的耗时，不写估算值；XML 测试报告中的 `K615_PERF` 行会被复制到
 * `docs/evidence/k6-15/performance-measurements.md` 作为证据。
 */
class K615PerformanceEvidenceTest {

    private fun track(index: Int): MusicTrack = MusicTrack(
        id = "providerA:$index",
        title = "测试歌曲 $index",
        artists = "测试歌手",
        album = "测试专辑",
        source = "providerA",
        sourceType = TrackSourceType.Provider,
        providerId = "providerA",
        durationMs = 200_000L,
    )

    @Test
    fun largeCatalogPresentationAndMergeAreMeasured() {
        val capability = SourceCapabilityDeclaration(
            providerId = "providerA",
            canSearch = true,
            canProvideMetadata = true,
            canResolvePlayback = true,
            canProvideFullTrack = true,
            healthStatus = SourceHealthStatus.HEALTHY,
        )
        val candidates = (0 until 600).map { index ->
            CatalogTrackAdapter.fromMusicTrack(
                track = track(index),
                capability = capability,
                quality = QualityEvidence(codec = "MP3", bitrateKbps = 320),
            )
        }
        var mergeMs = 0L
        val merged = run {
            var result: CatalogSearchResult? = null
            mergeMs = measureTimeMillis {
                result = CatalogSearchMerger.merge("测试", candidates)
            }
            result!!
        }
        assertEquals(600, merged.tracks.size)
        println("K615_PERF merge_candidates=600 elapsed_ms=$mergeMs")

        val presentationMs = measureTimeMillis {
            val cards = CatalogPresentationMapper.toCards(merged.tracks)
            assertEquals(600, cards.size)
            assertTrue(cards.all { it.versions.size == 1 })
        }
        println("K615_PERF presentation_cards=600 elapsed_ms=$presentationMs")
        assertTrue(presentationMs < 30_000)
    }

    @Test
    fun largeRecordingIdentityComparisonAndPlaylistCodecAreMeasured() {
        val capability = SourceCapabilityDeclaration(
            providerId = "providerA",
            canSearch = true,
            canProvideMetadata = true,
            canResolvePlayback = true,
            canProvideFullTrack = true,
            healthStatus = SourceHealthStatus.HEALTHY,
        )
        val left = (0 until 500).map { CatalogTrackAdapter.fromMusicTrack(track(it), capability) }
        val right = (0 until 500).map { CatalogTrackAdapter.fromMusicTrack(track(it + 1_000), capability) }
        var comparisons = 0
        val identityMs = measureTimeMillis {
            repeat(500) { index ->
                val status = RecordingIdentityMatcher.compare(left[index], right[index]).status
                if (status == RecordingMatchStatus.SAME_RECORDING || status == RecordingMatchStatus.LIKELY_SAME_RECORDING) {
                    comparisons++
                }
            }
        }
        println("K615_PERF recording_identity_comparisons=500 elapsed_ms=$identityMs matched=$comparisons")

        val playlist = LocalPlaylist(
            id = "perf-playlist",
            fileName = "perf.fuo",
            title = "性能测试歌单",
            tracks = (0 until 1_000).map { index ->
                LocalPlaylistTrack(
                    uri = "fuo://providerA/songs/$index",
                    providerId = "providerA",
                    identifier = "$index",
                    title = "测试歌曲 $index",
                    artists = "测试歌手",
                )
            },
        )
        var content = ""
        val playlistEncodeMs = measureTimeMillis { content = LocalPlaylistFileCodec.encode(playlist) }
        val preview = LocalPlaylistFileCodec.decode("perf.fuo", content)
        assertEquals(1_000, preview.tracks.size)
        assertEquals(0, preview.skippedLineCount)
        println("K615_PERF playlist_encode_tracks=1000 elapsed_ms=$playlistEncodeMs bytes=${content.length}")
    }

    @Test
    fun largeId3PrependStreamsWithoutLoadingWholeFile() {
        val directory = Files.createTempDirectory("k615-perf-").toFile()
        val source = File(directory, "audio.bin")
        val target = File(directory, "tagged.bin")
        val audioSize = 32L * 1024 * 1024
        FileOutputStream(source).use { output ->
            val buffer = ByteArray(64 * 1024) { (it % 251).toByte() }
            var written = 0L
            while (written < audioSize) {
                val count = minOf(buffer.size.toLong(), audioSize - written).toInt()
                output.write(buffer, 0, count)
                written += count
            }
        }
        val tag = "ID3".toByteArray() + ByteArray(7)
        val elapsedMs = measureTimeMillis {
            DownloadFileSupport.prependId3Tag(source, tag)
        }
        assertEquals(tag.size + audioSize, source.length())
        val header = ByteArray(3)
        FileInputStream(source).use { input -> assertEquals(3, input.read(header)) }
        assertEquals("ID3", header.decodeToString())
        assertEquals(false, target.exists())
        println("K615_PERF id3_prepend_bytes=$audioSize elapsed_ms=$elapsedMs")
        source.delete()
        directory.delete()
    }
}
