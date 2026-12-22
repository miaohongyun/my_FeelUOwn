package org.feeluown.mobile

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase

/**
 * K6.17-A2：本地音乐索引的 SQLite 读写端口。
 *
 * 生产由 [SQLiteDatabase.asIndexedLocalMusicStore] 适配；JVM 单元测试由 sqlite-jdbc 适配，
 * 两处执行同一份 [LocalMusicIndexSyncCoordinator] 编排逻辑，真正覆盖数据库写入边界。
 */
internal interface IndexedLocalMusicStore {
    fun readIndexedTracks(settings: LocalMusicScanSettings): List<MusicTrack>
    fun readStoredSignatures(): Map<Long, StoredIndexedSignature>
    fun indexMeta(key: String): String?
    fun putIndexMeta(key: String, value: String)
    fun existingMediaIds(): List<Long>
    fun deleteTrack(mediaId: Long)
    fun replaceTrack(record: IndexedTrackRecord)
    fun clearDirectories()
    fun replaceDirectory(directory: LocalMusicDirectory)
    fun inTransaction(block: () -> Unit)
}

/** 将 Android SQLiteDatabase 适配为索引读写端口。 */
internal fun SQLiteDatabase.asIndexedLocalMusicStore(): IndexedLocalMusicStore =
    object : IndexedLocalMusicStore {
        override fun readIndexedTracks(settings: LocalMusicScanSettings): List<MusicTrack> =
            this@asIndexedLocalMusicStore.readIndexedTracks(settings)

        override fun readStoredSignatures(): Map<Long, StoredIndexedSignature> =
            this@asIndexedLocalMusicStore.readStoredSignatures()

        override fun indexMeta(key: String): String? =
            this@asIndexedLocalMusicStore.indexMeta(key)

        override fun putIndexMeta(key: String, value: String) =
            this@asIndexedLocalMusicStore.putIndexMeta(key, value)

        override fun existingMediaIds(): List<Long> {
            val ids = mutableListOf<Long>()
            rawQuery("SELECT media_id FROM tracks", null).use { cursor ->
                while (cursor.moveToNext()) ids += cursor.getLong(0)
            }
            return ids
        }

        override fun deleteTrack(mediaId: Long) {
            delete("tracks", "media_id = ?", arrayOf(mediaId.toString()))
        }

        override fun replaceTrack(record: IndexedTrackRecord) {
            replace("tracks", null, record.toContentValues())
        }

        override fun clearDirectories() {
            delete("directories", null, null)
        }

        override fun replaceDirectory(directory: LocalMusicDirectory) {
            replace(
                "directories",
                null,
                ContentValues().apply {
                    put("id", directory.id)
                    put("name", directory.name)
                    put("cover_url", directory.coverUrl)
                },
            )
        }

        override fun inTransaction(block: () -> Unit) {
            beginTransaction()
            try {
                block()
                setTransactionSuccessful()
            } finally {
                endTransaction()
            }
        }
    }
