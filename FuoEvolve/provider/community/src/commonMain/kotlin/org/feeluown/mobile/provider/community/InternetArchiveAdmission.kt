package org.feeluown.mobile.provider.community

/**
 * K6.9：Internet Archive 条目的许可与版权链准入。
 *
 * 上游 `licenseurl` 只是元数据声明，不能单独证明上传者拥有版权或获得授权。这里把
 * “许可种类”和“权利状态”拆开：前者只描述条款文本，后者才决定条目能否进入普通用户
 * 可播放结果。商业录音若没有作者本人发布或明确权利链证据，一律隔离为 RIGHTS_UNVERIFIED。
 */

/** 可识别的 Internet Archive 许可种类，Public Domain Mark 与 CC0 明确区分。 */
enum class IaLicenseKind {
    CC0,
    PUBLIC_DOMAIN_MARK,
    PUBLIC_DOMAIN_UNSPECIFIED,
    CC_BY,
    CC_BY_SA,
    CC_BY_NC,
    CC_BY_NC_SA,
    CC_BY_ND,
    CC_BY_NC_ND,
    UNKNOWN,
}

/** 解析后的许可展示信息；`isKnown` 只表示许可文本可识别，不代表权利链已核实。 */
data class IaLicenseInfo(
    val kind: IaLicenseKind,
    val displayName: String,
    val url: String?,
    val standardCc: StandardCcLicense? = null,
) {
    val isKnown: Boolean get() = kind != IaLicenseKind.UNKNOWN
    val isPublicDomain: Boolean
        get() = kind == IaLicenseKind.CC0 ||
            kind == IaLicenseKind.PUBLIC_DOMAIN_MARK ||
            kind == IaLicenseKind.PUBLIC_DOMAIN_UNSPECIFIED
}

/** 版权/授权链状态。只有 VERIFIED_OPEN 才允许进入普通播放结果。 */
enum class IaRightsStatus {
    VERIFIED_OPEN,
    RIGHTS_UNVERIFIED,
}

/** 权利准入结论及人类可读证据，便于 UI 与报告追溯。 */
data class IaRightsDecision(
    val status: IaRightsStatus,
    val evidence: String,
)

/** 判断许可所需的条目级元数据，不含文件地址。 */
data class IaRightsMetadata(
    val creator: String = "",
    val uploader: String = "",
    val submitter: String = "",
    val rightsHolder: String = "",
    val rights: String = "",
    val collection: String = "",
    val description: String = "",
    val historicalCollection: Boolean = false,
)

/**
 * 从 Internet Archive 的 licenseurl / license 文本解析许可种类。
 *
 * 只识别标准 CC、CC0、Public Domain Mark；模糊的 “public domain” 文本保留为
 * PUBLIC_DOMAIN_UNSPECIFIED，但不能凭它单独放行权利状态。
 */
fun parseIaLicense(url: String?, name: String?): IaLicenseInfo {
    val rawUrl = url.orEmpty().trim()
    val combined = listOfNotNull(rawUrl.takeIf { it.isNotBlank() }, name?.takeIf { it.isNotBlank() })
        .joinToString(" ")
    val standard = parseStandardCcLicense(url, name)
    if (standard != null) {
        val kind = when (standard.code) {
            "CC0" -> IaLicenseKind.CC0
            "BY" -> IaLicenseKind.CC_BY
            "BY-SA" -> IaLicenseKind.CC_BY_SA
            "BY-NC" -> IaLicenseKind.CC_BY_NC
            "BY-NC-SA" -> IaLicenseKind.CC_BY_NC_SA
            "BY-ND" -> IaLicenseKind.CC_BY_ND
            "BY-NC-ND" -> IaLicenseKind.CC_BY_NC_ND
            else -> IaLicenseKind.UNKNOWN
        }
        return IaLicenseInfo(kind, ccLicenseDisplayName(standard.code), standard.url, standard)
    }
    if (combined.contains("creativecommons.org/publicdomain/mark", ignoreCase = true) ||
        combined.contains("creativecommons.org/licenses/publicdomain", ignoreCase = true) ||
        combined.contains("public domain mark", ignoreCase = true)
    ) {
        return IaLicenseInfo(
            IaLicenseKind.PUBLIC_DOMAIN_MARK,
            "Public Domain Mark 1.0",
            rawUrl.takeIf { it.startsWith("http", ignoreCase = true) },
        )
    }
    if (combined.contains("creativecommons.org/publicdomain/zero", ignoreCase = true)) {
        return IaLicenseInfo(
            IaLicenseKind.CC0,
            "CC0",
            rawUrl.takeIf { it.startsWith("http", ignoreCase = true) },
        )
    }
    if (combined.contains("public domain", ignoreCase = true) || combined.contains("公有领域", ignoreCase = true)) {
        return IaLicenseInfo(
            IaLicenseKind.PUBLIC_DOMAIN_UNSPECIFIED,
            "Public domain (unspecified)",
            rawUrl.takeIf { it.startsWith("http", ignoreCase = true) },
        )
    }
    return IaLicenseInfo(IaLicenseKind.UNKNOWN, "UNKNOWN", null)
}

