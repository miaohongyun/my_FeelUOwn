package org.feeluown.mobile

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/** 电视歌词临时会话管理、授权拒绝与安全边界的单元测试。 */
class TvLyricsSessionTest {
  /** 创建会话应生成唯一凭据，且新会话立即替换旧会话的单会话绑定。 */
  @Test
  fun createSessionIssuesUniqueCredentialsAndBindsOnlyOneActiveSession() {
    var now = 1_000L
    val manager = manager { now }

    val first = manager.createSession()
    val second = manager.createSession()

    assertNotEquals(first.sessionId, second.sessionId)
    assertNotEquals(first.authorizationToken, second.authorizationToken)
    assertEquals(second.sessionId, manager.activeSession()?.sessionId)
    assertEquals(
      TvLyricsAuthorizationResult.Denied(TvLyricsRejection.UnknownSession),
      manager.authorize(first.sessionId, first.authorizationToken),
    )
  }

  /** 一次性授权 token 只能消费一次，重放必须被拒绝。 */
  @Test
  fun authorizationTokenIsConsumedOnceAndReplayIsRejected() {
    var now = 1_000L
    val manager = manager { now }
    val session = manager.createSession()

    val granted = manager.authorize(session.sessionId, session.authorizationToken)
    assertTrue(granted is TvLyricsAuthorizationResult.Granted)
    assertEquals(
      TvLyricsAuthorizationResult.Denied(TvLyricsRejection.AuthorizationConsumed),
      manager.authorize(session.sessionId, session.authorizationToken),
    )
  }

  /** 超过 TTL 的会话授权与请求都应被视为过期并被清理。 */
  @Test
  fun expiredSessionIsRejectedAndPurged() {
    var now = 1_000L
    val manager = manager(ttlMs = 5_000L) { now }
    val session = manager.createSession()
    val granted = manager.authorize(session.sessionId, session.authorizationToken)
    assertTrue(granted is TvLyricsAuthorizationResult.Granted)
    manager.publishSnapshot(session.sessionId, granted.receiverToken, snapshot("track-1"))

    now += 5_000L
    assertEquals(1, manager.purgeExpired())
    assertNull(manager.activeSession())
    assertNull(manager.currentSnapshot(session.sessionId, granted.receiverToken))
    assertEquals(
      TvLyricsAuthorizationResult.Denied(TvLyricsRejection.UnknownSession),
      manager.authorize(session.sessionId, session.authorizationToken),
    )
  }

  /** 授权不得在过期边界上通过。 */
  @Test
  fun authorizationAtExactExpiryIsRejected() {
    var now = 1_000L
    val manager = manager(ttlMs = 5_000L) { now }
    val session = manager.createSession()

    now += 5_000L
    val result = manager.authorize(session.sessionId, session.authorizationToken)
    assertEquals(TvLyricsAuthorizationResult.Denied(TvLyricsRejection.Expired), result)
  }

  /** 用另一个会话的授权 token 必须被识别为跨会话攻击并拒绝。 */
  @Test
  fun crossSessionAuthorizationTokenIsRejected() {
    var now = 1_000L
    val manager = manager { now }
    val first = manager.createSession()
    val second = manager.createSession()

    assertEquals(
      TvLyricsAuthorizationResult.Denied(TvLyricsRejection.CrossSession),
      manager.authorize(second.sessionId, first.authorizationToken),
    )
  }

  /** 错误授权 token 必须被拒绝，且不会消费正确 token。 */
  @Test
  fun invalidAuthorizationTokenIsRejectedWithoutConsumingSession() {
    var now = 1_000L
    val manager = manager { now }
    val session = manager.createSession()

    assertEquals(
      TvLyricsAuthorizationResult.Denied(TvLyricsRejection.InvalidAuthorization),
      manager.authorize(session.sessionId, "0123456789abcdef"),
    )
    assertTrue(manager.authorize(session.sessionId, session.authorizationToken) is TvLyricsAuthorizationResult.Granted)
  }

