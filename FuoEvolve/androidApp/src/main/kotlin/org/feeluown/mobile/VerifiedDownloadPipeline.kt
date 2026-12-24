package org.feeluown.mobile

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.URLEncoder
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.Locale

/** 下载流水线 12 个可追踪步骤。 */
enum class DownloadPipelineStep {
    USER_INITIATED,
    IDENTITY_CHECKED,
    PERMISSION_CHECKED,
    DISK_SPACE_CHECKED,
    TASK_CREATED,
    STREAM_DOWNLOADED,
    HTTP_LENGTH_VERIFIED,
    ACTUAL_BYTES_VERIFIED,
    MEDIA_VERIFIED,
    ATOMIC_COMMITTED,
    INDEX_UPDATED,
    STATE_UPDATED,
}

/** 下载失败分类，供 UI/重试策略与用户可读提示使用。 */
enum class DownloadFailureKind {
    INVALID_IDENTITY,
    PATH_TRAVERSAL,
    PERMISSION_DENIED,
    DISK_SPACE_INSUFFICIENT,
    HTTP_STATUS_ERROR,
    RANGE_MISMATCH,
    CONTENT_LENGTH_MISMATCH,
    STREAM_INTERRUPTED,
    MEDIA_INVALID,
    ATOMIC_COMMIT_FAILED,
}

/** 已核验下载任务终态。 */
enum class VerifiedDownloadStatus {
    COMPLETED,
    FAILED,
}

/** 任务状态快照：只有磁盘原子提交并复核成功后才可能为 [VerifiedDownloadStatus.COMPLETED]。 */
data class VerifiedTaskStateSnapshot(
    val status: VerifiedDownloadStatus,
    val downloadedBytes: Long,
    val totalBytes: Long?,
    val completedUri: String?,
    val failureKind: DownloadFailureKind?,
    val failureMessage: String?,
)

/** HTTP 响应流及状态元数据（不记录或输出完整 URL/query）。 */
data class DownloadHttpStream(
    val inputStream: InputStream,
    val httpStatus: Int = 200,
    val contentLength: Long? = null,
    val contentRange: String? = null,
    val contentType: String? = null,
) : java.io.Closeable {
    override fun close() {
        inputStream.close()
    }
}

/** 一次可核验下载请求的全部声明信息。 */
data class VerifiedDownloadSpec(
    val taskId: String,
    val track: MusicTrack,
    val directory: File,
    val fileName: String,
    val format: String,
    val expectedTotalBytes: Long,
    val expectedContentLength: Long? = null,
    /** 外部恢复元数据指定的目标文件名（仅文件名，不含路径）；非空时优先沿用。 */
    val resumeTargetFileName: String? = null,
)

/** 流水线结果：成功与失败都包含已执行步骤轨迹、任务状态快照与可读原因。 */
data class VerifiedDownloadResult(
    val status: VerifiedDownloadStatus,
    val targetFile: File?,
    val partFile: File?,
    val completedSteps: List<DownloadPipelineStep>,
    val failureKind: DownloadFailureKind?,
    val failureMessage: String?,
    val resumable: Boolean,
    val downloadedBytes: Long,
    val totalBytes: Long,
    val didRestartFromBeginning: Boolean,
    val indexCallbackFailure: String?,
    val taskState: VerifiedTaskStateSnapshot,
)

/**
 * 文件名清洗、Windows 保留名规避、冲突去重与防路径穿越工具。
 */
object DownloadFileNaming {
    private val RESERVED_WINDOWS_NAMES = setOf(
        "CON", "PRN", "AUX", "NUL",
        "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
        "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9",
    )
    private val ILLEGAL_CHARS = Regex("[\\\\/:*?\"<>|]")
    private val MULTI_DOTS = Regex("\\.{2,}")

    /** 清洗基础名（不含扩展名）：去除非法字符与控制字符、保留名加前缀、截断并在空名时回退 hash。 */
    fun sanitizeBaseName(
        raw: String,
        fallbackSeed: String = "track",
        maxLength: Int = 80,
    ): String {
        val cleaned = raw
            .filterNot { it.code < 32 || it.code == 127 }
            .replace(ILLEGAL_CHARS, "_")
            .replace(MULTI_DOTS, ".")
            .trimStart('.', ' ')
            .trimEnd('.', ' ')
            .take(maxLength.coerceAtLeast(1))
            .trimEnd('.', ' ')
        // 仅由非法字符替换而来的 "_" 序列不是有效曲目名，必须回退到稳定 seed，
        // 避免把 "///" 之类输入保存为 "___.mp3"。
        val meaningful = cleaned.takeIf { it.any(Char::isLetterOrDigit) }.orEmpty()
        val withReservedGuard = if (isReservedWindowsName(meaningful)) "_$meaningful" else meaningful
        return withReservedGuard.ifBlank {
            "track_${sha256Hex(fallbackSeed).take(16)}"
        }
    }

