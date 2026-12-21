package org.feeluown.mobile

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DownloadFileSupportTest {
    @Test
    fun writesTextAtomicallyAndLeavesNoTemporaryFile() {
        val directory = Files.createTempDirectory("download-support").toFile()
        try {
            val target = File(directory, "downloads.json")
            DownloadFileSupport.writeTextAtomically(target, "[]")
            DownloadFileSupport.writeTextAtomically(target, "[{\"trackId\":\"1\"}]")

            assertEquals("[{\"trackId\":\"1\"}]", target.readText())
            assertTrue(directory.listFiles().orEmpty().none { it.name.endsWith(".tmp") })
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun backsUpCorruptIndexInsteadOfDeletingIt() {
        val directory = Files.createTempDirectory("download-corrupt").toFile()
        try {
            val target = File(directory, "downloads.json")
            target.writeText("{broken")
            val backup = DownloadFileSupport.backupCorrupt(target)

            assertNotNull(backup)
            assertTrue(backup.isFile)
            assertEquals("{broken", backup.readText())
            assertTrue(!target.exists())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun prependId3TagReplacesExistingTagWithoutLoadingWholeFile() {
        val directory = Files.createTempDirectory("download-id3").toFile()
        try {
            val target = File(directory, "song.mp3")
            val oldTag = byteArrayOf('I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), 3, 0, 0, 0, 0, 0, 5) +
                ByteArray(5) { 0x11 }
            val audio = ByteArray(128 * 1024) { index -> (index % 251).toByte() }
            target.writeBytes(oldTag + audio)
            assertEquals(oldTag.size.toLong(), DownloadFileSupport.id3v2TagLength(target))

            val newTag = byteArrayOf('I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), 3, 0, 0, 0, 0, 0, 3) +
                byteArrayOf(1, 2, 3)
            DownloadFileSupport.prependId3Tag(target, newTag)

            val result = target.readBytes()
            assertEquals(newTag.size + audio.size, result.size)
            assertContentEquals(newTag + audio, result)
            assertEquals(newTag.size.toLong(), DownloadFileSupport.id3v2TagLength(target))
            assertTrue(directory.listFiles().orEmpty().none { it.name.endsWith(".tmp") })
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun id3LengthIsZeroForNonTaggedOrShortFiles() {
        val directory = Files.createTempDirectory("download-id3-empty").toFile()
        try {
            val empty = File(directory, "empty.mp3").apply { writeBytes(ByteArray(0)) }
            val plain = File(directory, "plain.mp3").apply { writeBytes(ByteArray(32) { 0x7F }) }
            assertEquals(0L, DownloadFileSupport.id3v2TagLength(empty))
            assertEquals(0L, DownloadFileSupport.id3v2TagLength(plain))
            assertNull(DownloadFileSupport.backupCorrupt(File(directory, "missing.json")))
        } finally {
            directory.deleteRecursively()
        }
    }
}
