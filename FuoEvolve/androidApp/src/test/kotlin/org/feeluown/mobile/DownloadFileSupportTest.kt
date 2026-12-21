package org.feeluown.mobile

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** K6.16-A：损坏备份、ID3 头部保护与原子替换的失败路径。 */
class DownloadFileSupportTest {
    private fun id3Header(size: Int, version: Int = 3, flags: Int = 0): ByteArray = byteArrayOf(
        'I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(),
        version.toByte(), 0, flags.toByte(),
        ((size shr 21) and 0x7F).toByte(),
        ((size shr 14) and 0x7F).toByte(),
        ((size shr 7) and 0x7F).toByte(),
        (size and 0x7F).toByte(),
    )

    private fun tempDir(): File = Files.createTempDirectory("download-support").toFile()

    // A1：损坏索引备份

    @Test
    fun firstCorruptBackupCreatesUniqueFile() {
        val dir = tempDir()
        try {
            val target = File(dir, "downloads.json").apply { writeText("{broken-1") }
            val result = DownloadFileSupport.backupCorrupt(target)
            assertEquals(CorruptBackupStatus.BACKED_UP, result.status)
            val backup = assertNotNull(result.file)
            assertTrue(backup.name.contains(".corrupt."))
            assertEquals("{broken-1", backup.readText())
            assertTrue(!target.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun secondCorruptBackupKeepsFirstBackup() {
        val dir = tempDir()
        try {
            val target = File(dir, "downloads.json")
            target.writeText("{broken-1")
            val first = assertNotNull(DownloadFileSupport.backupCorrupt(target).file)
            target.writeText("{broken-2")
            val second = assertNotNull(DownloadFileSupport.backupCorrupt(target).file)

            assertNotEquals(first.name, second.name)
            assertEquals("{broken-1", first.readText())
            assertEquals("{broken-2", second.readText())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun thirdCorruptBackupKeepsAllEarlierBackups() {
        val dir = tempDir()
        try {
            val target = File(dir, "download_tasks.json")
            val contents = listOf("{bad-a", "{bad-b", "{bad-c")
            val backups = contents.map { raw ->
                target.writeText(raw)
                assertNotNull(DownloadFileSupport.backupCorrupt(target).file)
            }
            assertEquals(3, backups.map { it.name }.distinct().size)
            assertEquals(contents, backups.map { it.readText() })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun existingCorruptFileIsNeverOverwritten() {
        val dir = tempDir()
        try {
            val legacy = File(dir, "downloads.json.corrupt").apply { writeText("legacy") }
            val target = File(dir, "downloads.json").apply { writeText("{broken") }
            val result = DownloadFileSupport.backupCorrupt(target)

            assertEquals(CorruptBackupStatus.BACKED_UP, result.status)
            assertEquals("legacy", legacy.readText())
            assertNotEquals(legacy.name, result.file?.name)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun backupFailureKeepsOriginalFile() {
        val dir = tempDir()
        try {
            val target = File(dir, "downloads.json").apply { writeText("{broken") }
            // 注入一个目录作为备份目标，强制 renameTo 失败。
            val blocked = File(dir, "blocked-backup").apply { mkdir() }
            val result = DownloadFileSupport.backupCorrupt(target, blocked)

            assertEquals(CorruptBackupStatus.FAILED, result.status)
            assertEquals("{broken", target.readText())
            assertNotNull(result.reason)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun repeatedStartupReadsOfCorruptIndexKeepEveryBackup() {
        val dir = tempDir()
        try {
            val target = File(dir, "downloads.json")
            repeat(4) { index ->
                target.writeText("{\"broken\":$index")
                assertEquals(CorruptBackupStatus.BACKED_UP, DownloadFileSupport.backupCorrupt(target).status)
                assertTrue(!target.exists())
            }
            val backups = dir.listFiles().orEmpty().filter { it.name.contains(".corrupt.") }
            assertEquals(4, backups.size)
            assertEquals(4, backups.map { it.readText() }.distinct().size)
        } finally {
            dir.deleteRecursively()
        }
    }

    // A2：ID3 头部保护

    @Test
    fun normalId3HeaderIsReplaced() {
        val dir = tempDir()
        try {
            val target = File(dir, "song.mp3")
            val oldTag = id3Header(5) + ByteArray(5) { 0x11 }
            val audio = ByteArray(4096) { it.toByte() }
            target.writeBytes(oldTag + audio)
            assertEquals(oldTag.size.toLong(), DownloadFileSupport.id3v2TagLength(target))

            val newTag = id3Header(3) + byteArrayOf(1, 2, 3)
            val outcome = DownloadFileSupport.prependId3Tag(target, newTag)
            assertNotEquals(FileReplaceOutcome.BACKUP_RECOVERED, outcome)
            assertContentEquals(newTag + audio, target.readBytes())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun noId3TagPrependsNewTag() {
        val dir = tempDir()
        try {
            val target = File(dir, "plain.mp3").apply { writeBytes(ByteArray(64) { 0x7F }) }
            val newTag = id3Header(0)
            val result = DownloadFileSupport.prependId3Tag(target, newTag)
            assertNotEquals(FileReplaceOutcome.BACKUP_RECOVERED, result)
            assertContentEquals(newTag + ByteArray(64) { 0x7F }, target.readBytes())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun declaredId3LengthExceedingFileKeepsAudioBody() {
        val dir = tempDir()
        try {
            val target = File(dir, "oversized.mp3")
            val audio = id3Header(1_000) + ByteArray(32) { 0x42 }
            target.writeBytes(audio)
            assertEquals(0L, DownloadFileSupport.id3v2TagLength(target))

            val newTag = id3Header(0)
            DownloadFileSupport.prependId3Tag(target, newTag)
            assertContentEquals(newTag + audio, target.readBytes())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun invalidSynchsafeByteDoesNotSkipAudio() {
        val dir = tempDir()
        try {
            val target = File(dir, "bad-synchsafe.mp3")
            val header = id3Header(5)
            header[8] = 0x80.toByte() // synchsafe 高位非法
            val audio = header + ByteArray(32) { 0x31 }
            target.writeBytes(audio)
            assertEquals(0L, DownloadFileSupport.id3v2TagLength(target))

            val newTag = id3Header(0)
            DownloadFileSupport.prependId3Tag(target, newTag)
            assertContentEquals(newTag + audio, target.readBytes())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun footerFlagAddsTenBytes() {
        val dir = tempDir()
        try {
            val target = File(dir, "footer.mp3")
            val oldTag = id3Header(5, version = 4, flags = 0x10) + ByteArray(5) { 0x22 } + ByteArray(10) { 0x33 }
            val audio = ByteArray(16) { 0x44 }
            target.writeBytes(oldTag + audio)
            assertEquals((10 + 5 + 10).toLong(), DownloadFileSupport.id3v2TagLength(target))

            val newTag = id3Header(0, version = 4)
            DownloadFileSupport.prependId3Tag(target, newTag)
            assertContentEquals(newTag + audio, target.readBytes())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun shortFileReturnsZeroAndIsNotDamaged() {
        val dir = tempDir()
        try {
            val target = File(dir, "short.mp3").apply { writeBytes(byteArrayOf('I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte())) }
            assertEquals(0L, DownloadFileSupport.id3v2TagLength(target))
            val newTag = id3Header(0)
            DownloadFileSupport.prependId3Tag(target, newTag)
            assertContentEquals(newTag + byteArrayOf('I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte()), target.readBytes())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun invalidVersionAndReservedFlagsReturnZero() {
        val dir = tempDir()
        try {
            val unsupported = File(dir, "v5.mp3").apply { writeBytes(id3Header(5, version = 5) + ByteArray(5)) }
            val badFlags = File(dir, "flags.mp3").apply { writeBytes(id3Header(5, flags = 0x01) + ByteArray(5)) }
            assertEquals(0L, DownloadFileSupport.id3v2TagLength(unsupported))
            assertEquals(0L, DownloadFileSupport.id3v2TagLength(badFlags))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun failedWriteKeepsOriginalAudio() {
        val dir = tempDir()
        try {
            val target = File(dir, "audio.mp3").apply { writeBytes(ByteArray(32) { 0x55 }) }
            val original = target.readBytes()
            // 目标为目录时 prepend 会在写入前失败，原目录与其中数据不变。
            val asDirectory = File(dir, "as-directory").apply { mkdir() }
            assertFailsWith<IllegalStateException> { DownloadFileSupport.prependId3Tag(asDirectory, id3Header(0)) }
            assertTrue(asDirectory.isDirectory)
            assertContentEquals(original, target.readBytes())
        } finally {
            dir.deleteRecursively()
        }
    }

    // A3：原子替换

    @Test
    fun replacesMissingTargetAndKeepsContent() {
        val dir = tempDir()
        try {
            val target = File(dir, "new.json")
            val outcome = DownloadFileSupport.writeTextAtomically(target, "[]")
            assertNotEquals(FileReplaceOutcome.BACKUP_RECOVERED, outcome)
            assertEquals("[]", target.readText())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun replacesExistingTargetWithLatestContent() {
        val dir = tempDir()
        try {
            val target = File(dir, "downloads.json")
            DownloadFileSupport.writeTextAtomically(target, "[]")
            val outcome = DownloadFileSupport.writeTextAtomically(target, "[1]")
            assertNotEquals(FileReplaceOutcome.BACKUP_RECOVERED, outcome)
            assertEquals("[1]", target.readText())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun replaceFailureDoesNotDeleteOriginalDirectory() {
        val dir = tempDir()
        try {
            val target = File(dir, "still-a-directory").apply { mkdir() }
            val child = File(target, "keep-me.txt").apply { writeText("user data") }
            assertFailsWith<Throwable> { DownloadFileSupport.writeTextAtomically(target, "[]") }
            assertTrue(target.isDirectory)
            assertEquals("user data", child.readText())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun replaceFailureCleansTemporaryFiles() {
        val dir = tempDir()
        try {
            val target = File(dir, "still-a-directory").apply { mkdir() }
            File(target, "keep-me.txt").writeText("user data")
            runCatching { DownloadFileSupport.writeTextAtomically(target, "[]") }
            assertTrue(dir.listFiles().orEmpty().none { it.name.endsWith(".tmp") })
            assertTrue(target.isDirectory)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun corruptBackupStatusesAreDistinguishable() {
        val dir = tempDir()
        try {
            val missing = DownloadFileSupport.backupCorrupt(File(dir, "missing.json"))
            assertEquals(CorruptBackupStatus.NO_FILE, missing.status)
            assertNull(missing.file)
            val target = File(dir, "x.json").apply { writeText("{bad") }
            val backed = DownloadFileSupport.backupCorrupt(target)
            assertEquals(CorruptBackupStatus.BACKED_UP, backed.status)
            assertNotNull(backed.file)
        } finally {
            dir.deleteRecursively()
        }
    }
}