    /** 生成安全的完整音频文件名，整体长度不超过 [maxTotalLength]（默认 80 字符）。 */
    fun sanitizeFileName(
        rawFileName: String,
        fallbackExtension: String = "mp3",
        fallbackSeed: String = "track",
        maxTotalLength: Int = 80,
    ): String {
        val rawExt = rawFileName.substringAfterLast('.', "")
            .lowercase(Locale.ROOT)
            .filter { it.isLetterOrDigit() }
            .take(10)
        val ext = rawExt.ifBlank {
            fallbackExtension.lowercase(Locale.ROOT).filter { it.isLetterOrDigit() }.take(10).ifBlank { "mp3" }
        }
        val rawBase = if (rawFileName.contains('.')) rawFileName.substringBeforeLast('.') else rawFileName
        val baseLimit = (maxTotalLength - ext.length - 1).coerceAtLeast(8)
        val base = sanitizeBaseName(rawBase, fallbackSeed, baseLimit)
        return "$base.$ext"
    }

    /** 拒绝路径穿越与分隔符，并校验最终 canonicalPath 必须直接位于 [directory] 内。 */
    fun resolveSafeChild(directory: File, fileName: String): File {
        require(fileName.isNotBlank()) { "文件名不能为空" }
        require(!fileName.contains("..")) { "文件名不得包含 .." }
        require(!fileName.contains('/') && !fileName.contains('\\')) { "文件名不得包含路径分隔符" }
        require(!fileName.any { it.code < 32 || it.code == 127 }) { "文件名不得包含控制字符" }
        val canonicalDir = directory.canonicalFile
        val candidate = File(canonicalDir, fileName).canonicalFile
        require(candidate.parentFile == canonicalDir && candidate != canonicalDir) {
            "目标路径越界"
        }
        require(candidate.path.startsWith(canonicalDir.path + File.separator)) {
            "目标路径不在下载目录内"
        }
        return candidate
    }

    /** 同名不同曲去重：若目标文件已存在，追加曲目身份短 hash（仍冲突再加序号），绝不互相覆盖。 */
    fun deduplicateFile(directory: File, fileName: String, identity: String): File {
        val first = resolveSafeChild(directory, fileName)
        if (!first.exists()) return first
        val dot = fileName.lastIndexOf('.')
        val base = if (dot > 0) fileName.substring(0, dot) else fileName
        val ext = if (dot > 0) fileName.substring(dot + 1) else "mp3"
        val shortHash = sha256Hex(identity).take(8)
        for (attempt in 1..10_000) {
            val suffix = if (attempt == 1) "-$shortHash" else "-$shortHash-$attempt"
            val trimmedBase = base.take((79 - ext.length - suffix.length).coerceAtLeast(1))
            val candidate = resolveSafeChild(directory, "$trimmedBase$suffix.$ext")
            if (!candidate.exists()) return candidate
        }
        error("无法生成不冲突的文件名")
    }

    private fun isReservedWindowsName(baseName: String): Boolean {
        if (baseName.isBlank()) return false
        val stem = baseName.substringBefore('.').trimEnd('.', ' ').uppercase(Locale.ROOT)
        return stem in RESERVED_WINDOWS_NAMES || stem.matches(Regex("(COM|LPT)\\d", RegexOption.IGNORE_CASE))
    }
}

internal fun sha256Hex(value: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
    return digest.joinToString("") { byte -> (byte.toInt() and 0xFF).toString(16).padStart(2, '0') }
}

/** 声明格式的音频头校验：拒绝 HTML/XML 错误页、空壳与格式不匹配的垃圾字节。 */
object MediaFormatValidator {
    private val SUPPORTED_FORMATS = setOf("mp3", "flac", "m4a", "mp4", "ogg", "wav")

    fun normalizeFormat(format: String): String {
        val normalized = format.trim().lowercase(Locale.ROOT)
        return if (normalized == "m4s") "m4a" else normalized
    }

    fun isSupportedFormat(format: String): Boolean = normalizeFormat(format) in SUPPORTED_FORMATS

    fun isValidAudioFile(file: File, format: String): Boolean {
        if (!file.isFile || file.length() < 12L) return false
        val header = readHeader(file, 64) ?: return false
        return matchesHeader(header, normalizeFormat(format), file.length())
    }

