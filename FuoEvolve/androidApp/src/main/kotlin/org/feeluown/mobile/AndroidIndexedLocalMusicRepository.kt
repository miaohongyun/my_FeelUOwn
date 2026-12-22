package org.feeluown.mobile

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.io.File
import java.util.Locale

/**
 * Incremental MediaStore index used by the Android local library.
 *
 * The legacy repository is retained for media observation and write operations (metadata / lyrics)
 * so this migration changes indexing only. Track rows are upserted when MediaStore's modification
 * timestamp or the associated offline asset identity changes; missing media ids are removed.
 */
internal class AndroidIndexedLocalMusicRepository(
    context: Context,
    private val assetStore: AndroidOfflineAssetStore,
    private val audioQueryPort: MediaStoreAudioQueryPort = AndroidMediaStoreAudioQueryPort(context.applicationContext),
) : LocalMusicRepository {
    private val appContext = context.applicationContext
    private val legacy = AndroidLocalMusicRepository(appContext)
    private val database = IndexedLocalMusicDatabase(appContext)
    private val store by lazy { database.writableDatabase.asIndexedLocalMusicStore() }
    private val coordinator = LocalMusicIndexSyncCoordinator(
        audioQuery = audioQueryPort,
        store = { store },
        scanSettings = { scanSettings },
        coverQuery = { queryImageCovers() },
        lyricsQuery = { queryLyrics() },
        appLyricsQuery = { queryAppLyrics() },
        metadataOverridesQuery = { metadataOverrides() },
        metadataOverridesSink = { legacy.saveMetadataOverridesForScan(it) },
        assetsByUri = { assetStore.all().associateBy { asset -> asset.localUri } },
        inspect = { row, baseTrack, isActive ->
            AndroidLocalAudioInspector.inspect(
                context = appContext,
                uri = Uri.parse(row.uri),
                track = baseTrack,
                fileName = row.displayName,
                isActive = isActive,
            )
        },
        coverUriOf = ::indexedLocalCoverUri,
        logWarning = { message -> AppLogger.w(TAG, message) },
    )

    @Volatile
    private var scanSettings = LocalMusicScanSettings()

    override val directoryPolicy = LocalMusicDirectoryPolicy(
        defaultIncludedDirectoryIds = setOf(INDEX_MUSIC_ROOT_DIRECTORY_ID),
        includeUnspecifiedDirectoriesByDefault = false,
    )
    override val mediaChangeEvents: Flow<Unit> = legacy.mediaChangeEvents

    override suspend fun updateScanSettings(settings: LocalMusicScanSettings) {
        scanSettings = settings
        legacy.updateScanSettings(settings)
    }

    override suspend fun isDatabaseReady(): Boolean = withContext(Dispatchers.IO) {
        database.readableDatabase.indexMeta(INDEX_KEY_INITIALIZED) == "1"
    }

    override suspend fun isDatabaseStale(): Boolean = withContext(Dispatchers.IO) {
        coordinator.isDatabaseStale()
    }

    override suspend fun directories(): List<LocalMusicDirectory> = withContext(Dispatchers.IO) {
        database.readableDatabase.readDirectories()
    }

    override suspend fun tracks(): List<MusicTrack> = withContext(Dispatchers.IO) {
        database.readableDatabase.readIndexedTracks(scanSettings)
    }

    override suspend fun refreshDatabase(): List<MusicTrack> = withContext(Dispatchers.IO) {
        coordinator.refreshDatabase(isActive = { isActive })
    }

    override suspend fun search(keyword: String): List<MusicTrack> = withContext(Dispatchers.IO) {
        val normalized = keyword.trim()
        if (normalized.isEmpty()) emptyList()
        else database.readableDatabase.readIndexedTracks(scanSettings, normalized)
    }

    override suspend fun updateMetadata(track: MusicTrack, metadata: LocalTrackMetadata) {
        legacy.updateMetadata(track, metadata)
        val localUri = track.localUri ?: return
        val nextMetadata = metadata.copy(
            title = metadata.title.ifBlank { track.title },
            quality = metadata.quality ?: track.quality,
            sha256 = metadata.sha256 ?: track.sha256,
            fileSizeBytes = metadata.fileSizeBytes ?: track.fileSizeBytes,
        )
        database.writableDatabase.updateIndexedMetadata(
            localUri = localUri,
            metadata = nextMetadata,
        )
    }

    override suspend fun saveLyrics(track: MusicTrack, lyrics: String) {
        legacy.saveLyrics(track, lyrics)
        val localUri = track.localUri ?: return
        val text = lyrics.takeIf { it.isNotBlank() } ?: return
        database.writableDatabase.updateIndexedLyrics(localUri, text)
    }

    private fun queryImageCovers(): Map<String, String> {
        val collection = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val projection = mutableListOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DISPLAY_NAME,
        ).apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) add(MediaStore.Images.Media.RELATIVE_PATH)
            else {
                @Suppress("DEPRECATION")
                add(MediaStore.Images.Media.DATA)
            }
        }.toTypedArray()
        val rows = mutableListOf<IndexedImageRow>()
        try {
            appContext.contentResolver.query(collection, projection, null, null, null)
        } catch (_: SecurityException) {
            null
        }?.use { cursor ->
            val idColumn = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
            val nameColumn = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME)
            val relativePathColumn = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                cursor.getColumnIndex(MediaStore.Images.Media.RELATIVE_PATH)
            } else -1
            val dataColumn = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                @Suppress("DEPRECATION")
                cursor.getColumnIndex(MediaStore.Images.Media.DATA)
            } else -1
            while (cursor.moveToNext()) {
                val relativePath = if (relativePathColumn >= 0) cursor.getString(relativePathColumn).orEmpty() else ""
                val filePath = if (dataColumn >= 0) cursor.getString(dataColumn).orEmpty() else ""
                val directory = indexedDirectoryInfo(relativePath, filePath)
                rows += IndexedImageRow(
                    directoryId = directory.id,
                    displayName = cursor.getString(nameColumn).orEmpty(),
                    uri = ContentUris.withAppendedId(collection, cursor.getLong(idColumn)),
                )
            }
        }
        return rows
            .sortedWith(compareBy<IndexedImageRow> { it.directoryId }.thenBy { it.displayName.lowercase(Locale.ROOT) })
            .distinctBy { it.directoryId }
            .associate { it.directoryId to it.uri.toString() }
    }

    private fun queryLyrics(): Map<String, String> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return emptyMap()
        val collection = MediaStore.Files.getContentUri("external")
        val projection = arrayOf(
            MediaStore.Files.FileColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.RELATIVE_PATH,
        )
        val result = linkedMapOf<String, String>()
        try {
            appContext.contentResolver.query(
                collection,
                projection,
                "${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ?",
                arrayOf("%.lrc"),
                null,
            )
        } catch (_: SecurityException) {
            null
        }?.use { cursor ->
            val idColumn = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns._ID)
            val nameColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
            val pathColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.RELATIVE_PATH)
            while (cursor.moveToNext()) {
                val displayName = cursor.getString(nameColumn).orEmpty()
                if (!displayName.endsWith(".lrc", ignoreCase = true)) continue
                val key = indexedLyricKey(cursor.getString(pathColumn).orEmpty(), displayName) ?: continue
                val uri = ContentUris.withAppendedId(collection, cursor.getLong(idColumn))
                val text = runCatching {
                    appContext.contentResolver.openInputStream(uri)
                        ?.bufferedReader(Charsets.UTF_8)
                        ?.use { it.readText() }
                }.getOrNull()?.takeIf { it.isNotBlank() } ?: continue
                result[key] = text
            }
        }
        return result
    }

    private fun queryAppLyrics(): Map<String, String> {
        val directory = File(appContext.filesDir, INDEX_LYRICS_FOLDER)
        if (!directory.isDirectory) return emptyMap()
        return buildMap {
            directory.listFiles { file -> file.isFile && file.name.endsWith(".lrc", ignoreCase = true) }
                ?.forEach { file ->
                    val key = indexedLyricBaseName(file.name)?.lowercase(Locale.ROOT) ?: return@forEach
                    val text = runCatching { file.readText() }.getOrNull()?.takeIf { it.isNotBlank() } ?: return@forEach
                    put(key, text)
                }
        }
    }

    private fun metadataOverrides(): Map<String, LocalTrackMetadata> {
        val file = File(appContext.filesDir, INDEX_METADATA_OVERRIDE_FILE)
        if (!file.isFile) return emptyMap()
        return runCatching {
            val array = JSONArray(file.readText())
            buildMap {
                for (index in 0 until array.length()) {
                    val item = array.getJSONObject(index)
                    val uri = item.optString("uri").takeIf { it.isNotBlank() } ?: continue
                    put(
                        uri,
                        LocalTrackMetadata(
                            title = item.optString("title"),
                            artists = item.optString("artists"),
                            album = item.optString("album"),
                            quality = LocalTrackMetadataCodec.decodeQuality(
                                item.optString("quality").takeIf { it.isNotBlank() },
                            ),
                            sha256 = item.optString("sha256").takeIf { it.isNotBlank() },
                            fileSizeBytes = LocalTrackMetadataCodec.decodeFileSize(
                                item.optString("fileSizeBytes").takeIf { it.isNotBlank() },
                            ),
                        ),
                    )
                }
            }
        }.getOrDefault(emptyMap())
    }
}

