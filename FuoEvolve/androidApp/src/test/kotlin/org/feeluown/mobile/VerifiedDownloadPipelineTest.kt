package org.feeluown.mobile

import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import org.junit.After
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** K6.22-E 下载落盘流水线：全部使用真实临时目录与真实字节流。 */
class VerifiedDownloadPipelineTest {
    private val tempDirs = mutableListOf<File>()

    @After
    fun cleanUp() {
        tempDirs.forEach { it.deleteRecursively() }
    }

    private fun newTempDir(): File =
        Files.createTempDirectory("verified-pipeline").toFile().also { tempDirs += it }

    private fun allowedLicense() = TrackLicense(
        licenseType = "CC BY 4.0",
        licenseUrl = null,
        attribution = "测试作者",
        playLicense = true,
        downloadLicense = true,
        commercialUseAllowed = true,
        personalCopyAllowed = true,
        platformDownloadAllowed = true,
        downloadPermissionStatus = DownloadPermissionStatus.ALLOWED_PERSONAL,
        downloadPermissionEvidence = "provider-api:official-download-evidence",
        licenseSource = "test-fixture",
    )

    private fun allowedTrack(id: String = "provider:song-1") = MusicTrack(
        id = id,
        title = "Song",
        artists = "Artist",
        album = "Album",
        source = "provider",
        sourceType = TrackSourceType.Provider,
        providerId = "provider",
        license = allowedLicense(),
    )

    private fun mp3Bytes(size: Int, salt: Int = 0): ByteArray {
        require(size >= 32)
        val header = byteArrayOf(
            'I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), 3, 0, 0, 0, 0, 0, 0,
            0xFF.toByte(), 0xFB.toByte(),
        )
        val body = ByteArray(size - header.size) { index -> ((index * 31 + salt) % 251).toByte() }
        return header + body
    }

    private fun fixtureFor(format: String, size: Int = 2048): ByteArray {
        val bytes = ByteArray(size) { index -> ((index * 17 + 11) % 251).toByte() }
        when (format) {
            "mp3" -> return mp3Bytes(size)
            "flac" -> {
                // K6.23：合法 FLAC 必须带完整 STREAMINFO（含合法块大小、采样率与位深）。
                "fLaC".encodeToByteArray().copyInto(bytes, 0)
                bytes[4] = 0x80.toByte()
                bytes[5] = 0
                bytes[6] = 0
                bytes[7] = 34
                val payload = 8
                bytes[payload] = 0x10
                bytes[payload + 1] = 0x00
                bytes[payload + 2] = 0x10
                bytes[payload + 3] = 0x00
                // min/maxFrameSize 置 0（FLAC 允许未知帧大小），避免随机填充造成 max < min。
                for (offset in 4..9) bytes[payload + offset] = 0
                val sampleRate = 44_100
                val channels = 2
                val bits = 24
                val totalSamples = 441_000L
                bytes[payload + 10] = ((sampleRate ushr 12) and 0xFF).toByte()
                bytes[payload + 11] = ((sampleRate ushr 4) and 0xFF).toByte()
                bytes[payload + 12] = (((sampleRate and 0x0F) shl 4) or (((channels - 1) and 0x07) shl 1) or (((bits - 1) ushr 4) and 0x01)).toByte()
                bytes[payload + 13] = ((((bits - 1) and 0x0F) shl 4) or ((totalSamples ushr 32) and 0x0F).toInt()).toByte()
                bytes[payload + 14] = ((totalSamples ushr 24) and 0xFF).toByte()
                bytes[payload + 15] = ((totalSamples ushr 16) and 0xFF).toByte()
                bytes[payload + 16] = ((totalSamples ushr 8) and 0xFF).toByte()
                bytes[payload + 17] = (totalSamples and 0xFF).toByte()
            }
            "m4a", "mp4" -> {
                // 24 字节 box 头大小（大端 4 字节）+ ftyp + brand
                bytes[0] = 0
                bytes[1] = 0
                bytes[2] = 0
                bytes[3] = 24
                "ftyp".encodeToByteArray().copyInto(bytes, 4)
                "M4A ".encodeToByteArray().copyInto(bytes, 8)
            }
            "ogg" -> "OggS".encodeToByteArray().copyInto(bytes, 0)
            "wav" -> {
                "RIFF".encodeToByteArray().copyInto(bytes, 0)
                "WAVE".encodeToByteArray().copyInto(bytes, 8)
            }
        }
        return bytes
    }