    /** 校验已知扩展名的格式头；扩展名未知时回退为「匹配任一支持的音频格式头」。 */
    fun matchesHeaderOrAny(header: ByteArray, formatExtension: String, totalSize: Long): Boolean {
        val format = normalizeFormat(formatExtension)
        return if (format in SUPPORTED_FORMATS) {
            matchesHeader(header, format, totalSize)
        } else {
            matchesAnyHeader(header, totalSize)
        }
    }

    fun matchesAnyHeader(header: ByteArray, totalSize: Long): Boolean =
        SUPPORTED_FORMATS.any { matchesHeader(header, it, totalSize) }

    fun matchesHeader(header: ByteArray, format: String, totalSize: Long): Boolean {
        if (totalSize < 12L || header.size < 4) return false
        if (looksLikeMarkupOrTextError(header)) return false
        return when (normalizeFormat(format)) {
            "mp3" -> isMp3Header(header, totalSize)
            // K6.23：FLAC 必须通过完整 STREAMINFO 字段校验，仅凭 fLaC 四字节不视为合法音频文件。
            "flac" -> AudioFileQualityParser.detect(header)?.let { it.codec == "FLAC" && it.isLossless } == true
            "m4a", "mp4" -> isMp4Header(header, totalSize)
            "ogg" -> header.startsWithAscii("OggS")
            "wav" -> header.size >= 12 &&
                header.copyOfRange(0, 4).decodeToString() == "RIFF" &&
                header.copyOfRange(8, 12).decodeToString() == "WAVE"
            else -> false
        }
    }

    private fun looksLikeMarkupOrTextError(header: ByteArray): Boolean {
        var index = 0
        if (header.size >= 3 &&
            header[0] == 0xEF.toByte() && header[1] == 0xBB.toByte() && header[2] == 0xBF.toByte()
        ) {
            index = 3
        }
        while (index < header.size && (header[index] == ' '.code.toByte() || header[index] == '\n'.code.toByte() ||
                header[index] == '\r'.code.toByte() || header[index] == '\t'.code.toByte())
        ) {
            index++
        }
        return index < header.size && header[index] == '<'.code.toByte()
    }

    private fun isMp3Header(header: ByteArray, totalSize: Long): Boolean {
        val hasFrameSync = (header[0].toInt() and 0xFF) == 0xFF &&
            (header[1].toInt() and 0xE0) == 0xE0 &&
            (header[1].toInt() and 0x06) != 0
        if (hasFrameSync) return true
        if (!header.startsWithAscii("ID3") || header.size < 10) return false
        val version = header[3].toInt() and 0xFF
        val flags = header[5].toInt() and 0xFF
        if (version !in 2..4 || flags and 0x0F != 0) return false
        var tagSize = 0
        for (index in 6..9) {
            val byte = header[index].toInt() and 0xFF
            if (byte and 0x80 != 0) return false
            tagSize = (tagSize shl 7) or byte
        }
        val footer = if (flags and 0x10 != 0) 10L else 0L
        return 10L + tagSize + footer <= totalSize
    }

    private fun isMp4Header(header: ByteArray, totalSize: Long): Boolean {
        if (header.size < 12 || !header.copyOfRange(4, 8).decodeToString().equals("ftyp")) return false
        val boxSize = ((header[0].toLong() and 0xFF) shl 24) or
            ((header[1].toLong() and 0xFF) shl 16) or
            ((header[2].toLong() and 0xFF) shl 8) or
            (header[3].toLong() and 0xFF)
        return boxSize == 0L || boxSize in 8L..totalSize
    }

    private fun ByteArray.startsWithAscii(prefix: String): Boolean {
        if (size < prefix.length) return false
        return prefix.indices.all { this[it] == prefix[it].code.toByte() }
    }

    private fun readHeader(file: File, maxBytes: Int): ByteArray? = runCatching {
        FileInputStream(file).use { input ->
            val buffer = ByteArray(maxBytes)
            var offset = 0
            while (offset < maxBytes) {
                val read = input.read(buffer, offset, maxBytes - offset)
                if (read < 0) break
                offset += read
            }
            buffer.copyOf(offset)
        }
    }.getOrNull()
}