private class IndexedLocalMusicDatabase(context: Context) :
    SQLiteOpenHelper(context, INDEX_DATABASE_NAME, null, INDEX_DATABASE_VERSION) {
    override fun onCreate(db: SQLiteDatabase) {
        LocalMusicMigration.ensureSchema(db.asLocalMusicMigrationPort(), IndexedLocalMusicSchema)
    }

    /**
     * K6.16-B1：旧版本升级改为逐列安全补齐，禁止 DROP 表或清空用户本地索引。
     * SQLiteOpenHelper 已把 onUpgrade 包在事务内，任一步失败会整体回滚并保留旧数据。
     */
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (newVersion <= oldVersion) return
        LocalMusicMigration.ensureSchema(db.asLocalMusicMigrationPort(), IndexedLocalMusicSchema)
    }
}

private data class IndexedImageRow(
    val directoryId: String,
    val displayName: String,
    val uri: Uri,
)

internal data class IndexedTrackRecord(
    val track: MusicTrack,
    val directory: LocalMusicDirectory,
    val mediaId: Long,
    val dateAdded: Long,
    val dateModified: Long,
    val assetId: String?,
)

internal data class StoredIndexedSignature(
    val dateModified: Long,
    val localUri: String,
    val assetId: String?,
    val sha256: String?,
    val lyrics: String?,
)