    private fun spec(
        dir: File,
        bytes: ByteArray,
        format: String = "mp3",
        fileName: String = "Song.mp3",
        track: MusicTrack = allowedTrack(),
        resumeTargetFileName: String? = null,
        taskId: String = "task-1",
    ) = VerifiedDownloadSpec(
        taskId = taskId,
        track = track,
        directory = dir,
        fileName = fileName,
        format = format,
        expectedTotalBytes = bytes.size.toLong(),
        expectedContentLength = bytes.size.toLong(),
        resumeTargetFileName = resumeTargetFileName,
    )

    private class TruncatingThenFailingStream(
        private val bytes: ByteArray,
        private val failAt: Int,
    ) : InputStream() {
        private var position = 0

        override fun read(): Int {
            if (position >= failAt) throw IOException("simulated disconnect")
            if (position >= bytes.size) return -1
            return bytes[position++].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (position >= failAt) throw IOException("simulated disconnect")
            if (position >= bytes.size) return -1
            val count = minOf(len, failAt - position, bytes.size - position)
            bytes.copyInto(b, off, position, position + count)
            position += count
            return count
        }
    }

    @Test
    fun fullDownloadCompletesAll12StepsAndCommitsRealFileAtomically() {
        val dir = newTempDir()
        val audio = mp3Bytes(16_384)
        val indexedFiles = mutableListOf<File>()
        val target = File(dir, "Song.mp3")

        val result = VerifiedDownloadPipeline().execute(
            spec = spec(dir, audio),
            availableSpaceBytes = { 10L * 1024 * 1024 },
            openStream = { offset ->
                assertEquals(0L, offset)
                DownloadHttpStream(ByteArrayInputStream(audio), httpStatus = 200, contentLength = audio.size.toLong())
            },
            onLocalIndexUpdated = { file -> indexedFiles += file },
        )

        assertEquals(VerifiedDownloadStatus.COMPLETED, result.status)
        assertEquals(DownloadPipelineStep.entries.toList(), result.completedSteps)
        assertEquals(VerifiedDownloadStatus.COMPLETED, result.taskState.status)
        assertNull(result.failureKind)
        assertNull(result.failureMessage)
        assertEquals(listOf(target), indexedFiles)
        assertTrue(target.isFile)
        assertContentEquals(audio, target.readBytes())
        assertFalse(File(dir, ".Song.mp3.part").exists())
        assertEquals(target.toURI().toString(), result.taskState.completedUri)
    }

    @Test
    fun allSupportedAudioFormatHeadersPassValidation() {
        val dir = newTempDir()
        listOf("mp3", "flac", "m4a", "ogg", "wav").forEach { format ->
            val audio = fixtureFor(format, 4096)
            val fileName = "track-$format.$format"
            val result = VerifiedDownloadPipeline().execute(
                spec = spec(dir, audio, format = format, fileName = fileName, taskId = "task-$format"),
                availableSpaceBytes = { 1_000_000L },
                openStream = { DownloadHttpStream(ByteArrayInputStream(audio), 200, audio.size.toLong()) },
            )
            assertEquals(VerifiedDownloadStatus.COMPLETED, result.status, format)
            assertContentEquals(audio, result.targetFile!!.readBytes())
        }
    }

