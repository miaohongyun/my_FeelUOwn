package org.feeluown.mobile.provider.community

/**
 * K6.10：Internet Archive 条目的许可与权利链准入。
 *
 * 与 K6.9 相比的关键整改：
 * 1. CC0（作者放弃权利）与 Public Domain Mark（只是标注作品已进入公有领域）分开判断；
 *    PDM 不是许可，不能直接当作权利人授予的下载许可，必须先核验公有领域依据。
 * 2. 馆藏名称（audio_music / opensource_audio / 78rpm）、licenseurl、上传者自填字段都不能
 *    单独证明权利链已核实；每条结论都生成独立 [RightsEvidence]。
 * 3. 历史 78rpm 录音区分作品版权、录音制品权与数字化文件使用条件；只有录音制品公有领域
 *    依据时标记 RECORDING_PD_WORK_UNVERIFIED，不进入普通播放结果。
 * 4. 无充分证据一律 RIGHTS_UNVERIFIED；CC BY 等许可保留署名/非商业/禁止演绎条件，不按
 *    公有领域处理。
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

    /** 是否属于放弃/公有领域类文本；注意 PDM 只是标注，不等同于许可或下载授权。 */
    val isPublicDomain: Boolean
        get() = kind == IaLicenseKind.CC0 ||
            kind == IaLicenseKind.PUBLIC_DOMAIN_MARK ||
            kind == IaLicenseKind.PUBLIC_DOMAIN_UNSPECIFIED

    /** 是否需要先核验公有领域依据（CC0 是权利放弃声明，不在此列）。 */
    val requiresPublicDomainEvidence: Boolean
        get() = kind == IaLicenseKind.PUBLIC_DOMAIN_MARK ||
            kind == IaLicenseKind.PUBLIC_DOMAIN_UNSPECIFIED

    /** 是否保留署名条件（CC0/公有领域不要求，标准 CC BY 系列要求）。 */
    val requiresAttribution: Boolean
        get() = kind in setOf(
            IaLicenseKind.CC_BY,
            IaLicenseKind.CC_BY_SA,
            IaLicenseKind.CC_BY_NC,
            IaLicenseKind.CC_BY_NC_SA,
            IaLicenseKind.CC_BY_ND,
            IaLicenseKind.CC_BY_NC_ND,
        )

    val nonCommercialOnly: Boolean
        get() = kind in setOf(
            IaLicenseKind.CC_BY_NC,
            IaLicenseKind.CC_BY_NC_SA,
            IaLicenseKind.CC_BY_NC_ND,
        )

    val noDerivatives: Boolean
        get() = kind == IaLicenseKind.CC_BY_ND || kind == IaLicenseKind.CC_BY_NC_ND
}

/** 版权/授权链状态。只有 VERIFIED_OPEN 才允许进入普通播放结果。 */
enum class IaRightsStatus {
    VERIFIED_OPEN,
    /** 仅录音制品公有领域依据可见，底层作品版权或数字化文件条款未核实。 */
    RECORDING_PD_WORK_UNVERIFIED,
    RIGHTS_UNVERIFIED,
}

/** 权利准入结论及人类可读证据，便于 UI 与报告追溯。 */
data class IaRightsDecision(
    val status: IaRightsStatus,
    val evidence: String,
    val rightsEvidence: RightsEvidence,
    val basis: IaRightsBasis = IaRightsBasis.UNVERIFIED,
)

/** 判断许可所需的条目级元数据，不含文件地址。 */
data class IaRightsMetadata(
    val identifier: String = "",
    val title: String = "",
    val date: String = "",
    val creator: String = "",
    val uploader: String = "",
    val submitter: String = "",
    val rightsHolder: String = "",
    val rights: String = "",
    val collection: String = "",
    val description: String = "",
    /** 仅用于报告标注历史馆藏语境，不再作为自动放行条件。 */
    val historicalCollection: Boolean = false,
)

