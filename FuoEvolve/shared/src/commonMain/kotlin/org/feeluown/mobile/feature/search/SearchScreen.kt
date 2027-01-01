package org.feeluown.mobile

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

private const val COMPREHENSIVE_SECTION_LIMIT = 6
private const val UNIFIED_PREVIEW_LIMIT = 3

/**
 * Search feature UI contract.
 *
 * The screen owns no application-level controller dependency: search-specific actions are
 * dispatched through [SearchAction], while cross-feature operations are represented as narrow
 * callbacks. App-shell composition adapts cross-feature operations without exposing
 * [FuoPlayerController] as the feature state/action contract.
 */
internal data class SearchFeatureActions(
    val dispatch: (SearchAction) -> Unit,
    val onBack: () -> Unit,
    val onPlayResult: (Int) -> Unit,
    /** K6.14：搜索提交/范围切换时同步驱动统一曲库服务。 */
    val onUnifiedSearch: (String) -> Unit = {},
    val onPlayUnifiedTrack: (MusicTrack) -> Unit = {},
    /** K6.15：以统一结果的全部可播放卡片建立队列并从指定下标播放。 */
    val onPlayUnifiedTracks: (List<MusicTrack>, Int, String) -> Unit = { _, _, _ -> },
    val onAddToUpNext: (MusicTrack) -> Unit,
    val onDownload: (MusicTrack) -> Unit,
    val onChooseDownloadQuality: (MusicTrack) -> Unit,
    val onDeleteDownload: (MusicTrack) -> Unit,
    val onOpenArtist: (MusicTrack) -> Unit,
    val onOpenAlbum: (MusicTrack) -> Unit,
    val onOpenTrackDetail: (MusicTrack) -> (() -> Unit)?,
    val onAddToPlaylist: (MusicTrack) -> (() -> Unit)?,
    val onOpenMediaItem: (ProviderMediaItem) -> Unit,
    val onOpenPlaylist: (ProviderPlaylist) -> Unit,
    val onOpenVideo: (ProviderVideo) -> Unit,
    /** 全部音源关闭空状态里的「去开启音源」入口（K6.2.3）。 */
    val onOpenProviderSettings: () -> Unit,
    /** K6.31 UX P0-1：当前正在加载音源的曲目 ID（由播放会话 Loading 态派生），默认 null 兼容旧调用。 */
    val pendingTrackId: String? = null,
)