    @Test
    fun interruptedHalfwayKeepsPartAndResumesFromOffsetAfterMetadataRestore() {
        val dir = newTempDir()
        val audio = mp3Bytes(8_192)
        val half = 4_096
        val target = File(dir, "Song.mp3")

        val interrupted = VerifiedDownloadPipeline().execute(
            spec = spec(dir, audio),
            availableSpaceBytes = { 100_000L },
            openStream = { offset ->
                assertEquals(0L, offset)
                DownloadHttpStream(
                    inputStream = TruncatingThenFailingStream(audio, half),
                    httpStatus = 200,
                    contentLength = audio.size.toLong(),
                )
            },
        )

        assertEquals(VerifiedDownloadStatus.FAILED, interrupted.status)
        assertEquals(DownloadFailureKind.STREAM_INTERRUPTED, interrupted.failureKind)
        assertTrue(interrupted.resumable)
        assertEquals(VerifiedDownloadStatus.FAILED, interrupted.taskState.status)
        assertNull(interrupted.taskState.completedUri)
        assertFalse(target.exists(), "断网中途失败绝不能留下目标完成文件")
        assertFalse(interrupted.completedSteps.contains(DownloadPipelineStep.ATOMIC_COMMITTED))
        val part = File(dir, ".Song.mp3.part")
        assertTrue(part.isFile)
        assertEquals(half.toLong(), part.length())
        assertContentEquals(audio.copyOfRange(0, half), part.readBytes())

        // 持久化任务元数据到磁盘文件，再模拟重启读取恢复。
        val metadataFile = File(dir, "resume-task-1.meta")
        val checkpoint = DownloadResumeCheckpoint(
            taskId = "task-1",
            targetFileName = "Song.mp3",
            totalBytes = audio.size.toLong(),
            partBytes = half.toLong(),
            validator = "etag-123",
        )
        metadataFile.writeText(checkpoint.serialize(), Charsets.UTF_8)
        val restored = assertNotNull(DownloadResumeCheckpoint.deserialize(metadataFile.readText(Charsets.UTF_8)))
        assertEquals(checkpoint, restored)
        assertEquals(half.toLong(), restored.resumeOffsetIn(dir))
        assertEquals(part.canonicalFile, restored.partFile(dir).canonicalFile)

        val resumedOffsets = mutableListOf<Long>()
        val resumed = VerifiedDownloadPipeline().execute(
            spec = spec(dir, audio, resumeTargetFileName = restored.targetFileName),
            availableSpaceBytes = { 100_000L },
            openStream = { offset ->
                resumedOffsets += offset
                val start = offset.toInt()
                val remaining = audio.size - start
                DownloadHttpStream(
                    inputStream = ByteArrayInputStream(audio, start, remaining),
                    httpStatus = 206,
                    contentLength = remaining.toLong(),
                    contentRange = "bytes $start-${audio.size - 1}/${audio.size}",
                )
            },
        )

        assertEquals(listOf(half.toLong()), resumedOffsets)
        assertEquals(VerifiedDownloadStatus.COMPLETED, resumed.status)
        assertEquals(DownloadPipelineStep.entries.toList(), resumed.completedSteps)
        assertContentEquals(audio, target.readBytes(), "续传拼接后的字节必须与原始完整文件完全一致")
        assertFalse(part.exists())
    }

