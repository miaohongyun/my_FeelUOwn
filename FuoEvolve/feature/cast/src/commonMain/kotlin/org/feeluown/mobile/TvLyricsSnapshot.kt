package org.feeluown.mobile

/**
 * 电视歌词同步快照的纯数据模型与序列化。
 *
 * 快照只包含可以安全展示在电视浏览器上的歌词与时间信息，不携带音源真实地址、
 * 鉴权头、Cookie 或任何用户凭据。逐字时间数据完全来自上游真实数据；当上游没有
 * 逐字时间轴时保持为空列表，绝不通过插值或均分伪造。
 */

/** 单个逐字歌词时间片，时间单位为毫秒。 */
data class TvLyricsWord(
  val text: String,
  val startMs: Long,
  val endMs: Long? = null,
)

/** 一句歌词及其翻译、罗马音与可选的逐字时间数据。 */
data class TvLyricsLine(
  val text: String,
  val startMs: Long? = null,
  val endMs: Long? = null,
  val translation: String? = null,
  val romanization: String? = null,
  val words: List<TvLyricsWord> = emptyList(),
) {
  /** 仅当存在真实逐字时间片时才视为有逐字歌词。 */
  val hasWordTiming: Boolean
    get() = words.isNotEmpty()
}

/** 歌曲身份，仅含展示字段；禁止放入音源 URL、鉴权头或签名参数。 */
data class TvLyricsTrackIdentity(
  val trackId: String,
  val title: String,
  val artists: String,
  val album: String = "",
)

/**
 * 一次电视歌词同步的完整快照。
 *
 * [sequence] 单调递增，电视端据此丢弃乱序到达的旧快照；[emittedAtMs] 是手机发出
 * 快照时的单调时钟毫秒值，仅用于估算同步误差，不暴露绝对时间或音源信息。
 */
data class TvLyricsSnapshot(
  val track: TvLyricsTrackIdentity,
  val positionMs: Long? = null,
  val durationMs: Long? = null,
  val currentLine: TvLyricsLine? = null,
  val nextLine: TvLyricsLine? = null,
  val emittedAtMs: Long = 0L,
  val sequence: Long = 0L,
) {
  /** 当前句的翻译；无翻译时为空。 */
  val translation: String?
    get() = currentLine?.translation?.takeIf { it.isNotEmpty() }

  /** 当前句的罗马音；无罗马音时为空。 */
  val romanization: String?
    get() = currentLine?.romanization?.takeIf { it.isNotEmpty() }

  /** 当前句的逐字时间数据；无真实数据时明确为空列表。 */
  val currentWords: List<TvLyricsWord>
    get() = currentLine?.words.orEmpty()

  /** 当前句是否具备真实逐字时间数据。 */
  val hasWordTiming: Boolean
    get() = currentWords.isNotEmpty()

  /**
   * 序列化为仅含歌词数据的 JSON 文本。
   *
   * 逐字时间数据缺省时输出空数组与 `hasWordTiming:false`，电视端据此回退到普通
   * 整句高亮，不会自行编造逐字进度。字符串按 JSON 规则转义，避免破坏文档结构。
   */
  fun toJson(): String = buildString {
    append("{\"track\":")
    append(trackJson(track))
    append(",\"positionMs\":").append(nullableLong(positionMs))
    append(",\"durationMs\":").append(nullableLong(durationMs))
    append(",\"currentLine\":").append(lineJson(currentLine))
    append(",\"nextLine\":").append(lineJson(nextLine))
    append(",\"translation\":").append(nullableString(translation))
    append(",\"romanization\":").append(nullableString(romanization))
    append(",\"currentWords\":").append(wordsJson(currentWords))
    append(",\"hasWordTiming\":").append(hasWordTiming)
    append(",\"emittedAtMs\":").append(emittedAtMs)
    append(",\"sequence\":").append(sequence)
    append('}')
  }

  private fun trackJson(identity: TvLyricsTrackIdentity): String = buildString {
    append("{\"trackId\":").append(quote(identity.trackId))
    append(",\"title\":").append(quote(identity.title))
    append(",\"artists\":").append(quote(identity.artists))
    append(",\"album\":").append(quote(identity.album))
    append('}')
  }

  private fun lineJson(line: TvLyricsLine?): String {
    if (line == null) return "null"
    return buildString {
      append("{\"text\":").append(quote(line.text))
      append(",\"startMs\":").append(nullableLong(line.startMs))
      append(",\"endMs\":").append(nullableLong(line.endMs))
      append(",\"translation\":").append(nullableString(line.translation))
      append(",\"romanization\":").append(nullableString(line.romanization))
      append(",\"words\":").append(wordsJson(line.words))
      append(",\"hasWordTiming\":").append(line.hasWordTiming)
      append('}')
    }
  }

  private fun wordsJson(words: List<TvLyricsWord>): String = buildString {
    append('[')
    words.forEachIndexed { index, word ->
      if (index > 0) append(',')
      append("{\"text\":").append(quote(word.text))
      append(",\"startMs\":").append(word.startMs)
      append(",\"endMs\":").append(nullableLong(word.endMs))
      append('}')
    }
    append(']')
  }

  private fun nullableLong(value: Long?): String = value?.toString() ?: "null"

  private fun nullableString(value: String?): String = value?.let(::quote) ?: "null"

  /** 按 JSON 规范转义字符串，控制字符使用 \uXXXX 形式。 */
  private fun quote(value: String): String = buildString {
    append('"')
    value.forEach { ch ->
      when (ch) {
        '"' -> append("\\\"")
        '\\' -> append("\\\\")
        '\n' -> append("\\n")
        '\r' -> append("\\r")
        '\t' -> append("\\t")
        '\b' -> append("\\b")
        '\u000C' -> append("\\f")
        else -> {
          if (ch.code < 0x20) {
            append("\\u").append(ch.code.toString(16).padStart(4, '0'))
          } else {
            append(ch)
          }
        }
      }
    }
    append('"')
  }
}
