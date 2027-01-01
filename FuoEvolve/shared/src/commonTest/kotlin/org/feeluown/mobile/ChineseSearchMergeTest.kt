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

    @Test
    fun crossGroupVariantsDoNotOutrankStudioOriginalWhenInsertedFirst() {
        // K6.31 FIX-K631-2：模拟实测「光年之外 (live|伴奏)」「喜欢你 (Cover G.E.M. 邓紫棋)」上游排第一的场景。
        // 不同版本 recordingKey 不同组，跨组输出也必须把录音室原唱放在前面。
        val merged = mergeLogicalSearchTracks(
            listOf(
                track("stellarwave-aggregate:live01", "stellarwave-aggregate",
                    title = "光年之外 (live|伴奏)", artists = "邓紫棋 & 艾热", album = "Live 现场", durationMs = 240_000L),
                track("stellarwave-aggregate:studio1", "stellarwave-aggregate",
                    title = "光年之外", artists = "邓紫棋", album = "新的心跳", durationMs = 233_000L),
                track("qqmusic:cover02", "qqmusic",
                    title = "喜欢你 (Cover G.E.M. 邓紫棋)", artists = "黄宁", album = "翻唱集", durationMs = 210_000L),
                track("netease:like01", "netease",
                    title = "喜欢你", artists = "邓紫棋", album = "喜欢你", durationMs = 218_000L),
            ),
        )
        assertEquals(4, merged.size, "不同版本各自保留不合并")
        assertEquals("光年之外", merged[0].title, "录音室原唱必须排在 live|伴奏 变体之前")
        assertEquals("喜欢你", merged[1].title, "录音室原唱必须排在 Cover 翻唱之前")
        assertEquals("光年之外 (live|伴奏)", merged[2].title)
        assertEquals("喜欢你 (Cover G.E.M. 邓紫棋)", merged[3].title)
    }

    @Test
    fun explicitLiveQueryRanksLiveVersionFirst() {
        // K6.31 FIX-K631-2b：用户显式搜「遇见 Live」时，Live 版不得被原唱纯度重排压到后面。
        val studio = track("netease:yujian", "netease", title = "遇见", artists = "孙燕姿",
            album = "The Moment", durationMs = 210_000L)
        val live = track("qqmusic:yujian-live", "qqmusic", title = "遇见 (Live)", artists = "孙燕姿",
            album = "演唱会", durationMs = 215_000L)
        val merged = mergeLogicalSearchTracks(listOf(studio, live), query = "遇见 Live")
        assertEquals("遇见 (Live)", merged[0].title, "显式搜索 Live 版本时 Live 版必须排第一")
        assertEquals("遇见", merged[1].title)
    }

    @Test
    fun plainQueryWithoutVersionMarkerStillRanksStudioOriginalFirst() {
        // K6.31 FIX-K631-2b：查询词不含版本标记时，原唱纯度重排行为保持不变。
        val studio = track("netease:yujian", "netease", title = "遇见", artists = "孙燕姿",
            album = "The Moment", durationMs = 210_000L)
        val live = track("qqmusic:yujian-live", "qqmusic", title = "遇见 (Live)", artists = "孙燕姿",
            album = "演唱会", durationMs = 215_000L)
        val merged = mergeLogicalSearchTracks(listOf(live, studio), query = "遇见")
        assertEquals("遇见", merged[0].title, "普通查询仍须把录音室原唱排第一")
        val mergedDefault = mergeLogicalSearchTracks(listOf(live, studio))
        assertEquals("遇见", mergedDefault[0].title, "不传 query 的默认调用行为不变")
    }

    @Test
    fun appSearchResultOperationsTracksForQueryHonorsExplicitVersionIntent() {
        // K6.31 FIX-K631-2b：App 层 tracksForQuery 必须把查询词透传到合并重排。
        val results = ProviderSearchResults(
            tracks = listOf(
                track("netease:yujian", "netease", title = "遇见", artists = "孙燕姿",
                    album = "The Moment", durationMs = 210_000L),
                track("qqmusic:yujian-live", "qqmusic", title = "遇见 (Live)", artists = "孙燕姿",
                    album = "演唱会", durationMs = 215_000L),
            ),
        )
        val liveFirst = AppSearchResultOperations.tracksForQuery(results, "遇见 live")
        assertEquals("遇见 (Live)", liveFirst[0].title)
        val defaultFirst = AppSearchResultOperations.tracks(results)
        assertEquals("遇见", defaultFirst[0].title)
    }

    @Test
    fun englishTitleStartingWithLiveOrCoverIsNotTreatedAsExplicitVersionQuery() {
        // K6.31 F-1：英文歌名里的 Live/Cover（整词匹配）不得被当成用户显式搜索版本；
        // 若误用 kindsOf(query) 给 Live/Cover 组 +100，会把这些英文名曲的录音室原唱压后。
        assertEquals(emptySet(), explicitQueryVersionKinds("Live Forever"))
        assertEquals(emptySet(), explicitQueryVersionKinds("Cover Me"))
        assertEquals(emptySet(), explicitQueryVersionKinds("Solo"))

        val liveStudio = track("stellarwave-aggregate:liveforever", "stellarwave-aggregate",
            title = "Live Forever", artists = "Oasis", album = "Definitely Maybe", durationMs = 261_000L)
        val liveLive = track("qqmusic:liveforever-live", "qqmusic",
            title = "Live Forever (Live)", artists = "Oasis", album = "Live 现场", durationMs = 265_000L)
        val mergedLive = mergeLogicalSearchTracks(listOf(liveLive, liveStudio), query = "Live Forever")
        assertTrue(mergedLive.isNotEmpty())
        assertEquals("Live Forever", mergedLive[0].title, "搜索英文歌名 Live Forever 时录音室原唱必须排第一")
        assertEquals("stellarwave-aggregate", mergedLive[0].source)

        val coverStudio = track("stellarwave-aggregate:coverme", "stellarwave-aggregate",
            title = "Cover Me", artists = "Bruce Springsteen", album = "Born in the U.S.A.", durationMs = 225_000L)
        val coverCover = track("qqmusic:coverme-cover", "qqmusic",
            title = "Cover Me (Cover)", artists = "Cover Band", album = "翻唱集", durationMs = 230_000L)
        val mergedCover = mergeLogicalSearchTracks(listOf(coverCover, coverStudio), query = "Cover Me")
        assertTrue(mergedCover.isNotEmpty())
        assertEquals("Cover Me", mergedCover[0].title, "搜索英文歌名 Cover Me 时录音室原唱必须排第一")
        assertEquals("stellarwave-aggregate", mergedCover[0].source)
    }

    @Test
    fun explicitVersionSuffixFormsStillTriggerIntentBonus() {
        // K6.31 F-1：常见显式版本写法（尾词/括号/全角括号/带「版」）仍须识别为版本意图。
        assertEquals(setOf(SongVersionKind.LIVE), explicitQueryVersionKinds("遇见 Live"))
        assertEquals(setOf(SongVersionKind.LIVE), explicitQueryVersionKinds("遇见 (Live)"))
        assertEquals(setOf(SongVersionKind.LIVE), explicitQueryVersionKinds("遇见（Live）"))
        assertEquals(setOf(SongVersionKind.LIVE), explicitQueryVersionKinds("遇见 Live 版"))
        assertEquals(setOf(SongVersionKind.REMIX), explicitQueryVersionKinds("晴天 DJ"))
        assertEquals(setOf(SongVersionKind.INSTRUMENTAL), explicitQueryVersionKinds("晴天 伴奏"))
        assertEquals(setOf(SongVersionKind.INSTRUMENTAL), explicitQueryVersionKinds("富士山下（伴奏）"))
        assertEquals(setOf(SongVersionKind.LIVE), explicitQueryVersionKinds("晴天现场版"))

        // 显式搜索 DJ 版时，DJ/Remix 组必须排到录音室原唱前面（意图加权生效）。
        val studio = track("netease:qingtian", "netease", title = "晴天", artists = "周杰伦",
            album = "叶惠美", durationMs = 269_000L)
        val dj = track("qqmusic:qingtian-dj", "qqmusic", title = "晴天 (DJ 阿若版)", artists = "周杰伦",
            album = "叶惠美", durationMs = 272_000L)
        val merged = mergeLogicalSearchTracks(listOf(studio, dj), query = "晴天 DJ")
        assertEquals("晴天 (DJ 阿若版)", merged[0].title, "显式搜索 DJ 版时 DJ 版必须排第一")
    }

    @Test
    fun unknownDurationBeatsShortPreviewWithinSameGroup() {
        // 确保两条进入同组（时长差 <=30s 时不触发拆组）：用 40s 与 null？差值护栏只在双方非 null 时判断。
        // 构造 durationMs=40_000 短片段（<45s 扣 20）与 durationMs=null（不扣分），差值未知不触发 durationConflict。
        val a = track("netease:d40", "netease", durationMs = 40_000L)
        val b = track("netease:dnull", "netease", durationMs = null)
        val merged = mergeLogicalSearchTracks(listOf(a, b))
        assertEquals(1, merged.size)
        assertEquals("netease:dnull", merged.single().id,
            "durationMs 未知不得按短试听扣分，同组代表应选择未扣分的时长未知原唱")
    }
}
