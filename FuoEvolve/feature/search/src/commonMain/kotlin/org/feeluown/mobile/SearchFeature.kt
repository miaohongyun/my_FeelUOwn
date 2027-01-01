package org.feeluown.mobile

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable

/** K6.25-B/D：单源搜索超时 8s，与聚合内部 3.2s 平台上限及外层 6s 协调，消除超时倒挂。 */
private const val SEARCH_SOURCE_TIMEOUT_MILLIS = 8_000L

private class SearchSourceTimeoutException(sourceName: String) :
    Exception("$sourceName 搜索超时")

@Serializable
enum class SearchScope {
    Local,
    Provider,
    All,
}

@Serializable
enum class ProviderSearchTab {
    Comprehensive,
    /** K6.14：统一曲库结果，按作品/录音合并后展示版本、音质与授权状态。 */
    Unified,
    Songs,
    Artists,
    Albums,
    Playlists,
    Videos,
}

sealed interface SearchAction {
    data class QueryChanged(val value: String) : SearchAction
    data class ScopeChanged(val value: SearchScope) : SearchAction
    data class ProviderChanged(val providerId: String) : SearchAction
    data class ProviderTabChanged(val value: ProviderSearchTab) : SearchAction
    data object Submit : SearchAction
}

data class SearchFeatureState<Track, ProviderResults>(
    val providerSearchResults: ProviderResults,
    val query: String = "",
    val searchScope: SearchScope = SearchScope.All,
    val selectedSearchProviderId: String? = null,
    val searchResults: List<Track> = emptyList(),
    val providerSearchTab: ProviderSearchTab = ProviderSearchTab.Comprehensive,
    val isLoading: Boolean = false,
    val message: String? = null,
)

/**
 * Provider-facing search capability owned by the Search feature boundary.
 *
 * The concrete provider graph is adapted by the application composition layer. Keeping the
 * result type generic lets this module own search orchestration without depending on :shared.
 */
fun interface SearchProviderRepository<ProviderResults> {
    suspend fun searchAll(keyword: String, providerId: String?): ProviderResults
}

/** Local-library capability required by Search. */
fun interface SearchLocalRepository<Track> {
    suspend fun search(keyword: String): List<Track>
}

/** Operations Search needs to inspect provider results without knowing application domain models. */
interface SearchResultOperations<Track, ProviderResults> {
    fun empty(errorMessage: String? = null): ProviderResults
    fun tracks(results: ProviderResults): List<Track>
    fun merge(results: List<ProviderResults>): ProviderResults
    /** K6.31：允许实现方按当前查询词做展示重排；默认沿用不带查询词的结果。 */
    fun tracksForQuery(results: ProviderResults, query: String): List<Track> = tracks(results)
    /** K6.31：允许实现方按当前查询词做跨源合并重排；默认沿用不带查询词的结果。 */
    fun mergeForQuery(results: List<ProviderResults>, query: String): ProviderResults = merge(results)
    fun totalCount(results: ProviderResults): Int
    fun errorMessage(results: ProviderResults): String?
    fun trackId(track: Track): String
}

/** Search state/actions exposed to the app shell. */
interface SearchFeatureOwner<Track, ProviderResults> {
    val uiState: StateFlow<SearchFeatureState<Track, ProviderResults>>

    fun dispatch(action: SearchAction)

    fun clearResults()

    fun applyPreferences(
        searchScope: SearchScope,
        selectedSearchProviderId: String?,
    )

    fun normalizeProviderSelection(providerIds: Set<String>)

    fun searchRecognitionResult(title: String, artists: List<String>)

    fun searchText(text: String, providerId: String?)
}

fun <Track, ProviderResults> createSearchFeatureOwner(
    providerRepository: SearchProviderRepository<ProviderResults>,
    localRepository: SearchLocalRepository<Track>,
    resultOperations: SearchResultOperations<Track, ProviderResults>,
    scope: CoroutineScope,
    providerIdsForSearch: () -> List<String>,
    providerExists: (String) -> Boolean,
    openSearch: () -> Unit,
    onPreferencesChanged: (SearchScope, String?) -> Unit,
    failureMessage: (Throwable, String?) -> String,
    initialState: SearchFeatureState<Track, ProviderResults>,
): SearchFeatureOwner<Track, ProviderResults> = SearchController(
    providerRepository = providerRepository,
    localRepository = localRepository,
    resultOperations = resultOperations,
    scope = scope,
    state = SearchControllerState(initialState),
    providerIdsForSearch = providerIdsForSearch,
    providerExists = providerExists,
    openSearch = openSearch,
    onPreferencesChanged = onPreferencesChanged,
    failureMessage = failureMessage,
)

