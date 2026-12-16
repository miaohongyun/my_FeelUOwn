package org.feeluown.mobile

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.IntOffset
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
internal fun AppGlobalOverlays(uiGraph: AppUiGraph) {
    val playback = uiGraph.playback
    val layoutInfo = LocalAppLayoutInfo.current
    val overlaySpatialSpec = FuoMotion.defaultSpatialSpec<IntOffset>()
    val overlayEffectsSpec = FuoMotion.fastEffectsSpec<Float>()

    PlatformBackHandler(
        enabled = playback.isFullPlayerOpen && !playback.navigation.isQueueOpen,
        onBack = playback.navigation::closeFullPlayer,
    )

    AnimatedVisibility(
        visible = playback.isFullPlayerOpen,
        modifier = Modifier.fillMaxSize(),
        enter = slideInVertically(animationSpec = overlaySpatialSpec) { it / 2 } +
            fadeIn(animationSpec = overlayEffectsSpec),
        exit = slideOutVertically(animationSpec = overlaySpatialSpec) { it / 2 } +
            fadeOut(animationSpec = overlayEffectsSpec),
    ) {
        // Full player keeps a regular overlay transition. Its layout follows usable pane space
        // instead of raw device orientation, while the rest of the app keeps physical orientation.
        CompositionLocalProvider(
            LocalAppLayoutInfo provides layoutInfo.copy(isLandscape = layoutInfo.useFullPlayerTwoPane),
        ) {
            Box(Modifier.fillMaxSize()) {
                RuntimeFullPlayer()
            }
        }
    }
    LocalMetadataDialog()
    PlaylistTargetFeatureDialog(
        actions = playback.playlists,
        localPlaylist = uiGraph.localPlaylist,
    )
    TrackArtistTargetFeatureDialog(playback.providerTrackActions)
    DownloadQualityDialog(uiGraph.downloadQuality)
    SharedResourceProviderPromptDialog(uiGraph.sharedResources)
}

/**
 * 分享链接指向用户已关闭音源时的确认弹窗（K6.2.3）。
 *
 * 只提供「临时打开一次」与「取消」：不提供「永久启用」，
 * 用户同意后也不会修改音源设置。
 */
@Composable
private fun SharedResourceProviderPromptDialog(port: SharedResourceActionPort) {
    val prompt by port.providerPrompt.collectAsStateWithLifecycle()
    val current = prompt ?: return
    AlertDialog(
        onDismissRequest = port::declineProviderPrompt,
        title = { Text("音源已关闭") },
        text = { Text(current.message) },
        confirmButton = {
            TextButton(onClick = port::confirmTemporaryUse) {
                Text("临时打开")
            }
        },
        dismissButton = {
            TextButton(onClick = port::declineProviderPrompt) {
                Text("取消")
            }
        },
    )
}
