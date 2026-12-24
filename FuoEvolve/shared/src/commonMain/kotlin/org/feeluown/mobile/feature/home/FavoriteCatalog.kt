package org.feeluown.mobile

/**
 * K6.16-C：收藏资源类型与统一查询契约。
 *
 * 歌曲、在线歌单、本地歌单分属不同 ID 空间，必须以类型区分，
 * 避免把歌单收藏误认为歌曲收藏，也不重复创建收藏记录。
 */
enum class FavoriteResourceType {
    Song,
    Playlist,
    LocalPlaylist,
}

/** 收藏条目：type + id 构成唯一键，title 仅用于展示，不作为身份依据。 */
data class FavoriteEntry(
    val type: FavoriteResourceType,
    val id: String,
    val title: String,
    val subtitle: String? = null,
)

object FavoriteCatalog {
    /** 本地歌单收藏直接引用歌单稳定 ID，重命名不改引用，删除后自动从结果消失。 */
    fun localPlaylistFavorites(playlists: List<LocalPlaylist>): List<FavoriteEntry> =
        playlists
            .filter { it.isFavorite }
            .distinctBy { it.id }
            .map { playlist ->
                FavoriteEntry(
                    type = FavoriteResourceType.LocalPlaylist,
                    id = playlist.id,
                    title = playlist.title,
                    subtitle = "本地 · ${playlist.tracks.size} 首",
                )
            }

    /** K6.22-B：歌曲收藏按统一录音键映射为收藏条目，不展示内部 Provider/API 字段。 */
    fun songFavorites(records: List<FavoriteSongRecord>): List<FavoriteEntry> =
        records
            .distinctBy { it.recordingKey }
            .map { record ->
                FavoriteEntry(
                    type = FavoriteResourceType.Song,
                    id = record.recordingKey,
                    title = record.title.ifBlank { "未知歌曲" },
                    subtitle = record.artists.takeIf { it.isNotBlank() },
                )
            }

    /** 按资源类型分组，供首页收藏区域分区展示，禁止跨类型合并。 */
    fun groupByType(entries: List<FavoriteEntry>): Map<FavoriteResourceType, List<FavoriteEntry>> =
        entries.groupBy { it.type }

    /** 唯一收藏键，避免重复写入或重复展示。 */
    fun keyOf(type: FavoriteResourceType, id: String): String = "$type:$id"
}