    @Test
    fun contentRangeStartMismatchRejectsConcatenationAndKeepsPartialUntouched() {
        val dir = newTempDir()
        val audio = mp3Bytes(8_192)
        val half = 4_096
        val part = File(dir, ".Song.mp3.part").apply { writeBytes(audio.copyOfRange(0, half)) }
        val target = File(dir, "Song.mp3")

        val result = VerifiedDownloadPipeline().execute(
            spec = spec(dir, audio),
            availableSpaceBytes = { 100_000L },
            openStream = { requestedOffset ->
                assertEquals(half.toLong(), requestedOffset)
                // 服务器返回了错误的起始偏移，且 body 也从错误偏移开始
                val wrongStart = half - 512
                DownloadHttpStream(
                    inputStream = ByteArrayInputStream(audio, wrongStart, audio.size - wrongStart),
                    httpStatus = 206,
                    contentLength = (audio.size - wrongStart).toLong(),
                    contentRange = "bytes $wrongStart-${audio.size - 1}/${audio.size}",
                )
            },
        )

        assertEquals(VerifiedDownloadStatus.FAILED, result.status)
        assertEquals(DownloadFailureKind.RANGE_MISMATCH, result.failureKind)
        assertEquals(VerifiedDownloadStatus.FAILED, result.taskState.status)
        assertFalse(target.exists())
        assertContentEquals(audio.copyOfRange(0, half), part.readBytes(), "Range 不一致时绝不能污染已有 .part")
    }

    @Test
    fun serverIgnoringRangeWithHttp200RestartsSafelyInsteadOfAppending() {
        val dir = newTempDir()
        val audio = mp3Bytes(8_192)
        val part = File(dir, ".Song.mp3.part").apply { writeBytes(audio.copyOfRange(0, 4_096)) }

        val result = VerifiedDownloadPipeline().execute(
            spec = spec(dir, audio),
            availableSpaceBytes = { 100_000L },
            openStream = { requestedOffset ->
                assertEquals(4_096L, requestedOffset)
                DownloadHttpStream(ByteArrayInputStream(audio), httpStatus = 200, contentLength = audio.size.toLong())
            },
        )

        assertEquals(VerifiedDownloadStatus.COMPLETED, result.status)
        assertTrue(result.didRestartFromBeginning)
        assertContentEquals(audio, result.targetFile!!.readBytes())
        assertFalse(part.exists())
    }

    @Test
    fun contentLengthMismatchCleansFilesAndNeverMarksCompleted() {
        val dir = newTempDir()
        val audio = mp3Bytes(8_192)

        // 场景一：声明 Content-Length 与期望总大小不符（提前拒绝）。
        val earlyMismatch = VerifiedDownloadPipeline().execute(
            spec = spec(dir, audio),
            availableSpaceBytes = { 100_000L },
            openStream = {
                DownloadHttpStream(ByteArrayInputStream(audio), httpStatus = 200, contentLength = 4_000L)
            },
        )
        assertEquals(DownloadFailureKind.CONTENT_LENGTH_MISMATCH, earlyMismatch.failureKind)
        assertFalse(File(dir, "Song.mp3").exists())
        assertFalse(File(dir, ".Song.mp3.part").exists())

        // 场景二：头声明正确但总提前 EOF，实际字节数不足。
        val truncatedEof = VerifiedDownloadPipeline().execute(
            spec = spec(dir, audio),
            availableSpaceBytes = { 100_000L },
            openStream = {
                DownloadHttpStream(
                    ByteArrayInputStream(audio, 0, 5_000),
                    httpStatus = 200,
                    contentLength = audio.size.toLong(),
                )
            },
        )
        assertEquals(VerifiedDownloadStatus.FAILED, truncatedEof.status)
        assertEquals(DownloadFailureKind.CONTENT_LENGTH_MISMATCH, truncatedEof.failureKind)
        assertEquals(VerifiedDownloadStatus.FAILED, truncatedEof.taskState.status)
        assertFalse(File(dir, "Song.mp3").exists())
        assertFalse(File(dir, ".Song.mp3.part").exists(), "字节数不匹配时 .part 必须清理")
    }

