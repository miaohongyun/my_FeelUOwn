package org.feeluown.mobile

import kotlinx.coroutines.flow.StateFlow

/**
 * App-shell capabilities that Search needs from sibling features.
 *
 * Shared app-shell adapters compose these capabilities from narrow feature owners so Search itself
 * never depends on the compatibility controller or platform-specific forwarding objects.
 */
interface SearchAppPort {
    val providers: List<ProviderInfo>
    val downloadStates: Map<String, DownloadState>

    /**
     * 用户是否明确关闭了全部音源（K6.2.3）。
     *
     * 只来自设置里的启用集合，与网络错误、搜索无结果、Provider 故障无关。
     */
    val allProvidersDisabled: Boolean

    /** 设置损坏恢复提示（K6.2.3）；无提示时为 null。 */
    val recoveryNotice: String?

    /** 打开音源管理设置（全部音源关闭空状态的恢复入口，K6.2.3）。 */
    fun openProviderSettings()

    fun closeSearch()

    fun playResult(index: Int)

    /** K6.14：播放统一曲库卡片解析出的真实来源曲目。 */
    fun playUnifiedTrack(track: MusicTrack)

    /**
     * K6.15：以统一曲库结果中的全部可播放曲目建立播放队列，从 [index] 开始播放。
     *
     * 默认实现退化为单曲播放，保证旧调用方与测试端口兼容。
     */
    fun playUnifiedTracks(tracks: List<MusicTrack>, index: Int, query: String) {
        if (index in tracks.indices) playUnifiedTrack(tracks[index])
    }

    fun addToUpNext(track: MusicTrack)

    fun download(track: MusicTrack)

    /** 用户主动选择下载音质（更多选项入口）。 */
    fun chooseDownloadQuality(track: MusicTrack)

    fun deleteDownload(track: MusicTrack)

    fun openArtist(track: MusicTrack)

    fun openAlbum(track: MusicTrack)

    fun openTrackDetail(track: MusicTrack)

    fun canAddToPlaylist(track: MusicTrack): Boolean

    fun openPlaylistTargetPicker(track: MusicTrack)

    fun openMediaItem(item: ProviderMediaItem)

    fun openPlaylist(playlist: ProviderPlaylist)

    fun openVideo(video: ProviderVideo)
}

data class RecognitionDetailLoadState(
    val loadingTrackId: String? = null,
    val errorMessage: String? = null,
)

/** App-shell capabilities that Recognition needs outside its feature owner. */
interface RecognitionAppPort {
    val detailLoadState: StateFlow<RecognitionDetailLoadState>

    fun canOpenNeteaseDetail(song: RecognizedSong): Boolean

    suspend fun openNeteaseDetail(song: RecognizedSong)

    fun clearDetailLoadError()
}
