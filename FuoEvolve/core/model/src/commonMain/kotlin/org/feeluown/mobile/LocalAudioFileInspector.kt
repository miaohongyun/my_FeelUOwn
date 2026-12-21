package org.feeluown.mobile

/** 本地文件检查：读取音频头、计算 SHA-256，并生成统一本地资产记录。 */
object LocalAudioFileInspector {
    /** 一次读取整个文件的检查入口，供测试与小文件使用。 */
    fun inspect(
        bytes: ByteArray,
        trackId: String,
        uri: String,
        fileName: String = "",
        title: String = fileName,
        artists: String = "",
        album: String = "",
        durationMs: Long? = null,
        masterProvenance: String? = null,
    ): LocalAudioAsset? {
        val detected = AudioFileQualityParser.detect(bytes) ?: return null
        val sha256 = sha256Hex(bytes)
        val quality = AudioFileQualityParser.toQualityEvidence(
            detected = detected,
            fileSizeBytes = bytes.size.toLong(),
            sha256 = sha256,
            masterProvenance = masterProvenance,
        )
        return LocalAudioAsset(
            trackId = trackId,
            uri = uri,
            fileName = fileName,
            fileSizeBytes = bytes.size.toLong(),
            sha256 = sha256,
            quality = quality,
            title = title,
            artists = artists,
            album = album,
            durationMs = durationMs ?: detected.durationMs,
        )
    }

    /**
     * 生产扫描入口：头部字节用于识别容器/编码，SHA-256 由平台流式计算后传入。
     * 无法识别格式时仍保留真实 SHA-256 与文件大小，但音质保持 UNKNOWN。
     */
    fun inspectFromStream(
        headerBytes: ByteArray,
        fileSizeBytes: Long,
        sha256: String,
        trackId: String,
        uri: String,
        fileName: String = "",
        title: String = fileName,
        artists: String = "",
        album: String = "",
        durationMs: Long? = null,
        masterProvenance: String? = null,
    ): LocalAudioAsset {
        val detected = AudioFileQualityParser.detect(headerBytes)
        val quality = if (detected != null) {
            AudioFileQualityParser.toQualityEvidence(
                detected = detected,
                fileSizeBytes = fileSizeBytes,
                sha256 = sha256,
                masterProvenance = masterProvenance,
            ).let { evidence ->
                if (evidence.durationMs == null && durationMs != null) evidence.copy(durationMs = durationMs) else evidence
            }
        } else {
            QualityEvidence(
                fileSizeBytes = fileSizeBytes,
                sha256 = sha256,
                masterProvenance = masterProvenance,
                verificationMethod = QualityVerificationMethod.UNKNOWN,
                qualityTier = QualityTier.UNKNOWN,
            ).classified()
        }
        return LocalAudioAsset(
            trackId = trackId,
            uri = uri,
            fileName = fileName,
            fileSizeBytes = fileSizeBytes,
            sha256 = sha256,
            quality = quality,
            title = title,
            artists = artists,
            album = album,
            durationMs = durationMs ?: detected?.durationMs,
        )
    }

    /** 纯 Kotlin SHA-256，避免 Android/iOS 共用模型依赖平台摘要 API。 */
    fun sha256Hex(input: ByteArray): String {
        val digest = StreamingSha256()
        digest.update(input)
        return digest.finishHex()
    }
}