@Composable
internal fun SearchFeatureScreen(
    uiState: SearchUiState,
    unifiedState: UnifiedCatalogSearchState = UnifiedCatalogSearchState(),
    providers: List<ProviderInfo>,
    downloadStates: Map<String, DownloadState>,
    actions: SearchFeatureActions,
    onOpenRecognition: () -> Unit,
    /** 用户是否明确关闭了全部音源（K6.2.3）；只来自设置，不来自搜索错误/空结果。 */
    allProvidersDisabled: Boolean = false,
    /** 设置损坏恢复提示（K6.2.3）；无提示时为 null。 */
    recoveryNotice: String? = null,
) {
    val showAllProvidersDisabled = allProvidersDisabled && uiState.searchScope != SearchScope.Local
    val searchHistoryStore = rememberSearchHistoryStore()
    var searchHistory by remember(searchHistoryStore) {
        mutableStateOf(SearchHistoryPolicy.normalize(searchHistoryStore.load()))
    }
    var pendingHistoryDeletion by remember { mutableStateOf<String?>(null) }

    fun persistSearchHistory(updated: List<String>) {
        searchHistory = updated
        searchHistoryStore.save(updated)
    }

    fun recordSearch(keyword: String) {
        persistSearchHistory(SearchHistoryPolicy.record(searchHistory, keyword))
    }

    fun performSearch(keyword: String? = null) {
        val requestedKeyword = keyword ?: uiState.query
        val normalized = requestedKeyword.trim()
        if (keyword != null) {
            actions.dispatch(SearchAction.QueryChanged(keyword))
        }
        if (normalized.isNotBlank()) {
            recordSearch(normalized)
        }
        actions.dispatch(SearchAction.Submit)
        actions.onUnifiedSearch(normalized)
    }

    if (LocalAppLayoutInfo.current.useWideLayout) {
        Scaffold { paddingValues ->
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(paddingValues)
                    .padding(horizontal = FuoSpacing.xl, vertical = FuoSpacing.md),
                horizontalArrangement = Arrangement.spacedBy(FuoSpacing.xl),
            ) {
                Box(
                    modifier = Modifier
                        .weight(0.34f)
                        .widthIn(min = 300.dp, max = 380.dp)
                        .fillMaxHeight(),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = FuoSpacing.xxl)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(FuoSpacing.sm),
                    ) {
                        FuoSearchField(
                            modifier = Modifier.fillMaxWidth(),
                            query = uiState.query,
                            onQueryChange = { actions.dispatch(SearchAction.QueryChanged(it)) },
                            onSearch = { performSearch() },
                            enabled = !uiState.isLoading,
                            placeholder = "歌曲、歌手或专辑",
                            trailingContent = {
                                FuoIconButton(
                                    contentDescription = "搜索",
                                    enabled = !uiState.isLoading,
                                    onClick = { performSearch() },
                                ) {
                                    Icon(Icons.Filled.Search, contentDescription = null)
                                }
                            },
                        )
                        FilledTonalButton(
                            modifier = Modifier.fillMaxWidth(),
                            onClick = onOpenRecognition,
                        ) {
                            Icon(Icons.Filled.Mic, contentDescription = null)
                            Spacer(Modifier.size(8.dp))
                            Text("听歌识曲")
                        }
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            SearchScopeChip(actions, uiState, actions.onUnifiedSearch, SearchScope.All, "全部")
                            SearchScopeChip(actions, uiState, actions.onUnifiedSearch, SearchScope.Local, "本地")
                            providers.forEach { provider ->
                                SearchProviderChip(actions, uiState, actions.onUnifiedSearch, provider)
                            }
                        }
                        SearchHistoryStrip(
                            history = searchHistory,
                            onSearch = { performSearch(it) },
                            onLongPress = { pendingHistoryDeletion = it },
                        )
                    }
                    TextButton(
                        modifier = Modifier.align(Alignment.BottomStart),
                        onClick = actions.onBack,
                    ) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null)
                        Spacer(Modifier.size(4.dp))
                        Text("返回")
                    }
                }
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight(),
                    verticalArrangement = Arrangement.spacedBy(FuoSpacing.md),
                ) {
                    LoadingIndicator(uiState.isLoading)
                    if (showAllProvidersDisabled) {
                        AllProvidersDisabledState(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth(),
                            recoveryNotice = recoveryNotice,
                            onOpenProviderSettings = actions.onOpenProviderSettings,
                        )
                    } else {
                        ProviderSearchTabs(actions, uiState, unifiedState)
                        SearchResultList(
                            actions = actions,
                            downloadStates = downloadStates,
                            uiState = uiState,
                            unifiedState = unifiedState,
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth(),
                        )
                    }
                }
            }
        }
    } else {
        Scaffold(
            topBar = {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    tonalElevation = 0.dp,
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .statusBarsPadding()
                            .padding(horizontal = FuoSpacing.md, vertical = FuoSpacing.sm),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            IconButton(onClick = actions.onBack) {
                                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                            }
                            FuoSearchField(
                                modifier = Modifier.weight(1f),
                                query = uiState.query,
                                onQueryChange = { actions.dispatch(SearchAction.QueryChanged(it)) },
                                onSearch = { performSearch() },
                                enabled = !uiState.isLoading,
                                placeholder = "歌曲、歌手或专辑",
                                trailingContent = {
                                    Row {
                                        FuoIconButton(
                                            contentDescription = "听歌识曲",
                                            onClick = onOpenRecognition,
                                        ) {
                                            Icon(Icons.Filled.Mic, contentDescription = null)
                                        }
                                        FuoIconButton(
                                            contentDescription = "搜索",
                                            enabled = !uiState.isLoading,
                                            onClick = { performSearch() },
                                        ) {
                                            Icon(Icons.Filled.Search, contentDescription = null)
                                        }
                                    }
                                },
                            )
                        }
                        Row(
                            modifier = Modifier
                                .padding(start = FuoSpacing.sm)
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            SearchScopeChip(actions, uiState, actions.onUnifiedSearch, SearchScope.All, "全部")
                            SearchScopeChip(actions, uiState, actions.onUnifiedSearch, SearchScope.Local, "本地")
                            providers.forEach { provider ->
                                SearchProviderChip(actions, uiState, actions.onUnifiedSearch, provider)
                            }
                        }
                    }
                }
            },
        ) { paddingValues ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(paddingValues)
                    .padding(horizontal = FuoSpacing.lg),
                verticalArrangement = Arrangement.spacedBy(FuoSpacing.md),
            ) {
                LoadingIndicator(uiState.isLoading)
                if (showAllProvidersDisabled) {
                    AllProvidersDisabledState(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                        recoveryNotice = recoveryNotice,
                        onOpenProviderSettings = actions.onOpenProviderSettings,
                    )
                } else {
                    ProviderSearchTabs(actions, uiState, unifiedState)
                    SearchHistoryStrip(
                        history = searchHistory,
                        onSearch = { performSearch(it) },
                        onLongPress = { pendingHistoryDeletion = it },
                    )
                    val narrowListState = rememberSaveable(saver = LazyListState.Saver) { LazyListState() }
                    LazyColumn(
                        state = narrowListState,
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(FuoSpacing.xs),
                    ) {
                        searchResultItems(actions, downloadStates, uiState, unifiedState = unifiedState)
                    }
                }
            }
        }
    }

    pendingHistoryDeletion?.let { keyword ->
        AlertDialog(
            onDismissRequest = { pendingHistoryDeletion = null },
            title = { Text("删除搜索历史") },
            text = { Text("确定删除“$keyword”吗？") },
            confirmButton = {
                TextButton(
                    onClick = {
                        persistSearchHistory(SearchHistoryPolicy.remove(searchHistory, keyword))
                        pendingHistoryDeletion = null
                    },
                ) {
                    Text("删除")
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingHistoryDeletion = null }) {
                    Text("取消")
                }
            },
        )
    }
}

