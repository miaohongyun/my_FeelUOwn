package org.feeluown.mobile

import android.content.ContentUris
import android.content.Context
import android.os.Build
import android.provider.MediaStore

/**
 * K6.17-A1：MediaStore 音频查询的明确结果。
 *
 * 严格区分四种情况，避免把"权限被拒"或"查询返回 null"误当成"用户没有歌曲"：
 * - [Rows]：查询成功，rows 可能为空（正常空 Cursor，允许保存空索引）；
 * - [AccessDenied]：query 阶段或 Cursor 遍历阶段抛出 SecurityException；
 * - [QueryReturnedNull]：ContentResolver.query 返回 null（非异常，但不可当成空结果写库）。
 */
internal sealed interface MediaStoreAudioQueryOutcome {
    data class Rows(val rows: List<IndexedAudioRow>) : MediaStoreAudioQueryOutcome
    data object AccessDenied : MediaStoreAudioQueryOutcome
    data object QueryReturnedNull : MediaStoreAudioQueryOutcome
}

/**
 * K6.17-A2：MediaStore 音频查询的可注入端口。
 *
 * 生产由 [AndroidMediaStoreAudioQueryPort] 实现；JVM 单元测试注入假实现，
 * 从而在不依赖真机的情况下覆盖生产调用链的异常传播与数据库写入边界。
 */
internal interface MediaStoreAudioQueryPort {
    fun queryAudioRows(): MediaStoreAudioQueryOutcome
}

/** 与 Android Uri 解耦的音频行数据，便于 JVM 单元测试构造。 */
internal data class IndexedAudioRow(
    val uri: String,
    val title: String,
    val artist: String,
    val album: String,
    val albumId: Long,
    val durationMs: Long,
    val displayName: String,
    val relativePath: String,
    val filePath: String,
    val directory: LocalMusicDirectory,
    val mediaId: Long,
    val dateAdded: Long,
    val dateModified: Long,
)

/**
 * K6.17-A1：MediaStore 查询与 Cursor 遍历阶段 SecurityException 的纯转换执行器。
 *
 * 把"查询抛异常 / 查询返回 null / 遍历抛异常 / 正常结果"四类判定集中到可注入的纯逻辑，
 * 生产 [AndroidMediaStoreAudioQueryPort] 与 JVM 单元测试共用，确保异常传播行为被真实覆盖。
 */
internal class MediaStoreAudioQueryExecutor<C>(
    private val executeQuery: () -> C?,
    private val parseRows: (C) -> List<IndexedAudioRow>,
) {
    fun run(): MediaStoreAudioQueryOutcome {
        val cursor = try {
            executeQuery()
        } catch (_: SecurityException) {
            return MediaStoreAudioQueryOutcome.AccessDenied
        } ?: return MediaStoreAudioQueryOutcome.QueryReturnedNull
        return try {
            MediaStoreAudioQueryOutcome.Rows(parseRows(cursor))
        } catch (_: SecurityException) {
            MediaStoreAudioQueryOutcome.AccessDenied
        }
    }
}

/**
 * 生产 MediaStore 音频查询适配器。
 *
 * K6.17-A1 修复：不再在方法内部把 SecurityException 吞成 null；
 * query 阶段与 Cursor 遍历阶段的安全异常均转换为 [MediaStoreAudioQueryOutcome.AccessDenied]
 * 向上传播，由编排层保留既有本地索引。
 */
internal class AndroidMediaStoreAudioQueryPort(
    private val context: Context,
) : MediaStoreAudioQueryPort {
    override fun queryAudioRows(): MediaStoreAudioQueryOutcome {
        val collection = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        val projection = mutableListOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.TITLE,
            MediaStore.Audio.Media.ARTIST,
            MediaStore.Audio.Media.ALBUM,
            MediaStore.Audio.Media.ALBUM_ID,
            MediaStore.Audio.Media.DURATION,
            MediaStore.Audio.Media.DISPLAY_NAME,
            MediaStore.Audio.Media.DATE_ADDED,
            MediaStore.Audio.Media.DATE_MODIFIED,
        ).apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                add(MediaStore.Audio.Media.RELATIVE_PATH)
            } else {
                @Suppress("DEPRECATION")
                add(MediaStore.Audio.Media.DATA)
            }
        }.toTypedArray()
        val selection = "${MediaStore.Audio.Media.IS_MUSIC} != 0"
        val sortOrder = "${MediaStore.Audio.Media.DATE_ADDED} DESC"
        return MediaStoreAudioQueryExecutor<android.database.Cursor>(
            executeQuery = { context.contentResolver.query(collection, projection, selection, null, sortOrder) },
            parseRows = { cursor -> cursor.use { parseRows(it, collection) } },
        ).run()
    }

    private fun parseRows(
        cursor: android.database.Cursor,
        collection: android.net.Uri,
    ): List<IndexedAudioRow> {
        val rows = mutableListOf<IndexedAudioRow>()
        val idColumn = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
        val titleColumn = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
        val artistColumn = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
        val albumColumn = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM)
        val albumIdColumn = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM_ID)
        val durationColumn = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
        val displayNameColumn = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME)
        val dateAddedColumn = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DATE_ADDED)
        val dateModifiedColumn = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DATE_MODIFIED)
        val relativePathColumn = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            cursor.getColumnIndex(MediaStore.Audio.Media.RELATIVE_PATH)
        } else -1
        val dataColumn = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            @Suppress("DEPRECATION")
            cursor.getColumnIndex(MediaStore.Audio.Media.DATA)
        } else -1
        while (cursor.moveToNext()) {
            val relativePath = if (relativePathColumn >= 0) cursor.getString(relativePathColumn).orEmpty() else ""
            val filePath = if (dataColumn >= 0) cursor.getString(dataColumn).orEmpty() else ""
            val directory = indexedDirectoryInfo(relativePath, filePath)
            val mediaId = cursor.getLong(idColumn)
            rows += IndexedAudioRow(
                uri = ContentUris.withAppendedId(collection, mediaId).toString(),
                title = cursor.getString(titleColumn).orEmpty(),
                artist = cursor.getString(artistColumn).orEmpty(),
                album = cursor.getString(albumColumn).orEmpty(),
                albumId = cursor.getLong(albumIdColumn),
                durationMs = cursor.getLong(durationColumn),
                displayName = cursor.getString(displayNameColumn).orEmpty(),
                relativePath = relativePath,
                filePath = filePath,
                directory = directory,
                mediaId = mediaId,
                dateAdded = cursor.getLong(dateAddedColumn),
                dateModified = cursor.getLong(dateModifiedColumn),
            )
        }
        return rows
    }
}