/**
 * 从 Internet Archive 的 licenseurl / license 文本解析许可种类。
 *
 * 只识别标准 CC、CC0、Public Domain Mark；模糊的 “public domain” 文本保留为
 * PUBLIC_DOMAIN_UNSPECIFIED，不能凭它单独放行权利状态。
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
 * 评估条目权利链并生成独立证据记录。
 *
 * 判断顺序：
 * 1. 许可缺失/无法解析、保留所有权利、自认标签仅为满足表单/合理使用 → 隔离；
 * 2. PDM / 未指明公有领域：先核验公有领域依据，区分录音制品与底层作品；仅有录音依据时
 *    返回 RECORDING_PD_WORK_UNVERIFIED，不进入普通播放；
 * 3. CC0：需要作者本人/权利人与上传者身份对应，或明确作者授权声明；否则隔离；
 * 4. 标准 CC：同样需要作者本人/明确授权；CC BY-NC/ND 条件保留，不按公有领域；
 * 5. 78rpm 馆藏不再自动放行。
 */
fun evaluateIaRights(
    license: IaLicenseInfo,
    metadata: IaRightsMetadata,
    verifiedAt: String = IA_RIGHTS_AUDIT_TIME,
): IaRightsDecision {
    val identifier = metadata.identifier.trim().ifBlank { "unknown" }
    val title = metadata.title.trim()
    val date = metadata.date.trim()
    val creator = metadata.creator.trim()
    val uploaderRaw = listOf(metadata.uploader.trim(), metadata.submitter.trim())
        .filter { it.isNotBlank() }
        .distinct()
        .joinToString(" / ")
    val rightsHolder = metadata.rightsHolder.trim()
    val rightsStatement = metadata.rights.trim()
    val workIdentity = buildList {
        add(identifier)
        if (title.isNotBlank()) add(title)
        if (date.isNotBlank()) add(date)
    }.joinToString(" / ")
    val authorDisplay = creator.ifBlank { "未标注" }
    val holderDisplay = rightsHolder.ifBlank { "未标注" }
    val uploaderDisplay = uploaderRaw.ifBlank { "未标注" }
    val rightsDisplay = rightsStatement.ifBlank { "未提供" }
    val licenseBasis = buildString {
        append(license.displayName)
        license.url?.takeIf { it.isNotBlank() }?.let { append("（").append(it).append("）") }
        if (license.requiresAttribution) append("；保留署名条件")
        if (license.nonCommercialOnly) append("；仅限非商业")
        if (license.noDerivatives) append("；禁止演绎")
    }
    val evidenceSource = "archive.org/metadata/$identifier" +
        "（identifier/title/date/creator/uploader/submitter/rightsHolder/rights/description/licenseurl）"

    val pd = assessPublicDomain(metadata)
    val workBasis = pd.workBasis
    val recordingBasis = pd.recordingBasis
    val digitizationTerms = pd.digitizationTerms

    fun evidence(
        status: IaRightsStatus,
        basisText: String,
        notes: String,
    ): RightsEvidence = RightsEvidence(
        workIdentity = workIdentity,
        author = authorDisplay,
        rightsHolder = holderDisplay,
        uploader = uploaderDisplay,
        originalRightsStatement = rightsDisplay,
        licenseOrPublicDomainBasis = basisText,
        workCopyrightBasis = workBasis,
        recordingCopyrightBasis = recordingBasis,
        digitizationTerms = digitizationTerms,
        evidenceSource = evidenceSource,
        verificationStatus = status,
        verifiedAt = verifiedAt,
        notes = notes,
    )

    fun reject(summary: String, basisText: String = licenseBasis): IaRightsDecision {
        val record = evidence(IaRightsStatus.RIGHTS_UNVERIFIED, basisText, summary)
        return IaRightsDecision(IaRightsStatus.RIGHTS_UNVERIFIED, summary, record, IaRightsBasis.UNVERIFIED)
    }

    fun accept(basis: IaRightsBasis, summary: String, basisText: String = licenseBasis): IaRightsDecision {
        val record = evidence(IaRightsStatus.VERIFIED_OPEN, basisText, summary)
        return IaRightsDecision(IaRightsStatus.VERIFIED_OPEN, summary, record, basis)
    }

    if (!license.isKnown) return reject("许可缺失或无法解析")

    val combined = listOf(rightsStatement, rightsHolder, metadata.description, metadata.collection)
        .joinToString(" ")
    if (combined.contains("all rights reserved", ignoreCase = true) ||
        combined.contains("保留所有权利", ignoreCase = true) ||
        combined.contains("copyright status unknown", ignoreCase = true) ||
        combined.contains("版权状态未知", ignoreCase = true)
    ) {
        return reject("上游声明保留所有权利或版权状态未知")
    }
    val tagGamingSignals = listOf(
        "strictly to satisfy",
        "satisfy webform",
        "fair-use",
        "fair use",
        "personal archival",
        "promotional use only",
        "not licensed",
        "仅用于满足",
        "合理使用",
        "个人归档",
    )
    if (tagGamingSignals.any { combined.contains(it, ignoreCase = true) }) {
        return reject("上传者自述许可标签仅为满足表单/合理使用/个人归档，不能作为授权依据")
    }

    val creatorKey = normalizeIdentity(creator)
    fun identityKey(raw: String): String {
        val trimmed = raw.trim()
        val withoutEmailDomain = if (trimmed.contains('@')) trimmed.substringBefore('@') else trimmed
        return normalizeIdentity(withoutEmailDomain)
    }
    val publisherKeys = listOf(uploaderRaw, rightsHolder)
        .map(::identityKey)
        .filter { it.isNotBlank() }
    val selfPublished = creatorKey.length >= 2 && publisherKeys.any { it == creatorKey }
    val explicitPhrases = listOf(
        "author released",
        "artist self-published",
        "uploaded by the author",
        "uploaded by the artist",
        "official artist upload",
        "authorized by the artist",
        "authorized by the author",
        "作者本人发布",
        "作者本人上传",
        "作者授权",
        "本人发布",
        "本人上传",
        "歌手本人发布",
        "独立音乐人发布",
    )
    val explicitPhraseFound = explicitPhrases.any { combined.contains(it, ignoreCase = true) }
    val creatorMentioned = creatorKey.length >= 2 &&
        normalizeIdentity(metadata.description).contains(creatorKey)
    val explicitAuthorPermission = explicitPhraseFound && (selfPublished || creatorMentioned)
    val commercialSignal = listOf(
        "warner", "universal", "sony music", "emi ", "唱片公司", "唱片社", "record label",
        "record company", "commercial", "cd rip", "album rip", "official video", "灌录", "制片",
    ).any { combined.contains(it, ignoreCase = true) || metadata.collection.contains(it, ignoreCase = true) }

    // Public Domain Mark / 模糊公有领域：必须先核验公有领域依据，PDM 本身不是许可。
    if (license.requiresPublicDomainEvidence) {
        if (pd.workVerified && pd.recordingVerified) {
            return accept(
                basis = IaRightsBasis.PUBLIC_DOMAIN_VERIFIED,
                summary = "公有领域依据已核验：作品与录音制品均见明确公有领域/保护期届满依据；$licenseBasis",
                basisText = "$licenseBasis；公有领域依据：${pd.summary}",
            )
        }
        if (pd.recordingVerified) {
            val summary = "仅见录音制品公有领域依据（${pd.summary}），作品版权或数字化文件使用条件未核实；" +
                "不按已核实开放作品放行"
            val record = evidence(
                IaRightsStatus.RECORDING_PD_WORK_UNVERIFIED,
                "$licenseBasis；录音依据：${pd.recordingBasis}；作品依据：${pd.workBasis}",
                summary,
            )
            return IaRightsDecision(
                IaRightsStatus.RECORDING_PD_WORK_UNVERIFIED,
                summary,
                record,
                IaRightsBasis.UNVERIFIED,
            )
        }
        return reject("Public Domain Mark/公有领域声明缺少可核实依据（作品与录音均未核验）")
    }

    if (commercialSignal && !explicitAuthorPermission) {
        return reject("存在第三方商业录音/唱片公司线索，授权链未核实")
    }

    if (license.kind == IaLicenseKind.CC0) {
        if (selfPublished || explicitAuthorPermission) {
            val basis = if (selfPublished) "上传者/权利人与作者身份对应" else "上游明确声明作者授权"
            return accept(
                basis = IaRightsBasis.CC0_DEDICATION,
                summary = "$basis + CC0 权利放弃声明；许可条款保留",
                basisText = "$licenseBasis；$basis；证据：$evidenceSource",
            )
        }
        if (pd.workVerified && pd.recordingVerified) {
            return accept(
                basis = IaRightsBasis.PUBLIC_DOMAIN_VERIFIED,
                summary = "CC0 之外另有作品与录音公有领域依据：${pd.summary}",
                basisText = "$licenseBasis；公有领域依据：${pd.summary}",
            )
        }
        return reject("仅见 CC0 标签，未核实上传者/权利人与作者身份对应或明确授权")
    }

    // 标准 CC BY / BY-SA / BY-NC / BY-ND 等：需要作者本人发布或明确授权；条件保留。
    if (selfPublished || explicitAuthorPermission) {
        val basis = if (selfPublished) "上传者/权利人与作者身份对应" else "上游明确声明作者授权"
        val note = buildString {
            append(basis)
            append(" + ")
            append(license.displayName)
            if (license.requiresAttribution) append("（保留署名条件）")
            if (license.nonCommercialOnly) append("（仅限非商业）")
            if (license.noDerivatives) append("（禁止演绎）")
            append("；不按公有领域处理")
        }
        return accept(
            basis = if (selfPublished) IaRightsBasis.AUTHOR_SELF_PUBLISHED else IaRightsBasis.AUTHOR_EXPLICIT_PERMISSION,
            summary = note,
            basisText = "$licenseBasis；$basis；证据：$evidenceSource",
        )
    }
    return reject("仅见上游许可元数据，未核实作者本人发布或授权链")
}

