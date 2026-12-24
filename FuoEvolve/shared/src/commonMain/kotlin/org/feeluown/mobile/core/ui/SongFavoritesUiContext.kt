package org.feeluown.mobile

import androidx.compose.runtime.staticCompositionLocalOf
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * K6.22-K：歌曲收藏的跨界面 UI 契约。
 *
 * 将 suspend 仓储封装为可组合期订阅的状态与一次性操作，避免 UI 直接持有协程调度细节；
 * 收藏身份统一由 [LibraryTrackIdentityResolver] 推导，不向界面暴露内部 Provider/API 字段。
 */
interface SongFavoritesUiPort {
    /** 当前已收藏歌曲的统一录音键集合，供收藏按钮即时显示状态。 */
    val favoriteKeys: StateFlow<Set<String>>

    /** 从持久化仓储重新读取收藏集合，用于进入界面或进程恢复后同步。 */
    suspend fun refresh()

    /** 按统一身份切换收藏，返回真实落盘结果。 */
    suspend fun toggle(track: MusicTrack, isPreview: Boolean = false): SongFavoriteOperationResult

    /** 按统一录音键取消收藏。 */
    suspend fun unfavorite(recordingKey: String): SongFavoriteOperationResult

    /** 读取收藏快照，供收藏列表展示。 */
    suspend fun records(): List<FavoriteSongRecord>

    fun isFavorite(track: MusicTrack, isPreview: Boolean = false): Boolean =
        LibraryTrackIdentityResolver.ofTrack(track, isPreview).recordingKey in favoriteKeys.value
}

/** 真实平台实现：每次变更后从仓储回读，保证状态与真实持久化一致，绝不乐观伪造成功。 */
class DefaultSongFavoritesUiPort(
    private val repository: SongFavoritesRepository,
) : SongFavoritesUiPort {
    private val _favoriteKeys = MutableStateFlow<Set<String>>(emptySet())
    override val favoriteKeys: StateFlow<Set<String>> = _favoriteKeys.asStateFlow()

    override suspend fun refresh() {
        _favoriteKeys.value = repository.list().mapTo(LinkedHashSet()) { it.recordingKey }
    }

    override suspend fun toggle(track: MusicTrack, isPreview: Boolean): SongFavoriteOperationResult {
        val result = repository.toggle(track, isPreview)
        refresh()
        return result
    }

    override suspend fun unfavorite(recordingKey: String): SongFavoriteOperationResult {
        val result = repository.unfavorite(recordingKey)
        refresh()
        return result
    }

    override suspend fun records(): List<FavoriteSongRecord> = repository.list()
}

/** 尚未接入歌曲收藏的平台使用空实现，界面不显示伪造的收藏成功态。 */
object NoOpSongFavoritesUiPort : SongFavoritesUiPort {
    private val emptyKeys = MutableStateFlow<Set<String>>(emptySet())
    override val favoriteKeys: StateFlow<Set<String>> = emptyKeys.asStateFlow()
    override suspend fun refresh() = Unit
    override suspend fun toggle(track: MusicTrack, isPreview: Boolean) =
        SongFavoriteOperationResult(false, "当前平台不支持歌曲收藏")
    override suspend fun unfavorite(recordingKey: String) =
        SongFavoriteOperationResult(false, "当前平台不支持歌曲收藏")
    override suspend fun records(): List<FavoriteSongRecord> = emptyList()
}

/** 跨界面共享的歌曲收藏 UI 契约；由 AppShell 提供平台真实实现。 */
val LocalSongFavoritesUiPort = staticCompositionLocalOf<SongFavoritesUiPort> { NoOpSongFavoritesUiPort }
