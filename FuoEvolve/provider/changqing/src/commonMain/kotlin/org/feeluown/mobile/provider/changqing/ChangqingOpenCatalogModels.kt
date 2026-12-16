package org.feeluown.mobile.provider.changqing

/**
 * 长青替代 Provider 使用的最小开放曲库模型。
 *
 * 这里的曲目不是长青历史聚合源的“同曲库等价物”，而是有明确 CC 授权元数据的独立曲目。
 * 宁可暴露覆盖差距，也不把开放曲库结果伪装成商业平台的原曲。
 */
data class ChangqingCatalogTrack(
    val id: String,
    val name: String,
    val artist: String,
    val album: String,
    val durationSeconds: Int?,
    val audioUrl: String,
    val imageUrl: String,
    val shareUrl: String,
    val licenseCcUrl: String,
) {
    /** 从 CC 许可 URL 提取标准化许可代码，如 `BY-NC-ND`。 */
    val licenseCode: String
        get() = Regex("""/licenses/([^/]+)/""", RegexOption.IGNORE_CASE)
            .find(licenseCcUrl)?.groupValues?.get(1)?.uppercase().orEmpty()

    /** 从 CC 许可 URL 提取版本，如 `3.0`。 */
    val licenseVersion: String?
        get() = Regex("""/licenses/[^/]+/([^/]+)""", RegexOption.IGNORE_CASE)
            .find(licenseCcUrl)?.groupValues?.get(1)?.takeIf { it.isNotBlank() }

    /** 仅接受 creativecommons.org 的标准许可；未知组合保持 null，由上层标记 UNKNOWN。 */
    val standardLicense: String?
        get() {
            if (!Regex("""^https?://creativecommons\.org/licenses/""", RegexOption.IGNORE_CASE)
                    .containsMatchIn(licenseCcUrl)
            ) return null
            return when (licenseCode.replace("-", "")) {
                "BY" -> "BY"
                "BYSA" -> "BY-SA"
                "BYNC" -> "BY-NC"
                "BYNCSA" -> "BY-NC-SA"
                "BYND" -> "BY-ND"
                "BYNCND" -> "BY-NC-ND"
                "CC0", "ZERO" -> "CC0"
                "PD" -> "PD"
                else -> null
            }
        }
}

/** 搜索结果状态：空结果和真实失败必须分开。 */
data class ChangqingCatalogSearchResult(
    val tracks: List<ChangqingCatalogTrack>,
    val totalCount: Int = 0,
    val failure: ChangqingCatalogFailure = ChangqingCatalogFailure.None,
)

/** 开放曲库请求失败原因，由 Provider 映射到通用 [org.feeluown.mobile.ProviderFailure]。 */
enum class ChangqingCatalogFailure {
    None,
    MissingClientId,
    Network,
    Upstream,
}
