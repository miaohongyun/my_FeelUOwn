package org.feeluown.mobile

import kotlinx.serialization.Serializable

/** 官方平台合作状态。状态只能由真实外部证据推进，不能由代码或报告推断。 */
@Serializable
enum class OfficialPlatformPartnershipStatus {
    NOT_CONTACTED,
    APPLICATION_PREPARED,
    APPLICATION_SUBMITTED,
    UNDER_REVIEW,
    SANDBOX_GRANTED,
    CONTRACT_PENDING,
    APPROVED,
    REJECTED,
    NO_RESPONSE,
}

/**
 * 官方平台合作事实记录。
 *
 * 这里只描述合作状态与材料，不代表已经获得 SDK、曲库或播放授权；
 * 任何 production provider 都必须由真实 SDK/合同证据另行驱动。
 */
@Serializable
data class OfficialPlatformPartnership(
    val platformId: String,
    val displayName: String,
    val officialEntry: String,
    val status: OfficialPlatformPartnershipStatus,
    val contacted: Boolean = false,
    val submitted: Boolean = false,
    val receipt: String? = null,
    val sdkAdapterReady: Boolean = false,
    val materials: List<String> = emptyList(),
    val evidence: List<String> = emptyList(),
    val openQuestions: List<String> = emptyList(),
) {
    val canCreateProductionAdapter: Boolean
        get() = status in setOf(
            OfficialPlatformPartnershipStatus.SANDBOX_GRANTED,
            OfficialPlatformPartnershipStatus.APPROVED,
        ) && sdkAdapterReady && !receipt.isNullOrBlank()
}

/** 官方 SDK 适配器占位契约：没有真实授权时不得创建可用 Provider。 */
interface OfficialPlatformSdkAdapter {
    val platformId: String
    val partnership: OfficialPlatformPartnership

    fun canCreateProductionProvider(): Boolean = partnership.canCreateProductionAdapter
}

/** 没有 SDK 凭据时的唯一允许实现：明确不可用。 */
class UnavailableOfficialPlatformSdkAdapter(
    override val partnership: OfficialPlatformPartnership,
) : OfficialPlatformSdkAdapter {
    override val platformId: String = partnership.platformId

    override fun canCreateProductionProvider(): Boolean = false
}

object OfficialPlatformPartnershipRegistry {
    /** K6.13/K6.14 已知事实：四平台均只准备材料，未提交、未联系、无回执。 */
    val K613_BASELINE: List<OfficialPlatformPartnership> = listOf(
        OfficialPlatformPartnership(
            platformId = "qqmusic",
            displayName = "QQ 音乐（TME）",
            officialEntry = "https://open.y.qq.com/",
            status = OfficialPlatformPartnershipStatus.APPLICATION_PREPARED,
            materials = listOf(
                "docs/evidence/k6-13/platform-applications/project-intro.zh-CN.md",
                "docs/evidence/k6-13/platform-applications/qqmusic-application.zh-CN.md",
            ),
            evidence = listOf(
                "docs/evidence/k6-12/qqmusic-open.html",
                "docs/evidence/k6-12/qqmusic-open.headers",
                "docs/evidence/k6-12/qqmusic-mobile-web.html",
            ),
        ),
        OfficialPlatformPartnership(
            platformId = "kugou",
            displayName = "酷狗音乐",
            officialEntry = "https://open.kugou.com/",
            status = OfficialPlatformPartnershipStatus.APPLICATION_PREPARED,
            materials = listOf(
                "docs/evidence/k6-13/platform-applications/project-intro.zh-CN.md",
                "docs/evidence/k6-13/platform-applications/kugou-application.zh-CN.md",
            ),
            evidence = listOf(
                "docs/evidence/k6-12/kugou-musiclibrary.html",
                "docs/evidence/k6-12/kugou-open.html",
            ),
        ),
        OfficialPlatformPartnership(
            platformId = "netease",
            displayName = "网易云音乐",
            officialEntry = "https://music.163.com/st/developer/",
            status = OfficialPlatformPartnershipStatus.APPLICATION_PREPARED,
            materials = listOf(
                "docs/evidence/k6-13/platform-applications/project-intro.zh-CN.md",
                "docs/evidence/k6-13/platform-applications/netease-application.zh-CN.md",
            ),
            evidence = listOf("docs/evidence/k6-12/netease-open.html"),
        ),
        OfficialPlatformPartnership(
            platformId = "migu",
            displayName = "咪咕音乐",
            officialEntry = "https://open.migu.cn/",
            status = OfficialPlatformPartnershipStatus.APPLICATION_PREPARED,
            materials = listOf(
                "docs/evidence/k6-13/platform-applications/project-intro.zh-CN.md",
                "docs/evidence/k6-13/platform-applications/migu-application.zh-CN.md",
            ),
            evidence = listOf("docs/evidence/k6-12/migu-open.html"),
        ),
    )

    fun adapterFor(platformId: String): OfficialPlatformSdkAdapter? {
        val partnership = K613_BASELINE.firstOrNull { it.platformId == platformId } ?: return null
        return UnavailableOfficialPlatformSdkAdapter(partnership)
    }

    fun productionReadyPlatformIds(): Set<String> =
        K613_BASELINE.filter { it.canCreateProductionAdapter }.mapTo(linkedSetOf()) { it.platformId }
}
