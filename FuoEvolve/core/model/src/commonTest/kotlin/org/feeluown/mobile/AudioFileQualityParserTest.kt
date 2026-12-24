package org.feeluown.mobile

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AudioFileQualityParserTest {
    @Test
    fun parsesWavPcmHeader() {
        val detected = AudioFileQualityParser.detect(wavHeader())
        assertNotNull(detected)
        assertEquals("PCM", detected.codec)
        assertEquals("WAV", detected.container)
        assertEquals(44_100, detected.sampleRateHz)
        assertEquals(16, detected.bitDepth)
        assertEquals(2, detected.channels)
        assertEquals(1_000L, detected.durationMs)
        assertTrue(detected.isLossless)
    }

    @Test
    fun parsesFlacStreamInfo() {
        val detected = AudioFileQualityParser.detect(flacHeader())
        assertNotNull(detected)
        assertEquals("FLAC", detected.codec)
        assertEquals("FLAC", detected.container)
        assertEquals(44_100, detected.sampleRateHz)
        assertEquals(24, detected.bitDepth)
        assertEquals(2, detected.channels)
        assertEquals(10_000L, detected.durationMs)
        assertTrue(detected.isLossless)
    }

    @Test
    fun parsesMp3FrameHeaderAndId3Skip() {
        val detected = AudioFileQualityParser.detect(mp3Header())
        assertNotNull(detected)
        assertEquals("MP3", detected.codec)
        assertEquals(128, detected.bitrateKbps)
        assertEquals(44_100, detected.sampleRateHz)
        assertEquals(2, detected.channels)
    }

    @Test
    fun parsesAdtsAacHeader() {
        val detected = AudioFileQualityParser.detect(adtsHeader())
        assertNotNull(detected)
        assertEquals("AAC", detected.codec)
        assertEquals("ADTS", detected.container)
        assertEquals(44_100, detected.sampleRateHz)
        assertEquals(2, detected.channels)
    }

    @Test
    fun parsesM4aAacSampleEntry() {
        val detected = AudioFileQualityParser.detect(m4aHeader("mp4a"))
        assertNotNull(detected)
        assertEquals("AAC", detected.codec)
        assertEquals("M4A", detected.container)
        assertEquals(44_100, detected.sampleRateHz)
        assertEquals(2, detected.channels)
        assertEquals(12_345L, detected.durationMs)
    }

    @Test
    fun parsesM4aAlacSampleEntry() {
        val detected = AudioFileQualityParser.detect(m4aHeader("alac"))
        assertNotNull(detected)
        assertEquals("ALAC", detected.codec)
        assertTrue(detected.isLossless)
        assertEquals(24, detected.bitDepth)
    }

    @Test
    fun parsesOggVorbisAndOpus() {
        val vorbis = AudioFileQualityParser.detect(oggHeader(vorbis = true))
        assertNotNull(vorbis)
        assertEquals("VORBIS", vorbis.codec)
        assertEquals(44_100, vorbis.sampleRateHz)
        assertEquals(192, vorbis.bitrateKbps)

        val opus = AudioFileQualityParser.detect(oggHeader(vorbis = false))
        assertNotNull(opus)
        assertEquals("OPUS", opus.codec)
        assertEquals(48_000, opus.sampleRateHz)
    }

    @Test
    fun rejectsUnknownOrTruncatedBytes() {
        assertNull(AudioFileQualityParser.detect(ByteArray(8)))
        assertNull(AudioFileQualityParser.detect("not audio at all".encodeToByteArray()))
        assertNull(AudioFileQualityParser.detect(flacHeader().copyOf(12)))
    }

    @Test
    fun rejectsFlacMagicOnlyMalformedOrTruncatedStreamInfo() {
        // 仅 fLaC 四字节或后续全 0：没有合法 STREAMINFO 块头/长度。
        val magicOnly = ByteArray(42)
        magicOnly.putAscii(0, "fLaC")
        assertNull(AudioFileQualityParser.detect(magicOnly))
        // 截断到 STREAMINFO 尚未完整。
        assertNull(AudioFileQualityParser.detect(flacHeader().copyOf(41)))
        // STREAMINFO 长度字段被篡改（34 → 33）。
        val wrongLength = flacHeader().also { it[7] = 33 }
        assertNull(AudioFileQualityParser.detect(wrongLength))
        // 采样率为 0。
        assertNull(AudioFileQualityParser.detect(flacHeader(sampleRate = 0)))
        // 位深 3bit 低于 FLAC 规格下限 4bit。
        assertNull(AudioFileQualityParser.detect(flacHeader(bits = 3)))
        // 采样率越界（超过 655350Hz）。
        assertNull(AudioFileQualityParser.detect(flacHeader(sampleRate = 700_000)))
        // 最小块长度 0 非法。
        assertNull(AudioFileQualityParser.detect(flacHeader().also { it[8] = 0; it[9] = 0 }))
        // 扩展名伪装：MP3 字节改名为 .flac 只会按真实头识别为 MP3，绝不返回 FLAC。
        val renamed = AudioFileQualityParser.detect(mp3Header())
        assertNotNull(renamed)
        assertEquals("MP3", renamed.codec)
        assertTrue(!renamed.isLossless)
    }

    @Test
    fun parsesAiffAndAifcContainers() {
        val aiff = AudioFileQualityParser.detect(aiffHeader(formType = "AIFF", compression = null))
        assertNotNull(aiff)
        assertEquals("PCM", aiff.codec)
        assertEquals("AIFF", aiff.container)
        assertEquals(44_100, aiff.sampleRateHz)
        assertEquals(24, aiff.bitDepth)
        assertEquals(2, aiff.channels)
        assertEquals(1_000L, aiff.durationMs)
        assertTrue(aiff.isLossless)

        val aifcFloat = AudioFileQualityParser.detect(
            aiffHeader(formType = "AIFC", compression = "fl32", sampleRate = 48_000, bits = 32),
        )
        assertNotNull(aifcFloat)
        assertEquals("IEEE_FLOAT", aifcFloat.codec)
        assertEquals("AIFC", aifcFloat.container)
        assertEquals(48_000, aifcFloat.sampleRateHz)
        assertEquals(32, aifcFloat.bitDepth)
        assertTrue(aifcFloat.isLossless)

        val aifcLossy = AudioFileQualityParser.detect(
            aiffHeader(formType = "AIFC", compression = "ulaw", bits = 8),
        )
        assertNotNull(aifcLossy)
        assertEquals("MULAW", aifcLossy.codec)
        assertTrue(!aifcLossy.isLossless)

        // COMM 缺失或采样率非法时拒绝。
        val noComm = ByteArray(20)
        noComm.putAscii(0, "FORM")
        noComm.putU32be(4, 12)
        noComm.putAscii(8, "AIFF")
        assertNull(AudioFileQualityParser.detect(noComm))
        assertNull(AudioFileQualityParser.detect(aiffHeader(formType = "AIFF", compression = null, sampleRate = 0)))
    }

    @Test
    fun losslessExtensionAloneIsOnlyFormatEvidence() {
        val detected = AudioFileQualityParser.detect(flacHeader())!!
        val evidence = AudioFileQualityParser.toQualityEvidence(
            detected = detected,
            fileSizeBytes = 1_000_000,
            sha256 = "abc",
            masterProvenance = null,
        )
        assertEquals(QualityTier.LOSSLESS_FORMAT_ONLY, evidence.qualityTier)
    }

    @Test
    fun losslessVerifiedRequiresProvenanceAndNoLossyTranscode() {
        val detected = AudioFileQualityParser.detect(flacHeader())!!
        val verified = AudioFileQualityParser.toQualityEvidence(
            detected = detected,
            fileSizeBytes = 1_000_000,
            sha256 = "abc",
            masterProvenance = "author_supplied_original_master",
        )
        assertEquals(QualityTier.LOSSLESS_VERIFIED, verified.qualityTier)
        val transcoded = verified.copy(transcodeHistory = listOf("mp3 -> flac")).classified()
        assertEquals(QualityTier.LOSSLESS_FORMAT_ONLY, transcoded.qualityTier)
    }

    @Test
    fun bitrateClassificationDoesNotUseExtension() {
        val mp3 = AudioFileQualityParser.toQualityEvidence(
            DetectedAudioFormat(codec = "MP3", container = "MPEG_AUDIO", bitrateKbps = 320),
        )
        assertEquals(QualityTier.HIGH_BITRATE_LOSSY, mp3.qualityTier)
        val standard = AudioFileQualityParser.toQualityEvidence(
            DetectedAudioFormat(codec = "AAC", container = "M4A", bitrateKbps = 128),
        )
        assertEquals(QualityTier.STANDARD_AUDIO, standard.qualityTier)
        val unknown = AudioFileQualityParser.toQualityEvidence(
            DetectedAudioFormat(codec = "MP3", container = "MPEG_AUDIO", bitrateKbps = null),
        )
        assertEquals(QualityTier.UNKNOWN, unknown.qualityTier)
    }

    @Test
    fun highBitrateSortsAboveLosslessFormatOnlyOnlyByEvidenceTier() {
        val formatOnly = QualityEvidence(
            codec = "FLAC",
            container = "FLAC",
            sampleRateHz = 44_100,
            bitDepth = 16,
            verificationMethod = QualityVerificationMethod.CONTAINER_HEADER,
        ).classified()
        val highLossy = QualityEvidence(
            codec = "MP3",
            container = "MPEG_AUDIO",
            bitrateKbps = 320,
            verificationMethod = QualityVerificationMethod.CONTAINER_HEADER,
        ).classified()
        assertEquals(QualityTier.LOSSLESS_FORMAT_ONLY, formatOnly.qualityTier)
        assertEquals(QualityTier.HIGH_BITRATE_LOSSY, highLossy.qualityTier)
        assertTrue(qualitySortScore(formatOnly) > qualitySortScore(highLossy))
    }

    private fun wavHeader(): ByteArray {
        val dataSize = 176_400
        val bytes = ByteArray(44 + dataSize)
        bytes.putAscii(0, "RIFF")
        bytes.putU32le(4, (36 + dataSize).toLong())
        bytes.putAscii(8, "WAVE")
        bytes.putAscii(12, "fmt ")
        bytes.putU32le(16, 16)
        bytes.putU16le(20, 1)
        bytes.putU16le(22, 2)
        bytes.putU32le(24, 44_100)
        bytes.putU32le(28, 176_400)
        bytes.putU16le(32, 4)
        bytes.putU16le(34, 16)
        bytes.putAscii(36, "data")
        bytes.putU32le(40, dataSize.toLong())
        return bytes
    }

    private fun flacHeader(
        sampleRate: Int = 44_100,
        bits: Int = 24,
        channels: Int = 2,
        totalSamples: Long = 441_000L,
    ): ByteArray {
        val bytes = ByteArray(42)
        bytes.putAscii(0, "fLaC")
        bytes[4] = 0x80.toByte()
        bytes[5] = 0
        bytes[6] = 0
        bytes[7] = 34
        val payload = 8
        bytes.putU16be(payload, 4096)
        bytes.putU16be(payload + 2, 4096)
        bytes[payload + 10] = ((sampleRate ushr 12) and 0xFF).toByte()
        bytes[payload + 11] = ((sampleRate ushr 4) and 0xFF).toByte()
        bytes[payload + 12] = (((sampleRate and 0x0F) shl 4) or (((channels - 1) and 0x07) shl 1) or (((bits - 1) ushr 4) and 0x01)).toByte()
        bytes[payload + 13] = ((((bits - 1) and 0x0F) shl 4) or ((totalSamples ushr 32) and 0x0F).toInt()).toByte()
        bytes[payload + 14] = ((totalSamples ushr 24) and 0xFF).toByte()
        bytes[payload + 15] = ((totalSamples ushr 16) and 0xFF).toByte()
        bytes[payload + 16] = ((totalSamples ushr 8) and 0xFF).toByte()
        bytes[payload + 17] = (totalSamples and 0xFF).toByte()
        return bytes
    }

    private fun aiffHeader(
        formType: String,
        compression: String?,
        sampleRate: Int = 44_100,
        bits: Int = 24,
        channels: Int = 2,
        frames: Long = 44_100L,
    ): ByteArray {
        val isAifc = formType == "AIFC"
        val commPayload = ByteArray(if (isAifc) 22 else 18)
        commPayload.putU16be(0, channels)
        commPayload.putU32be(2, frames)
        commPayload.putU16be(6, bits)
        val extended = extended80(sampleRate)
        extended.copyInto(commPayload, 8)
        if (isAifc && compression != null) {
            commPayload.putAscii(18, compression)
        }
        val chunkSize = commPayload.size + (commPayload.size and 1)
        val bytes = ByteArray(12 + 8 + chunkSize)
        bytes.putAscii(0, "FORM")
        bytes.putU32be(4, (bytes.size - 8).toLong())
        bytes.putAscii(8, formType)
        bytes.putAscii(12, "COMM")
        bytes.putU32be(16, commPayload.size.toLong())
        commPayload.copyInto(bytes, 20)
        return bytes
    }

    private fun extended80(value: Int): ByteArray = when (value) {
        44_100 -> byteArrayOf(0x40, 0x0E, 0xAC.toByte(), 0x44, 0, 0, 0, 0, 0, 0)
        48_000 -> byteArrayOf(0x40, 0x0E, 0xBB.toByte(), 0x80.toByte(), 0, 0, 0, 0, 0, 0)
        else -> ByteArray(10)
    }

    private fun mp3Header(): ByteArray {
        val id3 = ByteArray(10 + 100)
        id3.putAscii(0, "ID3")
        id3[3] = 4
        id3[6] = 0
        id3[7] = 0
        id3[8] = 0
        id3[9] = 100
        val frame = byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0x90.toByte(), 0x00)
        return id3 + frame + ByteArray(128)
    }

    private fun adtsHeader(): ByteArray {
        val bytes = ByteArray(7 + 32)
        bytes[0] = 0xFF.toByte()
        bytes[1] = 0xF1.toByte()
        bytes[2] = ((1 shl 6) or (4 shl 2)).toByte()
        bytes[3] = (2 shl 6).toByte()
        return bytes
    }

    private fun m4aHeader(sampleEntry: String): ByteArray {
        val mvhdPayload = ByteArray(100)
        mvhdPayload[0] = 0
        mvhdPayload.putU32be(12, 1_000)
        mvhdPayload.putU32be(16, 12_345)
        val mvhd = atom("mvhd", mvhdPayload)

        val entry = ByteArray(36)
        entry.putU32be(0, 36)
        entry.putAscii(4, sampleEntry)
        entry.putU16be(14, 1)
        entry.putU16be(24, 2)
        entry.putU16be(26, 24)
        entry.putU32be(32, 44_100L shl 16)
        val stsdPayload = ByteArray(8) + entry
        stsdPayload.putU32be(0, 0)
        stsdPayload.putU32be(4, 1)
        val stsd = atom("stsd", stsdPayload)
        val stbl = atom("stbl", stsd)
        val minf = atom("minf", stbl)
        val mdia = atom("mdia", minf)
        val trak = atom("trak", mdia)
        val moov = atom("moov", mvhd + trak)

        val ftyp = ByteArray(20)
        ftyp.putU32be(0, 20)
        ftyp.putAscii(4, "ftyp")
        ftyp.putAscii(8, "M4A ")
        ftyp.putU32be(12, 0)
        ftyp.putAscii(16, "M4A ")
        return ftyp + moov
    }

    private fun oggHeader(vorbis: Boolean): ByteArray {
        val payload = ByteArray(30)
        if (vorbis) {
            payload[0] = 1
            payload.putAscii(1, "vorbis")
            payload.putU32le(7, 0)
            payload[11] = 2
            payload.putU32le(12, 44_100)
            payload.putU32le(20, 192_000)
        } else {
            payload.putAscii(0, "OpusHead")
            payload[8] = 1
            payload[9] = 2
            payload.putU32le(12, 48_000)
        }
        val bytes = ByteArray(27 + 1 + payload.size)
        bytes.putAscii(0, "OggS")
        bytes[5] = 2
        bytes[26] = 1
        bytes[27] = payload.size.toByte()
        payload.copyInto(bytes, 28)
        return bytes
    }

    private fun atom(type: String, payload: ByteArray): ByteArray {
        val bytes = ByteArray(8 + payload.size)
        bytes.putU32be(0, (8 + payload.size).toLong())
        bytes.putAscii(4, type)
        payload.copyInto(bytes, 8)
        return bytes
    }

    private fun ByteArray.putAscii(offset: Int, value: String) {
        value.forEachIndexed { index, char -> this[offset + index] = char.code.toByte() }
    }

    private fun ByteArray.putU16be(offset: Int, value: Int) {
        this[offset] = ((value ushr 8) and 0xFF).toByte()
        this[offset + 1] = (value and 0xFF).toByte()
    }

    private fun ByteArray.putU16le(offset: Int, value: Int) {
        this[offset] = (value and 0xFF).toByte()
        this[offset + 1] = ((value ushr 8) and 0xFF).toByte()
    }

    private fun ByteArray.putU32be(offset: Int, value: Long) {
        this[offset] = ((value ushr 24) and 0xFF).toByte()
        this[offset + 1] = ((value ushr 16) and 0xFF).toByte()
        this[offset + 2] = ((value ushr 8) and 0xFF).toByte()
        this[offset + 3] = (value and 0xFF).toByte()
    }

    private fun ByteArray.putU32le(offset: Int, value: Long) {
        this[offset] = (value and 0xFF).toByte()
        this[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        this[offset + 2] = ((value ushr 16) and 0xFF).toByte()
        this[offset + 3] = ((value ushr 24) and 0xFF).toByte()
    }
}
