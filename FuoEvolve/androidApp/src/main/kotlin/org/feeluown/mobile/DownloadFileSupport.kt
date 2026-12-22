package org.feeluown.mobile

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/** 损坏索引备份的状态；FAIL 只记录日志，不把内部路径展示给用户。 */
enum class CorruptBackupStatus {
    NO_FILE,
    BACKED_UP,
    FAILED,
}

data class CorruptBackupResult(
    val status: CorruptBackupStatus,
    val file: File? = null,
    /** 仅供日志使用的简短原因，绝不包含完整路径或堆栈。 */
    val reason: String? = null,
)

/** 原子替换的实际方式；调用方据此区分真正的原子替换与备份恢复。 */
enum class FileReplaceOutcome {
    ATOMIC,
    NON_ATOMIC_REPLACE,
    BACKUP_RECOVERED,
}

/**
 * 下载索引与音频文件写入的底层文件操作。
 *
 * 与 Android Framework 解耦，便于在 JVM 单元测试中验证原子写入、损坏备份和流式 ID3 前置写入。
 */
internal object DownloadFileSupport {
    private const val ID3_HEADER_SIZE = 10
    private val BACKUP_COUNTER = AtomicLong()
    private val BACKUP_TIMESTAMP = SimpleDateFormat("yyyyMMdd'T'HHmmssSSS", Locale.US)

    /** 通过同目录临时文件 + fsync + 原子 rename 替换文本文件，避免进程中断留下半截 JSON。 */
    fun writeTextAtomically(file: File, content: String): FileReplaceOutcome {
        val directory = file.parentFile ?: error("目标文件没有父目录：${file.name}")
        if (!directory.exists() && !directory.mkdirs()) {
            error("无法创建目录：${directory.name}")
        }
        val temp = File(directory, ".${file.name}.${System.nanoTime()}.tmp")
        try {
            FileOutputStream(temp).use { output ->
                output.write(content.toByteArray(Charsets.UTF_8))
                output.fd.sync()
            }
            return replaceFile(temp, file)
        } finally {
            if (temp.exists()) temp.delete()
        }
    }

    /**
     * 把损坏的索引文件改名保留为唯一 `.corrupt.<timestamp>.<n>` 文件。
     *
     * 不覆盖旧备份、不删除原始索引；改名失败时原文件保持原样，返回可识别的 [CorruptBackupStatus.FAILED]。
     * [backupOverride] 只用于测试注入故障路径，生产调用始终使用唯一名称。
     */
    fun backupCorrupt(file: File): CorruptBackupResult = backupCorrupt(file, null)

    internal fun backupCorrupt(file: File, backupOverride: File?): CorruptBackupResult {
        if (!file.isFile) return CorruptBackupResult(CorruptBackupStatus.NO_FILE)
        val backup = backupOverride ?: File(
            file.parentFile,
            "${file.name}.corrupt.${BACKUP_TIMESTAMP.format(System.currentTimeMillis())}.${BACKUP_COUNTER.incrementAndGet()}",
        )
        return if (file.renameTo(backup)) {
            CorruptBackupResult(CorruptBackupStatus.BACKED_UP, backup)
        } else {
            // renameTo 失败时 file 仍是原文件；绝不在这里删除它。
            CorruptBackupResult(CorruptBackupStatus.FAILED, reason = "损坏索引备份失败")
        }
    }

    /**
     * 返回文件开头已有 ID3v2 标签的总字节数。
     *
     * 头部损坏、版本不合法、synchsafe 字节非法、footer 非法或声明长度超过文件实际长度时返回 0，
     * 保证音频主体不会被当成旧标签跳过。
     */
    fun id3v2TagLength(file: File): Long {
        if (!file.isFile || file.length() < ID3_HEADER_SIZE) return 0L
        val header = ByteArray(ID3_HEADER_SIZE)
        try {
            RandomAccessFile(file, "r").use { input -> input.readFully(header) }
        } catch (_: IOException) {
            return 0L
        }
        if (!isId3Identifier(header)) return 0L
        val majorVersion = header[3].toInt() and 0xFF
        if (majorVersion !in 2..4) return 0L
        // ID3v2.4 起支持 footer；其他位保留，置位说明头部不可信。
        val flags = header[5].toInt() and 0xFF
        if (flags and 0x0F != 0) return 0L
        val hasFooter = flags and 0x10 != 0
        val size = synchsafeSize(header) ?: return 0L
        val declared = ID3_HEADER_SIZE.toLong() + size.toLong() + if (hasFooter) ID3_HEADER_SIZE.toLong() else 0L
        if (declared > file.length()) return 0L
        return declared
    }

    private fun isId3Identifier(header: ByteArray): Boolean =
        header[0] == 'I'.code.toByte() && header[1] == 'D'.code.toByte() && header[2] == '3'.code.toByte()