internal fun IndexedAudioRow.toTrack(
    asset: OfflineAsset?,
    metadataOverride: LocalTrackMetadata?,
    lyrics: String?,
    coverUriOf: (String, Long) -> String,
): MusicTrack {
    val legacyDownloaded = directory.id == INDEX_FEELUOWN_DIRECTORY_ID
    val sourceType = if (asset != null || legacyDownloaded) TrackSourceType.Downloaded else TrackSourceType.LocalMediaStore
    val uriString = uri
    return MusicTrack(
        id = asset?.providerTrackId ?: if (sourceType == TrackSourceType.Downloaded) "downloaded:$uriString" else "local:$uriString",
        title = metadataOverride?.title ?: asset?.title ?: this.title,
        artists = metadataOverride?.artists ?: asset?.artists ?: artist,
        album = metadataOverride?.album ?: asset?.album ?: this.album,
        source = asset?.source ?: "local",
        sourceType = sourceType,
        coverUrl = coverUriOf(uri, albumId),
        durationMs = (asset?.durationMs ?: durationMs).takeIf { it > 0 },
        localUri = uriString,
        localDirectoryId = directory.id,
        lyrics = lyrics,
        providerId = asset?.providerId,
        providerName = asset?.providerName,
        quality = metadataOverride?.quality,
        sha256 = metadataOverride?.sha256,
        fileSizeBytes = metadataOverride?.fileSizeBytes,
    )
}

internal fun IndexedAudioRow.toRecord(
    baseTrack: MusicTrack,
    directory: LocalMusicDirectory,
    mediaId: Long,
    dateAdded: Long,
    dateModified: Long,
    assetId: String?,
): IndexedTrackRecord = IndexedTrackRecord(
    track = baseTrack,
    directory = directory,
    mediaId = mediaId,
    dateAdded = dateAdded,
    dateModified = dateModified,
    assetId = assetId,
)