/**
 * 评估条目权利链。
 *
 * 现代商业录音必须有作者本人上传/明确授权证据；历史馆藏只在明确 78rpm 语境且许可已知时放行。
 * 任何 “All rights reserved” 或明显第三方唱片公司线索都会直接隔离。
 */
fun evaluateIaRights(license: IaLicenseInfo, metadata: IaRightsMetadata): IaRightsDecision {
    if (!license.isKnown) {
        return IaRightsDecision(IaRightsStatus.RIGHTS_UNVERIFIED, "许可缺失或无法解析")
    }
    val combined = listOf(metadata.rights, metadata.rightsHolder, metadata.description)
        .joinToString(" ") { it.trim() }
    if (combined.contains("all rights reserved", ignoreCase = true) ||
        combined.contains("保留所有权利", ignoreCase = true)
    ) {
        return IaRightsDecision(IaRightsStatus.RIGHTS_UNVERIFIED, "上游声明保留所有权利")
    }
    val creatorKey = normalizeIdentity(metadata.creator)
    val publisherKeys = listOf(metadata.uploader, metadata.submitter, metadata.rightsHolder)
        .map(::normalizeIdentity)
        .filter { it.isNotBlank() }
    val selfPublished = creatorKey.length >= 2 && publisherKeys.any { it == creatorKey }
    val explicitAuthorPermission = combined.contains("author released", ignoreCase = true) ||
        combined.contains("artist self-published", ignoreCase = true) ||
        combined.contains("作者本人发布", ignoreCase = true) ||
        combined.contains("作者授权", ignoreCase = true)
    val commercialSignal = listOf(
        "warner", "universal", "sony music", "emi ", "唱片公司", "record label",
        "commercial", "cd rip", "album rip", "official video",
    ).any { combined.contains(it, ignoreCase = true) || metadata.collection.contains(it, ignoreCase = true) }
    if (commercialSignal && !explicitAuthorPermission) {
        return IaRightsDecision(IaRightsStatus.RIGHTS_UNVERIFIED, "存在第三方商业录音线索，授权链未核实")
    }
    if (metadata.historicalCollection && metadata.collection.contains("78rpm", ignoreCase = true)) {
        return IaRightsDecision(
            IaRightsStatus.VERIFIED_OPEN,
            "78rpm 馆藏 + ${license.displayName}",
        )
    }
    if (selfPublished || explicitAuthorPermission) {
        val basis = if (selfPublished) "上传者/权利人与作者一致" else "上游明确声明作者授权"
        return IaRightsDecision(IaRightsStatus.VERIFIED_OPEN, "$basis + ${license.displayName}")
    }
    return IaRightsDecision(
        IaRightsStatus.RIGHTS_UNVERIFIED,
        "仅见上游许可元数据，未核实作者本人发布或授权链",
    )
}

/** 身份只用于判断“上传者是否就是作者”，不改写展示给用户的原始姓名。 */
private fun normalizeIdentity(raw: String): String = raw.lowercase()
    .replace(Regex("""[^a-z0-9\u4e00-\u9fff]+"""), "")
