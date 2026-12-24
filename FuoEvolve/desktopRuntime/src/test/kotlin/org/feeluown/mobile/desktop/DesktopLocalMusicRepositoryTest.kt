package org.feeluown.mobile.desktop

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.feeluown.mobile.LocalMusicScanSettings
import org.feeluown.mobile.QualityTier
import org.feeluown.mobile.QualityVerificationMethod

class DesktopLocalMusicRepositoryTest {
    @Test
    fun scanPersistsTracksAndAppliesDirectoryAndDurationFilters() = runBlocking {
        val temp = Files.createTempDirectory("fuoevolve-local-test")
        val music = Files.createDirectories(temp.resolve("Music/Album"))
        val song = music.resolve("song.mp3")
        Files.write(song, byteArrayOf(1, 2, 3))
        val storage = temp.resolve("state")
        val reader: (java.nio.file.Path) -> DesktopAudioMetadata = {
            DesktopAudioMetadata("Song", "Artist", "Album", 120_000L)
        }
        val repository = DesktopLocalMusicRepository(listOf(temp.resolve("Music")), storage, reader)

        val tracks = repository.refreshDatabase()

        assertEquals(1, tracks.size)
        assertEquals("Song", tracks.single().title)
        assertEquals("Music/Album/", tracks.single().localDirectoryId)
        assertEquals(3L, tracks.single().fileSizeBytes)
        assertTrue(tracks.single().sha256?.isNotBlank() == true)
        assertTrue(repository.isDatabaseReady())
        assertFalse(repository.isDatabaseStale())

        repository.updateScanSettings(LocalMusicScanSettings(minDurationSeconds = 121))
        assertTrue(repository.tracks().isEmpty())

        repository.updateScanSettings(
            LocalMusicScanSettings(excludedDirectoryIds = setOf("Music/Album"), minDurationSeconds = 0),
        )
        assertTrue(repository.tracks().isEmpty())

        val reloaded = DesktopLocalMusicRepository(
            listOf(temp.resolve("Music")),
            storage,
            metadataReader = { error("persisted index should be used") },
        )
        assertEquals("Song", reloaded.tracks().single().title)
        assertEquals(tracks.single().sha256, reloaded.tracks().single().sha256)
        assertEquals(3L, reloaded.tracks().single().fileSizeBytes)
    }

    @Test
    fun aiffFileIsIndexedWithContainerQualityEvenWhenTagReaderFails() = runBlocking {
        val temp = Files.createTempDirectory("fuoevolve-local-aiff")
        val music = Files.createDirectories(temp.resolve("Music"))
        val aiff = music.resolve("sample.aiff")
        Files.write(aiff, aiffHeaderBytes())

        val repository = DesktopLocalMusicRepository(
            roots = listOf(music),
            storageRoot = temp.resolve("state"),
            metadataReader = { error("jaudiotagger 不支持该容器时不得丢弃文件索引") },
        )

        val tracks = repository.refreshDatabase()

        assertEquals(1, tracks.size)
        val track = tracks.single()
        assertEquals("sample", track.title)
        assertTrue(track.localUri?.endsWith("/sample.aiff") == true)
        assertEquals("PCM", track.quality?.codec)
        assertEquals("AIFF", track.quality?.container)
        assertEquals(44_100, track.quality?.sampleRateHz)
        assertEquals(24, track.quality?.bitDepth)
        assertEquals(2, track.quality?.channels)
        assertEquals(QualityVerificationMethod.CONTAINER_HEADER, track.quality?.verificationMethod)
        assertEquals(QualityTier.LOSSLESS_FORMAT_ONLY, track.quality?.qualityTier)
    }

    private fun aiffHeaderBytes(): ByteArray {
        val comm = ByteArray(18)
        comm[0] = 0
        comm[1] = 2
        comm[2] = 0
        comm[3] = 0
        comm[4] = 0xAC.toByte()
        comm[5] = 0x44.toByte()
        comm[6] = 0
        comm[7] = 24
        byteArrayOf(0x40, 0x0E, 0xAC.toByte(), 0x44, 0, 0, 0, 0, 0, 0).copyInto(comm, 8)
        val bytes = ByteArray(12 + 8 + 18)
        "FORM".forEachIndexed { index, char -> bytes[index] = char.code.toByte() }
        val formSize = bytes.size - 8
        bytes[4] = ((formSize ushr 24) and 0xFF).toByte()
        bytes[5] = ((formSize ushr 16) and 0xFF).toByte()
        bytes[6] = ((formSize ushr 8) and 0xFF).toByte()
        bytes[7] = (formSize and 0xFF).toByte()
        "AIFF".forEachIndexed { index, char -> bytes[8 + index] = char.code.toByte() }
        "COMM".forEachIndexed { index, char -> bytes[12 + index] = char.code.toByte() }
        bytes[16] = 0
        bytes[17] = 0
        bytes[18] = 0
        bytes[19] = 18
        comm.copyInto(bytes, 20)
        return bytes
    }

    @Test
    fun fingerprintBecomesStaleWhenMusicFilesChange() = runBlocking {
        val temp = Files.createTempDirectory("fuoevolve-local-stale")
        val music = Files.createDirectories(temp.resolve("Music"))
        Files.write(music.resolve("one.mp3"), byteArrayOf(1))
        val repository = DesktopLocalMusicRepository(
            roots = listOf(music),
            storageRoot = temp.resolve("state"),
            metadataReader = { DesktopAudioMetadata(it.fileName.toString(), "", "", 60_000L) },
        )
        repository.refreshDatabase()
        assertFalse(repository.isDatabaseStale())

        Files.write(music.resolve("two.mp3"), byteArrayOf(2))

        assertTrue(repository.isDatabaseStale())
    }
}
