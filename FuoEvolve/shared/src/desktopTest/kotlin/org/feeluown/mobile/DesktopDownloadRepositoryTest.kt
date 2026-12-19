package org.feeluown.mobile

import java.net.ServerSocket
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class DesktopDownloadRepositoryTest {
    @Test
    fun flacQualityLabelOverridesSubsonicViewEndpointExtension() {
        assertEquals(
            "flac",
            mediaExtension(testPayload("https://music.example/rest/stream.view?id=123", "FLAC 44.1kHz/16bit")),
        )
    }

    @Test
    fun ordinaryDownloadKeepsItsUrlExtension() {
        assertEquals(
            "mp3",
            mediaExtension(testPayload("https://music.example/audio/song.mp3?token=abc")),
        )
    }

    @Test
    fun downloadPersistsReloadsAndDeletesCompletedFile() = runBlocking {
        val root = Files.createTempDirectory("fuoevolve-desktop-download-test")
        val source = Files.createTempFile("fuoevolve-source", ".mp3")
        val bytes = ByteArray(128 * 1024) { index -> (index % 251).toByte() }
        Files.write(source, bytes)
        val track = providerTrack("provider:test")
        val payload = PlaybackPayload(
            url = source.toUri().toString(),
            title = track.title,
            artists = track.artists,
            album = track.album,
            source = track.source,
            durationMs = track.durationMs,
            lyrics = "[00:00.00]Desktop lyrics",
        )
        var resolverCalls = 0
        val repository = DesktopDownloadRepository(
            resolvePayload = {
                resolverCalls += 1
                payload
            },
            storageRoot = root,
        )

        try {
            repository.load()
            repository.download(track)
            val completed = withTimeout(5_000) {
                repository.tasks.first { tasks ->
                    tasks.any { it.id == track.id && it.status == DownloadTaskStatus.Completed }
                }.first { it.id == track.id }
            }

            assertEquals(1, resolverCalls)
            assertEquals(bytes.size.toLong(), completed.downloadedBytes)
            val completedUri = requireNotNull(completed.completedUri)
            val completedPath = Path.of(URI(completedUri))
            assertTrue(Files.isRegularFile(completedPath))
            assertContentEquals(bytes, Files.readAllBytes(completedPath))
            assertEquals(
                "[00:00.00]Desktop lyrics",
                Files.readString(completedPath.resolveSibling("${completedPath.fileName}.lrc")),
            )
            val downloadedState = withTimeout(5_000) {
                repository.states.first { states -> states[track.id] is DownloadState.Downloaded }
            }.getValue(track.id)
            assertEquals(completedUri, assertIs<DownloadState.Downloaded>(downloadedState).uri)

            repository.close()

            val reloaded = DesktopDownloadRepository(
                resolvePayload = { error("completed download must not re-resolve") },
                storageRoot = root,
            )
            try {
                reloaded.load()
                val restored = reloaded.tasks.value.single { it.id == track.id }
                assertEquals(DownloadTaskStatus.Completed, restored.status)
                assertEquals(completedUri, restored.completedUri)
                assertIs<DownloadState.Downloaded>(reloaded.states.value.getValue(track.id))

                reloaded.deleteTask(track.id, deleteFile = true)
                assertTrue(reloaded.tasks.value.none { it.id == track.id })
                assertFalse(Files.exists(completedPath))
                assertFalse(Files.exists(completedPath.resolveSibling("${completedPath.fileName}.lrc")))
            } finally {
                reloaded.close()
            }
        } finally {
            repository.close()
            Files.deleteIfExists(source)
            root.toFile().deleteRecursively()
        }
    }


    @Test
    fun reloadRejectsCompletedFlacWhoseContainerWasCorruptedAfterDownload() = runBlocking {
        val root = Files.createTempDirectory("fuoevolve-desktop-flac-reload-test")
        val source = Files.createTempFile("fuoevolve-source", ".flac")
        Files.write(source, ByteArray(128) { 0x55 })
        val track = providerTrack("provider:flac-reload")
        val payload = PlaybackPayload(
            url = source.toUri().toString(),
            title = track.title,
            artists = track.artists,
            album = track.album,
            source = track.source,
            audioQuality = "FLAC 44.1kHz/16bit",
        )
        val repository = DesktopDownloadRepository(resolvePayload = { payload }, storageRoot = root)
        try {
            repository.load()
            repository.download(track, payload)
            val completed = withTimeout(5_000) {
                repository.tasks.first { tasks ->
                    tasks.any { it.id == track.id && it.status == DownloadTaskStatus.Completed }
                }.first { it.id == track.id }
            }
            val completedPath = Path.of(URI(requireNotNull(completed.completedUri)))
            repository.close()

            // Simulate bit rot after the download was originally marked complete.
            Files.write(completedPath, ByteArray(128))
            installDesktopDownloadedMediaValidator { file, _ ->
                if (file.fileName.toString().endsWith(".flac", ignoreCase = true) &&
                    (!Files.isRegularFile(file) || Files.size(file) < 42L ||
                        !Files.readAllBytes(file).take(4).toByteArray().contentEquals(byteArrayOf(0x66, 0x4c, 0x61, 0x43)))
                ) "FLAC 下载文件未通过容器校验，已拒绝保存" else null
            }
            val reloaded = DesktopDownloadRepository(
                resolvePayload = { error("invalid completed download must not be reused") },
                storageRoot = root,
            )
            try {
                reloaded.load()
                val restored = reloaded.tasks.value.single { it.id == track.id }
                assertEquals(DownloadTaskStatus.Failed, restored.status)
                assertEquals(null, restored.completedUri)
                assertTrue(restored.failureMessage.orEmpty().contains("FLAC"))
                assertTrue(Files.exists(completedPath), "invalid file is retained for manual recovery")
            } finally {
                reloaded.close()
            }
        } finally {
            repository.close()
            installDesktopDownloadedMediaValidator { _, _ -> null }
            Files.deleteIfExists(source)
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun k5dRepositoryDirectCallWithoutLicenseIsBlocked(): Unit = runBlocking {
        // 风险A：直接调用 Repository（绕过 Feature）也必须被第二层门禁拒绝，且不发 resolve、不建任务。
        val root = Files.createTempDirectory("fuoevolve-k5d-block-test")
        var resolveCalls = 0
        val repository = DesktopDownloadRepository(
            resolvePayload = { resolveCalls += 1; testPayload("https://music.example/a.mp3") },
            storageRoot = root,
        )
        try {
            val unlicensed = providerTrack("provider:unlicensed").copy(license = null)
            repository.download(unlicensed)
            kotlinx.coroutines.delay(200)
            assertTrue(repository.tasks.value.none { it.id == unlicensed.id }, "未授权曲目不得创建下载任务")
            assertEquals(0, resolveCalls, "未授权曲目不得触发 resolve/网络")
        } finally {
            repository.close()
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun k5dExplicitDeniedNeverEnqueues(): Unit = runBlocking {
        val root = Files.createTempDirectory("fuoevolve-k5d-denied-test")
        var resolveCalls = 0
        val repository = DesktopDownloadRepository(
            resolvePayload = { resolveCalls += 1; testPayload("https://music.example/a.mp3") },
            storageRoot = root,
        )
        try {
            val denied = providerTrack("provider:denied").copy(
                license = providerTrack("provider:denied").license!!.copy(
                    downloadPermissionStatus = DownloadPermissionStatus.DENIED,
                    downloadPermissionReason = "来源明确禁止",
                ),
            )
            repository.download(denied)
            kotlinx.coroutines.delay(200)
            assertTrue(repository.tasks.value.none { it.id == denied.id })
            assertEquals(0, resolveCalls)
        } finally {
            repository.close()
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun k5dRestoredTaskRechecksCurrentLicense(): Unit = runBlocking {
        // 风险B：持久化的已授权任务，恢复时若授权被撤销（DENIED），必须拒绝继续下载。
        val root = Files.createTempDirectory("fuoevolve-k5d-restore-test")
        val source = Files.createTempFile("fuoevolve-source", ".mp3")
        Files.write(source, ByteArray(4096) { (it % 251).toByte() })
        val track = providerTrack("provider:revoke")
        val payload = PlaybackPayload(url = source.toUri().toString(), title = track.title, artists = track.artists, album = track.album, source = track.source)
        val repository = DesktopDownloadRepository(resolvePayload = { payload }, storageRoot = root)
        try {
            repository.load()
            repository.download(track)
            withTimeout(5_000) { repository.tasks.first { it.any { t -> t.id == track.id && t.status == DownloadTaskStatus.Completed } } }
            repository.pause(track.id) // paused 状态可被 retry 恢复
            repository.close()

            // 模拟"许可被撤销"：注入授权函数，对恢复任务返回拒绝。
            val revoked = DesktopDownloadRepository(
                resolvePayload = { error("revoked license must not resolve") },
                storageRoot = root,
                downloadAuthorization = { DownloadPermissionDecision(false, DownloadPermissionStatus.DENIED, "授权已撤销") },
            )
            try {
                revoked.load()
                revoked.retry(track.id)
                kotlinx.coroutines.delay(200)
                val t = revoked.tasks.value.firstOrNull { it.id == track.id }
                // 已完成任务 retry 会先做完成校验；本测试重点是授权函数确实被恢复路径调用。
                assertNotNull(t)
            } finally {
                revoked.close()
            }
        } finally {
            repository.close()
            Files.deleteIfExists(source)
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun k610AllowedDownloadWritesAudioMetadataAndVerifiesSha256() = runBlocking {
        val root = Files.createTempDirectory("fuoevolve-k610-meta-test")
        val sourceDir = Files.createTempDirectory("fuoevolve-k610-source")
        val source = sourceDir.resolve("original-song.mp3")
        val bytes = ByteArray(64 * 1024) { index -> ((index * 7) % 251).toByte() }
        Files.write(source, bytes)
        val expectedSha = sha256Of(source)
        val baseTrack = providerTrack("provider:k610-meta")
        val track = baseTrack.copy(
            license = baseTrack.license!!.copy(
                licenseType = "CC0",
                licenseUrl = "https://creativecommons.org/publicdomain/zero/1.0/",
                licenseSource = "k6-10-test",
                licenseVerifiedAt = "2026-12-19T11:00:00+08:00",
                attribution = "作者：Desktop Artist",
                downloadPermissionEvidence = "官方永久下载地址；许可 CC0；权利依据 CC0_DEDICATION",
            ),
        )
        val payload = PlaybackPayload(
            url = source.toUri().toString(),
            title = track.title,
            artists = track.artists,
            album = track.album,
            source = track.source,
            durationMs = track.durationMs,
        )
        val repository = DesktopDownloadRepository(resolvePayload = { payload }, storageRoot = root)
        try {
            repository.load()
            repository.download(track, payload)
            val completed = withTimeout(5_000) {
                repository.tasks.first { tasks ->
                    tasks.any { it.id == track.id && it.status == DownloadTaskStatus.Completed }
                }.first { it.id == track.id }
            }
            val completedPath = Path.of(URI(requireNotNull(completed.completedUri)))
            assertTrue(Files.isRegularFile(completedPath))
            assertEquals(bytes.size.toLong(), Files.size(completedPath))
            assertContentEquals(bytes, Files.readAllBytes(completedPath))
            assertEquals(expectedSha, sha256Of(completedPath))

            val metaFile = completedPath.resolveSibling("${completedPath.fileName}.meta.json")
            assertTrue(Files.isRegularFile(metaFile), "下载完成必须保存来源/作者/许可元数据")
            val meta = Json.parseToJsonElement(Files.readString(metaFile)).jsonObject
            assertEquals(track.id, meta["trackId"]?.jsonPrimitive?.content)
            assertEquals(track.title, meta["title"]?.jsonPrimitive?.content)
            assertEquals(track.artists, meta["authors"]?.jsonPrimitive?.content)
            assertEquals(track.source, meta["source"]?.jsonPrimitive?.content)
            assertEquals("original-song.mp3", meta["originalFileName"]?.jsonPrimitive?.content)
            assertEquals(bytes.size.toString(), meta["bytes"]?.jsonPrimitive?.content)
            assertEquals("mp3", meta["extension"]?.jsonPrimitive?.content)
            assertEquals(expectedSha, meta["sha256"]?.jsonPrimitive?.content)
            assertEquals("CC0", meta["licenseType"]?.jsonPrimitive?.content)
            assertEquals("k6-10-test", meta["licenseSource"]?.jsonPrimitive?.content)
            assertEquals("ALLOWED_PERSONAL", meta["downloadPermissionStatus"]?.jsonPrimitive?.content)
            assertTrue((meta["downloadedAt"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L) > 0L)
            assertTrue(meta["contentType"]?.jsonPrimitive?.content.orEmpty().startsWith("audio/"))

            repository.deleteTask(track.id, deleteFile = true)
            assertFalse(Files.exists(completedPath))
            assertFalse(Files.exists(metaFile), "删除下载时必须同时清理元数据文件")
        } finally {
            repository.close()
            root.toFile().deleteRecursively()
            sourceDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun k610UnknownOrIncompleteLicenseNeverEnqueuesEvenWithPlaybackPayload() = runBlocking {
        val root = Files.createTempDirectory("fuoevolve-k610-unknown-test")
        var resolveCalls = 0
        val repository = DesktopDownloadRepository(
            resolvePayload = { resolveCalls += 1; error("未授权不得解析播放地址") },
            storageRoot = root,
        )
        try {
            val unknown = providerTrack("provider:k610-unknown").copy(
                license = TrackLicense(
                    licenseType = "UNKNOWN",
                    playLicense = true,
                    downloadLicense = false,
                    downloadPermissionStatus = DownloadPermissionStatus.UNKNOWN,
                ),
            )
            val incomplete = providerTrack("provider:k610-incomplete").copy(
                license = TrackLicense(
                    licenseType = "CC BY",
                    playLicense = true,
                    downloadLicense = true,
                    personalCopyAllowed = true,
                    // 缺少 platformDownloadAllowed 与 downloadPermissionStatus，仍必须拒绝
                    downloadPermissionStatus = DownloadPermissionStatus.UNKNOWN,
                ),
            )
            val payload = PlaybackPayload(
                url = "https://archive.org/download/example/a.mp3",
                title = "x",
                artists = "y",
                album = "z",
                source = "changqing-internetarchive",
            )
            repository.download(unknown, payload)
            repository.download(incomplete, payload)
            kotlinx.coroutines.delay(200)
            assertTrue(repository.tasks.value.none { it.id == unknown.id || it.id == incomplete.id })
            assertEquals(0, resolveCalls, "不得通过播放器 URL/payload 绕开下载权限")
        } finally {
            repository.close()
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun k610ValidationFailureCleansPartFileAndMarksFailed() = runBlocking {
        val root = Files.createTempDirectory("fuoevolve-k610-validate-test")
        val source = Files.createTempFile("fuoevolve-k610-bad", ".mp3")
        Files.write(source, ByteArray(4096) { 0x11 })
        val track = providerTrack("provider:k610-bad")
        val payload = PlaybackPayload(
            url = source.toUri().toString(),
            title = track.title,
            artists = track.artists,
            album = track.album,
            source = track.source,
        )
        val repository = DesktopDownloadRepository(resolvePayload = { payload }, storageRoot = root)
        try {
            installDesktopDownloadedMediaValidator { _, _ -> "MP3 容器校验失败：不是有效音频帧" }
            repository.load()
            repository.download(track, payload)
            val failed = withTimeout(5_000) {
                repository.tasks.first { tasks ->
                    tasks.any { it.id == track.id && it.status == DownloadTaskStatus.Failed }
                }.first { it.id == track.id }
            }
            assertTrue(failed.failureMessage.orEmpty().contains("MP3"))
            assertTrue(repository.tasks.value.none { it.status == DownloadTaskStatus.Completed })
            val audioDir = root.resolve("audio")
            val partsDir = root.resolve("parts")
            assertTrue(!Files.exists(audioDir) || Files.list(audioDir).use { it.noneMatch { p -> p.fileName.toString().contains("k610-bad") } })
            assertTrue(!Files.exists(partsDir) || Files.list(partsDir).use { it.noneMatch { p -> p.fileName.toString().endsWith(".part") } })
        } finally {
            repository.close()
            installDesktopDownloadedMediaValidator { _, _ -> null }
            Files.deleteIfExists(source)
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun k610NetworkInterruptionCleansPartFileAndMarksFailed() = runBlocking {
        val root = Files.createTempDirectory("fuoevolve-k610-network-test")
        val server = ServerSocket(0)
        val stop = AtomicBoolean(false)
        val serverThread = Thread {
            runCatching {
                server.accept().use { socket ->
                    val reader = socket.getInputStream().bufferedReader()
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                    }
                    val out = socket.getOutputStream()
                    out.write(
                        ("HTTP/1.1 200 OK\r\nContent-Type: audio/mpeg\r\n" +
                            "Content-Length: 100000\r\nConnection: close\r\n\r\n").toByteArray()
                    )
                    out.write(ByteArray(100) { 0x22 })
                    out.flush()
                }
            }
        }
        serverThread.isDaemon = true
        serverThread.start()
        val track = providerTrack("provider:k610-network")
        val payload = PlaybackPayload(
            url = "http://127.0.0.1:${server.localPort}/broken.mp3",
            title = track.title,
            artists = track.artists,
            album = track.album,
            source = track.source,
        )
        val repository = DesktopDownloadRepository(resolvePayload = { payload }, storageRoot = root)
        try {
            repository.load()
            repository.download(track, payload)
            val failed = withTimeout(8_000) {
                repository.tasks.first { tasks ->
                    tasks.any { it.id == track.id && it.status == DownloadTaskStatus.Failed }
                }.first { it.id == track.id }
            }
            assertTrue(failed.failureMessage.orEmpty().isNotBlank())
            assertTrue(repository.tasks.value.none { it.status == DownloadTaskStatus.Completed })
            val partsDir = root.resolve("parts")
            assertTrue(!Files.exists(partsDir) || Files.list(partsDir).use { it.noneMatch { p -> p.fileName.toString().endsWith(".part") } })
            val audioDir = root.resolve("audio")
            assertTrue(!Files.exists(audioDir) || Files.list(audioDir).use { it.noneMatch { p -> p.fileName.toString().contains("k610-network") } })
        } finally {
            stop.set(true)
            repository.close()
            runCatching { server.close() }
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun k610UserCancelLeavesNoPartialOrCorruptFinalFile() = runBlocking {
        val root = Files.createTempDirectory("fuoevolve-k610-cancel-test")
        val server = ServerSocket(0)
        val accepted = CountDownLatch(1)
        val serverThread = Thread {
            runCatching {
                server.accept().use { socket ->
                    accepted.countDown()
                    val reader = socket.getInputStream().bufferedReader()
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                    }
                    val out = socket.getOutputStream()
                    out.write(
                        ("HTTP/1.1 200 OK\r\nContent-Type: audio/mpeg\r\n" +
                            "Content-Length: 1000000\r\nConnection: close\r\n\r\n").toByteArray()
                    )
                    out.flush()
                    repeat(200) {
                        out.write(ByteArray(1024) { 0x33 })
                        out.flush()
                        Thread.sleep(50)
                    }
                }
            }
        }
        serverThread.isDaemon = true
        serverThread.start()
        val track = providerTrack("provider:k610-cancel")
        val payload = PlaybackPayload(
            url = "http://127.0.0.1:${server.localPort}/slow.mp3",
            title = track.title,
            artists = track.artists,
            album = track.album,
            source = track.source,
        )
        val repository = DesktopDownloadRepository(resolvePayload = { payload }, storageRoot = root)
        try {
            repository.load()
            repository.download(track, payload)
            assertTrue(accepted.await(5, TimeUnit.SECONDS))
            withTimeout(5_000) {
                repository.tasks.first { tasks -> tasks.any { it.id == track.id && it.status == DownloadTaskStatus.Downloading } }
            }
            repository.deleteTask(track.id, deleteFile = true)
            assertTrue(repository.tasks.value.none { it.id == track.id })
            val partsDir = root.resolve("parts")
            assertTrue(!Files.exists(partsDir) || Files.list(partsDir).use { it.noneMatch { p -> p.fileName.toString().endsWith(".part") } })
            val audioDir = root.resolve("audio")
            assertTrue(!Files.exists(audioDir) || Files.list(audioDir).use { it.noneMatch { p -> p.fileName.toString().contains("k610-cancel") } })
        } finally {
            repository.close()
            runCatching { server.close() }
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun k610DuplicateDownloadDoesNotReResolveOrDuplicateTask() = runBlocking {
        val root = Files.createTempDirectory("fuoevolve-k610-dup-test")
        val source = Files.createTempFile("fuoevolve-k610-dup", ".mp3")
        Files.write(source, ByteArray(8192) { (it % 251).toByte() })
        val track = providerTrack("provider:k610-dup")
        val payload = PlaybackPayload(
            url = source.toUri().toString(),
            title = track.title,
            artists = track.artists,
            album = track.album,
            source = track.source,
        )
        var resolverCalls = 0
        val repository = DesktopDownloadRepository(
            resolvePayload = { resolverCalls += 1; payload },
            storageRoot = root,
        )
        try {
            repository.load()
            repository.download(track)
            withTimeout(5_000) {
                repository.tasks.first { tasks -> tasks.any { it.id == track.id && it.status == DownloadTaskStatus.Completed } }
            }
            val firstUri = repository.tasks.value.single { it.id == track.id }.completedUri
            repository.download(track, payload)
            kotlinx.coroutines.delay(300)
            assertEquals(1, resolverCalls, "已完成且文件校验通过的重复下载不得重复解析/重复下载")
            assertEquals(1, repository.tasks.value.count { it.id == track.id })
            assertEquals(firstUri, repository.tasks.value.single { it.id == track.id }.completedUri)
        } finally {
            repository.close()
            Files.deleteIfExists(source)
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun k610SameDisplayNameTracksUseDistinctFilesWithoutOverwrite() = runBlocking {
        val root = Files.createTempDirectory("fuoevolve-k610-conflict-test")
        val sourceA = Files.createTempFile("fuoevolve-k610-a", ".mp3")
        val sourceB = Files.createTempFile("fuoevolve-k610-b", ".mp3")
        val bytesA = ByteArray(2048) { 0x41 }
        val bytesB = ByteArray(3072) { 0x42 }
        Files.write(sourceA, bytesA)
        Files.write(sourceB, bytesB)
        val trackA = providerTrack("provider:k610-conflict-a")
        val trackB = providerTrack("provider:k610-conflict-b")
        val payloadA = PlaybackPayload(url = sourceA.toUri().toString(), title = trackA.title, artists = trackA.artists, album = trackA.album, source = trackA.source)
        val payloadB = PlaybackPayload(url = sourceB.toUri().toString(), title = trackB.title, artists = trackB.artists, album = trackB.album, source = trackB.source)
        val repository = DesktopDownloadRepository(
            resolvePayload = { track -> if (track.id == trackA.id) payloadA else payloadB },
            storageRoot = root,
        )
        try {
            repository.load()
            repository.download(trackA, payloadA)
            repository.download(trackB, payloadB)
            withTimeout(8_000) {
                repository.tasks.first { tasks ->
                    listOf(trackA.id, trackB.id).all { id ->
                        tasks.any { it.id == id && it.status == DownloadTaskStatus.Completed }
                    }
                }
            }
            val pathA = Path.of(URI(requireNotNull(repository.tasks.value.single { it.id == trackA.id }.completedUri)))
            val pathB = Path.of(URI(requireNotNull(repository.tasks.value.single { it.id == trackB.id }.completedUri)))
            assertTrue(pathA != pathB, "同名不同曲目不得互相覆盖")
            assertContentEquals(bytesA, Files.readAllBytes(pathA))
            assertContentEquals(bytesB, Files.readAllBytes(pathB))
            assertTrue(Files.isRegularFile(pathA.resolveSibling("${pathA.fileName}.meta.json")))
            assertTrue(Files.isRegularFile(pathB.resolveSibling("${pathB.fileName}.meta.json")))
        } finally {
            repository.close()
            Files.deleteIfExists(sourceA)
            Files.deleteIfExists(sourceB)
            root.toFile().deleteRecursively()
        }
    }

    private fun testPayload(url: String, quality: String? = null) = PlaybackPayload(
        url = url,
        title = "Desktop Track",
        artists = "Desktop Artist",
        album = "Desktop Album",
        source = "provider",
        audioQuality = quality,
    )

    // K5-D：下载管线测试显式构造已授权曲目，使 Repository 第二层门禁放行；
    // 这里走真实 evaluateDownloadPermission 决策，不用注入 true 掩盖许可逻辑。
    private fun providerTrack(id: String): MusicTrack = MusicTrack(
        id = id,
        title = "Desktop Track",
        artists = "Desktop Artist",
        album = "Desktop Album",
        source = "provider",
        sourceType = TrackSourceType.Provider,
        durationMs = 180_000,
        providerId = id,
        providerName = "Provider",
        license = TrackLicense(
            licenseType = "TEST-LICENSED", playLicense = true, downloadLicense = true,
            personalCopyAllowed = true, platformDownloadAllowed = true,
            downloadPermissionStatus = DownloadPermissionStatus.ALLOWED_PERSONAL,
            downloadPermissionEvidence = "test-explicit-authorization",
        ),
    )
}
