package org.feeluown.mobile

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile

/**
 * 下载索引与音频文件写入的底层文件操作。
 *
 * 与 Android Framework 解耦，便于在 JVM 单元测试中验证原子写入、损坏备份和流式 ID3 前置写入。
 */
internal object DownloadFileSupport {
    private const val ID3_HEADER_SIZE = 10

    /** 通过同目录临时文件 + fsync + rename 原子替换文本文件，避免进程中断留下半截 JSON。 */
    fun writeTextAtomically(file: File, content: String) {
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
            replaceFile(temp, file)
        } finally {
            if (temp.exists()) temp.delete()
        }
    }

    /** 把损坏的索引文件改名保留为 `.corrupt`，不静默删除，便于后续排查与人工恢复。 */
    fun backupCorrupt(file: File): File? {
        if (!file.isFile) return null
        val backup = File(file.parentFile, "${file.name}.corrupt")
        if (backup.exists()) backup.delete()
        return if (file.renameTo(backup)) backup else null
    }

    /** 返回文件开头已有 ID3v2 标签的总字节数；没有标签或头部损坏时返回 0。 */
    fun id3v2TagLength(file: File): Long {
        if (!file.isFile || file.length() < ID3_HEADER_SIZE) return 0L
        val header = ByteArray(ID3_HEADER_SIZE)
        RandomAccessFile(file, "r").use { input ->
            input.readFully(header)
        }
        if (header[0] != 'I'.code.toByte() ||
            header[1] != 'D'.code.toByte() ||
            header[2] != '3'.code.toByte()
        ) {
            return 0L
        }
        val size = ((header[6].toInt() and 0x7F) shl 21) or
            ((header[7].toInt() and 0x7F) shl 14) or
            ((header[8].toInt() and 0x7F) shl 7) or
            (header[9].toInt() and 0x7F)
        val footer = if ((header[5].toInt() and 0x10) != 0) ID3_HEADER_SIZE else 0
        return (ID3_HEADER_SIZE.toLong() + size.toLong() + footer.toLong()).coerceAtMost(file.length())
    }

    /**
     * 在音频文件前写入新的 ID3v2 标签并移除旧标签。
     *
     * 采用流式复制而不是 `readBytes()`，避免大文件整首进入内存。
     */
    fun prependId3Tag(file: File, tagBytes: ByteArray) {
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
            replaceFile(temp, file)
        } finally {
            if (temp.exists()) temp.delete()
        }
    }

    private fun replaceFile(source: File, target: File) {
        if (source.renameTo(target)) return
        if (target.exists() && !target.delete()) {
            error("无法替换文件：${target.name}")
        }
        check(source.renameTo(target)) { "无法替换文件：${target.name}" }
    }
}
