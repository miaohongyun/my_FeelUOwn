package org.feeluown.mobile

/** 全部音源关闭空状态的标题（K6.2.3）：面向普通用户，不含内部术语。 */
const val ALL_PROVIDERS_DISABLED_TITLE = "所有音源都已关闭"

/** 全部音源关闭空状态的说明。 */
const val ALL_PROVIDERS_DISABLED_MESSAGE = "开启至少一个音源后，才能搜索和播放音乐。"

/** 全部音源关闭空状态的操作按钮文案。 */
const val ALL_PROVIDERS_DISABLED_ACTION = "去开启音源"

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
    return (providerOrderIds + DEFAULT_PROVIDER_ORDER_IDS + enabledIds)
        .distinct()
        .filter { providerId -> providerId in enabledIds && providerId in selectedIds }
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
