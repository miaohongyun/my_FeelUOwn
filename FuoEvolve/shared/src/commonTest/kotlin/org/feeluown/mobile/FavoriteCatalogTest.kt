package org.feeluown.mobile

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** K6.16-C：收藏资源类型与首页收藏统一查询契约测试。 */
class FavoriteCatalogTest {
    private fun playlist(
        id: String,
        title: String,
        favorite: Boolean,
        tracks: Int = 0,
    ) = LocalPlaylist(
        id = id,
        fileName = "$id.fuo",
        title = title,
        tracks = (0 until tracks).map { LocalPlaylistTrack("providerA:s$it", "providerA", "s$it") },
        isFavorite = favorite,
    )

    @Test
    fun favoriteLocalPlaylistAppearsInFavoriteQuery() {
        val entries = FavoriteCatalog.localPlaylistFavorites(
            listOf(playlist("p1", "我喜欢的", true), playlist("p2", "普通歌单", false)),
        )
        assertEquals(1, entries.size)
        assertEquals("p1", entries.single().id)
        assertEquals("我喜欢的", entries.single().title)
        assertEquals(FavoriteResourceType.LocalPlaylist, entries.single().type)
        assertTrue(entries.single().subtitle.orEmpty().startsWith("本地"))
    }

    @Test
    fun unfavoriteRemovesEntryImmediately() {
        val before = FavoriteCatalog.localPlaylistFavorites(listOf(playlist("p1", "我喜欢的", true)))
        val after = FavoriteCatalog.localPlaylistFavorites(listOf(playlist("p1", "我喜欢的", false)))
        assertEquals(1, before.size)
        assertTrue(after.isEmpty())
    }

    @Test
    fun renameKeepsStableFavoriteReference() {
        val before = FavoriteCatalog.localPlaylistFavorites(listOf(playlist("p1", "原名", true)))
        val after = FavoriteCatalog.localPlaylistFavorites(listOf(playlist("p1", "改名后", true)))
        assertEquals(before.single().id, after.single().id)
        assertEquals("改名后", after.single().title)
    }

    @Test
    fun deletedPlaylistDisappearsFromFavorites() {
        val playlists = listOf(playlist("p1", "歌单一", true), playlist("p2", "歌单二", true))
        val after = FavoriteCatalog.localPlaylistFavorites(playlists.filterNot { it.id == "p1" })
        assertEquals(listOf("p2"), after.map { it.id })
    }

    @Test
    fun duplicatePlaylistIdsAreNotDuplicated() {
        val entries = FavoriteCatalog.localPlaylistFavorites(
            listOf(playlist("p1", "同名", true), playlist("p1", "同名", true)),
        )
        assertEquals(1, entries.size)
    }

    @Test
    fun songAndPlaylistFavoritesUseDistinctTypesAndKeys() {
        val song = FavoriteEntry(FavoriteResourceType.Song, "p1", "晴天")
        val playlist = FavoriteEntry(FavoriteResourceType.Playlist, "p1", "晴天")
        val localPlaylist = FavoriteEntry(FavoriteResourceType.LocalPlaylist, "p1", "晴天")
        assertEquals(3, setOf(FavoriteCatalog.keyOf(song.type, song.id), FavoriteCatalog.keyOf(playlist.type, playlist.id), FavoriteCatalog.keyOf(localPlaylist.type, localPlaylist.id)).size)
        val grouped = FavoriteCatalog.groupByType(listOf(song, playlist, localPlaylist))
        assertEquals(1, grouped[FavoriteResourceType.Song]?.size)
        assertEquals(1, grouped[FavoriteResourceType.Playlist]?.size)
        assertEquals(1, grouped[FavoriteResourceType.LocalPlaylist]?.size)
    }

    @Test
    fun providerFavoriteAndLocalFavoriteStayInSeparateGroups() {
        val provider = FavoriteEntry(FavoriteResourceType.Playlist, "netease:123", "每日推荐")
        val local = FavoriteCatalog.localPlaylistFavorites(listOf(playlist("local-1", "本地精选", true))).single()
        val grouped = FavoriteCatalog.groupByType(listOf(provider, local))
        assertEquals(listOf("netease:123"), grouped[FavoriteResourceType.Playlist]?.map { it.id })
        assertEquals(listOf("local-1"), grouped[FavoriteResourceType.LocalPlaylist]?.map { it.id })
        assertFalse(grouped[FavoriteResourceType.Song]?.isNotEmpty() == true)
    }
}
