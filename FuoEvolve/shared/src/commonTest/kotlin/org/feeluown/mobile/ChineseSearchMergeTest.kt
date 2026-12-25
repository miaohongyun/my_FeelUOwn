package org.feeluown.mobile

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * K6.24-B 主搜索跨源同曲合并与版本隔离测试。
 *
 * 同一录音室原曲在网易/QQ/聚合命中时合并为一条；Live/伴奏等不同版本不误并；
 * 主展示曲目优先中文聚合主源与原生中文源，video 源排最后。
 */
class ChineseSearchMergeTest {

    private fun track(
        id: String,
        source: String,
        title: String = "晴天",
        artists: String = "周杰伦",
        album: String = "叶惠美",
        durationMs: Long? = 269_000L,
    ): MusicTrack = MusicTrack(
        id = id,
        title = title,
        artists = artists,
        album = album,
        source = source,
        sourceType = TrackSourceType.Provider,
        durationMs = durationMs,
    )

    @Test
    fun sameStudioRecordingFromThreeSourcesMergesIntoOne() {
        val merged = mergeLogicalSearchTracks(
            listOf(
                track("bilibili:BV1", "bilibili"),
                track("qqmusic:0039MnYb0qxYhV", "qqmusic"),
                track("netease:347230", "netease"),
                track("stellarwave-aggregate:347230", "stellarwave-aggregate"),
            ),
        )
        assertEquals(1, merged.size)
        assertEquals("stellarwave-aggregate", merged.single().source,
            "主中文聚合源应作为同曲主展示曲目")
    }

    @Test
    fun liveAndAccompanimentVersionsAreNotMergedWithStudio() {
        val merged = mergeLogicalSearchTracks(
            listOf(
                track("netease:347230", "netease", title = "晴天", album = "叶惠美"),
                track("qqmusic:live01", "qqmusic", title = "晴天 (Live)", album = "演唱会"),
                track("stellarwave-aggregate:acc01", "stellarwave-aggregate", title = "晴天 (伴奏)", album = "叶惠美"),
            ),
        )
        assertEquals(3, merged.size, "录音室/Live/伴奏三个版本必须各自保留")
    }

    @Test
    fun shortPreviewIsNotMergedWithFullRecording() {
        val merged = mergeLogicalSearchTracks(
            listOf(
                track("netease:347230", "netease", durationMs = 269_000L),
                track("qqmusic:preview01", "qqmusic", durationMs = 30_000L),
            ),
        )
        assertEquals(2, merged.size, "30s 试听片段时长冲突，不得与完整曲目合并")
    }

    @Test
    fun appSearchResultOperationsMergesCrossSourceTracksAndKeepsOtherSections() {
        val results = listOf(
            ProviderSearchResults(
                tracks = listOf(track("qqmusic:0039MnYb0qxYhV", "qqmusic")),
                artists = listOf(MediaRef("ar:1", "周杰伦", "netease", "网易云音乐", MediaRefType.Artist)),
            ),
            ProviderSearchResults(
                tracks = listOf(track("netease:347230", "netease")),
                playlists = listOf(ProviderPlaylist("pl:1", "周杰伦精选", "netease", "网易云音乐")),
            ),
        )
        val merged = AppSearchResultOperations.merge(results)
        assertEquals(1, merged.tracks.size, "跨源同曲合并后主搜索列表只展示一条")
        assertEquals(1, merged.artists.size, "合并不得影响歌手结果")
        assertEquals(1, merged.playlists.size, "合并不得影响歌单结果")
    }

    @Test
    fun bilibiliVideoCandidateRanksAfterOriginalAudioSource() {
        val merged = mergeLogicalSearchTracks(
            listOf(
                track("bilibili:BV1", "bilibili"),
                track("netease:347230", "netease"),
            ),
        )
        assertEquals(1, merged.size)
        assertEquals("netease", merged.single().source)
    }
}
