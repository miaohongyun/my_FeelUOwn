package org.feeluown.mobile.sourceupdate

/**
 * K6.2 重点审计候选目录（只读投影）。
 *
 * 与远端 `sources.json` 驱动的候选区（[DiscoveredCandidate]）**完全分开**：
 * - 这里是人工审查台账 [CommunitySourceRegistry] 的只读投影，不随远端清单刷新变化；
 * - 远端清单缺失、网络失败、条目被删除，都不会影响这里的 13 条记录；
 * - 以稳定 [CommunityCandidateRecord.candidateId] 去重，顺序固定，供报告与 UI 共用；
 * - **不提供安装、启用、批准入口**，也不把任何历史状态映射成「已发现」或「已批准」。
 *
 * 历史状态（如 `LX_RUNTIME_LOAD_PASSED`）只是历史证据，不等于真实搜索或播放通过；
 * 本阶段（K6.2）的取证结论单独放在 [K62AuditRecord] 里，避免用新证据静默改写历史台账。
 */

/** K6.2 本阶段的取证/静态审查结论。 */
enum class K62Outcome {
    /** 原地址失效且无可核对的同版本文件。 */
    SOURCE_NOT_FOUND,
    /** 取得了文件，但没有上游发布方可核对的 SHA，只能算「来源未核验」。 */
    SOURCE_OBTAINED_UNVERIFIED,
    /** 取得的文件与台账登记 SHA 不一致。按规则停止，不覆盖旧版本。 */
    HASH_MISMATCH,
    /** 静态扫描命中 BLOCK 规则（含超过扫描体积上限）。 */
    STATIC_BLOCKED,
    /** 静态扫描仅命中 WARN，需要人工审查。 */
    STATIC_NEEDS_REVIEW,
    /** 静态扫描无命中，但仍在隔离区，不代表来源可信或可运行。 */
    STATIC_CLEAN_QUARANTINED,
    /** 本阶段未执行。 */
    NOT_RUN,
}

/** 一条候选在本阶段的完整取证记录。 */
data class K62AuditRecord(
    val candidateId: String,
    val outcome: K62Outcome,
    /** 实际取得的字节数；未取得为 null。 */
    val obtainedBytes: Int? = null,
    /** 实际计算出的 SHA256；未取得为 null。 */
    val actualSha256: String? = null,
    /** 台账登记的 SHA256；台账没有登记为 null。 */
    val expectedSha256: String? = null,
    /** 与台账是否一致；无台账基准为 null（不能写成 true）。 */
    val shaMatchesLedger: Boolean? = null,
    /** 本次实际使用的下载地址（镜像也算，必须写明是镜像）。 */
    val sourceUrlUsed: String? = null,
    /** 来源仓库/发布页。 */
    val sourceRepo: String? = null,
    /** 许可证或授权证据；没有就写「无」。 */
    val licenseEvidence: String = "无",
    /** 镜像与原始文件的对照说明；没有镜像为 null。 */
    val mirrorNote: String? = null,
    /** 静态扫描命中的规则 id；未扫描为空。 */
    val staticFindings: List<String> = emptyList(),
    /** 人工可读的结论与限制。 */
    val note: String,
)

/** UI/报告用的只读审计条目。 */
data class AuditCandidateEntry(
    val candidateId: String,
    val name: String,
    /** 历史台账状态（原样，不映射成发现/批准）。 */
    val status: CommunityAuditStatus,
    val sourceLabel: String,
    val versionLabel: String,
    val shaLabel: String,
    val licenseLabel: String,
    val evidence: String,
    /** 历史验证等级说明；`null` 表示没有历史验证记录。 */
    val historicalVerification: String?,
    /** 本阶段结论。 */
    val k62: K62AuditRecord,
    /**
     * K6.2.1 复核结论。
     *
     * K6.2 的静态扫描用脚本自带的域名当白名单（`undeclared-host` 永远不命中），
     * 所以 [k62] 里那三个 `STATIC_CLEAN_QUARANTINED` 是**错的**。
     * 这里保留原结论用于对照，展示与判定一律以本字段为准。
     */
    val k621: K621AuditRecord,
)