/** 可持久化的续传检查点元数据；序列化为纯文本键值行，不含 URL 或 Token。 */
data class DownloadResumeCheckpoint(
    val taskId: String,
    val targetFileName: String,
    val totalBytes: Long,
    val partBytes: Long,
    val validator: String? = null,
) {
    /** 序列化为可持久化字符串。 */
    fun serialize(): String = listOf(
        "v=1",
        "taskId=${encode(taskId)}",
        "targetFileName=${encode(targetFileName)}",
        "totalBytes=$totalBytes",
        "partBytes=$partBytes",
        "validator=${encode(validator.orEmpty())}",
    ).joinToString("\n")

    /** 返回同目录下的 `.part` 临时文件（已校验路径不越界）。 */
    fun partFile(directory: File): File {
        DownloadFileNaming.resolveSafeChild(directory, targetFileName)
        val dir = directory.canonicalFile
        val part = File(dir, ".$targetFileName.part").canonicalFile
        require(part.parentFile == dir) { "临时文件路径越界" }
        return part
    }

    /** 重启后以磁盘 `.part` 实际大小作为续传起点；`.part` 缺失或超过总长时安全从 0 开始。 */
    fun resumeOffsetIn(directory: File): Long {
        val part = runCatching { partFile(directory) }.getOrNull() ?: return 0L
        if (!part.isFile) return 0L
        val actual = part.length()
        return if (actual in 1 until totalBytes) actual else 0L
    }

    companion object {
        /** 从序列化文本恢复；损坏或被篡改（含路径穿越文件名）时返回 null。 */
        fun deserialize(text: String): DownloadResumeCheckpoint? = runCatching {
            val map = text.lineSequence()
                .map { it.trim() }
                .filter { it.isNotBlank() }
                .associate { line ->
                    val key = line.substringBefore('=')
                    val value = line.substringAfter('=', "")
                    key to value
                }
            if (map["v"] != "1") return null
            val taskId = decode(map["taskId"].orEmpty())
            val targetFileName = decode(map["targetFileName"].orEmpty())
            val totalBytes = map["totalBytes"]?.toLongOrNull() ?: return null
            val partBytes = map["partBytes"]?.toLongOrNull() ?: return null
            if (taskId.isBlank() || targetFileName.isBlank() || totalBytes <= 0L || partBytes < 0L) return null
            if (targetFileName.contains("..") || targetFileName.contains('/') || targetFileName.contains('\\')) return null
            DownloadResumeCheckpoint(
                taskId = taskId,
                targetFileName = targetFileName,
                totalBytes = totalBytes,
                partBytes = partBytes,
                validator = decode(map["validator"].orEmpty()).takeIf { it.isNotBlank() },
            )
        }.getOrNull()

        private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")
        private fun decode(value: String): String = URLDecoder.decode(value, "UTF-8")
    }
}

/** 默认同目录原子提交（优先反射调用 NIO ATOMIC_MOVE，API<26 退化为同目录 rename）。 */
fun atomicMoveDownloadFile(source: File, target: File) {
    if (!source.isFile) throw IOException("临时文件不存在，无法提交")
    if (target.exists() && !target.isFile) throw IOException("提交目标不是普通文件")
    if (NioAtomicMover.available) {
        NioAtomicMover.move(source, target)
        return
    }
    // API 24/25 无 java.nio.file：同目录 rename 在 POSIX 上为原子替换；目标已存在时先移除避免失败。
    if (target.exists() && !target.delete()) throw IOException("无法移除旧目标文件，拒绝非原子覆盖")
    if (!source.renameTo(target)) throw IOException("原子提交失败")
}

/**
 * 以反射方式使用 java.nio.file.Files.move（API 26+），避免 minSdk 24 的 Lint NewApi 报错。
 * 在 API<26 设备上 java.nio.file 类不存在，[available] 为 false，自动回退到同目录 rename。
 */
private object NioAtomicMover {
    private val filesClass = runCatching { Class.forName("java.nio.file.Files") }.getOrNull()
    private val pathsClass = runCatching { Class.forName("java.nio.file.Paths") }.getOrNull()
    private val copyOptionClass = runCatching { Class.forName("java.nio.file.CopyOption") }.getOrNull()
    private val standardCopyOptionClass = runCatching { Class.forName("java.nio.file.StandardCopyOption") }.getOrNull()
    private val pathClass = runCatching { Class.forName("java.nio.file.Path") }.getOrNull()

    val available: Boolean = filesClass != null && pathsClass != null &&
        copyOptionClass != null && standardCopyOptionClass != null && pathClass != null

