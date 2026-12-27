@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package org.feeluown.mobile

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SearchFeatureTest {
    @Test
    fun ownerOwnsUiStateAndDispatchesSearchActions() = runTest {
        val persistedPreferences = mutableListOf<Pair<SearchScope, String?>>()
        val owner = createOwner(
            scope = this,
            onPreferencesChanged = { searchScope, providerId -> persistedPreferences += searchScope to providerId },
        )

        assertEquals(ProviderSearchTab.Comprehensive, owner.uiState.value.providerSearchTab)

        owner.dispatch(SearchAction.ScopeChanged(SearchScope.Local))
        owner.dispatch(SearchAction.ProviderChanged("netease"))
        owner.dispatch(SearchAction.QueryChanged("hello"))
        owner.dispatch(SearchAction.ProviderTabChanged(ProviderSearchTab.Albums))

        assertEquals("hello", owner.uiState.value.query)
        assertEquals(SearchScope.Provider, owner.uiState.value.searchScope)
        assertEquals("netease", owner.uiState.value.selectedSearchProviderId)
        assertEquals(ProviderSearchTab.Albums, owner.uiState.value.providerSearchTab)
        assertEquals(
            listOf(
                SearchScope.Local to null,
                SearchScope.Provider to "netease",
            ),
            persistedPreferences,
        )
    }

    @Test
    fun applyingPersistedPreferencesDoesNotWriteThemBack() = runTest {
        var writes = 0
        val owner = createOwner(
            scope = this,
            onPreferencesChanged = { _, _ -> writes += 1 },
        )

        owner.applyPreferences(SearchScope.Provider, "netease")

        assertEquals(SearchScope.Provider, owner.uiState.value.searchScope)
        assertEquals("netease", owner.uiState.value.selectedSearchProviderId)
        assertEquals(0, writes)
    }

    @Test
    fun globalSearchMergesLocalAndProviderTracksByIdentity() = runTest {
        val local = listOf(TestTrack("local:1"), TestTrack("shared"))
        val provider = TestProviderResults(
            tracks = listOf(TestTrack("shared"), TestTrack("netease:2")),
            playlistCount = 1,
        )
        val owner = createOwner(
            scope = this,
            localSearch = { local },
            providerSearch = { _, _ -> provider },
        )

        owner.dispatch(SearchAction.QueryChanged("song"))
        owner.dispatch(SearchAction.Submit)
        advanceUntilIdle()

        assertEquals(listOf("local:1", "shared", "netease:2"), owner.uiState.value.searchResults.map { it.id })
        assertEquals(provider, owner.uiState.value.providerSearchResults)
        assertEquals("搜索到 4 项", owner.uiState.value.message)
        assertFalse(owner.uiState.value.isLoading)
    }

    @Test
    fun globalSearchKeepsSuccessfulSourcesWhenOneProviderFails() = runTest {
        val owner = createOwner(
            scope = this,
            providerIds = listOf("netease", "qqmusic", "bilibili"),
            providerSearch = { _, providerId ->
                when (providerId) {
                    "netease" -> TestProviderResults(tracks = listOf(TestTrack("netease:1")))
                    "qqmusic" -> error("QQ Music temporarily unavailable")
                    "bilibili" -> TestProviderResults(tracks = listOf(TestTrack("bilibili:1")))
                    else -> TestProviderResults()
                }
            },
        )

        owner.dispatch(SearchAction.QueryChanged("晴天 周杰伦"))
        owner.dispatch(SearchAction.Submit)
        advanceUntilIdle()

        assertEquals(listOf("netease:1", "bilibili:1"), owner.uiState.value.searchResults.map { it.id })
        assertTrue(owner.uiState.value.providerSearchResults.errorMessage?.contains("QQ Music") == true)
        assertTrue(owner.uiState.value.message?.contains("部分音源不可用") == true)
        assertFalse(owner.uiState.value.isLoading)
    }

    @Test
    fun globalSearchKeepsFastSourcesWhenOneProviderTimesOut() = runTest {
        val owner = createOwner(
            scope = this,
            providerIds = listOf("slow", "qqmusic"),
            providerSearch = { _, providerId ->
                if (providerId == "slow") awaitCancellation()
                TestProviderResults(tracks = listOf(TestTrack("qqmusic:1")))
            },
        )

        owner.dispatch(SearchAction.QueryChanged("晴天 周杰伦"))
        owner.dispatch(SearchAction.Submit)
        runCurrent()
        advanceTimeBy(12_001)
        advanceUntilIdle()

        assertEquals(listOf("qqmusic:1"), owner.uiState.value.searchResults.map { it.id })
        assertTrue(owner.uiState.value.providerSearchResults.errorMessage?.contains("slow 搜索超时") == true)
        assertTrue(owner.uiState.value.message?.contains("部分音源不可用") == true)
        assertFalse(owner.uiState.value.isLoading)
    }

    @Test
    fun globalSearchKeepsProviderResultsWhenLocalLibraryFails() = runTest {
        val owner = createOwner(
            scope = this,
            localSearch = { error("local library unavailable") },
            providerSearch = { _, _ -> TestProviderResults(tracks = listOf(TestTrack("provider:1"))) },
        )

        owner.dispatch(SearchAction.QueryChanged("song"))
        owner.dispatch(SearchAction.Submit)
        advanceUntilIdle()

        assertEquals(listOf("provider:1"), owner.uiState.value.searchResults.map { it.id })
        assertTrue(owner.uiState.value.providerSearchResults.errorMessage?.contains("local library") == true)
        assertTrue(owner.uiState.value.message?.contains("部分音源不可用") == true)
    }

    @Test
    fun clearResultsDropsLoadedResults() = runTest {
        val owner = createOwner(
            scope = this,
            localSearch = { listOf(TestTrack("local:1")) },
            providerSearch = { _, _ -> TestProviderResults(listOf(TestTrack("provider:1"))) },
        )

        owner.dispatch(SearchAction.QueryChanged("song"))
        owner.dispatch(SearchAction.Submit)
        advanceUntilIdle()

        owner.clearResults()

        assertEquals(emptyList(), owner.uiState.value.searchResults)
        assertEquals(TestProviderResults(), owner.uiState.value.providerSearchResults)
        assertFalse(owner.uiState.value.isLoading)
    }

    @Test
    fun clearResultsPreventsCancelledSearchFromRepublishing() = runTest {
        var started = false
        val owner = createOwner(
            scope = this,
            providerSearch = { _, _ ->
                started = true
                awaitCancellation()
            },
        )

        owner.dispatch(SearchAction.QueryChanged("song"))
        owner.dispatch(SearchAction.Submit)
        runCurrent()
        assertTrue(started)

        owner.clearResults()
        advanceUntilIdle()

        assertEquals(emptyList(), owner.uiState.value.searchResults)
        assertEquals(TestProviderResults(), owner.uiState.value.providerSearchResults)
        assertFalse(owner.uiState.value.isLoading)
    }

    @Test
    fun recognitionResultResetsScopeAndBuildsSearchQuery() = runTest {
        var opened = 0
        val owner = createOwner(
            scope = this,
            openSearch = { opened += 1 },
        )
        owner.applyPreferences(SearchScope.Provider, "netease")
        owner.dispatch(SearchAction.ProviderTabChanged(ProviderSearchTab.Playlists))

        owner.searchRecognitionResult("Song", listOf("Artist A", "Artist B"))
        advanceUntilIdle()

        assertEquals("Song Artist A / Artist B", owner.uiState.value.query)
        assertEquals(SearchScope.All, owner.uiState.value.searchScope)
        assertEquals(null, owner.uiState.value.selectedSearchProviderId)
        assertEquals(ProviderSearchTab.Comprehensive, owner.uiState.value.providerSearchTab)
        assertEquals(1, opened)
    }

    @Test
    fun K6_25_主聚合先返回即上屏不等补充源() = runTest {
        val supplementGate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val owner = createOwner(
            scope = this,
            providerIds = listOf("stellarwave-aggregate", "bilibili"),
            providerSearch = { keyword, providerId ->
                if (providerId == "stellarwave-aggregate") {
                    TestProviderResults(listOf(TestTrack("agg:$keyword")))
                } else {
                    supplementGate.await()
                    TestProviderResults(listOf(TestTrack("bili:$keyword")))
                }
            },
        )
        owner.dispatch(SearchAction.QueryChanged("晴天"))
        owner.dispatch(SearchAction.Submit)
        runCurrent()
        assertEquals(listOf("agg:晴天"), owner.uiState.value.searchResults.map { it.id }, "主聚合返回即应上屏")
        assertTrue(owner.uiState.value.isLoading)
        supplementGate.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf("agg:晴天", "bili:晴天"), owner.uiState.value.searchResults.map { it.id })
        assertFalse(owner.uiState.value.isLoading)
    }

    @Test
    fun K6_25_旧generation迟到结果不覆盖新关键词() = runTest {
        val staleGate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val owner = createOwner(
            scope = this,
            providerIds = listOf("stellarwave-aggregate"),
            providerSearch = { keyword, _ ->
                if (keyword == "晴天") {
                    staleGate.await()
                    TestProviderResults(listOf(TestTrack("stale:晴天")))
                } else {
                    TestProviderResults(listOf(TestTrack("fresh:$keyword")))
                }
            },
        )
        owner.dispatch(SearchAction.QueryChanged("晴天"))
        owner.dispatch(SearchAction.Submit)
        runCurrent()
        owner.dispatch(SearchAction.QueryChanged("稻香"))
        owner.dispatch(SearchAction.Submit)
        advanceUntilIdle()
        assertEquals(listOf("fresh:稻香"), owner.uiState.value.searchResults.map { it.id })
        staleGate.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf("fresh:稻香"), owner.uiState.value.searchResults.map { it.id }, "旧查询迟到结果不得覆盖新查询")
    }

    private fun createOwner(
        scope: CoroutineScope,
        localSearch: suspend (String) -> List<TestTrack> = { emptyList() },
        providerSearch: suspend (String, String?) -> TestProviderResults = { _, _ -> TestProviderResults() },
        providerIds: List<String> = listOf("netease"),
        openSearch: () -> Unit = {},
        onPreferencesChanged: (SearchScope, String?) -> Unit = { _, _ -> },
    ): SearchFeatureOwner<TestTrack, TestProviderResults> = createSearchFeatureOwner(
        providerRepository = SearchProviderRepository(providerSearch),
        localRepository = SearchLocalRepository(localSearch),
        resultOperations = TestResultOperations,
        scope = scope,
        providerIdsForSearch = { providerIds },
        providerExists = { it in providerIds },
        openSearch = openSearch,
        onPreferencesChanged = onPreferencesChanged,
        failureMessage = { throwable, _ -> throwable.message ?: "search failed" },
        initialState = SearchFeatureState(providerSearchResults = TestProviderResults()),
    )
}

private data class TestTrack(val id: String)

private data class TestProviderResults(
    val tracks: List<TestTrack> = emptyList(),
    val playlistCount: Int = 0,
    val errorMessage: String? = null,
)

private object TestResultOperations : SearchResultOperations<TestTrack, TestProviderResults> {
    override fun empty(errorMessage: String?): TestProviderResults = TestProviderResults(errorMessage = errorMessage)

    override fun tracks(results: TestProviderResults): List<TestTrack> = results.tracks

    override fun merge(results: List<TestProviderResults>): TestProviderResults = TestProviderResults(
        tracks = results.flatMap { it.tracks }.distinctBy { it.id },
        playlistCount = results.sumOf { it.playlistCount },
        errorMessage = results.firstNotNullOfOrNull { it.errorMessage },
    )

    override fun totalCount(results: TestProviderResults): Int = results.tracks.size + results.playlistCount

    override fun errorMessage(results: TestProviderResults): String? = results.errorMessage

    override fun trackId(track: TestTrack): String = track.id
}