  /** 授权路径只允许固定结构，拒绝路径穿越、附加查询与非法字符。 */
  @Test
  fun authorizationPathIsParsedStrictly() {
    var now = 1_000L
    val manager = manager { now }
    val session = manager.createSession()
    val path = manager.authorizationPath(session.sessionId, session.authorizationToken)

    assertEquals(session.sessionId to session.authorizationToken, manager.parseAuthorizationPath(path))
    assertNull(manager.parseAuthorizationPath("$path?extra=1"))
    assertNull(manager.parseAuthorizationPath("/lyrics/${session.sessionId}/authorize/../secret"))
    assertNull(manager.parseAuthorizationPath("/lyrics/${session.sessionId}/authorize/NOT_HEX"))
    assertNull(manager.parseAuthorizationPath("http://host$path"))
    assertEquals(
      TvLyricsAuthorizationResult.Denied(TvLyricsRejection.ForbiddenPath),
      manager.authorizeFromPath("/lyrics/${session.sessionId}/stream/abc"),
    )
    assertTrue(manager.authorizeFromPath(path) is TvLyricsAuthorizationResult.Granted)
  }

  /** 未授权接收端与跨会话接收端 token 都不能读取快照。 */
  @Test
  fun unauthorizedAndCrossSessionReceiverTokensAreRejected() {
    var now = 1_000L
    val manager = manager { now }
    val first = manager.createSession()
    val firstGrant = manager.authorize(first.sessionId, first.authorizationToken)
    assertTrue(firstGrant is TvLyricsAuthorizationResult.Granted)
    val second = manager.createSession()
    val secondGrant = manager.authorize(second.sessionId, second.authorizationToken)
    assertTrue(secondGrant is TvLyricsAuthorizationResult.Granted)

    assertEquals(
      TvLyricsRequestResult.Denied(TvLyricsRejection.CrossSession),
      manager.validateRequest(
        path = "/lyrics/${second.sessionId}/snapshot",
        sessionId = first.sessionId,
        receiverToken = firstGrant.receiverToken,
      ),
    )
    assertEquals(
      TvLyricsRequestResult.Denied(TvLyricsRejection.UnauthorizedReceiver),
      manager.validateRequest(
        path = "/lyrics/${second.sessionId}/snapshot",
        sessionId = second.sessionId,
        receiverToken = firstGrant.receiverToken,
      ),
    )
    assertNull(manager.currentSnapshot(second.sessionId, firstGrant.receiverToken))
    assertEquals(
      TvLyricsRejection.UnauthorizedReceiver,
      manager.publishSnapshot(second.sessionId, firstGrant.receiverToken, snapshot("track-x")),
    )
  }

  /** 请求校验只放行 lyrics 白名单路径与资源类型。 */
  @Test
  fun requestValidationOnlyAllowsWhitelistedLyricResources() {
    var now = 1_000L
    val manager = manager { now }
    val session = manager.createSession()
    val grant = manager.authorize(session.sessionId, session.authorizationToken)
    assertTrue(grant is TvLyricsAuthorizationResult.Granted)
    val token = grant.receiverToken

    assertEquals(
      TvLyricsRequestResult.Allowed(TvLyricsResource.Page),
      manager.validateRequest("/lyrics/${session.sessionId}", session.sessionId, token),
    )
    assertEquals(
      TvLyricsRequestResult.Allowed(TvLyricsResource.Snapshot),
      manager.validateRequest("/lyrics/${session.sessionId}/snapshot", session.sessionId, token),
    )
    assertEquals(
      TvLyricsRequestResult.Allowed(TvLyricsResource.Script),
      manager.validateRequest("/lyrics/${session.sessionId}/app.js", session.sessionId, token),
    )
    assertEquals(
      TvLyricsRequestResult.Allowed(TvLyricsResource.Style),
      manager.validateRequest("/lyrics/${session.sessionId}/style.css", session.sessionId, token),
    )
    assertEquals(
      TvLyricsRequestResult.Denied(TvLyricsRejection.ForbiddenPath),
      manager.validateRequest("/lyrics/${session.sessionId}/admin", session.sessionId, token),
    )
    assertEquals(
      TvLyricsRequestResult.Denied(TvLyricsRejection.ForbiddenPath),
      manager.validateRequest("/index.html", session.sessionId, token),
    )
  }

