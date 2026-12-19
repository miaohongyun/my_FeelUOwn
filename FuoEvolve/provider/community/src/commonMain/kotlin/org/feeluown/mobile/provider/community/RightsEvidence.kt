package org.feeluown.mobile.provider.community

import org.feeluown.mobile.DownloadPermissionStatus

/**
 * K6.10：Internet Archive 条目的独立权利证据模型。
 *
 * 许可字段（licenseurl）只描述条款文本，不能单独证明上传者拥有版权或获得授权。
 * 本模型把“作品/录音身份、作者与权利人、上传者、原始权利声明、许可或公有领域依据、
 * 证据来源、核验状态与核验时间”固定下来，供播放准入、下载准入、UI 展示与审计报告共用。
 *
 * 核验状态严格区分：
 * - [IaRightsStatus.VERIFIED_OPEN]：作者本人/明确授权链或作品与录音两层公有领域依据均已核实；
 * - [IaRightsStatus.RECORDING_PD_WORK_UNVERIFIED]：仅录音制品公有领域依据可见，作品版权或数字化
 *   文件使用条件未核实，不得进入普通播放结果；
 * - [IaRightsStatus.RIGHTS_UNVERIFIED]：证据不足或存在保留权利/商业录音/伪造标签线索。
 */
data class RightsEvidence(
    /** 原始作品身份：identifier / title / date 等可追溯字段。 */
    val workIdentity: String,
    /** 作者/表演者（上游 creator 原始值，缺失时明确写“未标注”）。 */
    val author: String,
    /** 权利人（上游 rightsHolder 原始值，缺失时明确写“未标注”）。 */
    val rightsHolder: String,
    /** 上传者/提交者（上游 uploader/submitter 原始值，缺失时明确写“未标注”）。 */
    val uploader: String,
    /** 原始权利声明（上游 rights 字段原文；缺失时明确写“未提供”）。 */
    val originalRightsStatement: String,
    /** 许可或公有领域依据（许可名称、链接与判定依据摘要）。 */
    val licenseOrPublicDomainBasis: String,
    /** 作品版权（词曲/剧本等底层作品）核验结果。 */
    val workCopyrightBasis: String,
    /** 录音制品权核验结果。 */
    val recordingCopyrightBasis: String,
    /** 数字化文件使用条件（馆藏数字化与平台下载条款）。 */
    val digitizationTerms: String,
    /** 证据来源：具体元数据接口与字段，不只写“Internet Archive”。 */
    val evidenceSource: String,
    /** 核验状态。 */
    val verificationStatus: IaRightsStatus,
    /** 核验时间（ISO-8601，K6.10 静态审计时间）。 */
    val verifiedAt: String,
    /** 人类可读结论，供 UI/报告追溯。 */
    val notes: String,
)

/** 权利依据类型：决定播放与下载时不能只看许可名称，必须同时看依据来源。 */
enum class IaRightsBasis {
    /** 作者/权利人通过 CC0 明确放弃权利。 */
    CC0_DEDICATION,
    /** 作品版权与录音制品权均有可核实的公有领域依据。 */
    PUBLIC_DOMAIN_VERIFIED,
    /** 作者本人上传并采用开放 CC 许可（CC0 之外）。 */
    AUTHOR_SELF_PUBLISHED,
    /** 上游明确声明作者授权，且作者身份可与条目对应。 */
    AUTHOR_EXPLICIT_PERMISSION,
    /** 依据不足。 */
    UNVERIFIED,
}

/** K6.10 静态审计时间；真实网络复核时会在报告中记录具体抓取时间。 */
const val IA_RIGHTS_AUDIT_TIME = "2026-12-19T11:00:00+08:00"

/**
 * 权利依据本身是否足以支撑个人保存：只有作者/权利人以 CC0 明确放弃权利，或作品与录音两层
 * 公有领域依据均核实的条目。CC 许可还需要结合具体条款（署名/非商业/禁止演绎）判断，
 * 不能仅凭 basis 放行，因此调用方应使用 [iaPersonalDownloadAllowed]。
 */
fun IaRightsBasis.allowsPersonalDownload(): Boolean =
    this == IaRightsBasis.CC0_DEDICATION || this == IaRightsBasis.PUBLIC_DOMAIN_VERIFIED

/**
 * K6.10 逐曲个人保存许可：
 * - 未核实依据 / UNKNOWN 许可 → 拒绝；
 * - PDM（Public Domain Mark）必须先核验作品与录音两层公有领域依据，标签本身不是下载许可；
 * - CC0 需作者/权利人放弃权利（CC0_DEDICATION）或公有领域依据核实；
 * - CC BY / BY-SA / BY-NC / BY-ND 系列需作者本人发布或明确授权，保留署名等条款，
 *   个人非商业原样保存可放行，商业使用与演绎仍受 [iaCommercialUseAllowed] /
 *   [iaDerivativesAllowed] 独立限制。
 */
fun iaPersonalDownloadAllowed(license: IaLicenseInfo, basis: IaRightsBasis): Boolean {
    if (basis == IaRightsBasis.UNVERIFIED || !license.isKnown) return false
    if (license.requiresPublicDomainEvidence) return basis == IaRightsBasis.PUBLIC_DOMAIN_VERIFIED
    if (license.kind == IaLicenseKind.CC0) {
        return basis == IaRightsBasis.CC0_DEDICATION || basis == IaRightsBasis.PUBLIC_DOMAIN_VERIFIED
    }
    if (!license.requiresAttribution) return false
    return basis == IaRightsBasis.AUTHOR_SELF_PUBLISHED || basis == IaRightsBasis.AUTHOR_EXPLICIT_PERMISSION
}

/**
 * K6.10 下载权限状态：非商业或禁止演绎条件保留为 CONDITIONAL_NONCOMMERCIAL，
 * 由统一 evaluateDownloadPermission() 继续核验；依据不足返回 UNKNOWN。
 */
fun iaDownloadPermissionStatus(license: IaLicenseInfo, basis: IaRightsBasis): DownloadPermissionStatus = when {
    !iaPersonalDownloadAllowed(license, basis) -> DownloadPermissionStatus.UNKNOWN
    license.nonCommercialOnly || license.noDerivatives -> DownloadPermissionStatus.CONDITIONAL_NONCOMMERCIAL
    else -> DownloadPermissionStatus.ALLOWED_PERSONAL
}

/** K6.10：按许可种类与权利依据计算是否允许商业使用，不把 PDM 标签本身当成依据。 */
fun iaCommercialUseAllowed(license: IaLicenseInfo, basis: IaRightsBasis): Boolean = when {
    basis == IaRightsBasis.UNVERIFIED -> false
    license.kind == IaLicenseKind.CC0 || basis == IaRightsBasis.PUBLIC_DOMAIN_VERIFIED -> true
    license.requiresAttribution -> !license.nonCommercialOnly
    else -> false
}

/** K6.10：按许可种类与权利依据计算是否允许演绎；ND 与未知许可一律禁止演绎。 */
fun iaDerivativesAllowed(license: IaLicenseInfo, basis: IaRightsBasis): Boolean = when {
    basis == IaRightsBasis.UNVERIFIED -> false
    license.kind == IaLicenseKind.CC0 || basis == IaRightsBasis.PUBLIC_DOMAIN_VERIFIED -> true
    license.requiresAttribution -> !license.noDerivatives
    else -> false
}
