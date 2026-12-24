package org.feeluown.mobile

import kotlin.time.TimeSource

/**
 * 电视歌词临时会话管理与请求校验。
 *
 * 手机在投屏期间按需开启一个仅服务于歌词数据的临时会话：二维码携带一次性授权 token，
 * 电视浏览器首次访问授权路径后换取接收端 token，之后只能读取白名单内的歌词页面、
 * 快照与静态资源。会话绑定单个设备、带 TTL 过期与失效清理，绝不代理任意 URL，也绝不
 * 下发音源地址、鉴权头或用户凭据。
 *
 * 本类只负责会话与授权状态，不启动任何网络监听；HTTP 层由宿主按需绑定，并复用本类的
 * 校验结果决定是否响应。
 */

/** 会话授权或请求被拒绝的原因，便于宿主记录脱敏日志。 */
enum class TvLyricsRejection {
  /** 未知会话或会话已被新会话替换。 */
  UnknownSession,
  /** 会话已超过 TTL。 */
  Expired,
  /** 一次性授权 token 已被消费，拒绝重放。 */
  AuthorizationConsumed,
  /** 授权 token 与当前会话不匹配。 */
  InvalidAuthorization,
  /** 授权 token 属于另一个会话。 */
  CrossSession,
  /** 接收端 token 与当前会话不匹配。 */
  UnauthorizedReceiver,
  /** 请求路径不在歌词白名单内。 */
  ForbiddenPath,
  /** 请求试图借歌词服务代理外部地址。 */
  ProxyAttempt,
  /** 请求携带音源地址、凭据或额外查询参数。 */
  SensitivePayload,
}

/** 创建会话后交给宿主生成二维码的凭据（不含音源地址）。 */
data class TvLyricsSessionCredentials(
  val sessionId: String,
  val authorizationToken: String,
  val expiresAtMs: Long,
)

/** 一次性授权的结果。 */
sealed interface TvLyricsAuthorizationResult {
  /** 授权成功，返回接收端后续读取快照所用的 token。 */
  data class Granted(val receiverToken: String, val expiresAtMs: Long) : TvLyricsAuthorizationResult

  /** 授权被拒绝。 */
  data class Denied(val reason: TvLyricsRejection) : TvLyricsAuthorizationResult
}

/** 电视浏览器允许请求的歌词资源类型。 */
enum class TvLyricsResource {
  /** 歌词页面。 */
  Page,
  /** 歌词同步快照 JSON。 */
  Snapshot,
  /** 页面脚本。 */
  Script,
  /** 页面样式。 */
  Style,
}

/** 请求校验的结果。 */
sealed interface TvLyricsRequestResult {
  /** 请求合法，允许访问对应歌词资源。 */
  data class Allowed(val resource: TvLyricsResource) : TvLyricsRequestResult

  /** 请求被拒绝。 */
  data class Denied(val reason: TvLyricsRejection) : TvLyricsRequestResult
}

/**
 * 可注入的随机字节源。
 *
 * commonMain 不直接依赖平台安全随机实现，由宿主注入：Android 侧使用
 * `java.security.SecureRandom`，测试使用可控随机源。生产环境禁止回退到伪随机实现。
 */
fun interface TvLyricsRandomSource {
  /** 用随机字节填满 [bytes]；实现必须使用密码学安全随机源。 */
  fun nextBytes(bytes: ByteArray)
}

/**
 * 管理单个临时歌词会话及其授权状态。
 *
 * [clock] 返回单调时钟毫秒值，便于单元测试精确推进时间；默认使用系统单调时钟。
 * [random] 用于生成会话与 token，必须由宿主注入平台安全随机源（如 SecureRandom）；
 * 本类不提供任何伪随机默认值，避免生产环境静默回退到可预测随机源。
 */
