package org.feeluown.mobile

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.feeluown.mobile.playback.api.PlaybackSessionStatus

/** App-shell composition for the search feature. */
@Composable
internal fun SearchRoute(
    graph: SearchRouteGraph,
    onOpenRecognition: () -> Unit,
) {
    val uiState by graph.controller.uiState.collectAsStateWithLifecycle()
    val unifiedState by graph.unifiedCatalog.state.collectAsStateWithLifecycle()
    val appPort = graph.appPort
    val playbackSession = LocalPlaybackSession.current
    val playbackSessionState by playbackSession.state.collectAsStateWithLifecycle()
    // K6.31 UX P0-1：仅当播放会话处于 Loading 时把当前曲目视为 pending，加载结束/失败自动消失。
    val pendingTrackId = playbackSessionState.currentTrack?.id.takeIf {
        playbackSessionState.status == PlaybackSessionStatus.Loading
    }

    SearchFeatureScreen(
        uiState = uiState,
        unifiedState = unifiedState,
        providers = appPort.providers,
        downloadStates = appPort.downloadStates,
        actions = SearchFeatureActions(
            dispatch = graph.controller::dispatch,
            onBack = {
                graph.unifiedCatalog.clear()
                appPort.closeSearch()
            },
            onPlayResult = appPort::playResult,
            onUnifiedSearch = { keyword -> graph.unifiedCatalog.search(keyword) },
            onPlayUnifiedTrack = appPort::playUnifiedTrack,
            onPlayUnifiedTracks = appPort::playUnifiedTracks,
            onAddToUpNext = appPort::addToUpNext,
            onDownload = appPort::download,
            onChooseDownloadQuality = appPort::chooseDownloadQuality,
            onDeleteDownload = appPort::deleteDownload,
            onOpenArtist = appPort::openArtist,
            onOpenAlbum = appPort::openAlbum,
            onOpenTrackDetail = { track ->
                if (track.sourceType == TrackSourceType.Provider) {
                    { appPort.openTrackDetail(track) }
                } else {
                    null
                }
            },
            onAddToPlaylist = { track ->
                if (appPort.canAddToPlaylist(track)) {
                    { appPort.openPlaylistTargetPicker(track) }
                } else {
                    null
                }
            },
            onOpenMediaItem = appPort::openMediaItem,
            onOpenPlaylist = appPort::openPlaylist,
            onOpenVideo = appPort::openVideo,
            onOpenProviderSettings = appPort::openProviderSettings,
            pendingTrackId = pendingTrackId,
        ),
        onOpenRecognition = onOpenRecognition,
        allProvidersDisabled = appPort.allProvidersDisabled,
        recoveryNotice = appPort.recoveryNotice,
    )
}
