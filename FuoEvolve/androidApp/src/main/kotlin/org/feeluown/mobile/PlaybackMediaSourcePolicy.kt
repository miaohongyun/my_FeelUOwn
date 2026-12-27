package org.feeluown.mobile

import androidx.media3.common.PlaybackException
import androidx.media3.datasource.HttpDataSource

/**
 * K6.24-E Android 播放媒体源与错误分类纯策略函数。
 *
 * 错误分类与 URL/请求头判定与 Android 组件解耦，便于本地 JVM 单测确定性覆盖；
 * 所有输入都不含完整签名 URL 或凭据，绝不落日志。
 */

/** 路径部分以 `.m3u8` 结尾（忽略 query/fragment）视为 HLS。 */
internal fun isHlsPlaybackUrl(url: String): Boolean =
    url.substringBefore('?').substringBefore('#').endsWith(".m3u8", ignoreCase = true)

/** 下发给音频 CDN 的请求头只保留 Referer/User-Agent，剔除 Cookie/Authorization 等凭据。 */
internal fun sanitizeCdnHeadersForPlayer(headers: Map<String, String>): Map<String, String> =
    headers.filter { (key, _) ->
        val lower = key.lowercase()
        lower == "referer" || lower == "user-agent"
    }

/**
 * K6.25-C 稳定媒体缓存键：只由逻辑曲目、后端与规范化 URL path 组成。
 *
 * 去掉每次换线自增的 `lineAttemptKey` 与会过期的签名 query，
 * 让同一首歌换签名 URL 后仍可命中本地已缓存分片；不同曲目/不同后端仍严格隔离。
 * `lineAttemptKey` 只用于回调身份归属，绝不混入缓存 key。
 */
internal fun mediaCacheKey(trackId: String, backendId: String?, url: String): String {
    val normalizedPath = url.substringBefore('?').substringBefore('#')
    return "media|$trackId|backend=${backendId.orEmpty()}|path=$normalizedPath"
}

/**
 * 结构化分类：优先使用 HTTP 响应码与 Media3 错误码，最后才退回中文文案。
 * [httpStatusCode] 为 null 表示非 HTTP 错误；[causeNames] 为异常 cause 链的简名。
 */
internal fun classifyPlaybackFailureKind(
    errorCode: Int,
    httpStatusCode: Int?,
    causeNames: List<String>,
    errorCodeName: String? = null,
): PlaybackErrorKind {
    when (httpStatusCode) {
        401, 403 -> return PlaybackErrorKind.ADDRESS_EXPIRED
        in 200..599 -> return PlaybackErrorKind.HTTP_ERROR
    }
    val causes = causeNames.joinToString(" ").lowercase()
    if (errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ||
        errorCode == PlaybackException.ERROR_CODE_TIMEOUT ||
        causes.contains("sockettimeout") || causes.contains("timeoutexception")
    ) {
        return PlaybackErrorKind.TIMEOUT
    }
    if (causes.contains("unknownhost") || causes.contains("socketexception") ||
        causes.contains("connectexception") || causes.contains("ioexception")
    ) {
        return PlaybackErrorKind.NETWORK
    }
    if (errorCode in PARSING_ERROR_CODES ||
        errorCodeName.orEmpty().contains("PARSING", ignoreCase = true)
    ) {
        return PlaybackErrorKind.PARSING
    }
    if (errorCodeName.orEmpty().contains("DECODER", ignoreCase = true)) {
        return PlaybackErrorKind.DECODE
    }
    return classifyPlaybackError(null, errorCodeName).takeUnless { it == PlaybackErrorKind.RIGHTS_OR_PREVIEW }
        ?: PlaybackErrorKind.UNKNOWN
}

private val PARSING_ERROR_CODES = setOf(
    PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
    PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
    PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED,
    PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED,
)

/** 从 Media3 PlaybackException 及其 cause 链提取结构化分类与 HTTP 状态码。 */
internal fun classifyPlaybackException(error: PlaybackException): Pair<PlaybackErrorKind, Int?> {
    var httpStatusCode: Int? = null
    val causes = mutableListOf<String>()
    var current: Throwable? = error.cause
    while (current != null) {
        causes += current::class.simpleName.orEmpty()
        if (httpStatusCode == null && current is HttpDataSource.InvalidResponseCodeException) {
            httpStatusCode = current.responseCode
        }
        current = current.cause
    }
    return classifyPlaybackFailureKind(error.errorCode, httpStatusCode, causes, error.errorCodeName) to httpStatusCode
}
