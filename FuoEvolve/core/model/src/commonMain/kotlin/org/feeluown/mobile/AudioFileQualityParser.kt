package org.feeluown.mobile

/** 音频文件头探测结果；只描述容器/编码事实，不推断母带来源。 */
data class DetectedAudioFormat(
    val codec: String,
    val container: String,
    val bitrateKbps: Int? = null,
    val sampleRateHz: Int? = null,
    val bitDepth: Int? = null,
    val channels: Int? = null,
    val durationMs: Long? = null,
    val isLossless: Boolean = false,
    val verificationMethod: QualityVerificationMethod = QualityVerificationMethod.CONTAINER_HEADER,
)

/**
 * 纯 Kotlin 音频文件头解析器，供本地曲库与授权导入工具共用。
 *
 * 支持 MP3、FLAC、WAV、ADTS AAC、M4A（AAC/ALAC）和 OGG（Vorbis/Opus）。
 * 只读取头部信息，不读取标签，不做频谱/指纹验证；M4A 会读取实际 sample entry，
 * 不会仅凭 .m4a 扩展名把 AAC 当 ALAC。
 */
object AudioFileQualityParser {
    fun detect(bytes: ByteArray): DetectedAudioFormat? {
        if (bytes.size < 12) return null
        detectWav(bytes)?.let { return it }
        detectFlac(bytes)?.let { return it }
        detectOgg(bytes)?.let { return it }
        detectM4a(bytes)?.let { return it }
        detectMpegOrAdts(bytes)?.let { return it }
        return null
    }

    fun toQualityEvidence(
        detected: DetectedAudioFormat,
        fileSizeBytes: Long? = null,
        sha256: String? = null,
        masterProvenance: String? = null,
        transcodeHistory: List<String> = emptyList(),
    ): QualityEvidence = QualityEvidence(
        codec = detected.codec,
        container = detected.container,
        bitrateKbps = detected.bitrateKbps,
        sampleRateHz = detected.sampleRateHz,
        bitDepth = detected.bitDepth,
        channels = detected.channels,
        durationMs = detected.durationMs,
        fileSizeBytes = fileSizeBytes,
        sha256 = sha256,
        masterProvenance = masterProvenance,
        transcodeHistory = transcodeHistory,
        verificationMethod = detected.verificationMethod,
    ).classified()

    private fun detectWav(bytes: ByteArray): DetectedAudioFormat? {
        if (bytes.ascii(0, 4) != "RIFF" || bytes.ascii(8, 4) != "WAVE") return null
        var position = 12
        var codec: String? = null
        var channels: Int? = null
        var sampleRate: Int? = null
        var bits: Int? = null
        var byteRate = 0L
        var dataSize = 0L
        while (position + 8 <= bytes.size) {
            val chunkId = bytes.ascii(position, 4)
            val chunkSize = bytes.u32le(position + 4).coerceAtMost((bytes.size - position - 8).toLong()).toInt()
            val payload = position + 8
            when (chunkId) {
                "fmt " -> if (chunkSize >= 16) {
                    val formatTag = bytes.u16le(payload)
                    channels = bytes.u16le(payload + 2)
                    sampleRate = bytes.u32le(payload + 4).toInt()
                    byteRate = bytes.u32le(payload + 8)
                    bits = bytes.u16le(payload + 14)
                    codec = when (formatTag) {
                        1 -> "PCM"
                        3 -> "IEEE_FLOAT"
                        6 -> "ALAW"
                        7 -> "MULAW"
                        0xFFFE -> "PCM"
                        else -> "WAV_FORMAT_$formatTag"
                    }
                }
                "data" -> dataSize = bytes.u32le(position + 4)
            }
            val next = payload + chunkSize + (chunkSize and 1)
            if (next <= position) break
            position = next
        }
        val resolvedCodec = codec ?: return null
        val resolvedRate = sampleRate?.takeIf { it > 0 } ?: return null
        val durationMs = if (byteRate > 0 && dataSize > 0) dataSize * 1000L / byteRate else null
        return DetectedAudioFormat(
            codec = resolvedCodec,
            container = "WAV",
            bitrateKbps = if (byteRate > 0) (byteRate * 8L / 1000L).toInt() else null,
            sampleRateHz = resolvedRate,
            bitDepth = bits,
            channels = channels,
            durationMs = durationMs,
            isLossless = resolvedCodec in setOf("PCM", "IEEE_FLOAT"),
        )
    }

