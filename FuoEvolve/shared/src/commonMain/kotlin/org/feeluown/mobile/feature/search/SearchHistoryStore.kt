package org.feeluown.mobile

import androidx.compose.runtime.Composable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

internal interface SearchHistoryStore {
    fun load(): List<String>
    fun save(history: List<String>)
}

@Composable
internal expect fun rememberSearchHistoryStore(): SearchHistoryStore

private val searchHistoryJson = Json {
    ignoreUnknownKeys = true
}

internal fun decodeSearchHistory(raw: String?): List<String> {
    if (raw.isNullOrBlank()) return emptyList()
    return runCatching {
        searchHistoryJson.decodeFromString<List<String>>(raw)
    }.getOrDefault(emptyList())
        .map(String::trim)
        .filter(String::isNotBlank)
        .distinct()
}

internal fun encodeSearchHistory(history: List<String>): String =
    searchHistoryJson.encodeToString(history)

internal const val MAX_SEARCH_HISTORY_ITEMS = 20

/**
 * K6.16-D：搜索历史写入/删除的纯规则。
 *
 * 连续快速输入不写历史，只有真正提交搜索才记录；同一关键词忽略大小写去重，
 * 历史重搜只把已有记录置顶，不产生重复条目。
 */
internal object SearchHistoryPolicy {
    fun load(raw: String?, limit: Int = MAX_SEARCH_HISTORY_ITEMS): List<String> =
        decodeSearchHistory(raw).take(limit)

    fun normalize(history: List<String>, limit: Int = MAX_SEARCH_HISTORY_ITEMS): List<String> =
        history.map(String::trim).filter(String::isNotBlank).distinctBy { it.lowercase() }.take(limit)

    fun record(history: List<String>, keyword: String, limit: Int = MAX_SEARCH_HISTORY_ITEMS): List<String> {
        val normalized = keyword.trim()
        if (normalized.isBlank()) return normalize(history, limit)
        return buildList {
            add(normalized)
            history.forEach { item ->
                val trimmed = item.trim()
                if (trimmed.isNotBlank() && !trimmed.equals(normalized, ignoreCase = true)) add(trimmed)
            }
        }.let(::normalize).take(limit)
    }

    fun remove(history: List<String>, keyword: String): List<String> =
        history.filterNot { it.equals(keyword.trim(), ignoreCase = true) }
}
