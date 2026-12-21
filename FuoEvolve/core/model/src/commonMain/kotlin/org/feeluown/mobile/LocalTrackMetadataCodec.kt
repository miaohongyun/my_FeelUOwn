package org.feeluown.mobile

import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * 本地音质证据的持久化编解码。
 *
 * 各平台原有的 metadata override 只保存标题/歌手/专辑，K6.14 以可选字符串字段扩展，
 * 旧数据没有这些字段时保持原样，不推断音质、不补造 SHA-256。
 */
object LocalTrackMetadataCodec {
    private val json = Json { ignoreUnknownKeys = true }

    fun encodeQuality(quality: QualityEvidence?): String? = quality?.let {
        json.encodeToString(QualityEvidence.serializer(), it)
    }

    fun decodeQuality(payload: String?): QualityEvidence? {
        if (payload.isNullOrBlank()) return null
        return runCatching { json.decodeFromString(QualityEvidence.serializer(), payload) }.getOrNull()
    }

    fun decodeFileSize(payload: String?): Long? = payload?.toLongOrNull()?.takeIf { it > 0 }
}
