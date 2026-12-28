package org.feeluown.mobile

/** 全部音源关闭空状态的标题（K6.2.3）：面向普通用户，不含内部术语。 */
const val ALL_PROVIDERS_DISABLED_TITLE = "所有音源都已关闭"

/** 全部音源关闭空状态的说明。 */
const val ALL_PROVIDERS_DISABLED_MESSAGE = "开启至少一个音源后，才能搜索和播放音乐。"

/** 全部音源关闭空状态的操作按钮文案。 */
const val ALL_PROVIDERS_DISABLED_ACTION = "去开启音源"

/**
 * K6.10：当前真实可播放为 0 的来源（忆音中文流行、星海 78rpm 历史录音）。
 *
 * 这些 Provider 仍保留生产注册和默认顺序，老用户已启用的配置也不被改写；
 * 但默认搜索必须把它们排到最后，不占用默认搜索优先级。用户显式指定搜索来源时尊重其选择；
 * 找到可核实授权内容后再从本集合移除、提升优先级。
 */
val DEFAULT_SEARCH_DEPRIORITIZED_PROVIDER_IDS = setOf(
    "yiyin-chinesepop", "xinghai-historical",
)

/**
 * K6.25-D / K6.26-D：默认新装综合搜索不再重复公开搜索的原生中文平台与视频源。
 * 主聚合已并发搜索网易/QQ/酷狗/酷我并带统一后端池；bilibili 是视频源（canProvideFullTrack=false），
 * 混进默认中文歌搜索会出 MV 剪辑卡片并浪费并发流量。用户切到「按来源搜索」显式选这些来源时照常调用。
 */
val DEFAULT_REDUNDANT_NATIVE_PUBLIC_SEARCH_PROVIDER_IDS = setOf(
    "netease", "qqmusic", "bilibili",
)

/**
 * Resolves the provider subset/order used by global search directly from persisted app settings.
 * This keeps search construction independent from `FuoPlayerController` provider presentation state.
 *
 * K6.2.3：删除了 `ifEmpty { DEFAULT_ENABLED_PROVIDER_IDS }` 回退 ——
 * 用户显式关闭全部音源后启用集合为空，搜索必须真的为空，不能偷偷按默认集继续搜。
 * 首次安装（未显式控制）的 `AppSettings()` 默认值本身就是默认集，不依赖这里回退。
 */
fun AppSettings.searchProviderIdsForFeature(): List<String> {
    val enabledIds = enabledProviderIds
    val selectedIds = searchProviderIds.ifEmpty { enabledIds }
    val ordered = (providerOrderIds + DEFAULT_PROVIDER_ORDER_IDS + enabledIds)
        .distinct()
        .filter { providerId -> providerId in enabledIds && providerId in selectedIds }
    // K6.10：未显式指定搜索来源时，零可播放来源排到最后，不占用默认搜索优先级。
    // sortedBy 稳定排序，其它来源保持用户原有相对顺序。
    if (searchProviderIds.isNotEmpty()) return ordered
    return ordered.sortedBy { providerId ->
        if (providerId in DEFAULT_SEARCH_DEPRIORITIZED_PROVIDER_IDS) 1 else 0
    }
}

/**
 * K6.25-D：「综合搜索」（SearchScope.All / 统一曲库 SearchScope.All）使用的来源列表。
 *
 * 默认新装综合搜索只搜主聚合（它已并发搜网易/QQ/酷狗/酷我并带后端池），不再对原生 netease/qqmusic
 * 重复发起公开搜索，也不混入 bilibili 视频源结果；用户在「按来源搜索」显式选这些来源、或显式指定
 * `searchProviderIds` 时，仍走 [searchProviderIdsForFeature] 原列表，不受影响。
 */
fun AppSettings.comprehensiveSearchProviderIdsForFeature(): List<String> {
    val ordered = searchProviderIdsForFeature()
    return if (searchProviderIds.isEmpty() && enabledProviderIds == DEFAULT_ENABLED_PROVIDER_IDS) {
        ordered.filter { it !in DEFAULT_REDUNDANT_NATIVE_PUBLIC_SEARCH_PROVIDER_IDS }
    } else {
        ordered
    }
}

fun AppSettings.hasSearchProvider(providerId: String): Boolean =
    providerId in enabledProviderIds

/**
 * K6.5：供播放 / 下载 / 智能替换等非搜索路径使用的启用音源集合。
 *
 * - 未显式控制的空集合（异常或旧快照）按默认集归一化；
 * - 用户显式关闭全部来源（`providerSelectionUserControlled && enabledProviderIds.isEmpty()`）
 *   必须保持空集，不得在任何自动路径回退默认集。
 */
fun AppSettings.effectiveEnabledProviderIds(): Set<String> =
    if (enabledProviderIds.isEmpty() && !providerSelectionUserControlled) {
        DEFAULT_ENABLED_PROVIDER_IDS
    } else {
        enabledProviderIds
    }

/**
 * 用户是否明确关闭了全部音源（K6.2.3）。
 *
 * 只看设置里的启用集合，不看搜索结果、网络错误或 Provider 故障：
 * - `providerSelectionUserControlled == true` 且启用集合为空 → 用户主动关光了；
 * - 首次安装（`userControlled == false`）的空集合会被归一化成默认集，不算「全部关闭」。
 */
fun AppSettings.isAllProvidersDisabled(): Boolean =
    providerSelectionUserControlled && enabledProviderIds.isEmpty()
