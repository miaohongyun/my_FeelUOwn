package org.feeluown.mobile

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 电视歌词同步快照模型、缺省逐字歌词与序列化安全边界的单元测试。 */
class TvLyricsSnapshotTest {
  /** 快照应完整携带当前句、下一句、翻译、罗马音、歌曲身份与播放进度。 */
  @Test
  fun snapshotCarriesCurrentNextTranslationRomanizationAndProgress() {
    val snapshot = TvLyricsSnapshot(
      track = TvLyricsTrackIdentity("track-1", "晴天", "周杰伦", "叶惠美"),
      positionMs = 45_000L,
      durationMs = 269_000L,
      currentLine = TvLyricsLine(
        text = "故事的小黄花",
        startMs = 44_000L,
        endMs = 48_000L,
        translation = "Story's little yellow flower",
        romanization = "Gu shi de xiao huang hua",
      ),
      nextLine = TvLyricsLine(text = "从出生那年就飘着", startMs = 48_000L),
      emittedAtMs = 77_000L,
      sequence = 3L,
    )

    assertEquals("故事的小黄花", snapshot.currentLine?.text)
    assertEquals("从出生那年就飘着", snapshot.nextLine?.text)
    assertEquals("Story's little yellow flower", snapshot.translation)
    assertEquals("Gu shi de xiao huang hua", snapshot.romanization)
    assertEquals(45_000L, snapshot.positionMs)
    assertEquals(269_000L, snapshot.durationMs)
    assertEquals("track-1", snapshot.track.trackId)
    assertEquals(3L, snapshot.sequence)
  }

  /** 没有真实逐字时间轴时必须明确为空且绝不插值伪造。 */
  @Test
  fun missingWordTimingIsExplicitlyEmptyAndNeverFabricated() {
    val snapshot = TvLyricsSnapshot(
      track = TvLyricsTrackIdentity("track-1", "晴天", "周杰伦"),
      currentLine = TvLyricsLine(text = "故事的小黄花", startMs = 44_000L, endMs = 48_000L),
    )

    assertTrue(snapshot.currentWords.isEmpty())
    assertFalse(snapshot.hasWordTiming)
    assertFalse(snapshot.currentLine!!.hasWordTiming)
    assertNull(snapshot.translation)
    assertNull(snapshot.romanization)

    val json = snapshot.toJson()
    assertTrue(json.contains("\"currentWords\":[]"))
    assertTrue(json.contains("\"hasWordTiming\":false"))
    assertTrue(json.contains("\"words\":[]"))
  }

  /** 真实逐字时间数据应原样保留，并正确反映在 JSON 中。 */
  @Test
  fun realWordTimingIsPreserved() {
    val snapshot = TvLyricsSnapshot(
      track = TvLyricsTrackIdentity("track-1", "晴天", "周杰伦"),
      currentLine = TvLyricsLine(
        text = "故事的小黄花",
        words = listOf(
          TvLyricsWord("故", 44_000L, 44_400L),
          TvLyricsWord("事", 44_400L, 44_800L),
        ),
      ),
    )

    assertTrue(snapshot.hasWordTiming)
    assertEquals(2, snapshot.currentWords.size)
    assertEquals("故", snapshot.currentWords.first().text)
    val json = snapshot.toJson()
    assertTrue(json.contains("\"hasWordTiming\":true"))
    assertTrue(json.contains("\"startMs\":44000,\"endMs\":44400"))
  }

  /** JSON 需转义特殊字符，且输出中不得包含音源地址或凭据字段。 */
  @Test
  fun jsonEscapesTextAndContainsNoSourceUrlOrCredentials() {
    val snapshot = TvLyricsSnapshot(
      track = TvLyricsTrackIdentity("track-1", "A \"B\" \\ C", "Artist\nName"),
      currentLine = TvLyricsLine(
        text = "Line\twith\ttabs",
        translation = "with \"quotes\"",
      ),
    )

    val json = snapshot.toJson()
    assertTrue(json.contains("\\\"B\\\""))
    assertTrue(json.contains("\\\\"))
    assertTrue(json.contains("Artist\\nName"))
    assertTrue(json.contains("Line\\twith\\ttabs"))
    assertFalse(json.contains("http://", ignoreCase = true))
    assertFalse(json.contains("https://", ignoreCase = true))
    assertFalse(json.contains("cookie", ignoreCase = true))
    assertFalse(json.contains("vkey", ignoreCase = true))
    assertFalse(json.contains("headers", ignoreCase = true))
  }
}