object CommunityAuditCatalog {

    /** 用户点名的 13 个候选，顺序固定（报告、UI、测试共用同一份）。 */
    val FOCUS_CANDIDATE_IDS: List<String> = listOf(
        "changqing",
        "stellarwave",
        "yuanli-decompiled",
        "nianxin",
        "qdy",
        "yuningxi",
        "molan",
        "xinghai",
        "suyin",
        "music-downloader-v6",
        "yiyin",
        "tongyi",
        "fish-music",
    )

    /** 本阶段取证结果（键 = candidateId）。数据来自 2026-12-13 实际下载与扫描。 */
    val k62Records: Map<String, K62AuditRecord> = listOf(
        K62AuditRecord(
            candidateId = "changqing",
            outcome = K62Outcome.STATIC_BLOCKED,
            obtainedBytes = 44876,
            actualSha256 = "48d5fed8b46344e9298d55427382ce573485a264a2ae287ed829e2f2548223e8",
            expectedSha256 = "48d5fed8b46344e9298d55427382ce573485a264a2ae287ed829e2f2548223e8",
            shaMatchesLedger = true,
            sourceUrlUsed = "https://raw.githubusercontent.com/wzh15802/lxmusic/main/" +
                "长青SVIP音源(二改修复版) v1.2.0.js",
            sourceRepo = "https://github.com/wzh15802/lxmusic",
            licenseEvidence = "无（该仓库无 LICENSE 文件）",
            mirrorNote = "原 shellsec 仓库已 404；wzh15802 合集镜像字节与台账 SHA 逐字一致",
            staticFindings = listOf("membership-bypass", "obfuscated"),
            note = "SHA 一致，但静态仍命中 membership-bypass + 2806 处混淆。BLOCK 保持，不因重新取得而解除。",
        ),
        K62AuditRecord(
            candidateId = "stellarwave",
            outcome = K62Outcome.STATIC_BLOCKED,
            obtainedBytes = 74386,
            actualSha256 = "d186346cec8f813dc447bebcc4d5a29a5ad41f62c90102edb196d67cc870eaf2",
            expectedSha256 = "d186346cec8f813dc447bebcc4d5a29a5ad41f62c90102edb196d67cc870eaf2",
            shaMatchesLedger = true,
            sourceUrlUsed = "https://raw.githubusercontent.com/pdone/lx-music-source/main/xinglan/latest.js",
            sourceRepo = "https://github.com/pdone/lx-music-source",
            licenseEvidence = "无（pdone 仓库未声明 LICENSE）",
            mirrorNote = "pdone 镜像 74,386B，与台账 SHA 逐字一致",
            staticFindings = listOf("card-key", "xhr"),
            note = "SHA 一致，但静态命中 card-key（内嵌卡密）与 XMLHttpRequest。BLOCK 保持。",
        ),
        K62AuditRecord(
            candidateId = "yuanli-decompiled",
            outcome = K62Outcome.SOURCE_NOT_FOUND,
            sourceRepo = "原引用：13413.kstore.vip（第三方聚合）",
            licenseEvidence = "无",
            note = "反编译版本，无原始仓库、无脚本 URL、无 SHA。原引用域名本身是历史 BLOCK 域，不下载、不伪造。",
        ),
        K62AuditRecord(
            candidateId = "nianxin",
            outcome = K62Outcome.SOURCE_NOT_FOUND,
            expectedSha256 = "86f6c05f8fef7169fd010a1da362824b5c4b7f5695f89d384fe53564f3fa88d2",
            shaMatchesLedger = null,
            sourceRepo = "原 shellsec（已 404）；guoyue2010 合集有 v1.0.0",
            licenseEvidence = "无（合集仓库为 Apache-2.0，但脚本自身无单独声明）",
            mirrorNote = "guoyue2010 的「念心音源 v1.0.0.js」为 27,246B，台账 v1.0.2 为 26,672B；" +
                "版本不同，不做 SHA 对照，也不用新版本覆盖旧记录",
            note = "台账登记的 v1.0.2 已无可靠来源。不同版本的镜像不能当作同一文件核对，保持未取得。",
        ),
        K62AuditRecord(
            candidateId = "qdy",
            outcome = K62Outcome.STATIC_BLOCKED,
            obtainedBytes = 31090,
            actualSha256 = "213f73232562b528826dd97601e74212b517014e06fd614b28d8d8aa0dda400c",
            expectedSha256 = "213f73232562b528826dd97601e74212b517014e06fd614b28d8d8aa0dda400c",
            shaMatchesLedger = true,
            sourceUrlUsed = "https://raw.githubusercontent.com/pdone/lx-music-source/main/qdy/latest.js",
            sourceRepo = "https://github.com/pdone/lx-music-source",
            licenseEvidence = "无（pdone 仓库未声明 LICENSE）",
            mirrorNote = "pdone 镜像 31,090B，与台账 SHA 逐字一致",
            staticFindings = listOf("membership-bypass"),
            note = "SHA 一致，静态命中 membership-bypass。聚合多后端的会员绕过位置未拆解，BLOCK 保持。",
        ),
        K62AuditRecord(
            candidateId = "yuningxi",
            outcome = K62Outcome.STATIC_CLEAN_QUARANTINED,
            obtainedBytes = 144621,
            actualSha256 = "5dd4752c16c17f7bab45dccf87dcd3f3c2a6e251e62bad68bde9554bfd275f79",
            expectedSha256 = "5dd4752c16c17f7bab45dccf87dcd3f3c2a6e251e62bad68bde9554bfd275f79",
            shaMatchesLedger = true,
            sourceUrlUsed = "https://raw.githubusercontent.com/pdone/lx-music-source/main/yuningxi/latest.js",
            sourceRepo = "https://github.com/pdone/lx-music-source",
            licenseEvidence = "无（pdone 仓库未声明 LICENSE）",
            mirrorNote = "pdone 镜像 144,621B，与台账 SHA 逐字一致",
            staticFindings = emptyList(),
            note = "SHA 一致，静态无规则命中。域名由字符串拼接、静态不可见的问题仍在；" +
                "QUARANTINE 保持，本阶段不执行、不升级为可受控测试。",
        ),
        K62AuditRecord(
            candidateId = "molan",
            outcome = K62Outcome.SOURCE_NOT_FOUND,
            expectedSha256 = "b6da06bf9a1730c4e579ebc7593949d3abcff4e0c61d4b32bd140adf347286ff",
            shaMatchesLedger = null,
            sourceRepo = "原 shellsec（已 404）；guoyue2010 合集有 v2.3.4",
            licenseEvidence = "无（合集仓库为 Apache-2.0，但脚本自身无单独声明）",
            mirrorNote = "guoyue2010 的「墨澜聚合音源v2.3.4.js」为 130,161B，台账 v2.3.6 为 583,536B；" +
                "版本与体积都不同，不做 SHA 对照",
            note = "台账登记的 v2.3.6 已无可靠来源；不拿 v2.3.4 顶替，保持未取得。",
        ),
        K62AuditRecord(
            candidateId = "xinghai",
            outcome = K62Outcome.SOURCE_NOT_FOUND,
            expectedSha256 = "1f1aa4759c63496b4580a4e0d7de5a1ad70bd9c41154110f4fa05c363dc2fd15",
            shaMatchesLedger = null,
            sourceRepo = "原 shellsec（已 404）；pdone latest 为 3.2.23",
            licenseEvidence = "无（pdone 仓库未声明 LICENSE）",
            mirrorNote = "pdone latest.js 为 25,535B、guoyue2010 为 19,814B，均与台账 22,466B 不同版本；" +
                "不做 SHA 对照",
            note = "台账登记的 22,466B 版本已无可靠来源，保持未取得。",
        ),
        K62AuditRecord(
            candidateId = "suyin",
            outcome = K62Outcome.STATIC_CLEAN_QUARANTINED,
            obtainedBytes = 17656,
            actualSha256 = "d10c9c28823b5c2ce4e3fef3b25b8ff16d2d165bd0883e2b866900ef7c0dc0ee",
            expectedSha256 = "d10c9c28823b5c2ce4e3fef3b25b8ff16d2d165bd0883e2b866900ef7c0dc0ee",
            shaMatchesLedger = true,
            sourceUrlUsed = "https://raw.githubusercontent.com/pdone/lx-music-source/main/suyin/latest.js",
            sourceRepo = "https://github.com/pdone/lx-music-source",
            licenseEvidence = "无（pdone 仓库未声明 LICENSE）",
            mirrorNote = "pdone 镜像 17,656B，与台账 SHA 逐字一致",
            staticFindings = emptyList(),
            note = "SHA 一致、静态无命中。历史 LX_RUNTIME_LOAD_PASSED 仅为模拟初始化证据，" +
                "本阶段未重新执行；不等于真实搜索或播放通过。",
        ),
        K62AuditRecord(
            candidateId = "music-downloader-v6",
            outcome = K62Outcome.STATIC_BLOCKED,
            obtainedBytes = 1822744,
            actualSha256 = "4c3db594211ec21b9f7acd226eeb295752e146f3527617c85448540072b46b05",
            expectedSha256 = null,
            shaMatchesLedger = null,
            sourceUrlUsed = "https://raw.githubusercontent.com/guoyue2010/lxmusic-/main/" +
                "V260504/第一批次/音乐下载器 v6.js",
            sourceRepo = "https://github.com/guoyue2010/lxmusic-",
            licenseEvidence = "Apache-2.0（仓库根 LICENSE）",
            mirrorNote = "同一文件在 V260620/V260714/V260716/推荐 目录重复出现；本次取 V260504 第一批次",
            staticFindings = listOf("oversized"),
            note = "来源调查结论：可验证合集仓库中存在该文件（1,822,744B），但**没有上游发布的 SHA**，" +
                "属来源未核验；静态扫描因超过 SourceStaticPolicy 默认 1MB 上限直接判 oversized BLOCKED，" +
                "未做逐行审计。不执行、不接入。",
        ),
        K62AuditRecord(
            candidateId = "yiyin",
            outcome = K62Outcome.SOURCE_OBTAINED_UNVERIFIED,
            obtainedBytes = 1498,
            actualSha256 = "84de7276c0180d8ad8dd778f521a37bbed6a6fd9ccd7287cb476bda04a760812",
            expectedSha256 = null,
            shaMatchesLedger = null,
            sourceUrlUsed = "https://raw.githubusercontent.com/guoyue2010/lxmusic-/main/" +
                "V2603/一般-支持单平台FLAC或多平台320k/忆音音源 v1.js",
            sourceRepo = "https://github.com/guoyue2010/lxmusic-",
            licenseEvidence = "Apache-2.0（仓库根 LICENSE）",
            mirrorNote = "合集镜像中的同名文件，未定位到原作者仓库，不能视为原作者授权来源",
            staticFindings = emptyList(),
            note = "取得 1,498B 同名文件，静态扫描 CLEAN；但无上游 SHA、无原作者仓库，" +
                "只能算来源未核验。不因静态 CLEAN 升级状态。",
        ),
        K62AuditRecord(
            candidateId = "tongyi",
            outcome = K62Outcome.SOURCE_NOT_FOUND,
            licenseEvidence = "无",
            note = "Web 检索仍未找到可验证的官方仓库、原始脚本或版本记录；不伪造来源与 SHA。",
        ),
        K62AuditRecord(
            candidateId = "fish-music",
            outcome = K62Outcome.STATIC_BLOCKED,
            obtainedBytes = 639619,
            actualSha256 = "a711e152c4f28c32fd46b38839a70f476e0b669905773a90e2ce63246136af47",
            expectedSha256 = "a711e152c4f28c32fd46b38839a70f476e0b669905773a90e2ce63246136af47",
            shaMatchesLedger = true,
            sourceUrlUsed = "https://raw.githubusercontent.com/pdone/lx-music-source/main/fish/latest.js",
            sourceRepo = "https://github.com/pdone/lx-music-source",
            licenseEvidence = "无（pdone 仓库未声明 LICENSE）",
            mirrorNote = "pdone 镜像 639,619B，与台账 SHA 逐字一致",
            staticFindings = listOf("obfuscated"),
            note = "SHA 一致，但 47,587 处 _0x 混淆，静态无法审计网络与凭据行为。OBFUSCATED 保持，不执行。",
        ),
    ).associateBy { it.candidateId }

