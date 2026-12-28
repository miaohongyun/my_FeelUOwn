package org.feeluown.mobile

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs

/** K6.25-A/D：跨源合并 bestMatches 去重与综合搜索源精简单测。 */
@OptIn(ExperimentalCoroutinesApi::class)
class K625SearchMergeBestMatchesTest {

    private fun track(id: String, source: String, tags: List<String> = emptyList()) = MusicTrack(
        id = id,
        title = "晴天",
        artists = "周杰伦",
        album = "叶惠美",
        source = source,
        sourceType = TrackSourceType.Provider,
        providerId = id,
        durationMs = 269_000L,
        providerTags = tags,
    )

    @Test
    fun `bestMatches按逻辑录音身份跨源去重且tracks不让bestMatches绕过合并`() {
        val aggregateTrack = track("stellarwave-aggregate:wy:347230", "stellarwave-aggregate")
        val neteaseTrack = track("netease:347230", "netease")

        // 1) tracks(results) 中 results.tracks 与 bestMatches 同曲不得重复出现。
        val singleSource = AppSearchResultOperations.tracks(
            ProviderSearchResults(
                tracks = listOf(neteaseTrack),
                bestMatches = listOf(ProviderSearchHit.Track(aggregateTrack)),
            ),
        )
        assertEquals(1, singleSource.size, "bestMatches 不得绕过 mergeLogicalSearchTracks 造成同曲重复")
        assertEquals("stellarwave-aggregate", singleSource.single().source, "优先保留多后端覆盖的主聚合条目")

        // 2) 多源 merge 时 bestMatches 也跨源去重，而非按原始 track id 去重。
        val merged = AppSearchResultOperations.merge(
            listOf(
                ProviderSearchResults(bestMatches = listOf(ProviderSearchHit.Track(neteaseTrack))),
                ProviderSearchResults(bestMatches = listOf(ProviderSearchHit.Track(aggregateTrack))),
            ),
        )
        assertEquals(1, merged.bestMatches.size, "bestMatches 跨源同曲必须只保留一条")
        val hit = assertIs<ProviderSearchHit.Track>(merged.bestMatches.single())
        assertEquals("stellarwave-aggregate", hit.value.source)
    }

    @Test
    fun `preview-only标记的试听与同曲完整曲目在合并中隔离`() {
        val full = track("stellarwave-aggregate:wy:347230", "stellarwave-aggregate")
        val preview = track("apple-music-preview:123", "apple-music-preview", tags = listOf("preview-only"))
        val merged = mergeLogicalSearchTracks(listOf(full, preview))
        assertEquals(2, merged.size, "preview-only 试听片段不得并入完整原唱条目")
    }

    @Test
    fun `默认综合搜索不重复搜原生网易QQ且显式关闭主聚合后完全不触发其搜索`() = runTest {
        val calledProviderIds = mutableListOf<String?>()
        val fakeRepo = object : ProviderSearchRepository {
            override suspend fun search(keyword: String, providerId: String?): List<MusicTrack> =
                searchAll(keyword, providerId).tracks

            override suspend fun searchAll(keyword: String, providerId: String?): ProviderSearchResults {
                calledProviderIds += providerId
                return ProviderSearchResults(
                    tracks = listOf(track("result:$providerId:1", providerId ?: "local")),
                )
            }
        }
        val localRepo = object : LocalMusicRepository {
            override suspend fun updateScanSettings(settings: LocalMusicScanSettings) = Unit
            override suspend fun directories(): List<LocalMusicDirectory> = emptyList()
            override suspend fun tracks(): List<MusicTrack> = emptyList()
            override suspend fun refreshDatabase(): List<MusicTrack> = emptyList()
            override suspend fun search(keyword: String): List<MusicTrack> = emptyList()
        }

        // 1) 默认新装综合搜索：只调主聚合，不重复公开搜原生 netease/qqmusic，也不混入 bilibili 视频源。
        val defaultSettings = AppSettings()
        val defaultIds = defaultSettings.comprehensiveSearchProviderIdsForFeature()
        assertEquals(listOf("stellarwave-aggregate"), defaultIds)
        val controller1 = createSearchFeatureController(
            providerRepository = fakeRepo,
            localRepository = localRepo,
            scope = this,
            providerIdsForSearch = { defaultIds },
            providerExists = { true },
            openSearch = {},
            onPreferencesChanged = { _, _ -> },
        )
        controller1.searchText("晴天", null)
        advanceUntilIdle()
        assertEquals(setOf("stellarwave-aggregate"), calledProviderIds.toSet())
        assertFalse("netease" in calledProviderIds)
        assertFalse("qqmusic" in calledProviderIds)
        assertFalse("bilibili" in calledProviderIds)

        // 2) 用户显式关闭主聚合：providerIdsForSearch 不含它，也绝不偷偷发起其搜索。
        calledProviderIds.clear()
        val closedSettings = AppSettings(
            enabledProviderIds = setOf("bilibili"),
            providerSelectionUserControlled = true,
            searchProviderIds = emptySet(),
        )
        val closedIds = closedSettings.comprehensiveSearchProviderIdsForFeature()
        assertEquals(listOf("bilibili"), closedIds)
        val controller2 = createSearchFeatureController(
            providerRepository = fakeRepo,
            localRepository = localRepo,
            scope = this,
            providerIdsForSearch = { closedIds },
            providerExists = { true },
            openSearch = {},
            onPreferencesChanged = { _, _ -> },
        )
        controller2.searchText("晴天", null)
        advanceUntilIdle()
        assertEquals(listOf("bilibili"), calledProviderIds.distinct())
    }
}