  /** 任何试图代理外部地址或夹带音源 URL、凭据的请求都必须被拒绝。 */
  @Test
  fun proxyAndCredentialRequestsAreRejected() {
    var now = 1_000L
    val manager = manager { now }
    val session = manager.createSession()
    val grant = manager.authorize(session.sessionId, session.authorizationToken)
    assertTrue(grant is TvLyricsAuthorizationResult.Granted)
    val token = grant.receiverToken
    val base = "/lyrics/${session.sessionId}/snapshot"

    assertEquals(
      TvLyricsRequestResult.Denied(TvLyricsRejection.ProxyAttempt),
      manager.validateRequest("$base?url=http://cdn.example/song.mp3", session.sessionId, token),
    )
    assertEquals(
      TvLyricsRequestResult.Denied(TvLyricsRejection.ProxyAttempt),
      manager.validateRequest("/stream/${session.sessionId}/audio.mp3", session.sessionId, token),
    )
    assertEquals(
      TvLyricsRequestResult.Denied(TvLyricsRejection.ProxyAttempt),
      manager.validateRequest("/lyrics/${session.sessionId}/../proxy", session.sessionId, token),
    )
    assertEquals(
      TvLyricsRequestResult.Denied(TvLyricsRejection.SensitivePayload),
      manager.validateRequest(base, session.sessionId, token, query = "vkey=secret"),
    )
    assertEquals(
      TvLyricsRequestResult.Denied(TvLyricsRejection.SensitivePayload),
      manager.validateRequest("$base/Cookie", session.sessionId, token),
    )
  }

  /** 授权后一旦会话过期，即便持有合法接收端 token 也不能再读取快照。 */
  @Test
  fun authorizedReceiverCannotReadAfterExpiry() {
    var now = 1_000L
    val manager = manager(ttlMs = 20_000L) { now }
    val session = manager.createSession()
    val grant = manager.authorize(session.sessionId, session.authorizationToken)
    assertTrue(grant is TvLyricsAuthorizationResult.Granted)
    manager.publishSnapshot(session.sessionId, grant.receiverToken, snapshot("track-1"))
    assertNotNull(manager.currentSnapshot(session.sessionId, grant.receiverToken))

    now += 20_000L
    assertEquals(
      TvLyricsRequestResult.Denied(TvLyricsRejection.Expired),
      manager.validateRequest("/lyrics/${session.sessionId}/snapshot", session.sessionId, grant.receiverToken),
    )
    assertNull(manager.currentSnapshot(session.sessionId, grant.receiverToken))
  }

  /** 手机切歌后发布新快照应刷新歌曲身份与歌词，sequence 单调递增。 */
  @Test
  fun publishingSnapshotOnTrackChangeRefreshesTheReceiver() {
    var now = 1_000L
    val manager = manager { now }
    val session = manager.createSession()
    val grant = manager.authorize(session.sessionId, session.authorizationToken)
    assertTrue(grant is TvLyricsAuthorizationResult.Granted)
    val token = grant.receiverToken

    assertNull(manager.publishSnapshot(session.sessionId, token, snapshot("track-1", "晴天")))
    val first = manager.currentSnapshot(session.sessionId, token)
    assertNotNull(first)
    assertEquals("track-1", first.track.trackId)
    assertEquals(1L, first.sequence)

    assertNull(manager.publishSnapshot(session.sessionId, token, snapshot("track-2", "稻香")))
    val second = manager.currentSnapshot(session.sessionId, token)
    assertNotNull(second)
    assertEquals("track-2", second.track.trackId)
    assertEquals("稻香", second.track.title)
    assertEquals(2L, second.sequence)
    assertTrue(second.sequence > first.sequence)
  }

  /** 停止投屏时主动失效会话应清空快照并解除活跃绑定。 */
  @Test
  fun invalidateRemovesSessionAndSnapshot() {
    var now = 1_000L
    val manager = manager { now }
    val session = manager.createSession()
    val grant = manager.authorize(session.sessionId, session.authorizationToken)
    assertTrue(grant is TvLyricsAuthorizationResult.Granted)
    manager.publishSnapshot(session.sessionId, grant.receiverToken, snapshot("track-1"))

    assertTrue(manager.invalidate(session.sessionId))
    assertFalse(manager.invalidate(session.sessionId))
    assertNull(manager.activeSession())
    assertNull(manager.currentSnapshot(session.sessionId, grant.receiverToken))
  }