@Composable
private fun SearchHistoryStrip(
    history: List<String>,
    onSearch: (String) -> Unit,
    onLongPress: (String) -> Unit,
) {
    if (history.isEmpty()) return
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(FuoSpacing.xs),
    ) {
        Text(
            text = "搜索历史",
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            history.forEach { keyword ->
                SearchHistoryChip(
                    keyword = keyword,
                    onClick = { onSearch(keyword) },
                    onLongPress = { onLongPress(keyword) },
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SearchHistoryChip(
    keyword: String,
    onClick: () -> Unit,
    onLongPress: () -> Unit,
) {
    Surface(
        modifier = Modifier.combinedClickable(
            role = Role.Button,
            onClick = onClick,
            onLongClick = onLongPress,
        ),
        shape = MaterialTheme.shapes.extraLarge,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
    ) {
        Text(
            text = keyword,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            style = MaterialTheme.typography.labelLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun SearchResultList(
    actions: SearchFeatureActions,
    downloadStates: Map<String, DownloadState>,
    uiState: SearchUiState,
    unifiedState: UnifiedCatalogSearchState,
    modifier: Modifier,
) {
    val listState = rememberSaveable(saver = LazyListState.Saver) { LazyListState() }
    LazyColumn(
        state = listState,
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(FuoSpacing.xs),
    ) {
        searchResultItems(
            actions = actions,
            downloadStates = downloadStates,
            uiState = uiState,
            unifiedState = unifiedState,
            compactTop = true,
        )
    }
}

@Composable
private fun ProviderSearchTabs(
    actions: SearchFeatureActions,
    uiState: SearchUiState,
    unifiedState: UnifiedCatalogSearchState,
) {
    if (uiState.searchScope == SearchScope.Local) return
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(vertical = FuoSpacing.xs),
        horizontalArrangement = Arrangement.spacedBy(FuoSpacing.sm),
    ) {
        ProviderSearchTab.entries.forEach { tab ->
            FilterChip(
                selected = uiState.providerSearchTab == tab,
                onClick = { actions.dispatch(SearchAction.ProviderTabChanged(tab)) },
                label = { Text(tab.label(uiState, unifiedState)) },
            )
        }
    }
    uiState.providerSearchResults.errorMessage?.let {
        Text(
            text = it,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
        )
    }
}

private fun androidx.compose.foundation.lazy.LazyListScope.searchResultItems(
    actions: SearchFeatureActions,
    downloadStates: Map<String, DownloadState>,
    uiState: SearchUiState,
    unifiedState: UnifiedCatalogSearchState = UnifiedCatalogSearchState(),
    compactTop: Boolean = false,
) {
    when (uiState.providerSearchTab.takeIf { uiState.searchScope != SearchScope.Local } ?: ProviderSearchTab.Songs) {
        ProviderSearchTab.Comprehensive -> comprehensiveItems(
            actions = actions,
            downloadStates = downloadStates,
            uiState = uiState,
            unifiedState = unifiedState,
            compactTop = compactTop,
        )
        ProviderSearchTab.Unified -> unifiedSongs(unifiedState, actions, uiState.query, compactTop)
        ProviderSearchTab.Songs -> songs(uiState.searchResults, actions, downloadStates, uiState.query, compactTop)
        ProviderSearchTab.Artists -> mediaItems(
            uiState.providerSearchResults.artists,
            "没有歌手结果",
            actions,
        )
        ProviderSearchTab.Albums -> mediaItems(
            uiState.providerSearchResults.albums,
            "没有专辑结果",
            actions,
        )
        ProviderSearchTab.Playlists -> playlists(uiState.providerSearchResults.playlists, actions)
        ProviderSearchTab.Videos -> videos(uiState.providerSearchResults.videos, actions)
    }
}

private fun androidx.compose.foundation.lazy.LazyListScope.comprehensiveItems(
    actions: SearchFeatureActions,
    downloadStates: Map<String, DownloadState>,
    uiState: SearchUiState,
    unifiedState: UnifiedCatalogSearchState,
    compactTop: Boolean,
) {
    val providerResults = uiState.providerSearchResults
    val unifiedCards = unifiedState.view.cards
    val isEmpty = uiState.searchResults.isEmpty() &&
        providerResults.artists.isEmpty() &&
        providerResults.albums.isEmpty() &&
        providerResults.playlists.isEmpty() &&
        providerResults.videos.isEmpty() &&
        unifiedCards.isEmpty()
    if (isEmpty) {
        if (!uiState.isLoading && !unifiedState.view.isLoading) {
            item { EmptySearchHint(uiState.query, compactTop = compactTop) }
        }
        return
    }

    if (unifiedCards.isNotEmpty()) {
        sectionTitle("为你找到的歌曲")
        unifiedPreviewItems(unifiedState, actions)
    }

    val bestCardHits = providerResults.bestMatches.filter { hit ->
        hit is ProviderSearchHit.Artist ||
            hit is ProviderSearchHit.Album ||
            hit is ProviderSearchHit.Playlist
    }
    val bestListHits = providerResults.bestMatches.filter { hit ->
        hit is ProviderSearchHit.Track || hit is ProviderSearchHit.Video
    }
    if (bestCardHits.isNotEmpty() || bestListHits.isNotEmpty()) {
        sectionTitle("最佳结果")
        if (bestCardHits.isNotEmpty()) {
            item(key = "best:cards") {
                BestMatchCardGrid(bestCardHits, actions)
            }
        }
        itemsIndexed(
            bestListHits,
            key = { _, hit -> "best:list:${bestMatchKey(hit)}" },
        ) { _, hit ->
            bestMatchListRow(hit, uiState, actions, downloadStates)
        }
    }

    val tracks = uiState.searchResults.take(COMPREHENSIVE_SECTION_LIMIT)
    if (tracks.isNotEmpty()) {
        sectionTitle("歌曲")
        itemsIndexed(tracks, key = { _, track -> "comprehensive-track:${track.id}" }) { _, track ->
            val index = uiState.searchResults.indexOfFirst { it.id == track.id }
            TrackRow(
                track = track,
                downloadState = downloadStates[track.id],
                onClick = { if (index >= 0) actions.onPlayResult(index) },
                pendingTrackId = actions.pendingTrackId,
                onAddToUpNext = { actions.onAddToUpNext(track) },
                onDownload = { actions.onDownload(track) },
                onChooseDownloadQuality = { actions.onChooseDownloadQuality(track) },
                onDeleteDownload = { actions.onDeleteDownload(track) },
                onOpenArtist = { actions.onOpenArtist(track) },
                onOpenAlbum = { actions.onOpenAlbum(track) },
                onOpenDetail = actions.onOpenTrackDetail(track),
                onAddToPlaylist = actions.onAddToPlaylist(track),
            )
        }
    }

    if (providerResults.artists.isNotEmpty()) {
        sectionTitle("歌手")
        item(key = "comprehensive:artists") {
            ProviderMediaItemGrid(
                items = providerResults.artists,
                onClick = actions.onOpenMediaItem,
                onMore = { actions.dispatch(SearchAction.ProviderTabChanged(ProviderSearchTab.Artists)) },
                maxRows = 2,
            )
        }
    }

    if (providerResults.albums.isNotEmpty()) {
        sectionTitle("专辑")
        item(key = "comprehensive:albums") {
            ProviderMediaItemGrid(
                items = providerResults.albums,
                onClick = actions.onOpenMediaItem,
                onMore = { actions.dispatch(SearchAction.ProviderTabChanged(ProviderSearchTab.Albums)) },
                maxRows = 2,
            )
        }
    }

    if (providerResults.playlists.isNotEmpty()) {
        sectionTitle("歌单")
        item(key = "comprehensive:playlists") {
            ProviderPlaylistGrid(
                playlists = providerResults.playlists,
                onClick = actions.onOpenPlaylist,
                onMore = { actions.dispatch(SearchAction.ProviderTabChanged(ProviderSearchTab.Playlists)) },
                maxRows = 2,
            )
        }
    }

    val videoItems = providerResults.videos.take(COMPREHENSIVE_SECTION_LIMIT)
    if (videoItems.isNotEmpty()) {
        sectionTitle("视频")
        item(key = "comprehensive:videos") {
            ProviderVideoList(videoItems, actions.onOpenVideo)
        }
    }
}

@Composable
private fun BestMatchCardGrid(
    hits: List<ProviderSearchHit>,
    actions: SearchFeatureActions,
) {
    val layoutInfo = LocalAppLayoutInfo.current
    val columns = layoutInfo.gridColumns.coerceAtLeast(1)
    val spacing = if (layoutInfo.useWideLayout) FuoSpacing.sm else FuoSpacing.md
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(spacing),
    ) {
        hits.chunked(columns).forEach { row ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(spacing),
            ) {
                row.forEach { hit ->
                    when (hit) {
                        is ProviderSearchHit.Artist -> ProviderMediaItemCard(
                            item = hit.value,
                            onClick = { actions.onOpenMediaItem(hit.value) },
                            modifier = Modifier.weight(1f),
                        )
                        is ProviderSearchHit.Album -> ProviderMediaItemCard(
                            item = hit.value,
                            onClick = { actions.onOpenMediaItem(hit.value) },
                            modifier = Modifier.weight(1f),
                        )
                        is ProviderSearchHit.Playlist -> ProviderPlaylistCard(
                            playlist = hit.value,
                            onClick = { actions.onOpenPlaylist(hit.value) },
                            modifier = Modifier.weight(1f),
                        )
                        is ProviderSearchHit.Track,
                        is ProviderSearchHit.Video -> Unit
                    }
                }
                repeat(columns - row.size) {
                    Spacer(Modifier.weight(1f))
                }
            }
        }
    }
}

private fun androidx.compose.foundation.lazy.LazyListScope.sectionTitle(title: String) {
    item(key = "section:$title") {
        Text(
            text = title,
            modifier = Modifier.padding(top = FuoSpacing.md, bottom = FuoSpacing.xs),
            style = MaterialTheme.typography.titleSmall,
        )
    }
}

@Composable
private fun bestMatchListRow(
    hit: ProviderSearchHit,
    uiState: SearchUiState,
    actions: SearchFeatureActions,
    downloadStates: Map<String, DownloadState>,
) {
    when (hit) {
        is ProviderSearchHit.Track -> {
            val track = hit.value
            val index = uiState.searchResults.indexOfFirst { it.id == track.id }
            TrackRow(
                track = track,
                downloadState = downloadStates[track.id],
                onClick = { if (index >= 0) actions.onPlayResult(index) },
                pendingTrackId = actions.pendingTrackId,
                onAddToUpNext = { actions.onAddToUpNext(track) },
                onDownload = { actions.onDownload(track) },
                onChooseDownloadQuality = { actions.onChooseDownloadQuality(track) },
                onDeleteDownload = { actions.onDeleteDownload(track) },
                onOpenArtist = { actions.onOpenArtist(track) },
                onOpenAlbum = { actions.onOpenAlbum(track) },
                onOpenDetail = actions.onOpenTrackDetail(track),
                onAddToPlaylist = actions.onAddToPlaylist(track),
            )
        }
        is ProviderSearchHit.Video -> ProviderVideoList(listOf(hit.value), actions.onOpenVideo)
        is ProviderSearchHit.Artist,
        is ProviderSearchHit.Album,
        is ProviderSearchHit.Playlist -> Unit
    }
}

private fun bestMatchKey(hit: ProviderSearchHit): String = when (hit) {
    is ProviderSearchHit.Track -> "track:${hit.value.id}"
    is ProviderSearchHit.Artist -> "artist:${hit.value.id}"
    is ProviderSearchHit.Album -> "album:${hit.value.id}"
    is ProviderSearchHit.Playlist -> "playlist:${hit.value.id}"
    is ProviderSearchHit.Video -> "video:${hit.value.id}"
}

private fun androidx.compose.foundation.lazy.LazyListScope.unifiedSongs(
    state: UnifiedCatalogSearchState,
    actions: SearchFeatureActions,
    query: String,
    compactTop: Boolean,
) {
    val cards = state.view.cards
    if (state.view.isLoading) {
        item(key = "unified:loading") {
            Text(
                text = state.view.message ?: "正在查找歌曲…",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
    if (cards.isEmpty()) {
        // 加载中已有进度提示，不再叠加空状态，避免"正在查找"和"没有结果"同时出现。
        if (!state.view.isLoading) {
            item {
                EmptySearchHint(
                    query = state.view.emptyStateMessage ?: query,
                    compactTop = compactTop,
                )
            }
        }
        return
    }
    itemsIndexed(cards, key = { _, card -> "unified:${card.canonicalTrackId}" }) { _, card ->
        CatalogTrackRow(card = card, state = state, actions = actions)
    }
}

private fun androidx.compose.foundation.lazy.LazyListScope.unifiedPreviewItems(
    state: UnifiedCatalogSearchState,
    actions: SearchFeatureActions,
) {
    state.view.cards.take(UNIFIED_PREVIEW_LIMIT).forEach { card ->
        item(key = "unified-preview:${card.canonicalTrackId}") {
            CatalogTrackRow(card = card, state = state, actions = actions, compact = true)
        }
    }
    item(key = "unified-preview:more") {
        TextButton(
            onClick = { actions.dispatch(SearchAction.ProviderTabChanged(ProviderSearchTab.Unified)) },
        ) {
            Text("查看全部歌曲")
        }
    }
}

@Composable
private fun CatalogTrackRow(
    card: CatalogTrackCard,
    state: UnifiedCatalogSearchState,
    actions: SearchFeatureActions,
    compact: Boolean = false,
) {
    val playableTrack = state.playableTrackFor(card)
    val uriHandler = LocalUriHandler.current
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(
            modifier = Modifier.padding(horizontal = FuoSpacing.md, vertical = FuoSpacing.sm),
            verticalArrangement = Arrangement.spacedBy(FuoSpacing.xs),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(FuoSpacing.sm),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = card.title,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val subtitle = buildList {
                        card.artists.joinToString(" / ").takeIf(String::isNotBlank)?.let(::add)
                        card.album?.takeIf(String::isNotBlank)?.let(::add)
                    }.joinToString(" · ")
                    if (subtitle.isNotBlank()) {
                        Text(
                            text = subtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Text(
                        text = card.statusText,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (card.playable) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }
                if (card.playable && playableTrack != null) {
                    val queueIndex = state.playableQueueIndexFor(card)
                    FilledTonalButton(
                        onClick = {
                            if (queueIndex != null) {
                                actions.onPlayUnifiedTracks(state.playableTracks, queueIndex, state.view.query)
                            } else {
                                actions.onPlayUnifiedTrack(playableTrack)
                            }
                        },
                    ) {
                        Text("播放")
                    }
                } else {
                    // K6.20：App 内暂不可播放时，只提供用户主动点击的官方平台页面入口，
                    // 不自动跳转、不伪装 App 内播放成功；无任何官方链接时不显示按钮。
                    val officialUrl = card.officialExternalUrl ?: card.officialFallbackUrl
                    if (!officialUrl.isNullOrBlank()) {
                        TextButton(
                            onClick = { runCatching { uriHandler.openUri(officialUrl) } },
                        ) {
                            Text("在官方音乐平台打开")
                        }
                    }
                }
            }
            if (!compact && card.availableQualities.isNotEmpty()) {
                Text(
                    text = "音质：${card.availableQualities.joinToString(" · ")}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (!compact && card.versions.size > 1) {
                Text(
                    text = "可选版本",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                card.versions.take(4).forEach { version ->
                    val versionTrack = state.trackForVersion(version)
                    TextButton(
                        onClick = { versionTrack?.let(actions.onPlayUnifiedTrack) },
                        enabled = versionTrack != null,
                    ) {
                        Text(
                            text = if (version.playable) {
                                version.versionLabel
                            } else {
                                "${version.versionLabel}（暂不可播放）"
                            },
                        )
                    }
                }
                if (card.versions.size > 4) {
                    Text(
                        text = "另有 ${card.versions.size - 4} 个版本",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (card.showProviderDetails && !card.providerDetails.isNullOrBlank()) {
                Text(
                    text = "来源：${card.providerDetails}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

private fun androidx.compose.foundation.lazy.LazyListScope.songs(
    tracks: List<MusicTrack>,
    actions: SearchFeatureActions,
    downloadStates: Map<String, DownloadState>,
    query: String,
    compactTop: Boolean,
) {
    if (tracks.isEmpty()) {
        item { EmptySearchHint(query, compactTop = compactTop) }
    } else {
        itemsIndexed(tracks, key = { _, item -> item.id }) { index, track ->
            TrackRow(
                track = track,
                downloadState = downloadStates[track.id],
                onClick = { actions.onPlayResult(index) },
                pendingTrackId = actions.pendingTrackId,
                onAddToUpNext = { actions.onAddToUpNext(track) },
                onDownload = { actions.onDownload(track) },
                onChooseDownloadQuality = { actions.onChooseDownloadQuality(track) },
                onDeleteDownload = { actions.onDeleteDownload(track) },
                onOpenArtist = { actions.onOpenArtist(track) },
                onOpenAlbum = { actions.onOpenAlbum(track) },
                onOpenDetail = actions.onOpenTrackDetail(track),
                onAddToPlaylist = actions.onAddToPlaylist(track),
            )
        }
    }
}

private fun androidx.compose.foundation.lazy.LazyListScope.mediaItems(
    items: List<ProviderMediaItem>,
    emptyMessage: String,
    actions: SearchFeatureActions,
) {
    if (items.isEmpty()) {
        item { ProviderContentMessage(emptyMessage) }
    } else {
        item(key = "search-media-grid:${items.first().type}") {
            ProviderMediaItemGrid(items = items, onClick = actions.onOpenMediaItem)
        }
    }
}

private fun androidx.compose.foundation.lazy.LazyListScope.playlists(
    playlists: List<ProviderPlaylist>,
    actions: SearchFeatureActions,
) {
    if (playlists.isEmpty()) {
        item { ProviderContentMessage("没有歌单结果") }
    } else {
        item(key = "search-playlist-grid") {
            ProviderPlaylistGrid(playlists = playlists, onClick = actions.onOpenPlaylist)
        }
    }
}

private fun androidx.compose.foundation.lazy.LazyListScope.videos(
    videos: List<ProviderVideo>,
    actions: SearchFeatureActions,
) {
    if (videos.isEmpty()) {
        item { ProviderContentMessage("没有视频结果") }
    } else {
        item(key = "search-video-list") {
            ProviderVideoList(videos, actions.onOpenVideo)
        }
    }
}

private fun ProviderSearchTab.label(
    uiState: SearchUiState,
    unifiedState: UnifiedCatalogSearchState,
): String = when (this) {
    ProviderSearchTab.Comprehensive -> "综合"
    ProviderSearchTab.Unified -> "全部歌曲 ${unifiedState.view.cards.size}"
    ProviderSearchTab.Songs -> "歌曲 ${uiState.searchResults.size}"
    ProviderSearchTab.Artists -> "歌手 ${uiState.providerSearchResults.artists.size}"
    ProviderSearchTab.Albums -> "专辑 ${uiState.providerSearchResults.albums.size}"
    ProviderSearchTab.Playlists -> "歌单 ${uiState.providerSearchResults.playlists.size}"
    ProviderSearchTab.Videos -> "视频 ${uiState.providerSearchResults.videos.size}"
}

@Composable
private fun AllProvidersDisabledState(
    modifier: Modifier,
    recoveryNotice: String?,
    onOpenProviderSettings: () -> Unit,
) {
    FuoEmptyState(
        modifier = modifier.padding(top = 24.dp),
        title = ALL_PROVIDERS_DISABLED_TITLE,
        supportingText = recoveryNotice?.let { "$it\n$ALL_PROVIDERS_DISABLED_MESSAGE" }
            ?: ALL_PROVIDERS_DISABLED_MESSAGE,
        actionLabel = ALL_PROVIDERS_DISABLED_ACTION,
        onAction = onOpenProviderSettings,
    )
}

@Composable
private fun EmptySearchHint(query: String, compactTop: Boolean = false) {
    FuoEmptyState(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = if (compactTop) 0.dp else 24.dp),
        title = if (query.isBlank()) "输入关键词查找音乐" else "没有结果",
    )
}

@Composable
private fun SearchScopeChip(
    actions: SearchFeatureActions,
    uiState: SearchUiState,
    onUnifiedSearch: (String) -> Unit,
    scope: SearchScope,
    label: String,
) {
    FilterChip(
        selected = uiState.searchScope == scope && scope != SearchScope.Provider,
        onClick = {
            actions.dispatch(SearchAction.ScopeChanged(scope))
            if (uiState.query.isNotBlank()) onUnifiedSearch(uiState.query)
        },
        label = { Text(label) },
    )
}

@Composable
private fun SearchProviderChip(
    actions: SearchFeatureActions,
    uiState: SearchUiState,
    onUnifiedSearch: (String) -> Unit,
    provider: ProviderInfo,
) {
    FilterChip(
        selected = uiState.searchScope == SearchScope.Provider &&
            uiState.selectedSearchProviderId == provider.providerId,
        onClick = {
            actions.dispatch(SearchAction.ProviderChanged(provider.providerId))
            if (uiState.query.isNotBlank()) onUnifiedSearch(uiState.query)
        },
        label = { Text(provider.providerName) },
    )
}
