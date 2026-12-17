package org.feeluown.mobile.provider.changqing

/**
 * 长青替代 Provider 使用的 Audius 开放曲库模型（K6.5）。
 *
 * K6.5 纠正了 K6.4 的重复曲库问题：K6.4 的 `changqing-independent` 实际调用 Jamendo，
 * 与既有 `jamendo` Provider 曲库重复，不能算作长青独立来源。这里改用 Audius 公开 API，
 * 曲库、接口与曲目 ID 都与 Jamendo 完全独立。
 *
 * 仍需明确：Audius 是平台用户上传的开放曲库，不能覆盖长青历史商业曲库；
 * 曲目许可通常未逐曲声明，因此许可状态必须保守标记为 UNKNOWN，不得冒充已授权原曲库。
 */
data class ChangqingCatalogTrack(
    val id: String,
    val name: String,
    val artist: String,
    val durationSeconds: Int?,
    val artworkUrl: String,
    val shareUrl: String,
    val isStreamable: Boolean,
    val streamUrl: String,
    val license: String = "",
)

/** 搜索结果状态：空结果和真实失败必须分开。 */
data class ChangqingCatalogSearchResult(
    val tracks: List<ChangqingCatalogTrack>,
    val totalCount: Int = tracks.size,
    val failure: ChangqingCatalogFailure = ChangqingCatalogFailure.None,
)

/** 开放曲库请求失败原因，由 Provider 映射到通用 [org.feeluown.mobile.ProviderFailure]。 */
enum class ChangqingCatalogFailure {
    None,
    Network,
    Upstream,
}