    private fun detectFlac(bytes: ByteArray): DetectedAudioFormat? {
        if (bytes.ascii(0, 4) != "fLaC") return null
        var position = 4
        while (position + 4 <= bytes.size) {
            val header = bytes.u8(position)
            val blockType = header and 0x7F
            val blockLength = bytes.u24be(position + 1)
            val payload = position + 4
            if (payload + blockLength > bytes.size) break
            if (blockType == 0 && blockLength >= 34) {
                val b0 = bytes.u8(payload + 10)
                val b1 = bytes.u8(payload + 11)
                val b2 = bytes.u8(payload + 12)
                val b3 = bytes.u8(payload + 13)
                val sampleRate = (b0 shl 12) or (b1 shl 4) or (b2 ushr 4)
                val channels = ((b2 ushr 1) and 0x07) + 1
                val bits = (((b2 and 0x01) shl 4) or (b3 ushr 4)) + 1
                val totalSamples = ((b3 and 0x0F).toLong() shl 32) or
                    (bytes.u8(payload + 14).toLong() shl 24) or
                    (bytes.u8(payload + 15).toLong() shl 16) or
                    (bytes.u8(payload + 16).toLong() shl 8) or
                    bytes.u8(payload + 17).toLong()
                if (sampleRate <= 0) return null
                return DetectedAudioFormat(
                    codec = "FLAC",
                    container = "FLAC",
                    sampleRateHz = sampleRate,
                    bitDepth = bits,
                    channels = channels,
                    durationMs = if (totalSamples > 0) totalSamples * 1000L / sampleRate else null,
                    isLossless = true,
                )
            }
            if (header and 0x80 != 0) break
            position = payload + blockLength
        }
        return null
    }

    private fun detectOgg(bytes: ByteArray): DetectedAudioFormat? {
        if (bytes.ascii(0, 4) != "OggS") return null
        if (bytes.size < 28) return null
        val segmentCount = bytes.u8(26)
        val payload = 27 + segmentCount
        if (payload + 16 > bytes.size) return null
        if (bytes.ascii(payload, 7) == "\u0001vorbis") {
            val channels = bytes.u8(payload + 11)
            val sampleRate = bytes.u32le(payload + 12).toInt()
            val nominalBitrate = bytes.u32le(payload + 20)
            return DetectedAudioFormat(
                codec = "VORBIS",
                container = "OGG",
                bitrateKbps = if (nominalBitrate > 0) (nominalBitrate / 1000L).toInt() else null,
                sampleRateHz = sampleRate.takeIf { it > 0 },
                channels = channels.takeIf { it > 0 },
                isLossless = false,
            )
        }
        if (bytes.ascii(payload, 8) == "OpusHead") {
            val channels = bytes.u8(payload + 9)
            val inputRate = bytes.u32le(payload + 12).toInt()
            return DetectedAudioFormat(
                codec = "OPUS",
                container = "OGG",
                sampleRateHz = inputRate.takeIf { it > 0 } ?: 48_000,
                channels = channels.takeIf { it > 0 },
                isLossless = false,
            )
        }
        return null
    }

    private fun detectM4a(bytes: ByteArray): DetectedAudioFormat? {
        val ftyp = bytes.findAscii("ftyp", 0, minOf(bytes.size, 64)) ?: return null
        if (ftyp < 4) return null
        val moov = findAtom(bytes, 0, bytes.size, "moov") ?: return null
        val durationMs = findAtom(bytes, moov.first, moov.second, "mvhd")?.let { (start, end) ->
            readMvhdDurationMs(bytes, start, end)
        }
        var cursor = moov.first
        while (cursor + 8 <= moov.second) {
            val atom = readAtomHeader(bytes, cursor, moov.second) ?: break
            if (atom.type == "trak") {
                val result = readTrakAudioFormat(bytes, atom.payloadStart, atom.payloadEnd, durationMs)
                if (result != null) return result
            }
            cursor = atom.next
        }
        return null
    }