private class SearchControllerState<Track, ProviderResults>(
    initialState: SearchFeatureState<Track, ProviderResults>,
) {
    private val mutableUiState = MutableStateFlow(initialState)
    val uiState: StateFlow<SearchFeatureState<Track, ProviderResults>> = mutableUiState.asStateFlow()

    fun update(transform: (SearchFeatureState<Track, ProviderResults>) -> SearchFeatureState<Track, ProviderResults>) {
        mutableUiState.value = transform(mutableUiState.value)
    }
}

/** Owns search state and search-specific orchestration. */
private class SearchController<Track, ProviderResults>(
    private val providerRepository: SearchProviderRepository<ProviderResults>,
    private val localRepository: SearchLocalRepository<Track>,
    private val resultOperations: SearchResultOperations<Track, ProviderResults>,
    private val scope: CoroutineScope,
    private val state: SearchControllerState<Track, ProviderResults>,
    private val providerIdsForSearch: () -> List<String>,
    private val providerExists: (String) -> Boolean,
    private val openSearch: () -> Unit,
    private val onPreferencesChanged: (SearchScope, String?) -> Unit,
    private val failureMessage: (Throwable, String?) -> String,
) : SearchFeatureOwner<Track, ProviderResults> {
    override val uiState: StateFlow<SearchFeatureState<Track, ProviderResults>> = state.uiState

    private var searchJob: Job? = null
    private var searchGeneration = 0L

    override fun dispatch(action: SearchAction) {
        when (action) {
            is SearchAction.QueryChanged -> onQueryChange(action.value)
            is SearchAction.ScopeChanged -> onScopeChange(action.value)
            is SearchAction.ProviderChanged -> onProviderChange(action.providerId)
            is SearchAction.ProviderTabChanged -> onProviderTabChange(action.value)
            SearchAction.Submit -> search()
        }
    }

    override fun applyPreferences(
        searchScope: SearchScope,
        selectedSearchProviderId: String?,
    ) {
        state.update { current ->
            current.copy(
                searchScope = searchScope,
                selectedSearchProviderId = selectedSearchProviderId,
            )
        }
    }

    override fun clearResults() {
        searchGeneration += 1L
        searchJob?.cancel()
        searchJob = null
        state.update {
            it.copy(
                searchResults = emptyList(),
                providerSearchResults = resultOperations.empty(),
                isLoading = false,
                message = null,
            )
        }
    }

    override fun normalizeProviderSelection(providerIds: Set<String>) {
        val current = state.uiState.value
        if (current.selectedSearchProviderId !in providerIds) {
            val previousScope = current.searchScope
            val previousProviderId = current.selectedSearchProviderId
            state.update {
                it.copy(
                    selectedSearchProviderId = null,
                    searchScope = if (it.searchScope == SearchScope.Provider) SearchScope.All else it.searchScope,
                )
            }
            val updated = state.uiState.value
            if (
                previousScope != updated.searchScope ||
                previousProviderId != updated.selectedSearchProviderId
            ) {
                notifyPreferencesChanged()
            }
        }
    }

    private fun onQueryChange(value: String) {
        state.update { it.copy(query = value) }
    }

    private fun onScopeChange(value: SearchScope) {
        state.update { current ->
            current.copy(
                searchScope = value,
                selectedSearchProviderId = current.selectedSearchProviderId.takeIf { value == SearchScope.Provider },
            )
        }
        notifyPreferencesChanged()
        if (state.uiState.value.query.isNotBlank()) search()
    }

    private fun onProviderChange(providerId: String) {
        state.update {
            it.copy(
                searchScope = SearchScope.Provider,
                selectedSearchProviderId = providerId,
            )
        }
        notifyPreferencesChanged()
        if (state.uiState.value.query.isNotBlank()) search()
    }

    private fun onProviderTabChange(value: ProviderSearchTab) {
        state.update { it.copy(providerSearchTab = value) }
    }

    override fun searchRecognitionResult(title: String, artists: List<String>) {
        state.update {
            it.copy(
                query = buildList {
                    title.trim().takeIf(String::isNotBlank)?.let(::add)
                    artists.joinToString(" / ").trim().takeIf(String::isNotBlank)?.let(::add)
                }.joinToString(" "),
                searchScope = SearchScope.All,
                selectedSearchProviderId = null,
                providerSearchTab = ProviderSearchTab.Comprehensive,
            )
        }
        notifyPreferencesChanged()
        openSearch()
        search()
    }

    override fun searchText(text: String, providerId: String?) {
        val keyword = text.trim()
        if (keyword.isBlank()) {
            state.update { it.copy(message = "没有可搜索的信息") }
            return
        }
        state.update { current ->
            if (providerId != null && providerExists(providerId)) {
                current.copy(
                    query = keyword,
                    searchScope = SearchScope.Provider,
                    selectedSearchProviderId = providerId,
                )
            } else {
                current.copy(query = keyword)
            }
        }
        notifyPreferencesChanged()
        openSearch()
        search()
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun search() {
        val generation = ++searchGeneration
        searchJob?.cancel()
        searchJob = null
        val keyword = state.uiState.value.query.trim()
        if (keyword.isEmpty()) {
            state.update {
                it.copy(
                    searchResults = emptyList(),
                    providerSearchResults = resultOperations.empty(),
                    isLoading = false,
                    message = "请输入关键词",
                )
            }
            return
        }

        searchJob = scope.launch {
            if (generation != searchGeneration) return@launch
            state.update { it.copy(isLoading = true, message = "正在搜索：$keyword") }
            try {
                val results = withTimeout(25_000) {
                    when (state.uiState.value.searchScope) {
                        SearchScope.Local -> {
                            val local = try {
                                withTimeout(SEARCH_SOURCE_TIMEOUT_MILLIS) {
                                    localRepository.search(keyword)
                                }
                            } catch (timeout: TimeoutCancellationException) {
                                throw SearchSourceTimeoutException("本地音乐库")
                            }
                            if (generation == searchGeneration) {
                                state.update { it.copy(providerSearchResults = resultOperations.empty()) }
                            }
                            local
                        }

                        SearchScope.Provider -> {
                            val current = state.uiState.value
                            val provider = try {
                                withTimeout(SEARCH_SOURCE_TIMEOUT_MILLIS) {
                                    providerRepository.searchAll(keyword, current.selectedSearchProviderId)
                                }
                            } catch (timeout: TimeoutCancellationException) {
                                throw SearchSourceTimeoutException(current.selectedSearchProviderId ?: "音源")
                            }
                            if (generation == searchGeneration) {
                                state.update { it.copy(providerSearchResults = provider) }
                            }
                            resultOperations.tracksForQuery(provider, keyword)
                        }

                        SearchScope.All -> coroutineScope {
                            // Each source is an independent failure boundary. A provider outage or
                            // local-library scan error must not discard successful results from
                            // the other sources.
                            val localDeferred = async {
                                try {
                                    withTimeout(SEARCH_SOURCE_TIMEOUT_MILLIS) {
                                        localRepository.search(keyword)
                                    } to null
                                } catch (timeout: TimeoutCancellationException) {
                                    emptyList<Track>() to failureMessage(
                                        SearchSourceTimeoutException("本地音乐库"),
                                        null,
                                    )
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (error: Exception) {
                                    emptyList<Track>() to failureMessage(error, null)
                                }
                            }
                            val providerDeferreds = providerIdsForSearch().distinct().map { providerId ->
                                async {
                                    try {
                                        withTimeout(SEARCH_SOURCE_TIMEOUT_MILLIS) {
                                            providerRepository.searchAll(keyword, providerId)
                                        }
                                    } catch (timeout: TimeoutCancellationException) {
                                        resultOperations.empty(
                                            failureMessage(SearchSourceTimeoutException(providerId), providerId),
                                        )
                                    } catch (cancelled: CancellationException) {
                                        throw cancelled
                                    } catch (error: Exception) {
                                        resultOperations.empty(failureMessage(error, providerId))
                                    }
                                }
                            }
                            // K6.25-D：渐进上屏——任一来源完成即增量合并当前已到结果并更新 UI，
                            // 主聚合返回即可见，不必等补充源；generation 保护旧查询迟到结果不覆盖新关键词。
                            // K6.26-D：completed 记录 (providerIndex, result)，合并时按 providerIdsForSearch()
                            // 固定下标排序，保证同样输入下代表曲目与顺序可复现，不受完成先后抖动影响。
                            val completed = mutableMapOf<Int, ProviderResults>()
                            var progressiveLocal: List<Track> = emptyList()
                            var progressiveLocalError: String? = null
                            // 多平台无锁串行事件队列（iOS 无 synchronized）：回调只投递事件，
                            // 由单一子协程顺序合并与更新 UI，避免并发竞态且不丢中间快照。
                            val incrementalEvents = Channel<() -> Unit>(Channel.UNLIMITED)
                            val incrementalCollector = launch {
                                for (event in incrementalEvents) event()
                            }
                            fun publishIncremental() {
                                if (generation != searchGeneration) return
                                val merged = resultOperations.mergeForQuery(
                                    completed.keys.sorted().mapNotNull { completed[it] } + listOfNotNull(
                                        progressiveLocalError?.let { resultOperations.empty(it) },
                                    ),
                                    keyword,
                                )
                                state.update { current ->
                                    current.copy(
                                        providerSearchResults = merged,
                                        searchResults = mergeResults(
                                            progressiveLocal,
                                            resultOperations.tracksForQuery(merged, keyword),
                                        ),
                                    )
                                }
                            }
                            localDeferred.invokeOnCompletion { cause ->
                                if (cause == null) {
                                    val (localTracks, error) = localDeferred.getCompleted()
                                    incrementalEvents.trySend {
                                        progressiveLocal = localTracks
                                        progressiveLocalError = error
                                        publishIncremental()
                                    }
                                }
                            }
                            providerDeferreds.forEachIndexed { index, deferred ->
                                deferred.invokeOnCompletion { cause ->
                                    if (cause == null) {
                                        val item = deferred.getCompleted()
                                        incrementalEvents.trySend {
                                            completed[index] = item
                                            publishIncremental()
                                        }
                                    }
                                }
                            }
                            val (local, localError) = localDeferred.await()
                            val providerResults = providerDeferreds.awaitAll().toMutableList()
                            incrementalEvents.close()
                            incrementalCollector.join()
                            localError?.let { providerResults += resultOperations.empty(it) }
                            val provider = resultOperations.mergeForQuery(providerResults, keyword)
                            if (generation == searchGeneration) {
                                state.update { it.copy(providerSearchResults = provider) }
                            }
                            mergeResults(local, resultOperations.tracksForQuery(provider, keyword))
                        }
                    }
                }
                if (generation == searchGeneration) {
                    state.update { current ->
                        val total = when (current.searchScope) {
                            SearchScope.Local -> results.size
                            SearchScope.Provider,
                            SearchScope.All -> resultOperations.totalCount(current.providerSearchResults) +
                                if (current.searchScope == SearchScope.All) {
                                    localOnlyCount(results, resultOperations.tracksForQuery(current.providerSearchResults, keyword))
                                } else {
                                    0
                                }
                        }
                        val providerError = resultOperations.errorMessage(current.providerSearchResults)
                        current.copy(
                            searchResults = results,
                            message = when {
                                total == 0 && providerError != null -> providerError
                                total == 0 -> "没有搜索结果"
                                providerError != null -> "搜索到 $total 项（部分音源不可用）"
                                else -> "搜索到 $total 项"
                            }
                        )
                    }
                }
            } catch (timeout: TimeoutCancellationException) {
                if (generation == searchGeneration) {
                    val current = state.uiState.value
                    val failure = failureMessage(timeout, current.selectedSearchProviderId)
                    state.update {
                        it.copy(
                            searchResults = emptyList(),
                            providerSearchResults = resultOperations.empty(errorMessage = failure),
                            message = failure,
                        )
                    }
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (exception: Exception) {
                if (generation == searchGeneration) {
                    val current = state.uiState.value
                    val failure = failureMessage(exception, current.selectedSearchProviderId)
                    state.update {
                        it.copy(
                            searchResults = emptyList(),
                            providerSearchResults = resultOperations.empty(errorMessage = failure),
                            message = failure,
                        )
                    }
                }
            } finally {
                if (generation == searchGeneration) {
                    searchJob = null
                    state.update { it.copy(isLoading = false) }
                }
            }
        }
    }

    private fun notifyPreferencesChanged() {
        val current = state.uiState.value
        onPreferencesChanged(current.searchScope, current.selectedSearchProviderId)
    }

    private fun mergeResults(local: List<Track>, provider: List<Track>): List<Track> {
        val seen = linkedSetOf<String>()
        return (local + provider).filter { seen.add(resultOperations.trackId(it)) }
    }

    private fun localOnlyCount(allTracks: List<Track>, providerTracks: List<Track>): Int {
        if (providerTracks.isEmpty()) return allTracks.size
        val providerIds = providerTracks.map(resultOperations::trackId).toSet()
        return allTracks.count { resultOperations.trackId(it) !in providerIds }
    }
}