    @Test
    fun httpErrorStatusIsRejectedWithoutCreatingFiles() {
        val dir = newTempDir()
        val audio = mp3Bytes(2_048)
        val result = VerifiedDownloadPipeline().execute(
            spec = spec(dir, audio),
            availableSpaceBytes = { 100_000L },
            openStream = {
                DownloadHttpStream(
                    inputStream = ByteArrayInputStream("<html>403 Forbidden</html>".encodeToByteArray()),
                    httpStatus = 403,
                    contentLength = 26L,
                )
            },
        )
        assertEquals(DownloadFailureKind.HTTP_STATUS_ERROR, result.failureKind)
        assertTrue(!result.failureMessage.isNullOrBlank())
        assertFalse(File(dir, "Song.mp3").exists())
        assertTrue(dir.listFiles().orEmpty().none { it.isFile })
    }

    @Test
    fun htmlAndGarbageBytesMasqueradingAsAudioAreRejected() {
        val dir = newTempDir()
        val pipeline = VerifiedDownloadPipeline()

        val html = ("<!DOCTYPE html>\n<html><body>Not Found</body></html>\n").repeat(60).encodeToByteArray()
        val htmlResult = pipeline.execute(
            spec = spec(dir, html, format = "mp3", fileName = "Fake.mp3", taskId = "fake-html"),
            availableSpaceBytes = { 1_000_000L },
            openStream = { DownloadHttpStream(ByteArrayInputStream(html), 200, html.size.toLong(), contentType = "text/html") },
        )
        assertEquals(DownloadFailureKind.MEDIA_INVALID, htmlResult.failureKind)
        assertEquals(VerifiedDownloadStatus.FAILED, htmlResult.taskState.status)
        assertFalse(File(dir, "Fake.mp3").exists())
        assertFalse(File(dir, ".Fake.mp3.part").exists())

        // 相同长度但去掉 text/html Content-Type 的 HTML 依然靠文件头拦截。
        val htmlNoHeader = pipeline.execute(
            spec = spec(dir, html, format = "flac", fileName = "Fake2.flac", track = allowedTrack("t2"), taskId = "fake-html-2"),
            availableSpaceBytes = { 1_000_000L },
            openStream = { DownloadHttpStream(ByteArrayInputStream(html), 200, html.size.toLong()) },
        )
        assertEquals(DownloadFailureKind.MEDIA_INVALID, htmlNoHeader.failureKind)
        assertFalse(File(dir, "Fake2.flac").exists())

        val garbage = ByteArray(4_096) { (it % 7).toByte() }
        val garbageResult = pipeline.execute(
            spec = spec(dir, garbage, format = "mp3", fileName = "Garbage.mp3", taskId = "garbage"),
            availableSpaceBytes = { 1_000_000L },
            openStream = { DownloadHttpStream(ByteArrayInputStream(garbage), 200, garbage.size.toLong()) },
        )
        assertEquals(DownloadFailureKind.MEDIA_INVALID, garbageResult.failureKind)
        assertFalse(File(dir, "Garbage.mp3").exists())
    }