    /**
     * 13 条重点审计条目，顺序固定、按 candidateId 去重。
     *
     * 台账里查不到的 id 不会伪造记录，直接暴露为缺项（由测试和报告共同卡住）。
     */
    fun focusEntries(): List<AuditCandidateEntry> = FOCUS_CANDIDATE_IDS.mapNotNull { id ->
        val record = CommunitySourceRegistry.find(id) ?: return@mapNotNull null
        val k62 = k62Records[id] ?: K62AuditRecord(
            candidateId = id,
            outcome = K62Outcome.NOT_RUN,
            note = "本阶段未执行取证。",
        )
        AuditCandidateEntry(
            candidateId = record.candidateId,
            name = record.name,
            status = record.status,
            sourceLabel = record.repositoryUrl ?: record.sourceUrl ?: record.downloadUrl ?: "未登记来源",
            versionLabel = record.version ?: "未登记",
            shaLabel = record.sha256 ?: "未登记",
            licenseLabel = record.license ?: "无",
            evidence = record.evidence,
            historicalVerification = historicalVerificationOf(record),
            k62 = k62,
            k621 = CommunityStaticReaudit.recordOf(id),
        )
    }

    /** 台账里缺失的重点候选 id（正常应为空）。 */
    fun missingFocusIds(): List<String> = FOCUS_CANDIDATE_IDS.filter { CommunitySourceRegistry.find(it) == null }