internal fun SQLiteDatabase.readStoredSignatures(): Map<Long, StoredIndexedSignature> {
        val result = linkedMapOf<Long, StoredIndexedSignature>()
        rawQuery("SELECT media_id, date_modified, local_uri, asset_id, sha256, lyrics FROM tracks", null).use { cursor ->
            while (cursor.moveToNext()) {
                result[cursor.getLong(0)] = StoredIndexedSignature(
                    dateModified = cursor.getLong(1),
                    localUri = cursor.getString(2).orEmpty(),
                    assetId = cursor.getString(3)?.takeIf { it.isNotBlank() },
                    sha256 = cursor.getString(4)?.takeIf { it.isNotBlank() },
                    lyrics = cursor.getString(5)?.takeIf { it.isNotBlank() },
                )
            }
        }
        return result
    }

private fun SQLiteDatabase.readDirectories(): List<LocalMusicDirectory> {
    val counts = linkedMapOf<String, Int>()
    rawQuery("SELECT directory_id, COUNT(*) FROM tracks GROUP BY directory_id", null).use { cursor ->
        while (cursor.moveToNext()) counts[cursor.getString(0).orEmpty()] = cursor.getInt(1)
    }
    val result = mutableListOf<LocalMusicDirectory>()
    rawQuery("SELECT id, name, cover_url FROM directories ORDER BY name COLLATE NOCASE", null).use { cursor ->
        while (cursor.moveToNext()) {
            val id = cursor.getString(0).orEmpty()
            result += LocalMusicDirectory(
                id = id,
                name = cursor.getString(1).orEmpty(),
                trackCount = counts[id] ?: 0,
                coverUrl = cursor.getString(2)?.takeIf { it.isNotBlank() },
            )
        }
    }
    return result
}

internal fun SQLiteDatabase.readIndexedTracks(
    settings: LocalMusicScanSettings,
    keyword: String? = null,
): List<MusicTrack> {
    val where = mutableListOf<String>()
    val args = mutableListOf<String>()
    if (settings.minDurationSeconds > 0) {
        where += "duration_ms >= ?"
        args += (settings.minDurationSeconds * 1000L).toString()
    }
    keyword?.takeIf { it.isNotBlank() }?.let { value ->
        where += "(title LIKE ? COLLATE NOCASE OR artists LIKE ? COLLATE NOCASE OR album LIKE ? COLLATE NOCASE)"
        val pattern = "%$value%"
        repeat(3) { args += pattern }
    }
    val selection = where.takeIf { it.isNotEmpty() }?.joinToString(" AND ")?.let { "WHERE $it" }.orEmpty()
    val result = mutableListOf<MusicTrack>()
    rawQuery(
        """
        SELECT id, title, artists, album, source, source_type, provider_id, provider_name,
               cover_url, duration_ms, local_uri, lyrics, directory_id, quality_json, sha256, file_size_bytes
        FROM tracks
        $selection
        ORDER BY date_added DESC, title COLLATE NOCASE ASC
        """.trimIndent(),
        args.toTypedArray(),
    ).use { cursor ->
        while (cursor.moveToNext()) {
            val directoryId = cursor.getString(12).orEmpty()
            if (!isLocalMusicDirectoryEnabled(directoryId, settings)) continue
            result += MusicTrack(
                id = cursor.getString(0).orEmpty(),
                title = cursor.getString(1).orEmpty(),
                artists = cursor.getString(2).orEmpty(),
                album = cursor.getString(3).orEmpty(),
                source = cursor.getString(4).orEmpty(),
                sourceType = runCatching { TrackSourceType.valueOf(cursor.getString(5).orEmpty()) }
                    .getOrDefault(TrackSourceType.LocalMediaStore),
                providerId = cursor.getString(6)?.takeIf { it.isNotBlank() },
                providerName = cursor.getString(7)?.takeIf { it.isNotBlank() },
                coverUrl = cursor.getString(8)?.takeIf { it.isNotBlank() },
                durationMs = cursor.getLong(9).takeIf { it > 0 },
                localUri = cursor.getString(10).orEmpty(),
                lyrics = cursor.getString(11)?.takeIf { it.isNotBlank() },
                localDirectoryId = directoryId,
                quality = LocalTrackMetadataCodec.decodeQuality(cursor.getString(13)),
                sha256 = cursor.getString(14)?.takeIf { it.isNotBlank() },
                fileSizeBytes = LocalTrackMetadataCodec.decodeFileSize(cursor.getString(15)),
            )
        }
    }
    return result
}

