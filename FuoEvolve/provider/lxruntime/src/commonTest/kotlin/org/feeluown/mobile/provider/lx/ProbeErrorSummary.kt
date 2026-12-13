package org.feeluown.mobile.provider.lx

/**
 * 探测错误摘要：**集中**脱敏 + 截断。
 *
 * 为什么不能只靠 `take(240)`：截断只限制长度，不改变内容。异常消息里如果带
 * `Cookie: MUSIC_U=…`、`Authorization: Bearer …`、`cardKey=…` 或 `?token=…`，
 * 截断后照样会把这些值原样写进探测结果和报告。所以这里先脱敏，再截断。
 *
 * 设计约束：
 * - 保留异常类型名与消息里可诊断的部分（网络拒绝、初始化失败、超时仍可区分）；
 * - 不展开 cause 链——cause 里的消息同样可能带凭据，且无法保证脱敏覆盖；
 * - 不做「整条消息丢弃」式处理，避免把所有错误伪装成同一个错误。
 */
internal object ProbeErrorSummary {

    /** 摘要长度上限。脱敏之后仍要限长，防止整段脚本被带出来。 */
    const val MAX_LENGTH = 240

    private const val REDACTED = "[REDACTED]"

    /** `scheme://user:pass@host` 里的用户信息。 */
    private val USERINFO = Regex("""(://)[^/\s@]+@""")

    /** URL 查询串里的敏感参数名。`keyword=…` 这类不匹配（要求 `key=` 后紧跟 `=`）。 */
    private val QUERY = Regex(
        """([?&](?:access[_-]?token|refresh[_-]?token|token|key|sign|auth|cookie|cardkey|card_key|musickey|music_u|music_a)=)[^&\s#]*""",
        RegexOption.IGNORE_CASE,
    )

    /** `Cookie:` / `Set-Cookie:` / `Authorization:` 头部。整行取值一律抹掉。 */
    private val HEADER = Regex(
        """(?i)\b(set-cookie|cookie|authorization)\s*[:=]\s*(?:bearer\s+)?[^\r\n]*""",
    )

    /** 常见的 `name=value` 形态凭据字段。 */
    private val KEY_VALUE = Regex(
        """(?i)\b(access[_-]?token|refresh[_-]?token|token|cardkey|card_key|musickey|music_u|music_a|secret|appkey|app_key|password|passwd)\b\s*[:=]\s*[^\s,;&"']+""",
    )

    /** 中文键名的卡密/密钥字段。 */
    private val CHINESE_KEY = Regex("""(卡密|共享密钥|密钥)\s*[:=：]\s*[^\s,;&"']+""")

    private val WHITESPACE = Regex("""\s+""")

    /**
     * 生成可直接写进报告的异常摘要。
     *
     * @param error 任意异常；[kotlinx.coroutines.CancellationException] 不应传进来，
     *   调用方必须先原样重抛取消。
     */
    fun describe(error: Throwable): String {
        val type = error::class.simpleName?.takeIf { it.isNotBlank() } ?: "Throwable"
        val message = redact(error.message.orEmpty()).replace(WHITESPACE, " ").trim()
        val summary = if (message.isEmpty()) type else "$type: $message"
        return summary.take(MAX_LENGTH)
    }

    /**
     * 对任意文本做敏感信息脱敏。
     *
     * 顺序有讲究：先抹 URL 用户信息与查询串（它们有明确边界），再抹头部（整行取值），
     * 最后抹通用的 `key=value`。反过来做的话，`Cookie:` 规则会把后面的 URL 一起吃掉。
     */
    fun redact(raw: String): String {
        var text = raw
        text = USERINFO.replace(text) { match -> "${match.groupValues[1]}$REDACTED@" }
        text = QUERY.replace(text) { match -> "${match.groupValues[1]}$REDACTED" }
        text = HEADER.replace(text) { match -> "${match.groupValues[1]}=$REDACTED" }
        text = KEY_VALUE.replace(text) { match -> "${match.groupValues[1]}=$REDACTED" }
        text = CHINESE_KEY.replace(text) { match -> "${match.groupValues[1]}=$REDACTED" }
        return text
    }
}