    @Test
    fun unauthorizedTrackIsRejectedBeforeOpeningNetworkStream() {
        val dir = newTempDir()
        var openCalls = 0
        val unknownTrack = allowedTrack().copy(
            license = allowedLicense().copy(
                downloadPermissionStatus = DownloadPermissionStatus.UNKNOWN,
                downloadLicense = false,
                platformDownloadAllowed = false,
            ),
        )
        val unknownResult = VerifiedDownloadPipeline().execute(
            spec = spec(dir, mp3Bytes(2_048), track = unknownTrack),
            availableSpaceBytes = { 10_000_000L },
            openStream = { openCalls++; DownloadHttpStream(ByteArrayInputStream(ByteArray(0))) },
        )
        assertEquals(DownloadFailureKind.PERMISSION_DENIED, unknownResult.failureKind)
        assertEquals(0, openCalls)
        assertFalse(unknownResult.completedSteps.contains(DownloadPipelineStep.TASK_CREATED))

        val missingEvidenceTrack = allowedTrack().copy(license = allowedLicense().copy(downloadPermissionEvidence = null))
        val missingEvidence = VerifiedDownloadPipeline().execute(
            spec = spec(dir, mp3Bytes(2_048), track = missingEvidenceTrack),
            availableSpaceBytes = { 10_000_000L },
            openStream = { openCalls++; DownloadHttpStream(ByteArrayInputStream(ByteArray(0))) },
        )
        assertEquals(DownloadFailureKind.PERMISSION_DENIED, missingEvidence.failureKind)
        assertEquals(0, openCalls)
        assertTrue(dir.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun insufficientDiskSpaceRejectsImmediatelyWithoutCreatingFiles() {
        val dir = newTempDir()
        var openCalls = 0
        val audio = mp3Bytes(4_096)
        val result = VerifiedDownloadPipeline().execute(
            spec = spec(dir, audio),
            availableSpaceBytes = { 10L },
            openStream = { openCalls++; DownloadHttpStream(ByteArrayInputStream(audio), 200, audio.size.toLong()) },
        )
        assertEquals(VerifiedDownloadStatus.FAILED, result.status)
        assertEquals(DownloadFailureKind.DISK_SPACE_INSUFFICIENT, result.failureKind)
        assertEquals(0, openCalls)
        assertTrue(dir.listFiles().orEmpty().none { it.isFile }, "磁盘不足时不得留下 .part 或目标文件")
        assertEquals(VerifiedDownloadStatus.FAILED, result.taskState.status)
    }

    @Test
    fun atomicCommitFailureLeavesNoCompletedFileAndCleansPart() {
        val dir = newTempDir()
        val audio = mp3Bytes(4_096)
        var indexCalled = false
        val result = VerifiedDownloadPipeline().execute(
            spec = spec(dir, audio),
            availableSpaceBytes = { 1_000_000L },
            openStream = { DownloadHttpStream(ByteArrayInputStream(audio), 200, audio.size.toLong()) },
            commitAction = { _, _ -> throw IOException("injected atomic rename failure") },
            onLocalIndexUpdated = { indexCalled = true },
        )

        assertEquals(VerifiedDownloadStatus.FAILED, result.status)
        assertEquals(DownloadFailureKind.ATOMIC_COMMIT_FAILED, result.failureKind)
        assertFalse(result.failureMessage.isNullOrBlank())
        assertEquals(VerifiedDownloadStatus.FAILED, result.taskState.status)
        assertFalse(File(dir, "Song.mp3").exists(), "提交失败时目标位置不能出现伪完成文件")
        assertFalse(File(dir, ".Song.mp3.part").exists(), "提交失败后临时残留应被清理")
        assertFalse(indexCalled, "提交失败不得触发本地音乐索引更新")
        assertFalse(result.completedSteps.contains(DownloadPipelineStep.ATOMIC_COMMITTED))
    }

    @Test
    fun fileNameSanitizationHandlesIllegalCharactersReservedNamesLengthAndFallback() {
        val illegal = DownloadFileNaming.sanitizeFileName("a/b:c*d?e\"f<g>h|i", "mp3")
        assertTrue(illegal.none { it in "/\\:*?\"<>|" })
        assertFalse(illegal.contains(".."))

        listOf("CON", "con.mp3", "PRN", "AUX.mp3", "NUL", "COM1", "lpt1.mp3").forEach { reserved ->
            val sanitized = DownloadFileNaming.sanitizeFileName(reserved, "mp3")
            val stem = sanitized.substringBefore('.').uppercase()
            assertFalse(
                stem in setOf("CON", "PRN", "AUX", "NUL", "COM1", "LPT1"),
                "$reserved 不应保留为 Windows 保留名：$sanitized",
            )
        }

        val longName = DownloadFileNaming.sanitizeFileName("很".repeat(200), "flac")
        assertTrue(longName.length <= 80, "长度截断后应不超过 80 字符：${longName.length}")

        val fallback1 = DownloadFileNaming.sanitizeFileName("///", "mp3", fallbackSeed = "seed-x")
        val fallback2 = DownloadFileNaming.sanitizeFileName("   ", "mp3", fallbackSeed = "seed-x")
        assertTrue(fallback1.isNotBlank())
        assertTrue(fallback1.startsWith("track_"))
        assertEquals(fallback1, fallback2, "空白回退名应对相同 seed 稳定")
    }

    @Test
    fun pathTraversalAndSeparatorAreRejectedAndCanonicalPathStaysInsideDirectory() {
        val dir = newTempDir()
        val outsideMarker = File(dir.parentFile, "k622-outside-sentinel-${System.nanoTime()}")
        try {
            assertFailsWith<IllegalArgumentException> { DownloadFileNaming.resolveSafeChild(dir, "../escape.mp3") }
            assertFailsWith<IllegalArgumentException> { DownloadFileNaming.resolveSafeChild(dir, "sub/escape.mp3") }
            assertFailsWith<IllegalArgumentException> { DownloadFileNaming.resolveSafeChild(dir, "sub\\escape.mp3") }

            val audio = mp3Bytes(2_048)
            val pipeline = VerifiedDownloadPipeline()
            for (badName in listOf("../evil.mp3", "sub/evil.mp3", "sub\\evil.mp3", "a..b.mp3")) {
                val result = pipeline.execute(
                    spec = spec(dir, audio, fileName = badName),
                    availableSpaceBytes = { 1_000_000L },
                    openStream = { DownloadHttpStream(ByteArrayInputStream(audio), 200, audio.size.toLong()) },
                )
                assertEquals(DownloadFailureKind.PATH_TRAVERSAL, result.failureKind, badName)
                assertEquals(VerifiedDownloadStatus.FAILED, result.taskState.status)
            }
            assertTrue(!outsideMarker.exists())
            assertTrue(dir.listFiles().orEmpty().isEmpty())

            // 篡改的恢复元数据同样无法穿越目录。
            val tampered = "v=1\ntaskId=x\ntargetFileName=..%2Fevil.mp3\ntotalBytes=100\npartBytes=10\nvalidator="
            assertNull(DownloadResumeCheckpoint.deserialize(tampered))
        } finally {
            outsideMarker.delete()
        }
    }

    @Test
    fun conflictingNamesForDifferentTracksDoNotOverwriteEachOther() {
        val dir = newTempDir()
        val trackABytes = mp3Bytes(4_096, salt = 1)
        val trackBBytes = mp3Bytes(4_096, salt = 99)
        val trackA = allowedTrack("id-A")
        val trackB = allowedTrack("id-B")
        val pipeline = VerifiedDownloadPipeline()

        val resultA = pipeline.execute(
            spec = spec(dir, trackABytes, fileName = "同名歌曲.mp3", track = trackA, taskId = "task-A"),
            availableSpaceBytes = { 1_000_000L },
            openStream = { DownloadHttpStream(ByteArrayInputStream(trackABytes), 200, trackABytes.size.toLong()) },
        )
        val resultB = pipeline.execute(
            spec = spec(dir, trackBBytes, fileName = "同名歌曲.mp3", track = trackB, taskId = "task-B"),
            availableSpaceBytes = { 1_000_000L },
            openStream = { DownloadHttpStream(ByteArrayInputStream(trackBBytes), 200, trackBBytes.size.toLong()) },
        )

        assertEquals(VerifiedDownloadStatus.COMPLETED, resultA.status)
        assertEquals(VerifiedDownloadStatus.COMPLETED, resultB.status)
        val fileA = assertNotNull(resultA.targetFile)
        val fileB = assertNotNull(resultB.targetFile)
        assertNotEquals(fileA.name, fileB.name)
        assertContentEquals(trackABytes, fileA.readBytes(), "第二首同名曲不得覆盖第一首文件")
        assertContentEquals(trackBBytes, fileB.readBytes())
    }
}
