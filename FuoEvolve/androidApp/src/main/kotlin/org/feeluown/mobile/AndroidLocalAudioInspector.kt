package org.feeluown.mobile

import android.content.Context
import android.net.Uri

/** Android 本地文件流式检查：MediaStore content:// 与 file:// 都走 ContentResolver。 */
internal object AndroidLocalAudioInspector {
    private const val HEADER_BYTES = 256 * 1024
    private const val BUFFER_BYTES = 64 * 1024

    /**
     * 在 IO 线程读取文件；权限失败、文件消失、取消时返回 null，不中断整批扫描。
     */
    fun inspect(
        context: Context,
        uri: Uri,
        track: MusicTrack,
        fileName: String,
        isActive: () -> Boolean = { true },
    ): LocalAudioAsset? = runCatching {
        val header = ByteArray(HEADER_BYTES)
        val buffer = ByteArray(BUFFER_BYTES)
        val digest = StreamingSha256()
        var headerLength = 0
        var totalBytes = 0L
        context.contentResolver.openInputStream(uri)?.use { input ->
            headerLength = readFully(input, header, isActive)
            if (headerLength <= 0 || !isActive()) return@runCatching null
            digest.update(header, 0, headerLength)
            totalBytes += headerLength.toLong()
            while (isActive()) {
                val read = input.read(buffer)
                if (read < 0) break
                if (read == 0) continue
                digest.update(buffer, 0, read)
                totalBytes += read.toLong()
            }
        } ?: return@runCatching null
        if (!isActive()) return@runCatching null
        LocalAudioFileInspector.inspectFromStream(
            headerBytes = header.copyOf(headerLength),
            fileSizeBytes = totalBytes,
            sha256 = digest.finishHex(),
            trackId = track.id,
            uri = uri.toString(),
            fileName = fileName,
            title = track.title,
            artists = track.artists,
            album = track.album,
            durationMs = track.durationMs,
        )
    }.getOrNull()

    private fun readFully(input: java.io.InputStream, target: ByteArray, isActive: () -> Boolean): Int {
        var total = 0
        while (total < target.size && isActive()) {
            val read = input.read(target, total, target.size - total)
            if (read < 0) break
            total += read
        }
        return total
    }
}