  /** 会话 ID、一次性授权凭据与接收端凭据必须全部来自注入的随机源，不存在隐藏伪随机回退。 */
  @Test
  fun everyCredentialComesFromTheInjectedRandomSource() {
    var now = 1_000L
    val firstSource = RecordingRandomSource()
    val first = TvLyricsSessionManager(clock = { now }, random = firstSource)
    val session = first.createSession()
    val grant = first.authorize(session.sessionId, session.authorizationToken)
    assertTrue(grant is TvLyricsAuthorizationResult.Granted)
    assertEquals(listOf(12, 24, 24), firstSource.callSizes)
    assertEquals(firstSource.expectedHex(0), session.sessionId)
    assertEquals(firstSource.expectedHex(1), session.authorizationToken)
    assertEquals(firstSource.expectedHex(2), grant.receiverToken)

    val repeated = TvLyricsSessionManager(clock = { now }, random = RecordingRandomSource())
    val repeatedSession = repeated.createSession()
    val repeatedGrant = repeated.authorize(repeatedSession.sessionId, repeatedSession.authorizationToken)
    assertEquals(session.sessionId, repeatedSession.sessionId)
    assertEquals(session.authorizationToken, repeatedSession.authorizationToken)
    assertEquals(
      grant.receiverToken,
      (repeatedGrant as TvLyricsAuthorizationResult.Granted).receiverToken,
    )
  }

  /** 向活跃会话发布快照必须先完成授权；失效活跃会话后不可再发布或读取。 */
  @Test
  fun publishActiveSnapshotRequiresGrantAndInvalidateActiveRevokes() {
    var now = 1_000L
    val manager = manager(ttlMs = 20_000L) { now }
    val session = manager.createSession()
    val snapshot = snapshot("track-1")

    assertEquals(TvLyricsRejection.UnauthorizedReceiver, manager.publishActiveSnapshot(snapshot))

    val grant = manager.authorize(session.sessionId, session.authorizationToken)
    assertTrue(grant is TvLyricsAuthorizationResult.Granted)
    val token = grant.receiverToken
    assertNull(manager.publishActiveSnapshot(snapshot))
    assertNotNull(manager.currentSnapshot(session.sessionId, token))

    now += 20_000L
    assertEquals(TvLyricsRejection.Expired, manager.publishActiveSnapshot(snapshot))

    val fresh = manager.createSession()
    assertTrue(manager.authorize(fresh.sessionId, fresh.authorizationToken) is TvLyricsAuthorizationResult.Granted)
    assertNull(manager.publishActiveSnapshot(snapshot))
    assertTrue(manager.invalidateActive())
    assertFalse(manager.invalidateActive())
    assertNull(manager.activeSession())
    assertEquals(TvLyricsRejection.UnknownSession, manager.publishActiveSnapshot(snapshot))
  }

  private class RecordingRandomSource : TvLyricsRandomSource {
    val callSizes = mutableListOf<Int>()
    private val generated = mutableListOf<ByteArray>()
    private var counter = 0

    override fun nextBytes(bytes: ByteArray) {
      callSizes += bytes.size
      for (index in bytes.indices) {
        counter = (counter + 1) and 0xff
        val value = if (counter == 0) 1 else counter
        bytes[index] = value.toByte()
      }
      generated += bytes.copyOf()
    }

    fun expectedHex(callIndex: Int): String =
      generated[callIndex].joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
  }

  private fun manager(ttlMs: Long = 600_000L, clock: () -> Long): TvLyricsSessionManager {
    val random = Random(20261223L)
    return TvLyricsSessionManager(
      ttlMs = ttlMs,
      clock = clock,
      random = TvLyricsRandomSource { bytes -> random.nextBytes(bytes) },
    )
  }

  private fun snapshot(trackId: String, title: String = "晴天"): TvLyricsSnapshot = TvLyricsSnapshot(
    track = TvLyricsTrackIdentity(trackId = trackId, title = title, artists = "周杰伦"),
    positionMs = 12_000L,
    durationMs = 269_000L,
    currentLine = TvLyricsLine(text = "故事的小黄花", translation = "Story's little yellow flower"),
    nextLine = TvLyricsLine(text = "从出生那年就飘着"),
    emittedAtMs = 1_000L,
  )
}