/** 公有领域依据核验结果：严格区分底层作品、录音制品与数字化文件条件。 */
private data class PublicDomainAssessment(
    val workVerified: Boolean,
    val recordingVerified: Boolean,
    val workBasis: String,
    val recordingBasis: String,
    val digitizationTerms: String,
    val summary: String,
)

private fun assessPublicDomain(metadata: IaRightsMetadata): PublicDomainAssessment {
    val rights = metadata.rights.trim()
    val description = metadata.description.trim()
    val date = metadata.date.trim()
    val combined = listOf(rights, description, date).joinToString(" ")
    val pdClaim = rights.contains("public domain", ignoreCase = true) ||
        rights.contains("公有领域", ignoreCase = true) ||
        rights.contains("版权已过期", ignoreCase = true) ||
        rights.contains("copyright expired", ignoreCase = true) ||
        rights.contains("no copyright", ignoreCase = true)
    val legalBasis = listOf(
        "first published",
        "statutory protection ended",
        "music modernization act",
        "17 u.s.c",
        "copyright expired",
        "pre-1923",
        "before 1923",
        "100 years",
        "life of the author",
        "publication year",
        "首次出版",
        "保护期届满",
        "作者逝世",
        "版权已过期",
    ).any { combined.contains(it, ignoreCase = true) }
    val year = Regex("""\b(1[5-9]\d{2}|20[0-2]\d)\b""")
        .find(listOf(rights, date).joinToString(" "))
        ?.value
        ?.toIntOrNull()
    val recordingMentioned = listOf("sound recording", "recording", "录音制品", "录音").any {
        combined.contains(it, ignoreCase = true)
    }
    val workMentioned = listOf(
        "musical work", "underlying work", "composition", "sheet music",
        "词曲", "作品版权", "底层作品", "乐谱",
    ).any { combined.contains(it, ignoreCase = true) }
    val recordingVerified = pdClaim && legalBasis && recordingMentioned && year != null
    val workVerified = pdClaim && legalBasis && workMentioned
    val digitizationTerms = when {
        combined.contains("packard campus", ignoreCase = true) ||
            combined.contains("national jukebox", ignoreCase = true) ||
            combined.contains("library of congress", ignoreCase = true) ->
            "Library of Congress Packard Campus / National Jukebox 数字化与在线访问说明；下载条款未单独核实"
        combined.contains("digitized", ignoreCase = true) || combined.contains("数字化", ignoreCase = true) ->
            "条目声明经过数字化，但数字化文件使用/下载条款未单独核实"
        else -> "未提供数字化文件使用条件"
    }
    val recordingBasis = when {
        recordingVerified -> "录音制品：$rights（出版/首次发行年份 $year）"
        else -> "录音制品：未核验（缺少明确公有领域法律依据或年份）"
    }
    val workBasis = when {
        workVerified -> "底层作品：$rights（明确包含作品/词曲公有领域依据）"
        else -> "底层作品：未单独核验（不能由录音制品公有领域推导）"
    }
    val summary = listOf(recordingBasis, workBasis).joinToString("；")
    return PublicDomainAssessment(
        workVerified = workVerified,
        recordingVerified = recordingVerified,
        workBasis = workBasis,
        recordingBasis = recordingBasis,
        digitizationTerms = digitizationTerms,
        summary = summary,
    )
}

/** 身份只用于判断“上传者是否就是作者”，不改写展示给用户的原始姓名。 */
private fun normalizeIdentity(raw: String): String = raw.lowercase()
    .replace(Regex("""[^a-z0-9\u4e00-\u9fff]+"""), "")