    /** 重点候选里重复的 id（正常应为空）。 */
    fun duplicateFocusIds(): List<String> {
        val ids = focusEntries().map { it.candidateId }
        return ids.groupingBy { it }.eachCount().filterValues { it > 1 }.keys.toList()
    }

    /**
     * 历史验证等级说明。
     *
     * `LX_RUNTIME_LOAD_PASSED` 只是「在隔离运行时里加载/初始化成功」的历史证据，
     * 必须明确标注 **非真实搜索、非真实播放**，不能被 UI 读成可用。
     */
    fun historicalVerificationOf(record: CommunityCandidateRecord): String? = when (record.status) {
        CommunityAuditStatus.LX_RUNTIME_LOAD_PASSED ->
            "历史 LX 模拟初始化通过（${record.lxSimulatedPlatforms.joinToString("/")}），" +
                "属历史证据；非真实搜索、非 URL 解析、非真实播放"
        CommunityAuditStatus.REAL_SEARCH_PASSED ->
            "历史真实搜索通过记录；仍不等于 URL 解析或播放通过"
        CommunityAuditStatus.FETCHED -> "仅取得文件并计算 SHA；未做运行时验证"
        CommunityAuditStatus.DISCOVERED -> "仅登记来源；未取证"
        CommunityAuditStatus.UNVERIFIABLE -> "未取得可验证来源"
        CommunityAuditStatus.BLOCKED, CommunityAuditStatus.OBFUSCATED,
        CommunityAuditStatus.QUARANTINED -> "历史审查已阻断/隔离；本阶段不解除"
        CommunityAuditStatus.STATIC_REVIEW_PASSED -> "历史静态审查通过；不等于可运行"
        CommunityAuditStatus.ELIGIBLE_FOR_CONTROLLED_TEST -> "历史标记可进入受控测试；本阶段未执行"
    }

    /** 本阶段实际取得字节的候选数。 */
    val obtainedCount: Int get() = k62Records.values.count { it.obtainedBytes != null }

    /** 本阶段 SHA 与台账一致的数量。 */
    val shaVerifiedCount: Int get() = k62Records.values.count { it.shaMatchesLedger == true }
}