    private fun readTrakAudioFormat(
        bytes: ByteArray,
        start: Int,
        end: Int,
        durationMs: Long?,
    ): DetectedAudioFormat? {
        val mdia = findAtom(bytes, start, end, "mdia") ?: return null
        val minf = findAtom(bytes, mdia.first, mdia.second, "minf") ?: return null
        val stbl = findAtom(bytes, minf.first, minf.second, "stbl") ?: return null
        val stsd = findAtom(bytes, stbl.first, stbl.second, "stsd") ?: return null
        val payload = stsd.first
        if (payload + 8 > stsd.second) return null
        val entryCount = bytes.u32be(payload + 4).toInt()
        var cursor = payload + 8
        repeat(entryCount.coerceAtMost(8)) {
            if (cursor + 36 > stsd.second) return null
            val entrySize = bytes.u32be(cursor).toInt()
            if (entrySize < 36 || cursor + entrySize > stsd.second) return null
            val format = bytes.ascii(cursor + 4, 4)
            val channels = bytes.u16be(cursor + 24).takeIf { it > 0 }
            val sampleSize = bytes.u16be(cursor + 26).takeIf { it > 0 }
            val sampleRate = (bytes.u32be(cursor + 32) ushr 16).toInt().takeIf { it > 0 }
            when (format) {
                "alac" -> return DetectedAudioFormat(
                    codec = "ALAC",
                    container = "M4A",
                    sampleRateHz = sampleRate,
                    bitDepth = sampleSize,
                    channels = channels,
                    durationMs = durationMs,
                    isLossless = true,
                )
                "mp4a" -> return DetectedAudioFormat(
                    codec = "AAC",
                    container = "M4A",
                    sampleRateHz = sampleRate,
                    channels = channels,
                    durationMs = durationMs,
                    isLossless = false,
                )
                "Opus" -> return DetectedAudioFormat(
                    codec = "OPUS",
                    container = "M4A",
                    sampleRateHz = sampleRate,
                    channels = channels,
                    durationMs = durationMs,
                    isLossless = false,
                )
            }
            cursor += entrySize
        }
        return null
    }

    private fun readMvhdDurationMs(bytes: ByteArray, start: Int, end: Int): Long? {
        if (start + 20 > end) return null
        return if (bytes.u8(start) == 1) {
            if (start + 32 > end) return null
            val timescale = bytes.u32be(start + 20)
            val duration = bytes.u64be(start + 24)
            if (timescale > 0) duration * 1000L / timescale else null
        } else {
            val timescale = bytes.u32be(start + 12)
            val duration = bytes.u32be(start + 16)
            if (timescale > 0) duration * 1000L / timescale else null
        }
    }

    private fun detectMpegOrAdts(bytes: ByteArray): DetectedAudioFormat? {
        var start = 0
        if (bytes.ascii(0, 3) == "ID3" && bytes.size >= 10) {
            val tagSize = ((bytes.u8(6) and 0x7F) shl 21) or
                ((bytes.u8(7) and 0x7F) shl 14) or
                ((bytes.u8(8) and 0x7F) shl 7) or
                (bytes.u8(9) and 0x7F)
            start = 10 + tagSize + if (bytes.u8(5) and 0x10 != 0) 10 else 0
        }
        val limit = minOf(bytes.size - 4, start + 4096)
        var position = start
        while (position <= limit) {
            if (bytes.u8(position) == 0xFF && bytes.u8(position + 1) and 0xE0 == 0xE0) {
                val b1 = bytes.u8(position + 1)
                val b2 = bytes.u8(position + 2)
                val b3 = bytes.u8(position + 3)
                val layer = (b1 ushr 1) and 0x03
                if (layer == 0) {
                    val sampleRateIndex = (b2 ushr 2) and 0x0F
                    val sampleRate = ADTS_SAMPLE_RATES.getOrNull(sampleRateIndex) ?: return null
                    val channelConfig = ((b2 and 0x01) shl 2) or ((b3 ushr 6) and 0x03)
                    return DetectedAudioFormat(
                        codec = "AAC",
                        container = "ADTS",
                        sampleRateHz = sampleRate,
                        channels = channelConfig.takeIf { it > 0 },
                        isLossless = false,
                    )
                }
                val version = (b1 ushr 3) and 0x03
                val bitrateIndex = (b2 ushr 4) and 0x0F
                val sampleRateIndex = (b2 ushr 2) and 0x03
                val bitrateTable = when {
                    version == 3 && layer == 3 -> MPEG1_LAYER1_BITRATES
                    version == 3 && layer == 2 -> MPEG1_LAYER2_BITRATES
                    version == 3 -> MPEG1_LAYER3_BITRATES
                    layer == 1 -> MPEG2_LAYER1_BITRATES
                    layer == 2 -> MPEG2_LAYER2_BITRATES
                    else -> MPEG2_LAYER3_BITRATES
                }
                val bitrate = bitrateTable.getOrNull(bitrateIndex) ?: return null
                val sampleRate = when (version) {
                    3 -> MPEG1_SAMPLE_RATES
                    2 -> MPEG2_SAMPLE_RATES
                    0 -> MPEG2_5_SAMPLE_RATES
                    else -> return null
                }.getOrNull(sampleRateIndex) ?: return null
                val codec = when (layer) {
                    3 -> "MP1"
                    2 -> "MP2"
                    else -> "MP3"
                }
                return DetectedAudioFormat(
                    codec = codec,
                    container = "MPEG_AUDIO",
                    bitrateKbps = bitrate,
                    sampleRateHz = sampleRate,
                    channels = if (((b3 ushr 6) and 0x03) == 3) 1 else 2,
                    isLossless = false,
                )
            }
            position += 1
        }
        return null
    }

