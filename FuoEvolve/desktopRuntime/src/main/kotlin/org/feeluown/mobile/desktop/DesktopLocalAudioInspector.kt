package org.feeluown.mobile.desktop

import org.feeluown.mobile.LocalAudioAsset
import org.feeluown.mobile.LocalAudioFileInspector
import org.feeluown.mobile.MusicTrack
import org.feeluown.mobile.StreamingSha256
import java.nio.file.Files
import java.nio.file.Path

/** Desktop 本地文件流式检查：先读头部识别编码，再分批计算 SHA-256。 */
internal object DesktopLocalAudioInspector {
    private const val HEADER_BYTES = 256 * 1024
    private const val BUFFER_BYTES = 64 * 1024

    /**
     * 在 IO 线程读取文件；权限失败、文件消失或取消时返回 null，不中断整批扫描。
     */
    fun inspect(
        path: Path,
        track: MusicTrack,
        isActive: () -> Boolean = { true },
    ): LocalAudioAsset? = runCatching {
        val header = ByteArray(HEADER_BYTES)
        val buffer = ByteArray(BUFFER_BYTES)
        val digest = StreamingSha256()
        var headerLength = 0
        var totalBytes = 0L
        Files.newInputStream(path).use { input ->
            headerLength = readFully(input, header)
            if (headerLength <= 0) return@runCatching null
            digest.update(header, 0, headerLength)
            totalBytes += headerLength.toLong()
            while (isActive()) {
                val read = input.read(buffer)
                if (read < 0) break
                if (read == 0) continue
                digest.update(buffer, 0, read)
                totalBytes += read.toLong()
            }
        }
        if (!isActive()) return@runCatching null
        LocalAudioFileInspector.inspectFromStream(
            headerBytes = header.copyOf(headerLength),
            fileSizeBytes = totalBytes,
            sha256 = digest.finishHex(),
            trackId = track.id,
            uri = track.localUri ?: path.toUri().toString(),
            fileName = path.fileName.toString(),
            title = track.title,
            artists = track.artists,
            album = track.album,
            durationMs = track.durationMs,
        )
    }.getOrNull()

    private fun readFully(input: java.io.InputStream, target: ByteArray): Int {
        var total = 0
        while (total < target.size) {
            val read = input.read(target, total, target.size - total)
            if (read < 0) break
            total += read
        }
        return total
    }
}