/** K6.17-A2：与 Android ContentValues 解耦的纯列映射，供生产 SQLite 与 JVM sqlite-jdbc 共用。 */
internal fun IndexedTrackRecord.toColumnValues(): Map<String, Any?> = buildMap {
    put("row_id", assetId ?: track.localUri.orEmpty())
    put("id", track.id)
    put("local_uri", track.localUri.orEmpty())
    put("title", track.title)
    put("artists", track.artists)
    put("album", track.album)
    put("source", track.source)
    put("source_type", track.sourceType.name)
    put("provider_id", track.providerId)
    put("provider_name", track.providerName)
    put("cover_url", track.coverUrl)
    put("duration_ms", track.durationMs ?: 0L)
    put("lyrics", track.lyrics)
    put("directory_id", directory.id)
    put("directory_name", directory.name)
    put("media_id", mediaId)
    put("date_added", dateAdded)
    put("date_modified", dateModified)
    put("asset_id", assetId)
    LocalTrackMetadataCodec.encodeQuality(track.quality)?.let { put("quality_json", it) }
    track.sha256?.takeIf { it.isNotBlank() }?.let { put("sha256", it) }
    track.fileSizeBytes?.takeIf { it > 0 }?.let { put("file_size_bytes", it) }
}

internal fun IndexedTrackRecord.toContentValues(): ContentValues = ContentValues().apply {
    toColumnValues().forEach { (key, value) ->
        when (value) {
            null -> putNull(key)
            is String -> put(key, value)
            is Long -> put(key, value)
            is Int -> put(key, value)
            else -> put(key, value.toString())
        }
    }
}

private fun SQLiteDatabase.updateIndexedMetadata(localUri: String, metadata: LocalTrackMetadata) {
    update(
        "tracks",
        ContentValues().apply {
            put("title", metadata.title)
            put("artists", metadata.artists)
            put("album", metadata.album)
            LocalTrackMetadataCodec.encodeQuality(metadata.quality)?.let { put("quality_json", it) }
            metadata.sha256?.takeIf { it.isNotBlank() }?.let { put("sha256", it) }
            metadata.fileSizeBytes?.takeIf { it > 0 }?.let { put("file_size_bytes", it) }
        },
        "local_uri = ?",
        arrayOf(localUri),
    )
}

private fun SQLiteDatabase.updateIndexedLyrics(localUri: String, lyrics: String) {
    update("tracks", ContentValues().apply { put("lyrics", lyrics) }, "local_uri = ?", arrayOf(localUri))
}

internal fun SQLiteDatabase.indexMeta(key: String): String? {
    query("meta", arrayOf("value"), "key = ?", arrayOf(key), null, null, null).use { cursor ->
        return if (cursor.moveToFirst()) cursor.getString(0) else null
    }
}

internal fun SQLiteDatabase.putIndexMeta(key: String, value: String) {
    replace("meta", null, ContentValues().apply { put("key", key); put("value", value) })
}

internal fun indexedDirectoryInfo(relativePath: String, filePath: String): LocalMusicDirectory {
    val segments = when {
        relativePath.isNotBlank() -> relativePath
            .replace('\\', '/')
            .split('/')
            .filter { it.isNotBlank() }
        filePath.isNotBlank() -> legacyRelativeDirectorySegments(filePath)
        else -> emptyList()
    }
    if (segments.isEmpty()) {
        return LocalMusicDirectory(
            id = INDEX_STORAGE_ROOT_DIRECTORY_ID,
            name = "存储根目录",
            trackCount = 0,
        )
    }
    val topLevelName = segments.first()
    if (!topLevelName.equals(INDEX_MUSIC_DIRECTORY_NAME, ignoreCase = true)) {
        return LocalMusicDirectory(
            id = "$topLevelName/",
            name = topLevelName,
            trackCount = 0,
        )
    }
    val firstLevelName = segments.getOrNull(1)
    return if (firstLevelName.isNullOrBlank()) {
        LocalMusicDirectory(id = INDEX_MUSIC_ROOT_DIRECTORY_ID, name = "歌曲", trackCount = 0)
    } else {
        LocalMusicDirectory(id = "$INDEX_MUSIC_DIRECTORY_NAME/$firstLevelName/", name = firstLevelName, trackCount = 0)
    }
}