class TvLyricsSessionManager(
  private val ttlMs: Long = DEFAULT_TTL_MS,
  private val clock: () -> Long = { TimeSource.Monotonic.markNow().elapsedNow().inWholeMilliseconds },
  private val random: TvLyricsRandomSource,
) {
  /** 会话内部状态；授权 token 只能被消费一次，快照仅保存最新一份。 */
  private class SessionEntry(
    val sessionId: String,
    val authorizationToken: String,
    val expiresAtMs: Long,
  ) {
    var authorizationConsumed: Boolean = false
    var receiverToken: String? = null
    var snapshot: TvLyricsSnapshot? = null
    var sequence: Long = 0L
  }

  private val sessions = mutableMapOf<String, SessionEntry>()
  private var activeSessionId: String? = null

  /**
   * 开启一个新的临时歌词会话；同一时刻只允许一个活跃会话。
   *
   * 新会话创建时旧会话立即失效，避免局域网内同时存在多个可用授权入口。
   */
  fun createSession(nowMs: Long = clock()): TvLyricsSessionCredentials {
    purgeExpired(nowMs)
    val sessionId = randomHex(SESSION_ID_BYTES)
    val authorizationToken = randomHex(AUTH_TOKEN_BYTES)
    val expiresAtMs = nowMs + ttlMs
    sessions[sessionId] = SessionEntry(sessionId, authorizationToken, expiresAtMs)
    activeSessionId = sessionId
    return TvLyricsSessionCredentials(sessionId, authorizationToken, expiresAtMs)
  }

  /** 返回当前活跃会话凭据；会话不存在或已过期时返回空。 */
  fun activeSession(nowMs: Long = clock()): TvLyricsSessionCredentials? {
    purgeExpired(nowMs)
    val id = activeSessionId ?: return null
    val entry = sessions[id] ?: return null
    return TvLyricsSessionCredentials(entry.sessionId, entry.authorizationToken, entry.expiresAtMs)
  }

  /** 构造一次性授权路径，供宿主编入二维码内容。 */
  fun authorizationPath(sessionId: String, authorizationToken: String): String =
    "$LYRICS_PATH_PREFIX/$sessionId/$AUTHORIZE_SEGMENT/$authorizationToken"

  /**
   * 解析授权路径中的会话 ID 与一次性授权 token。
   *
   * 路径段只允许固定小写十六进制字符，天然拒绝路径穿越、附加查询与任意 URL。
   */
  fun parseAuthorizationPath(path: String): Pair<String, String>? {
    if (path.contains('?') || path.contains('#')) return null
    if (path.contains('\\') || path.contains("//") || path.contains('@')) return null
    val parts = path.split('/').filter { it.isNotEmpty() }
    if (parts.size != 4) return null
    if (parts[0] != LYRICS_PATH_PREFIX.trim('/')) return null
    if (parts[2] != AUTHORIZE_SEGMENT) return null
    val sessionId = parts[1]
    val token = parts[3]
    if (!isHex(sessionId) || !isHex(token)) return null
    return sessionId to token
  }

  /**
   * 用一次性授权 token 换取接收端 token。
   *
   * 拒绝过期会话、错误 token、跨会话 token 与重复授权，防止二维码被转发后反复使用。
   */
  fun authorize(
    sessionId: String,
    authorizationToken: String,
    nowMs: Long = clock(),
  ): TvLyricsAuthorizationResult {
    val entry = sessions[sessionId] ?: return TvLyricsAuthorizationResult.Denied(TvLyricsRejection.UnknownSession)
    if (nowMs >= entry.expiresAtMs) {
      purgeExpired(nowMs)
      return TvLyricsAuthorizationResult.Denied(TvLyricsRejection.Expired)
    }
    if (activeSessionId != sessionId) {
      return TvLyricsAuthorizationResult.Denied(TvLyricsRejection.UnknownSession)
    }
    if (entry.authorizationConsumed) {
      return TvLyricsAuthorizationResult.Denied(TvLyricsRejection.AuthorizationConsumed)
    }
    if (entry.authorizationToken != authorizationToken) {
      val belongsToOther = sessions.values.any {
        it.sessionId != sessionId && it.authorizationToken == authorizationToken
      }
      val reason = if (belongsToOther) TvLyricsRejection.CrossSession else TvLyricsRejection.InvalidAuthorization
      return TvLyricsAuthorizationResult.Denied(reason)
    }
    purgeExpired(nowMs)
    sessions.keys.filter { it != sessionId }.forEach(sessions::remove)
    entry.authorizationConsumed = true
    val receiverToken = randomHex(RECEIVER_TOKEN_BYTES)
    entry.receiverToken = receiverToken
    return TvLyricsAuthorizationResult.Granted(receiverToken, entry.expiresAtMs)
  }

  /**
   * 从授权路径完成一次性授权，便于 HTTP 层直接对接。
   *
   * 路径格式非法时按禁止路径处理，不泄露任何会话信息。
   */
  fun authorizeFromPath(path: String, nowMs: Long = clock()): TvLyricsAuthorizationResult {
    val parsed = parseAuthorizationPath(path)
      ?: return TvLyricsAuthorizationResult.Denied(TvLyricsRejection.ForbiddenPath)
    return authorize(parsed.first, parsed.second, nowMs)
  }

  /**
   * 校验电视浏览器的一次歌词资源请求。
   *
   * 仅允许白名单内的页面、快照、脚本与样式路径；禁止任何查询参数，禁止携带音源
   * URL、Cookie、签名或代理特征，禁止跨会话与未授权接收端访问。
   */
  fun validateRequest(
    path: String,
    sessionId: String,
    receiverToken: String,
    query: String = "",
    nowMs: Long = clock(),
  ): TvLyricsRequestResult {
    if (looksLikeProxyAttempt(path, query)) {
      return TvLyricsRequestResult.Denied(TvLyricsRejection.ProxyAttempt)
    }
    if (looksLikeSensitivePayload(path, query)) {
      return TvLyricsRequestResult.Denied(TvLyricsRejection.SensitivePayload)
    }
    val parsed = parseLyricPath(path)
      ?: return TvLyricsRequestResult.Denied(TvLyricsRejection.ForbiddenPath)
    if (parsed.first != sessionId) {
      return TvLyricsRequestResult.Denied(TvLyricsRejection.CrossSession)
    }
    val entry = sessions[sessionId] ?: return TvLyricsRequestResult.Denied(TvLyricsRejection.UnknownSession)
    if (nowMs >= entry.expiresAtMs) {
      purgeExpired(nowMs)
      return TvLyricsRequestResult.Denied(TvLyricsRejection.Expired)
    }
    purgeExpired(nowMs)
    if (activeSessionId != sessionId) {
      return TvLyricsRequestResult.Denied(TvLyricsRejection.UnknownSession)
    }
    val grantedToken = entry.receiverToken
      ?: return TvLyricsRequestResult.Denied(TvLyricsRejection.UnauthorizedReceiver)
    if (grantedToken != receiverToken) {
      return TvLyricsRequestResult.Denied(TvLyricsRejection.UnauthorizedReceiver)
    }
    return TvLyricsRequestResult.Allowed(parsed.second)
  }

  /**
   * 发布歌词同步快照；仅接受已授权接收端，且快照不含音源地址或凭据。
   *
   * 手机切歌后调用本方法以新的歌曲身份刷新快照，电视端在下一次读取时自动更新。
   */
  fun publishSnapshot(
    sessionId: String,
    receiverToken: String,
    snapshot: TvLyricsSnapshot,
    nowMs: Long = clock(),
  ): TvLyricsRejection? {
    val validation = validateRequest(
      path = "$LYRICS_PATH_PREFIX/$sessionId/snapshot",
      sessionId = sessionId,
      receiverToken = receiverToken,
      nowMs = nowMs,
    )
    val entry = sessions[sessionId]
      ?: return (validation as? TvLyricsRequestResult.Denied)?.reason ?: TvLyricsRejection.UnknownSession
    if (validation is TvLyricsRequestResult.Denied) return validation.reason
    entry.sequence += 1L
    entry.snapshot = snapshot.copy(sequence = entry.sequence)
    return null
  }

  /** 读取当前歌词同步快照；会话未授权或已过期时返回空。 */
  fun currentSnapshot(
    sessionId: String,
    receiverToken: String,
    nowMs: Long = clock(),
  ): TvLyricsSnapshot? {
    val validation = validateRequest(
      path = "$LYRICS_PATH_PREFIX/$sessionId/snapshot",
      sessionId = sessionId,
      receiverToken = receiverToken,
      nowMs = nowMs,
    )
    if (validation is TvLyricsRequestResult.Denied) return null
    return sessions[sessionId]?.snapshot
  }

  /**
   * 向当前活跃且已授权的会话发布快照，供宿主在投屏期间直接调用。
   *
   * 手机侧无需持有接收端凭据：会话尚未授权、已过期或不存在时返回对应拒绝原因且不写入。
   */
  fun publishActiveSnapshot(
    snapshot: TvLyricsSnapshot,
    nowMs: Long = clock(),
  ): TvLyricsRejection? {
    val sessionId = activeSessionId ?: return TvLyricsRejection.UnknownSession
    val entry = sessions[sessionId] ?: return TvLyricsRejection.UnknownSession
    if (nowMs >= entry.expiresAtMs) {
      purgeExpired(nowMs)
      return TvLyricsRejection.Expired
    }
    val receiverToken = entry.receiverToken
      ?: return TvLyricsRejection.UnauthorizedReceiver
    return publishSnapshot(sessionId, receiverToken, snapshot, nowMs)
  }

  /**
   * 清理所有已过期的会话及其快照，返回被清理的会话数量。
   *
   * 过期清理同时释放活跃会话绑定，确保局域网不会残留可访问的歌词入口。
   */
  fun purgeExpired(nowMs: Long = clock()): Int {
    val expired = sessions.filterValues { nowMs >= it.expiresAtMs }.keys
    expired.forEach { sessions.remove(it) }
    if (activeSessionId != null && activeSessionId !in sessions) {
      activeSessionId = null
    }
    return expired.size
  }

  /** 停止投屏时主动失效会话并清空快照，返回是否确实移除了一个会话。 */
  fun invalidate(sessionId: String): Boolean {
    val removed = sessions.remove(sessionId) != null
    if (activeSessionId == sessionId) activeSessionId = null
    return removed
  }

  /** 停止投屏时失效当前活跃会话；没有活跃会话时返回 false。 */
  fun invalidateActive(): Boolean {
    val sessionId = activeSessionId ?: return false
    return invalidate(sessionId)
  }

  /** 解析白名单歌词路径，返回会话 ID 与对应资源类型。 */
  private fun parseLyricPath(path: String): Pair<String, TvLyricsResource>? {
    val clean = path.substringBefore('?').substringBefore('#')
    if (clean.contains('\\') || clean.contains("//") || clean.contains('@')) return null
    val parts = clean.split('/').filter { it.isNotEmpty() }
    if (parts.size !in 2..3) return null
    if (parts[0] != LYRICS_PATH_PREFIX.trim('/')) return null
    val sessionId = parts[1]
    if (!isHex(sessionId)) return null
    val resource = when {
      parts.size == 2 -> TvLyricsResource.Page
      parts[2] == SNAPSHOT_SEGMENT -> TvLyricsResource.Snapshot
      parts[2] == SCRIPT_SEGMENT -> TvLyricsResource.Script
      parts[2] == STYLE_SEGMENT -> TvLyricsResource.Style
      else -> return null
    }
    return sessionId to resource
  }

  /** 识别试图把歌词服务当作通用局域网代理的请求。 */
  private fun looksLikeProxyAttempt(path: String, query: String): Boolean {
    val combined = "$path?$query".lowercase()
    return combined.contains("://") ||
      PROXY_MARKERS.any { combined.contains(it) } ||
      combined.contains("..") ||
      combined.contains("%2e") ||
      combined.contains("%2f") ||
      combined.contains("..\\")
  }

  /** 识别携带音源地址、凭据或附加查询参数的请求。 */
  private fun looksLikeSensitivePayload(path: String, query: String): Boolean {
    if (query.isNotEmpty()) return true
    val combined = path.lowercase()
    return CREDENTIAL_MARKERS.any { combined.contains(it) }
  }

  /** 仅允许小写十六进制字符的会话与 token 段。 */
  private fun isHex(value: String): Boolean =
    value.isNotEmpty() && value.all { it in '0'..'9' || it in 'a'..'f' }

  /** 生成固定长度的十六进制随机串。 */
  private fun randomHex(byteCount: Int): String {
    val bytes = ByteArray(byteCount)
    random.nextBytes(bytes)
    return bytes.joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
  }

  private companion object {
    const val DEFAULT_TTL_MS = 10L * 60L * 1_000L
    const val SESSION_ID_BYTES = 12
    const val AUTH_TOKEN_BYTES = 24
    const val RECEIVER_TOKEN_BYTES = 24
    const val LYRICS_PATH_PREFIX = "/lyrics"
    const val AUTHORIZE_SEGMENT = "authorize"
    const val SNAPSHOT_SEGMENT = "snapshot"
    const val SCRIPT_SEGMENT = "app.js"
    const val STYLE_SEGMENT = "style.css"
    val PROXY_MARKERS = listOf("/proxy", "/fetch", "/stream", "/http", "/https", "/url", "/raw", "url=", "uri=", "target=")
    val CREDENTIAL_MARKERS = listOf("cookie", "authorization", "vkey", "music_u", "secret", "password", "credential", "headers")
  }
}
