package org.feeluown.mobile

/**
 * 把底层异常转换成普通用户能理解、可采取行动的提示。
 *
 * 只根据异常链中的稳定语义分类，不回显异常类名、URL、堆栈或 Provider 内部字段；
 * 调用方已有更具体的 Provider 用户文案时应优先使用该文案。
 */
fun Throwable.toUserFacingMessage(fallback: String): String {
    var current: Throwable? = this
    while (current != null) {
        val message = current.message.orEmpty()
        val lower = message.lowercase()
        when {
            lower.contains("timeout") || message.contains("超时") ->
                return "请求超时，请检查网络后重试"
            lower.contains("unable to resolve host") ||
                lower.contains("unknownhost") ||
                lower.contains("failed to connect") ||
                lower.contains("network is unreachable") ||
                lower.contains("connection refused") ||
                lower.contains("connection reset") ->
                return "网络连接失败，请检查网络后重试"
            lower.contains("http 401") || message.contains("登录已失效") || message.contains("未登录") ->
                return "登录状态已失效，请重新登录后再试"
            lower.contains("http 403") || message.contains("没有权限") ->
                return "当前内容暂时无法访问"
            lower.contains("http 404") || lower.contains("media not found") || lower.contains("not found") ->
                return "没有找到可播放的音频资源"
            lower.contains("http 429") -> return "请求过于频繁，请稍后重试"
            message.contains("容器校验") || lower.contains("flac") && message.contains("校验") ->
                return "音频文件校验失败，请重试"
            message.contains("权限") || lower.contains("permission denied") ->
                return "没有访问权限，请在系统设置中开启后再试"
            else -> current = current.cause
        }
    }
    return fallback
}