    fun move(source: File, target: File) {
        if (!available) throw IOException("当前系统不支持 NIO 原子提交")
        val getPath = pathsClass!!.getMethod("get", String::class.java, Array<String>::class.java)
        val sourcePath = getPath.invoke(null, source.absolutePath, emptyArray<String>())
        val targetPath = getPath.invoke(null, target.absolutePath, emptyArray<String>())
        val replaceExisting = standardCopyOptionClass!!.getField("REPLACE_EXISTING").get(null)
        val atomicMove = standardCopyOptionClass.getField("ATOMIC_MOVE").get(null)
        val optionArrayType = java.lang.reflect.Array.newInstance(copyOptionClass, 0).javaClass
        val move = filesClass!!.getMethod("move", pathClass, pathClass, optionArrayType)
        val atomicOptions = java.lang.reflect.Array.newInstance(copyOptionClass, 2)
        java.lang.reflect.Array.set(atomicOptions, 0, replaceExisting)
        java.lang.reflect.Array.set(atomicOptions, 1, atomicMove)
        try {
            move.invoke(null, sourcePath, targetPath, atomicOptions)
        } catch (primary: java.lang.reflect.InvocationTargetException) {
            val cause = primary.targetException
            val unsupported = cause is UnsupportedOperationException ||
                cause.javaClass.simpleName == "AtomicMoveNotSupportedException"
            if (!unsupported) throw cause
            val fallbackOptions = java.lang.reflect.Array.newInstance(copyOptionClass, 1)
            java.lang.reflect.Array.set(fallbackOptions, 0, replaceExisting)
            try {
                move.invoke(null, sourcePath, targetPath, fallbackOptions)
            } catch (_: java.lang.reflect.InvocationTargetException) {
                throw cause
            }
        }
    }
}

/**
 * K6.22-E 可测试的下载落盘流水线核心（纯 JVM，不依赖 Android Context）。
 *
 * 顺序执行：用户发起 → 身份 → 权限 → 磁盘 → 建任务 → 流式下载 → HTTP 与声明长度校验 →
 * 实际字节校验 → 媒体可解析性 → 原子提交 → 更新本地音乐索引回调 → 更新任务状态。
 * 任何失败都不会留下看似 COMPLETED 的目标文件或任务状态。
 */