@Suppress("DEPRECATION")
private fun legacyRelativeDirectorySegments(filePath: String): List<String> {
    val normalizedFilePath = filePath.replace('\\', '/').trimEnd('/')
    val directoryPath = normalizedFilePath.substringBeforeLast('/', "").trimEnd('/')
    if (directoryPath.isBlank()) return emptyList()
    val primaryRoot = Environment.getExternalStorageDirectory().path.replace('\\', '/').trimEnd('/')
    val relativeDirectoryPath = when {
        directoryPath == primaryRoot -> ""
        directoryPath.startsWith("$primaryRoot/") -> directoryPath.removePrefix("$primaryRoot/")
        directoryPath.startsWith("/storage/") -> directoryPath.removePrefix("/storage/").substringAfter('/', "")
        else -> directoryPath.substringAfterLast('/')
    }
    return relativeDirectoryPath.split('/').filter { it.isNotBlank() }
}

internal fun IndexedAudioRow.indexedLyrics(
    folderLyrics: Map<String, String>,
    appLyrics: Map<String, String>,
): String? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
        val audioFile = filePath.takeIf { it.isNotBlank() }?.let(::File)
        audioFile?.resolveSibling("${audioFile.nameWithoutExtension}.lrc")
            ?.takeIf { it.isFile }
            ?.let { runCatching { it.readText() }.getOrNull()?.takeIf(String::isNotBlank) }
            ?.let { return it }
        val base = audioFile?.nameWithoutExtension ?: indexedLyricBaseName(displayName) ?: return null
        return appLyrics[base.lowercase(Locale.ROOT)]
    }
    indexedLyricKey(relativePath, displayName)?.let(folderLyrics::get)?.let { return it }
    val base = indexedLyricBaseName(displayName)?.lowercase(Locale.ROOT) ?: return null
    return appLyrics[base]
}

internal fun mediaFingerprint(rows: List<IndexedAudioRow>): String {
    var maxAdded = 0L
    var maxModified = 0L
    var hash = 1125899906842597L
    rows.forEach { row ->
        maxAdded = maxOf(maxAdded, row.dateAdded)
        maxModified = maxOf(maxModified, row.dateModified)
        hash = hash * 31 + row.mediaId
        hash = hash * 31 + row.dateModified
        hash = hash * 31 + row.durationMs
    }
    return "${rows.size}:$maxAdded:$maxModified:$hash"
}

private fun indexedLyricKey(relativePath: String, fileName: String): String? {
    val base = indexedLyricBaseName(fileName) ?: return null
    return "${relativePath.trim('/').lowercase(Locale.ROOT)}/${base.lowercase(Locale.ROOT)}"
}

private fun indexedLyricBaseName(fileName: String): String? =
    fileName.substringBeforeLast('.', "").ifBlank { null }

private fun indexedAlbumArtUri(albumId: Long): String? {
    if (albumId <= 0) return null
    return Uri.parse("content://media/external/audio/albumart")
        .buildUpon()
        .appendPath(albumId.toString())
        .build()
        .toString()
}

private fun indexedLocalCoverUri(audioUri: String, albumId: Long): String = Uri.Builder()
    .scheme("fuo-cover")
    .appendQueryParameter("albumArt", indexedAlbumArtUri(albumId).orEmpty())
    .appendQueryParameter("audio", audioUri)
    .build()
    .toString()

private const val TAG = "IndexedLocalMusic"
private const val INDEX_DATABASE_NAME = "local_music_index_v3.db"
private const val INDEX_DATABASE_VERSION = 3
internal const val INDEX_LAYOUT_VERSION = "all-media-top-level-v5-audio-inspection"
internal const val INDEX_KEY_INITIALIZED = "initialized"
internal const val INDEX_KEY_LAYOUT_VERSION = "layout_version"
internal const val INDEX_KEY_FINGERPRINT = "media_fingerprint"
private const val INDEX_MUSIC_DIRECTORY_NAME = "Music"
private const val INDEX_MUSIC_ROOT_DIRECTORY_ID = "Music/"
private const val INDEX_STORAGE_ROOT_DIRECTORY_ID = "__storage_root__/"
private const val INDEX_FEELUOWN_DIRECTORY_ID = "Music/FeelUOwn/"
private const val INDEX_METADATA_OVERRIDE_FILE = "local_music_metadata.json"
private const val INDEX_LYRICS_FOLDER = "lyrics"