    private data class AtomHeader(val type: String, val payloadStart: Int, val payloadEnd: Int, val next: Int)

    private fun findAtom(bytes: ByteArray, start: Int, end: Int, type: String): Pair<Int, Int>? {
        var cursor = start
        while (cursor + 8 <= end) {
            val atom = readAtomHeader(bytes, cursor, end) ?: return null
            if (atom.type == type) return atom.payloadStart to atom.payloadEnd
            cursor = atom.next
        }
        return null
    }

    private fun readAtomHeader(bytes: ByteArray, offset: Int, end: Int): AtomHeader? {
        if (offset + 8 > end) return null
        val size32 = bytes.u32be(offset)
        val type = bytes.ascii(offset + 4, 4)
        val headerSize: Int
        val size: Long
        when (size32) {
            1L -> {
                if (offset + 16 > end) return null
                headerSize = 16
                size = bytes.u64be(offset + 8)
            }
            0L -> {
                headerSize = 8
                size = (end - offset).toLong()
            }
            else -> {
                headerSize = 8
                size = size32
            }
        }
        if (size < headerSize || offset + size > end) return null
        val payloadStart = offset + headerSize
        val payloadEnd = offset + size.toInt()
        return AtomHeader(type, payloadStart, payloadEnd, payloadEnd)
    }

    private val ADTS_SAMPLE_RATES = listOf(
        96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350,
    )
    private val MPEG1_SAMPLE_RATES = listOf(44100, 48000, 32000)
    private val MPEG2_SAMPLE_RATES = listOf(22050, 24000, 16000)
    private val MPEG2_5_SAMPLE_RATES = listOf(11025, 12000, 8000)
    private val MPEG1_LAYER1_BITRATES = listOf(0, 32, 64, 96, 128, 160, 192, 224, 256, 288, 320, 352, 384, 416, 448, 0)
    private val MPEG1_LAYER2_BITRATES = listOf(0, 32, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 384, 0)
    private val MPEG1_LAYER3_BITRATES = listOf(0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 0)
    private val MPEG2_LAYER1_BITRATES = listOf(0, 32, 48, 56, 64, 80, 96, 112, 128, 144, 160, 176, 192, 224, 256, 0)
    private val MPEG2_LAYER2_BITRATES = listOf(0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160, 0)
    private val MPEG2_LAYER3_BITRATES = listOf(0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160, 0)
}

private fun ByteArray.u8(index: Int): Int = this[index].toInt() and 0xFF
private fun ByteArray.u16be(index: Int): Int = (u8(index) shl 8) or u8(index + 1)
private fun ByteArray.u16le(index: Int): Int = u8(index) or (u8(index + 1) shl 8)
private fun ByteArray.u24be(index: Int): Int = (u8(index) shl 16) or (u8(index + 1) shl 8) or u8(index + 2)
private fun ByteArray.u32be(index: Int): Long =
    (u8(index).toLong() shl 24) or (u8(index + 1).toLong() shl 16) or
        (u8(index + 2).toLong() shl 8) or u8(index + 3).toLong()
private fun ByteArray.u32le(index: Int): Long =
    u8(index).toLong() or (u8(index + 1).toLong() shl 8) or
        (u8(index + 2).toLong() shl 16) or (u8(index + 3).toLong() shl 24)
private fun ByteArray.u64be(index: Int): Long =
    (u32be(index) shl 32) or u32be(index + 4)
private fun ByteArray.ascii(offset: Int, length: Int): String {
    if (offset < 0 || length <= 0 || offset + length > size) return ""
    return buildString(length) {
        repeat(length) { append((this@ascii.u8(offset + it)).toChar()) }
    }
}
private fun ByteArray.findAscii(needle: String, start: Int, end: Int): Int? {
    if (needle.isEmpty() || start < 0 || end > size || end - start < needle.length) return null
    var index = start
    while (index + needle.length <= end) {
        if (ascii(index, needle.length) == needle) return index
        index += 1
    }
    return null
}