class VerifiedDownloadPipeline {
    fun execute(
        spec: VerifiedDownloadSpec,
        availableSpaceBytes: () -> Long,
        openStream: (resumeOffset: Long) -> DownloadHttpStream,
        mediaValidator: (File, String) -> Boolean = MediaFormatValidator::isValidAudioFile,
        commitAction: (File, File) -> Unit = ::atomicMoveDownloadFile,
        onLocalIndexUpdated: (File) -> Unit = {},
    ): VerifiedDownloadResult {
        val steps = mutableListOf(DownloadPipelineStep.USER_INITIATED)

        // 2. 身份与目标路径校验（拒绝路径穿越、分隔符与越界 canonicalPath）。
        if (spec.taskId.isBlank() || spec.track.id.isBlank()) {
            return failure(DownloadFailureKind.INVALID_IDENTITY, "曲目身份缺失，无法创建下载任务", false, steps, null, spec.expectedTotalBytes)
        }
        val rawName = spec.resumeTargetFileName ?: spec.fileName
        if (spec.fileName.contains("..") || spec.fileName.contains('/') || spec.fileName.contains('\\') ||
            File(spec.fileName).isAbsolute
        ) {
            return failure(
                DownloadFailureKind.PATH_TRAVERSAL,
                "目标文件名包含路径分隔符或路径穿越，已拒绝",
                false, steps, null, spec.expectedTotalBytes,
            )
        }
        val targetDir = try {
            val dir = spec.directory.canonicalFile
            require(!dir.exists() || dir.isDirectory) { "目标下载目录不是文件夹" }
            val preferredName = if (rawName == spec.fileName && spec.resumeTargetFileName == null) DownloadFileNaming.sanitizeFileName(
                rawFileName = spec.fileName,
                fallbackExtension = spec.format,
                fallbackSeed = "${spec.track.source}:${spec.track.id}",
            ) else rawName
            val firstCandidate = DownloadFileNaming.resolveSafeChild(dir, preferredName)
            // 同名不同曲绝不互相覆盖：新下载遇到已存在的**有效音频**时按曲目身份追加短 hash；
            // 若已有文件损坏则沿用原路径以便重下修复；显式恢复元数据仍沿用原文件名以保证断点续传。
            val existingIsValidAudio = firstCandidate.exists() &&
                runCatching { mediaValidator(firstCandidate, spec.format) }.getOrDefault(false)
            if (spec.resumeTargetFileName == null && existingIsValidAudio) {
                DownloadFileNaming.deduplicateFile(
                    dir,
                    preferredName,
                    identity = "${spec.track.source}:${spec.track.id}:${spec.track.title}",
                )
            } else {
                firstCandidate
            }
        } catch (error: Exception) {
            return failure(DownloadFailureKind.PATH_TRAVERSAL, "目标文件名或路径不合法，已拒绝写入", false, steps, null, spec.expectedTotalBytes)
        }
        steps += DownloadPipelineStep.IDENTITY_CHECKED

        // 3. 权限门禁（逐曲 fail-closed，证据不全同样拒绝）。
        val permission = evaluateStrictDownloadPermission(spec.track)
        if (!permission.allowed) {
            return failure(
                DownloadFailureKind.PERMISSION_DENIED,
                permission.reason ?: "该曲目许可不允许下载",
                false, steps, null, spec.expectedTotalBytes,
            )
        }
        steps += DownloadPipelineStep.PERMISSION_CHECKED

        val partFile = try {
            File(targetDir.parentFile, ".${targetDir.name}.part").canonicalFile.also {
                require(it.parentFile == spec.directory.canonicalFile)
            }
        } catch (error: Exception) {
            return failure(DownloadFailureKind.PATH_TRAVERSAL, "临时文件路径校验失败", false, steps, null, spec.expectedTotalBytes)
        }

        if (spec.expectedTotalBytes <= 0L) {
            return failure(DownloadFailureKind.CONTENT_LENGTH_MISMATCH, "声明的文件总大小无效", false, steps, partFile, spec.expectedTotalBytes)
        }

        // 4. 磁盘空间检查：空间不足立即拒绝，不创建 .part 也不建目标文件。
        val existingPartLength = if (partFile.isFile) partFile.length() else 0L
        val initialResumeOffset = if (existingPartLength in 1 until spec.expectedTotalBytes) existingPartLength else 0L
        val neededBytes = spec.expectedTotalBytes - initialResumeOffset
        val availableBytes = runCatching { availableSpaceBytes() }.getOrDefault(0L)
        if (availableBytes < neededBytes) {
            return failure(
                DownloadFailureKind.DISK_SPACE_INSUFFICIENT,
                "磁盘可用空间不足，无法完成下载",
                false, steps, partFile, spec.expectedTotalBytes,
            )
        }
        steps += DownloadPipelineStep.DISK_SPACE_CHECKED

        // 5. 建任务（确保目录存在，记录检查点信息，但不创建完成文件）。
        try {
            val dir = partFile.parentFile
            if (!dir.exists() && !dir.mkdirs()) {
                return failure(DownloadFailureKind.PATH_TRAVERSAL, "无法创建下载目录", false, steps, partFile, spec.expectedTotalBytes)
            }
        } catch (error: Exception) {
            return failure(DownloadFailureKind.PATH_TRAVERSAL, "创建下载目录失败", false, steps, partFile, spec.expectedTotalBytes)
        }
        steps += DownloadPipelineStep.TASK_CREATED

        val resumeOffset = initialResumeOffset
        if (partFile.exists() && resumeOffset == 0L) {
            // 残留大小超出总长度的异常 .part 不用于续传，清掉后从头下载。
            runCatching { partFile.delete() }
        }

        // 6-7. 流式下载与 HTTP / Content-Range / Content-Length 校验。
        val stream = try {
            openStream(resumeOffset)
        } catch (error: Exception) {
            return failure(
                DownloadFailureKind.STREAM_INTERRUPTED,
                "无法连接下载服务器，稍后重试可继续下载",
                true, steps, partFile, spec.expectedTotalBytes,
            )
        }

        var didRestartFromBeginning = false
        stream.use { response ->
            if (response.httpStatus != 200 && response.httpStatus != 206) {
                return failure(
                    DownloadFailureKind.HTTP_STATUS_ERROR,
                    "下载服务器返回错误状态 HTTP ${response.httpStatus}",
                    response.httpStatus >= 500, steps, partFile, spec.expectedTotalBytes,
                )
            }

            val responseLength = response.contentLength?.takeIf { it >= 0L }
            var append = false
            var startOffset = 0L

            if (resumeOffset > 0L && response.httpStatus == 206) {
                val range = parseContentRange(response.contentRange)
                if (range == null || range.first != resumeOffset ||
                    range.second != spec.expectedTotalBytes - 1L ||
                    (range.third != null && range.third != spec.expectedTotalBytes)
                ) {
                    return failure(
                        DownloadFailureKind.RANGE_MISMATCH,
                        "服务器返回的 Content-Range 与断点偏移不一致，已拒绝拼接文件",
                        true, steps, partFile, spec.expectedTotalBytes,
                    )
                }
                val expectedBody = spec.expectedTotalBytes - resumeOffset
                if (responseLength != null && responseLength != expectedBody) {
                    runCatching { partFile.delete() }
                    return failure(
                        DownloadFailureKind.CONTENT_LENGTH_MISMATCH,
                        "续传响应的 Content-Length 与剩余文件大小不一致",
                        false, steps, partFile, spec.expectedTotalBytes, didRestartFromBeginning = false,
                    )
                }
                append = true
                startOffset = resumeOffset
            } else if (response.httpStatus == 206) {
                val range = parseContentRange(response.contentRange)
                if (range == null || range.first != 0L || range.second != spec.expectedTotalBytes - 1L ||
                    (range.third != null && range.third != spec.expectedTotalBytes)
                ) {
                    return failure(
                        DownloadFailureKind.RANGE_MISMATCH,
                        "服务器返回的 Content-Range 与文件总大小不一致",
                        false, steps, partFile, spec.expectedTotalBytes,
                    )
                }
                if (responseLength != null && responseLength != spec.expectedTotalBytes) {
                    runCatching { partFile.delete() }
                    return failure(
                        DownloadFailureKind.CONTENT_LENGTH_MISMATCH,
                        "响应 Content-Length 与声明文件大小不符",
                        false, steps, partFile, spec.expectedTotalBytes,
                    )
                }
            } else {
                // HTTP 200：服务器不支持 Range（或未请求 Range），安全从头覆盖，绝不向旧 .part 追加。
                if (resumeOffset > 0L) didRestartFromBeginning = true
                if (responseLength != null && responseLength != spec.expectedTotalBytes) {
                    runCatching { partFile.delete() }
                    return failure(
                        DownloadFailureKind.CONTENT_LENGTH_MISMATCH,
                        "响应 Content-Length 与期望文件总大小不符",
                        false, steps, partFile, spec.expectedTotalBytes, didRestartFromBeginning,
                    )
                }
            }

            spec.expectedContentLength?.let { declared ->
                if (declared != spec.expectedTotalBytes - startOffset && declared != spec.expectedTotalBytes) {
                    runCatching { partFile.delete() }
                    return failure(
                        DownloadFailureKind.CONTENT_LENGTH_MISMATCH,
                        "期望 Content-Length 与实际文件大小不符",
                        false, steps, partFile, spec.expectedTotalBytes, didRestartFromBeginning,
                    )
                }
            }

            var sessionBytes = 0L
            try {
                FileOutputStream(partFile, append).use { output ->
                    if (append && partFile.length() != startOffset) {
                        throw IOException("临时文件长度在写入前发生变化")
                    }
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    while (true) {
                        val read = response.inputStream.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        sessionBytes += read
                    }
                    output.fd.sync()
                }
            } catch (error: Exception) {
                return failure(
                    DownloadFailureKind.STREAM_INTERRUPTED,
                    "下载过程中断（网络异常），可从断点继续",
                    true, steps, partFile, spec.expectedTotalBytes, didRestartFromBeginning,
                )
            }

            steps += DownloadPipelineStep.STREAM_DOWNLOADED

            val expectedSessionBytes = spec.expectedTotalBytes - startOffset
            if (sessionBytes != expectedSessionBytes ||
                (responseLength != null && sessionBytes != responseLength)
            ) {
                runCatching { partFile.delete() }
                return failure(
                    DownloadFailureKind.CONTENT_LENGTH_MISMATCH,
                    "下载流字节数与声明 Content-Length 不一致，已清理不完整文件",
                    false, steps, partFile, spec.expectedTotalBytes, didRestartFromBeginning,
                )
            }
            steps += DownloadPipelineStep.HTTP_LENGTH_VERIFIED

            // 8. 实际落盘字节校验。
            val actualSize = partFile.length()
            if (actualSize != spec.expectedTotalBytes) {
                runCatching { partFile.delete() }
                return failure(
                    DownloadFailureKind.CONTENT_LENGTH_MISMATCH,
                    "落盘文件字节数与期望总大小不一致，已清理",
                    false, steps, partFile, spec.expectedTotalBytes, didRestartFromBeginning,
                )
            }
            steps += DownloadPipelineStep.ACTUAL_BYTES_VERIFIED

            // 9. 媒体可解析性（拒绝 text/html、HTML 错误页与垃圾字节）。
            val contentTypeInvalid = response.contentType?.substringBefore(';')?.trim()
                ?.equals("text/html", ignoreCase = true) == true
            if (contentTypeInvalid || !runCatching { mediaValidator(partFile, spec.format) }.getOrDefault(false)) {
                runCatching { partFile.delete() }
                return failure(
                    DownloadFailureKind.MEDIA_INVALID,
                    "下载内容不是有效的音频文件，已拒绝保存",
                    false, steps, partFile, spec.expectedTotalBytes, didRestartFromBeginning,
                )
            }
            steps += DownloadPipelineStep.MEDIA_VERIFIED

            // 10. 原子提交：同目录 .part → 目标文件。
            try {
                commitAction(partFile, targetDir)
            } catch (error: Exception) {
                runCatching { partFile.delete() }
                return failure(
                    DownloadFailureKind.ATOMIC_COMMIT_FAILED,
                    "下载文件提交失败，临时文件已清理",
                    false, steps, partFile, spec.expectedTotalBytes, didRestartFromBeginning,
                )
            }
            if (!targetDir.isFile || targetDir.length() != spec.expectedTotalBytes) {
                runCatching { if (targetDir.isFile) targetDir.delete() }
                runCatching { partFile.delete() }
                return failure(
                    DownloadFailureKind.ATOMIC_COMMIT_FAILED,
                    "提交后的文件校验未通过",
                    false, steps, partFile, spec.expectedTotalBytes, didRestartFromBeginning,
                )
            }
            steps += DownloadPipelineStep.ATOMIC_COMMITTED

            // 11. 更新本地音乐索引回调（回调失败不伪造文件不存在，但如实记录）。
            var indexFailure: String? = null
            try {
                onLocalIndexUpdated(targetDir)
            } catch (_: Exception) {
                indexFailure = "本地音乐索引刷新回调异常，请稍后手动刷新"
            }
            steps += DownloadPipelineStep.INDEX_UPDATED

            // 12. 更新任务状态为 COMPLETED。
            steps += DownloadPipelineStep.STATE_UPDATED
            val completedUri = targetDir.toURI().toString()
            return VerifiedDownloadResult(
                status = VerifiedDownloadStatus.COMPLETED,
                targetFile = targetDir,
                partFile = partFile,
                completedSteps = steps.toList(),
                failureKind = null,
                failureMessage = null,
                resumable = false,
                downloadedBytes = spec.expectedTotalBytes,
                totalBytes = spec.expectedTotalBytes,
                didRestartFromBeginning = didRestartFromBeginning,
                indexCallbackFailure = indexFailure,
                taskState = VerifiedTaskStateSnapshot(
                    status = VerifiedDownloadStatus.COMPLETED,
                    downloadedBytes = spec.expectedTotalBytes,
                    totalBytes = spec.expectedTotalBytes,
                    completedUri = completedUri,
                    failureKind = null,
                    failureMessage = null,
                ),
            )
        }
    }