    /** synchsafe 每个字节最高位必须为 0，否则不是合法 ID3v2 长度。 */
    private fun synchsafeSize(header: ByteArray): Int? {
        var size = 0
        for (index in 6..9) {
            val byte = header[index].toInt() and 0xFF
            if (byte and 0x80 != 0) return null
            size = (size shl 7) or byte
        }
        return size
    }

    /**
     * 在音频文件前写入新的 ID3v2 标签并移除可识别的旧标签。
     *
     * 采用流式复制而不是 `readBytes()`，避免大文件整首进入内存；替换失败时原文件保持可用。
     */
    fun prependId3Tag(file: File, tagBytes: ByteArray): FileReplaceOutcome {
        if (!file.isFile) error("待写入标签的音频文件不存在")
        val existingTagLength = id3v2TagLength(file)
        val directory = file.parentFile ?: error("音频文件没有父目录")
        val temp = File(directory, ".${file.name}.${System.nanoTime()}.tag.tmp")
        try {
            FileOutputStream(temp).use { output ->
                output.write(tagBytes)
                FileInputStream(file).use { input ->
                    var skipped = 0L
                    while (skipped < existingTagLength) {
                        val count = input.skip(existingTagLength - skipped)
                        if (count <= 0L) break
                        skipped += count
                    }
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                    }
                }
                output.fd.sync()
            }
            return replaceFile(temp, file)
        } finally {
            if (temp.exists()) temp.delete()
        }
    }

    /**
     * 同目录原子替换优先；不支持原子移动时退化为 REPLACE_EXISTING 覆盖。
     * 最后手段是先把原文件改名为备份、写入成功后再删除备份，失败则恢复备份，绝不先删除唯一原文件。
     *
     * Android API 24–25 没有 java.nio.file（API 26 起才可用），因此把 NIO 调用隔离在 [NioFileMover]
     * 中，仅在类可用时加载；旧系统退化为同目录 renameTo（Linux/Android 上 rename(2) 本身即原子替换），
     * 失败时仍走备份恢复路径。
     */
    @android.annotation.SuppressLint("NewApi")
    private fun replaceFile(source: File, target: File): FileReplaceOutcome {
        // 绝不把目录、符号链接等非普通文件当成可覆盖的索引/音频目标。
        if (target.exists() && !target.isFile) {
            throw IOException("替换目标不是普通文件")
        }
        if (nioFileMoveAvailable) {
            try {
                return NioFileMover.replace(source, target)
            } catch (primary: IOException) {
                return replaceWithBackup(source, target, primary)
            }
        }
        if (source.renameTo(target)) return FileReplaceOutcome.NON_ATOMIC_REPLACE
        return replaceWithBackup(source, target, IOException("无法替换文件"))
    }

    /** 仅当运行时确实存在 java.nio.file（Android 26+ 或 JVM 单测）才走 NIO 路径。 */
    private val nioFileMoveAvailable: Boolean by lazy {
        runCatching { Class.forName("java.nio.file.Files") }.isSuccess
    }

    /**
     * NIO 文件替换实现。独立成对象，避免 Android 24/25 在加载 DownloadFileSupport 时解析
     * 不存在的 java.nio.file 类型。
     */
    @android.annotation.SuppressLint("NewApi")
    private object NioFileMover {
        fun replace(source: File, target: File): FileReplaceOutcome {
            val sourcePath = source.toPath()
            val targetPath = target.toPath()
            try {
                Files.move(sourcePath, targetPath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                return FileReplaceOutcome.ATOMIC
            } catch (_: IOException) {
                // 继续尝试非原子但同样不会先删除目标的覆盖方式。
            } catch (_: UnsupportedOperationException) {
                // 某些文件系统不支持 ATOMIC_MOVE。
            }
            Files.move(sourcePath, targetPath, StandardCopyOption.REPLACE_EXISTING)
            return FileReplaceOutcome.NON_ATOMIC_REPLACE
        }
    }

    /** 覆盖失败时的最后手段：先保留原文件为备份，替换成功再删除备份，失败则恢复。 */
    private fun replaceWithBackup(source: File, target: File, primary: IOException): FileReplaceOutcome {
        if (!target.exists()) throw primary
        val backup = File(target.parentFile, ".${target.name}.${System.nanoTime()}.replace-bak")
        if (!target.renameTo(backup)) throw primary
        try {
            check(source.renameTo(target)) { "恢复替换失败" }
            backup.delete()
            return FileReplaceOutcome.BACKUP_RECOVERED
        } catch (_: Throwable) {
            if (!target.exists() && backup.exists()) backup.renameTo(target)
            throw primary
        }
    }
}
