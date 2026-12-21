package org.feeluown.mobile

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import platform.Foundation.NSData
import platform.Foundation.NSUserDefaults
import platform.posix.memcpy

class IosLocalMusicRepository(
    private val mediaLibrary: IosMediaLibraryOutput,
) : LocalMusicRepository {
    private var scanSettings = LocalMusicScanSettings()
    private var libraryTracks = emptyList<MusicTrack>()
    private var cachedTracks = emptyList<MusicTrack>()
    private val defaults = NSUserDefaults.standardUserDefaults

    val hasPermission: Boolean
        get() = mediaLibrary.hasPermission()

    fun requestPermission(onGranted: () -> Unit) {
        mediaLibrary.requestPermission { granted ->
            if (granted) onGranted()
        }
    }

    override suspend fun updateScanSettings(settings: LocalMusicScanSettings) {
        scanSettings = settings
        cachedTracks = filterTracks(libraryTracks)
    }

    override suspend fun isDatabaseReady(): Boolean = hasPermission

    override suspend fun isDatabaseStale(): Boolean = libraryTracks.isEmpty() && hasPermission

    override suspend fun directories(): List<LocalMusicDirectory> {
        if (cachedTracks.isEmpty()) return emptyList()
        return listOf(
            LocalMusicDirectory(
                id = LIBRARY_DIRECTORY_ID,
                name = "歌曲",
                trackCount = cachedTracks.size,
                coverUrl = cachedTracks.firstNotNullOfOrNull { it.coverUrl },
            ),
        )
    }

    override suspend fun tracks(): List<MusicTrack> = if (libraryTracks.isEmpty()) refreshDatabase() else cachedTracks

    override suspend fun refreshDatabase(): List<MusicTrack> = withContext(Dispatchers.Default) {
        if (!hasPermission) return@withContext emptyList()
        val root = Json.parseToJsonElement(mediaLibrary.tracksJson()).jsonObject
        libraryTracks = root["tracks"]?.jsonArray.orEmpty().map { element ->
            val item = element.jsonObject
            val persistentId = item["id"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val baseTrack = MusicTrack(
                id = "ios-media:$persistentId",
                title = item["title"]?.jsonPrimitive?.contentOrNull.orEmpty().ifBlank { "未知歌曲" },
                artists = item["artists"]?.jsonPrimitive?.contentOrNull.orEmpty().ifBlank { "未知歌手" },
                album = item["album"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                source = "本地音乐",
                sourceType = TrackSourceType.LocalMediaStore,
                coverUrl = item["artwork_url"]?.jsonPrimitive?.contentOrNull,
                durationMs = item["duration_ms"]?.jsonPrimitive?.longOrNull,
                localUri = item["local_uri"]?.jsonPrimitive?.contentOrNull,
                localDirectoryId = LIBRARY_DIRECTORY_ID,
            )
            val withOverrides = applyOverrides(baseTrack)
            LocalLibraryEnhancer.trackWithInspection(withOverrides, inspectTrack(withOverrides))
        }
        cachedTracks = filterTracks(libraryTracks)
        cachedTracks
    }

    override suspend fun search(keyword: String): List<MusicTrack> {
        val normalized = keyword.trim()
        if (normalized.isEmpty()) return tracks()
        return tracks().filter {
            it.title.contains(normalized, ignoreCase = true) ||
                it.artists.contains(normalized, ignoreCase = true) ||
                it.album.contains(normalized, ignoreCase = true)
        }
    }

    override suspend fun updateMetadata(track: MusicTrack, metadata: LocalTrackMetadata) {
        val next = metadata.copy(
            title = metadata.title.ifBlank { track.title },
            quality = metadata.quality ?: track.quality,
            sha256 = metadata.sha256 ?: track.sha256,
            fileSizeBytes = metadata.fileSizeBytes ?: track.fileSizeBytes,
        )
        defaults.setObject(
            listOf(
                next.title,
                next.artists,
                next.album,
                LocalTrackMetadataCodec.encodeQuality(next.quality).orEmpty(),
                next.sha256.orEmpty(),
                next.fileSizeBytes?.toString().orEmpty(),
            ).joinToString(METADATA_SEPARATOR),
            metadataKey(track.id),
        )
        defaults.synchronize()
        libraryTracks = libraryTracks.map { item ->
            if (item.id == track.id) {
                item.copy(
                    title = next.title,
                    artists = next.artists,
                    album = next.album,
                    quality = next.quality,
                    sha256 = next.sha256,
                    fileSizeBytes = next.fileSizeBytes,
                )
            } else {
                item
            }
        }
        cachedTracks = filterTracks(libraryTracks)
    }

    override suspend fun saveLyrics(track: MusicTrack, lyrics: String) {
        defaults.setObject(lyrics, lyricsKey(track.id))
        defaults.synchronize()
        libraryTracks = libraryTracks.map { item ->
            if (item.id == track.id) item.copy(lyrics = lyrics) else item
        }
        cachedTracks = filterTracks(libraryTracks)
    }

    private fun applyOverrides(track: MusicTrack): MusicTrack {
        val parts = defaults.stringForKey(metadataKey(track.id))?.split(METADATA_SEPARATOR, limit = 6)
        return track.copy(
            title = parts?.getOrNull(0)?.takeIf { it.isNotBlank() } ?: track.title,
            artists = parts?.getOrNull(1)?.takeIf { it.isNotBlank() } ?: track.artists,
            album = parts?.getOrNull(2) ?: track.album,
            quality = LocalTrackMetadataCodec.decodeQuality(parts?.getOrNull(3)),
            sha256 = parts?.getOrNull(4)?.takeIf { it.isNotBlank() },
            fileSizeBytes = LocalTrackMetadataCodec.decodeFileSize(parts?.getOrNull(5)),
            lyrics = defaults.stringForKey(lyricsKey(track.id))?.takeIf { it.isNotBlank() },
        )
    }

    /**
     * 只对原生输出明确可读的 file:// 曲目做真实检查。
     * ipod-library:// 没有可访问文件路径，保持音质 UNKNOWN，不伪造 SHA-256。
     */
    private fun inspectTrack(track: MusicTrack): LocalAudioAsset? {
        val localUri = track.localUri ?: return null
        val sha256 = mediaLibrary.audioSha256(localUri) ?: return null
        val header = mediaLibrary.readAudioHeader(localUri, HEADER_BYTES.toLong())?.toByteArray() ?: return null
        if (header.isEmpty()) return null
        val fileSizeBytes = mediaLibrary.audioFileSize(localUri) ?: track.fileSizeBytes ?: 0L
        return LocalLibraryEnhancer.inspectFromStream(
            track = track,
            headerBytes = header,
            fileSizeBytes = fileSizeBytes,
            sha256 = sha256,
            fileName = localUri.substringAfterLast('/'),
        )
    }

    private fun metadataKey(trackId: String) = "ios_local_metadata_$trackId"

    private fun lyricsKey(trackId: String) = "ios_local_lyrics_$trackId"

    private fun filterTracks(tracks: List<MusicTrack>): List<MusicTrack> {
        if (LIBRARY_DIRECTORY_ID in scanSettings.excludedDirectoryIds) return emptyList()
        val minDurationMs = scanSettings.minDurationSeconds.toLong() * 1_000L
        return tracks.filter { (it.durationMs ?: 0) >= minDurationMs }
    }

    private companion object {
        private const val LIBRARY_DIRECTORY_ID = "ios-media-library"
        private const val METADATA_SEPARATOR = "\u001f"
        private const val HEADER_BYTES = 256 * 1024
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun NSData.toByteArray(): ByteArray {
    val pointer = bytes ?: return ByteArray(0)
    val result = ByteArray(length.toInt())
    if (result.isEmpty()) return result
    result.usePinned { pinned ->
        memcpy(pinned.addressOf(0), pointer, length)
    }
    return result
}