    private fun failure(
        kind: DownloadFailureKind,
        message: String,
        resumable: Boolean,
        steps: MutableList<DownloadPipelineStep>,
        partFile: File?,
        totalBytes: Long,
        didRestartFromBeginning: Boolean = false,
    ): VerifiedDownloadResult {
        if (steps.lastOrNull() != DownloadPipelineStep.STATE_UPDATED) {
            steps += DownloadPipelineStep.STATE_UPDATED
        }
        val remainingBytes = partFile?.takeIf { it.isFile }?.length() ?: 0L
        return VerifiedDownloadResult(
            status = VerifiedDownloadStatus.FAILED,
            targetFile = null,
            partFile = partFile,
            completedSteps = steps.toList(),
            failureKind = kind,
            failureMessage = message,
            resumable = resumable,
            downloadedBytes = remainingBytes,
            totalBytes = totalBytes,
            didRestartFromBeginning = didRestartFromBeginning,
            indexCallbackFailure = null,
            taskState = VerifiedTaskStateSnapshot(
                status = VerifiedDownloadStatus.FAILED,
                downloadedBytes = remainingBytes,
                totalBytes = totalBytes.takeIf { it > 0L },
                completedUri = null,
                failureKind = kind,
                failureMessage = message,
            ),
        )
    }

    /** 返回 Triple(start, endInclusive, totalBytesOrNull)。 */
    private fun parseContentRange(header: String?): Triple<Long, Long, Long?>? {
        if (header.isNullOrBlank()) return null
        val match = CONTENT_RANGE_PATTERN.matchEntire(header.trim()) ?: return null
        val start = match.groupValues[1].toLongOrNull() ?: return null
        val end = match.groupValues[2].toLongOrNull() ?: return null
        val total = match.groupValues[3].takeUnless { it == "*" }?.toLongOrNull()
        if (start < 0L || end < start) return null
        return Triple(start, end, total)
    }

    private companion object {
        val CONTENT_RANGE_PATTERN = Regex("bytes (\\d+)-(\\d+)/(\\d+|\\*)", RegexOption.IGNORE_CASE)
    }
}
