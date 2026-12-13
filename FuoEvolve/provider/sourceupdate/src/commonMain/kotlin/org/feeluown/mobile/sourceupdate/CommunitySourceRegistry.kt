package org.feeluown.mobile.sourceupdate

/**
 * 阶段 E 全量社区音源候选登记表（E0 盘点 / E1 取证 / E2 静态审查）。
 *
 * 这是**人工审查的取证台账**，不是信任根，也不是可安装目录：
 * - 每个候选有唯一稳定 [candidateId]；同名不同版本分别登记；
 * - [sha256]/[fileSize]/[version] 来自 E1 实际下载文件的计算，未获取的一律 null 且状态 UNVERIFIABLE；
 * - [status] 严格按证据升级，禁止未下载标 HASH_VERIFIED、未静态审查就标 LX_RUNTIME_LOAD_PASSED；
 * - 任何候选都**不写 APPROVED**——批准/安装必须走用户显式操作与受控目录签名发布流程。
 *
 * 数据来源（2026-11-20 实际联网取证）：
 * - shellsec/lx-music-source 主清单 sources.json（24 条，含真实脚本 URL）；
 * - pdone/lx-music-source 官方最新版（flower/sixyin/huibq/lx/ikun/grass/juhe）；
 * - xzh767/lxmusic-source-all（zhizun/废材公社）；
 * - Web 公开检索的仓库/发布页（星澜 lick563/Xinglan-aggregate-sound-sources、
 *   MusicFree 订阅站 hebijunge/musicfree-plugins 等）。
 * 清单原文与脚本快照保存在离线取证目录，报告见 docs/community-source-audit.zh-CN.md。
 */

/** 候选来源类型。 */
enum class CommunitySourceType {
    /** 独立 LX 脚本。 */
    STANDALONE,
    /** 聚合接口（包装多个后端）。 */
    AGGREGATOR,
    /** 插件订阅集合（含多个插件，非单一音源）。 */
    SUBSCRIPTION_SET,
    /** 需要用户自有 Token/Cookie 的配置型来源。 */
    TOKEN_CONFIG,
    /** 反编译版本，需额外核查来源/许可证/修改。 */
    DECOMPILED,
}

/** 审查状态（只上升不自动批准；每个状态都必须有对应证据）。 */
enum class CommunityAuditStatus {
    /** 已登记但未能获取可验证来源/文件。 */
    UNVERIFIABLE,
    /** 已登记，来源URL已知但尚未取证。 */
    DISCOVERED,
    /** 已下载到隔离区并计算 SHA256。 */
    FETCHED,
    /** 静态审查通过。 */
    STATIC_REVIEW_PASSED,
    /** 静态审查命中 BLOCK 规则。 */
    BLOCKED,
    /** 来源不明/混淆严重/需进一步调查，隔离。 */
    QUARANTINED,
    /** 关键行为无法判断。 */
    OBFUSCATED,
    /** LX Runtime 模拟加载通过（非真实音频）。 */
    LX_RUNTIME_LOAD_PASSED,
    /** 真实搜索验证通过（本阶段默认不做）。 */
    REAL_SEARCH_PASSED,
    /** 可进入下一轮受控测试（≠自动批准/安装）。 */
    ELIGIBLE_FOR_CONTROLLED_TEST,
    ;

    val isTerminalBlock: Boolean get() = this == BLOCKED || this == QUARANTINED || this == OBFUSCATED
}

/** 一条阶段 E 候选的完整取证记录。 */
data class CommunityCandidateRecord(
    val candidateId: String,
    val name: String,
    val aliases: List<String> = emptyList(),
    val sourceUrl: String? = null,
    val repositoryUrl: String? = null,
    val downloadUrl: String? = null,
    val version: String? = null,
    val sha256: String? = null,
    /** 许可信息（G1 要求可追溯）。null/空 = 来源仓库无 LICENSE 或未确认。 */
    val license: String? = null,
    val fileSize: Long? = null,
    val discoveredAt: String = "2026-11-20",
    val sourceType: CommunitySourceType,
    val platforms: List<String> = emptyList(),
    val status: CommunityAuditStatus,
    /** 静态规则命中（ruleId -> 次数），来自离线扫描。 */
    val staticFindings: Map<String, Int> = emptyMap(),
    val obfuscationMarkers: Int = 0,
    val declaredHosts: List<String> = emptyList(),
    /** 人工复核结论/风险证据/阻断原因。 */
    val evidence: String,
    /** E3 LX 架构模拟验证声明的平台（SIMULATED_INIT 级，非空表示加载初始化通过；非真实可用）。 */
    val lxSimulatedPlatforms: List<String> = emptyList(),
    /** 与已登记候选重复的 id（E1 去重）。 */
    val duplicateOf: String? = null,
) {
    val hasVerifiedHash: Boolean get() = sha256 != null
    val isBlocked: Boolean get() = status.isTerminalBlock
    /** 是否通过 E3 架构模拟验证（仅加载级，非真实）。 */
    val lxSimulatedPassed: Boolean get() = status == CommunityAuditStatus.LX_RUNTIME_LOAD_PASSED &&
        lxSimulatedPlatforms.isNotEmpty()
}

/** 聚合项目/订阅集合的子项映射（E4 拆解的台账，本阶段只登记不验证）。 */
data class CommunityBundleRecord(
    val bundleId: String,
    val name: String,
    val sourceUrl: String?,
    val claimedCount: Int?,
    val verifiedCount: Int,
    val status: CommunityAuditStatus,
    val evidence: String,
    val children: List<String> = emptyList(),
)

/**
 * shellsec 主清单里 24 条脚本的取证常量（E1 实际计算）。
 * 键 = 清单 id；值 = 完整 sha256（小写 hex）。
 */
private const val SHELLSEC_BASE = "https://github.com/shellsec/lx-music-source/blob/master/sources"
private const val PDONE_BASE = "https://github.com/pdone/lx-music-source/blob/main"
private const val XZH_BASE = "https://github.com/xzh767/lxmusic-source-all/blob/main"

/**
 * 全量候选登记（E0-E2）。不伪造未获取的 SHA；找不到的明确 UNVERIFIABLE。
 */
object CommunitySourceRegistry {
    val candidates: List<CommunityCandidateRecord> = buildList {
        // ===== A. 此前五个候选（本阶段重新取证） =====
        add(CommunityCandidateRecord(
            candidateId = "changqing", name = "长青SVIP音源(二改修复版)",
            aliases = listOf("长青", "元力菌长青"),
            sourceUrl = "https://mp.weixin.qq.com/ (微信公众号 元力菌 / TZB679)",
            repositoryUrl = "https://github.com/shellsec/lx-music-source",
            downloadUrl = "$SHELLSEC_BASE/changqing/%E9%95%BF%E9%9D%92SVIP%E9%9F%B3%E6%BA%90(%E4%BA%8C%E6%94%B9%E4%BF%AE%E5%A4%8D%E7%89%88).js",
            version = "v1.2.0", sha256 = "48d5fed8b46344e9298d55427382ce573485a264a2ae287ed829e2f2548223e8",
            fileSize = 44876, sourceType = CommunitySourceType.STANDALONE,
            status = CommunityAuditStatus.BLOCKED,
            staticFindings = mapOf("membership-bypass" to 1, "obfuscated" to 2806),
            obfuscationMarkers = 2806,
            declaredHosts = listOf("13413.kstore.vip"),
            evidence = "BLOCK 保持：@name 含 SVIP；@update_url=13413.kstore.vip（历史 BLOCK 域名）；" +
                "@mail=微信公众号元力菌（SVIP 反编译来源）；控制流平坦化 2806 处 _0x 混淆，无法逐行审计，" +
                "无法可靠拆分合规功能。不关闭 membership-bypass 规则，不把 SVIP 包装成音质增强。" +
                "注意：本轮文件 sha 与历史 6a94298… 不同（二改修复版），属同名不同版本，分别登记。",
        ))
        add(CommunityCandidateRecord(
            candidateId = "feichangdao", name = "非常刀", aliases = listOf("非常刀 v5"),
            repositoryUrl = "https://github.com/shellsec/lx-music-source",
            downloadUrl = "$SHELLSEC_BASE/feichangdao/%E9%9D%9E%E5%B8%B8%E5%88%80.js",
            sha256 = "49486cab064e64d5ad63723e670c44ee55eadadcc790ccf493351fbde64284d7",
            fileSize = 17846, sourceType = CommunitySourceType.STANDALONE,
            status = CommunityAuditStatus.QUARANTINED,
            obfuscationMarkers = 0,
            declaredHosts = listOf("175.27.166.236", "api-vehicle.volcengine.com", "api.chksz.top",
                "api.qishui.com", "api.xcvts.cn", "cp.chksz.top", "music-api.gdstudio.xyz",
                "music.haitangw.cc", "music.nxinxz.com", "musicapi.haitangw.net", "oiapi.net", "t.me"),
            evidence = "SHA 与历史记录 49486ca…64284d 完全一致（文件未变）。静态正则无 BLOCK 命中，" +
                "但域名含裸 IP 175.27.166.236、t.me 与多个第三方 API；含 hires/flac24bit/master 音质映射。" +
                "历史 LX 模拟初始化通过（SIMULATED_INIT），但真实音质/授权未验证。QUARANTINE：" +
                "需逐域名确认授权与数据流，禁止通配符白名单，不做商业付费音质真实下载。",
        ))
        add(CommunityCandidateRecord(
            candidateId = "yuningxi", name = "lx-玉宁熙-Pro", aliases = listOf("玉宁熙 v1.2.5", "玉宁熙"),
            repositoryUrl = "https://github.com/shellsec/lx-music-source",
            downloadUrl = "$SHELLSEC_BASE/yuningxi/lx-%E7%8E%89%E5%AE%81%E7%86%99-Pro.js",
            sha256 = "5dd4752c16c17f7bab45dccf87dcd3f3c2a6e251e62bad68bde9554bfd275f79",
            fileSize = 144621, sourceType = CommunitySourceType.STANDALONE,
            status = CommunityAuditStatus.QUARANTINED,
            obfuscationMarkers = 0,
            evidence = "SHA 与历史 5dd4752…d275f79 完全一致。URL 由字符串拼接，静态域名不可见（host_count=0）；" +
                "历史声明 2s/4 次限频。静态 BLOCK 未命中，但域名需运行时专项逆向；" +
                "QUARANTINE：不放宽 SSRF，遵守限频不并发。历史 LX SIMULATED_INIT 通过（非真实）。",
        ))
        add(CommunityCandidateRecord(
            candidateId = "fish-music", name = "fish_music", aliases = listOf("Fish", "Fish v1.9.0"),
            repositoryUrl = "https://github.com/shellsec/lx-music-source",
            downloadUrl = "$SHELLSEC_BASE/fish-music/fish_music.js",
            version = "1.9.0", sha256 = "a711e152c4f28c32fd46b38839a70f476e0b669905773a90e2ce63246136af47",
            fileSize = 639619, sourceType = CommunitySourceType.STANDALONE,
            status = CommunityAuditStatus.OBFUSCATED,
            obfuscationMarkers = 47587,
            evidence = "重度混淆：47587 处 _0x 标记，控制流平坦化，无法静态审计网络与凭据行为。" +
                "历史域名 flower.tempmusics.tk 系运行时执行才暴露。不执行、不安装，保持隔离。",
        ))
        add(CommunityCandidateRecord(
            candidateId = "flower-pdone", name = "野花", aliases = listOf("Flower", "野花音源"),
            sourceUrl = "https://www.winapps.cc/blog/3q27xp7v6f",
            repositoryUrl = PDONE_BASE,
            downloadUrl = "$PDONE_BASE/flower/latest.js",
            version = "1", sha256 = "15c166987edde41cf5917b3160c0ab253ff17e5e6bc6765c9eaa11a822c4aa97",
            fileSize = 10057, sourceType = CommunitySourceType.STANDALONE,
            status = CommunityAuditStatus.QUARANTINED,
            evidence = "pdone 官方 flower/latest.js v1。静态域名 grep 不可见（字符串拆分，host_count=0）；" +
                "历史通过执行发现真实域名 flower.tempmusics.tk，证明静态扫描与运行时域名白名单必须互补。" +
                "QUARANTINE：不执行，需运行时受控环境逆向域名后再评。",
        ))

        // ===== B. 新增独立音源（14 项；能取到真实文件的登记 SHA，否则 UNVERIFIABLE） =====
        add(CommunityCandidateRecord(
            candidateId = "xinghai", name = "星海音乐源",
            repositoryUrl = "https://github.com/shellsec/lx-music-source",
            downloadUrl = "$SHELLSEC_BASE/xinghai/%E6%98%9F%E6%B5%B7%E9%9F%B3%E4%B9%90%E6%BA%90.js",
            sha256 = "1f1aa4759c63496b4580a4e0d7de5a1ad70bd9c41154110f4fa05c363dc2fd15",
            fileSize = 22466, sourceType = CommunitySourceType.STANDALONE,
            status = CommunityAuditStatus.BLOCKED,
            staticFindings = mapOf("card-key" to 1),
            evidence = "静态命中 card-key：注释声明「卡密（可选）：填了就能用 QQ 等仅认证用户音源」——" +
                "依赖卡密访问认证音源，存在访问控制边界不清。BLOCK 待人工确认卡密机制与授权。",
        ))
        add(CommunityCandidateRecord(
            candidateId = "sixyin", name = "六音 (SixYin)",
            repositoryUrl = PDONE_BASE, downloadUrl = "$PDONE_BASE/sixyin/latest.js",
            sha256 = "a407ffe0ab23c29cd32ce249b83e61c8e2b70719895f16034566ad7557282785",
            fileSize = 333015, sourceType = CommunitySourceType.STANDALONE,
            status = CommunityAuditStatus.BLOCKED,
            staticFindings = mapOf("dynamic-function" to 1, "obfuscated" to 16316),
            obfuscationMarkers = 16316,
            evidence = "new Function 动态执行 + 16316 处混淆，历史 LX 验证即因此 REJECT_AUTO_CATALOG。" +
                "无法静态审计，BLOCK 保持。",
        ))
        add(CommunityCandidateRecord(
            candidateId = "yecao", name = "野草", aliases = listOf("野草🌾", "Grass"),
            repositoryUrl = "https://github.com/shellsec/lx-music-source",
            downloadUrl = "$SHELLSEC_BASE/grass/%E9%87%8E%E8%8D%89%F0%9F%8C%BE.js",
            version = "1", sha256 = "d694275f382427d3fef809fc77338ef014dc330af710cca6b3233ece8740510f",
            fileSize = 9176, sourceType = CommunitySourceType.STANDALONE,
            status = CommunityAuditStatus.QUARANTINED,
            evidence = "静态干净（0 域名 grep 可见，0 混淆），但历史执行发现域名 grass.tempmusics.tk。" +
                "QUARANTINE：需运行时受控逆向域名。pdone/grass 与 shellsec/grass SHA 相同（重复，见 duplicateOf）。",
            duplicateOf = "grass-pdone",
        ))
        add(CommunityCandidateRecord(
            candidateId = "nianxin", name = "念心音源",
            repositoryUrl = "https://github.com/shellsec/lx-music-source",
            downloadUrl = "$SHELLSEC_BASE/nianxin/%E5%BF%B5%E5%BF%83%E9%9F%B3%E6%BA%90.js",
            version = "1.0.2", sha256 = "86f6c05f8fef7169fd010a1da362824b5c4b7f5695f89d384fe53564f3fa88d2",
            fileSize = 26672, sourceType = CommunitySourceType.STANDALONE,
            status = CommunityAuditStatus.BLOCKED,
            staticFindings = mapOf("obfuscated" to 1241), obfuscationMarkers = 1241,
            evidence = "1241 处 _0x 混淆（\\x 编码），静态域名不可见（host_count=1 但为声明非请求），" +
                "无法可靠审计数据外传。BLOCK 待去混淆。宣传五平台覆盖未经真实验证。",
        ))
        add(CommunityCandidateRecord(
            candidateId = "qdy", name = "全豆要[聚合音源]",
            repositoryUrl = "https://github.com/shellsec/lx-music-source",
            downloadUrl = "$SHELLSEC_BASE/qdy/%E5%85%A8%E8%B1%86%E8%A6%81%5B%E8%81%9A%E5%90%88%E9%9F%B3%E6%BA%90%5D.js",
            version = "9.3", sha256 = "213f73232562b528826dd97601e74212b517014e06fd614b28d8d8aa0dda400c",
            fileSize = 31090, sourceType = CommunitySourceType.AGGREGATOR,
            status = CommunityAuditStatus.BLOCKED,
            staticFindings = mapOf("membership-bypass" to 1),
            evidence = "静态命中 membership-bypass；聚合接口包装多后端，需拆解后端与会员绕过位置。" +
                "宣传「全 FLAC / 100% 成功率」无复核数据，不进入产品承诺。",
        ))
        add(CommunityCandidateRecord(
            candidateId = "huibq", name = "HUIBQ 音源", aliases = listOf("Huibq"),
            repositoryUrl = PDONE_BASE, downloadUrl = "$PDONE_BASE/huibq/latest.js",
            sha256 = "a9adeb456690b523008038224091cee31977606302d79082eb06adb3c75c9146",
            fileSize = 2727, sourceType = CommunitySourceType.STANDALONE,
            status = CommunityAuditStatus.LX_RUNTIME_LOAD_PASSED,
            lxSimulatedPlatforms = listOf("kw", "kg", "tx", "wy", "mg"),
            evidence = "pdone 官方 huibq/latest.js（2727B）。与 shellsec/huibi（回避聚合，83639B）" +
                "是不同文件、不同项目，已分别登记去重。静态无 BLOCK；E3 LX 模拟加载初始化通过（SIMULATED_INIT，" +
                "声明 kw/kg/tx/wy/mg 五平台），非真实搜索/播放；宣传五平台 320k 未真实验证。",
        ))
        add(CommunityCandidateRecord(
            candidateId = "tongyi", name = "统一音乐源",
            sourceUrl = "未定位到可验证的官方仓库/发布页",
            sourceType = CommunitySourceType.STANDALONE, status = CommunityAuditStatus.UNVERIFIABLE,
            evidence = "Web 检索未找到明确名为「统一音乐源」的官方仓库、原始脚本或版本记录；" +
                "与「统一音乐」类通用描述易混淆。不伪造来源/SHA，保持 UNVERIFIABLE。",
        ))
        add(CommunityCandidateRecord(
            candidateId = "molan", name = "墨澜聚合音源", aliases = listOf("墨澜 v2.3.3"),
            repositoryUrl = "https://github.com/shellsec/lx-music-source",
            downloadUrl = "$SHELLSEC_BASE/molan/%E5%A2%A8%E6%BE%9C%E8%81%9A%E5%90%88%E9%9F%B3%E6%BA%90.js",
            version = "2.3.6", sha256 = "b6da06bf9a1730c4e579ebc7593949d3abcff4e0c61d4b32bd140adf347286ff",
            fileSize = 583536, sourceType = CommunitySourceType.AGGREGATOR,
            status = CommunityAuditStatus.BLOCKED,
            staticFindings = mapOf("obfuscated" to 38839), obfuscationMarkers = 38839,
            evidence = "38839 处 _0x 混淆，无法静态审计；聚合多后端（v4.0.0 合并了墨澜+星澜框架）。" +
                "宣传母带音质未验证。BLOCK 待去混淆与逐后端审查。",
        ))
        add(CommunityCandidateRecord(
            candidateId = "yiyin", name = "忆音音源",
            sourceUrl = "CSDN/blog 提及（gitcode 镜像 V260504/第一批次）",
            sourceType = CommunitySourceType.STANDALONE, status = CommunityAuditStatus.UNVERIFIABLE,
            evidence = "仅在第三方博客/镜像描述中出现（HUIBQ/忆音 320k 组合），未定位到原作者仓库与可验证原始文件。" +
                "不把转载描述当原作者声明，不伪造 SHA。",
        ))
        // G1：幻音已从 pdone 官方 latest.js 取到真实文件（E 阶段为 UNVERIFIABLE，此处按证据升级）。
        add(CommunityCandidateRecord(
            candidateId = "huanyin", name = "幻音音源 v3", aliases = listOf("幻音"),
            repositoryUrl = PDONE_BASE, downloadUrl = "$PDONE_BASE/huanyin/latest.js",
            version = "v3", sha256 = "4a81129240ecae3ebf6b42f28c73e2d37bbcb6fccac9a73a401d90cdd36bee5f",
            fileSize = 7316, license = null, sourceType = CommunitySourceType.STANDALONE,
            status = CommunityAuditStatus.LX_RUNTIME_LOAD_PASSED,
            lxSimulatedPlatforms = listOf("mg"),
            declaredHosts = listOf("api.xcvts.cn", "music-dl.sayqz.com"),
            evidence = "G1：pdone 官方 huanyin/latest.js（7316B，作者竹佀）。inited 声明 ['musicUrl','search']，" +
                "脚本内 action==='search' && source==='mg' → searchMiguMusic 真实实现（非仅上游 API）。" +
                "隔离 QuickJS load+initialize 通过（空 allowedHosts，LOADED）；未做真实 search 调用（属 G3）。" +
                "合规缺口：pdone 仓库无 LICENSE；search 依赖第三方 api.xcvts.cn；声明四平台但 search 仅 mg。" +
                "注意：LX 官方协议无 search action，此为社区非标准扩展，产品无调用链。未接入。",
        ))
        add(CommunityCandidateRecord(
            candidateId = "kulao", name = "裤佬SVIP音源(二改整合版)",
            repositoryUrl = "https://github.com/shellsec/lx-music-source",
            downloadUrl = "$SHELLSEC_BASE/kulao/%F0%9F%91%96%E8%A3%A4%E4%BD%ACSVIP%E9%9F%B3%E6%BA%90(%E4%BA%8C%E6%94%B9%E6%95%B4%E5%90%88%E7%89%88).js",
            sha256 = "58e8cb1403a0eb394d6405dc560c3cd4329fa62aa19c5d753d048a9a6e626d97",
            fileSize = 16108, sourceType = CommunitySourceType.STANDALONE,
            status = CommunityAuditStatus.BLOCKED,
            staticFindings = mapOf("membership-bypass" to 1),
            evidence = "@name 含 SVIP，静态命中 membership-bypass；11 个域名需逐个审授权。" +
                "不得把 SVIP 功能包装成音质增强，BLOCK 保持。",
        ))
        add(CommunityCandidateRecord(
            candidateId = "dujia-v7", name = "独家音源 V7", aliases = listOf("独家音源", "lx"),
            repositoryUrl = "https://github.com/shellsec/lx-music-source",
            downloadUrl = "$SHELLSEC_BASE/lx/%E7%8B%AC%E5%AE%B6%E9%9F%B3%E6%BA%90.js",
            version = "7", sha256 = "79a5c4703e060eaff6f8ffaac05d2fadf5e22b7729f6fe151d1cca2fa3935171",
            fileSize = 64094, sourceType = CommunitySourceType.STANDALONE,
            status = CommunityAuditStatus.BLOCKED,
            staticFindings = mapOf("membership-bypass" to 1),
            evidence = "静态命中 membership-bypass（SVIP 相关）；与 pdone/lx 为同一文件（SHA 相同，已去重）。" +
                "静态域名不可见（host_count=0）。BLOCK 待确认会员绕过具体位置。",
        ))
        add(CommunityCandidateRecord(
            candidateId = "zhizun", name = "至尊源", aliases = listOf("至尊音源"),
            repositoryUrl = XZH_BASE, downloadUrl = "$XZH_BASE/zhizun.js",
            sha256 = "ddc095aca3dc4df5a00ea6df3b84a31d17c1055fad3e1ee09edd6308ccc17210",
            fileSize = 10089, sourceType = CommunitySourceType.STANDALONE,
            status = CommunityAuditStatus.LX_RUNTIME_LOAD_PASSED,
            lxSimulatedPlatforms = listOf("kw", "kg", "tx", "wy", "mg"),
            evidence = "xzh767/lxmusic-source-all 的 zhizun.js（10089B）。静态无 BLOCK 命中，2 个声明域名。" +
                "E3 LX 模拟加载初始化通过（SIMULATED_INIT，声明 kw/kg/tx/wy/mg），非真实搜索/播放；" +
                "真实平台覆盖/音质未验证。",
        ))

        // ===== 额外发现：shellsec 主清单中静态干净且 E3 加载成功的候选 =====
        add(CommunityCandidateRecord(
            candidateId = "gd-studio", name = "gdstudio音乐源",
            repositoryUrl = "https://github.com/shellsec/lx-music-source",
            downloadUrl = "$SHELLSEC_BASE/gd-studio/gdstudio%E9%9F%B3%E4%B9%90%E6%BA%90.js",
            version = "1.0.1", sha256 = "05631b29ff18a4b8688b4464abf0f38952474cd4d8d6c4149c365b0190c7fd28",
            fileSize = 8689, sourceType = CommunitySourceType.STANDALONE,
            status = CommunityAuditStatus.LX_RUNTIME_LOAD_PASSED,
            lxSimulatedPlatforms = listOf("wy", "kw", "tx", "kg", "mg"),
            evidence = "shellsec 主清单额外发现（非任务书点名候选）。静态无 BLOCK，2 个声明域名；" +
                "E3 LX 模拟加载初始化通过（SIMULATED_INIT，声明五平台），非真实搜索/播放。" +
                "登记入台账以便追踪，未批准/未安装。",
        ))

        // ===== C. 系列与功能型音源 =====
        add(CommunityCandidateRecord(
            candidateId = "ikun-v515", name = "ikun 音源 v515", aliases = listOf("ikun", "ikun 公益版"),
            repositoryUrl = PDONE_BASE, downloadUrl = "$PDONE_BASE/ikun/latest.js",
            sha256 = "8db6c45bc225f1f15fc2e96f7d9ad3bf2e49dd1f2a998cdf23704185ea41fe89",
            fileSize = 4991, sourceType = CommunitySourceType.STANDALONE,
            status = CommunityAuditStatus.FETCHED,
            evidence = "pdone 官方 ikun/latest.js（4991B）。静态无 BLOCK；据第三方描述覆盖五平台、128k~master，" +
                "但宣传音质与成功率未经真实验证。公益版/不同版本号需分别登记（此处仅登记实际获取的 v515 类文件）。",
        ))
        // F1 兼容性候选：E3 已取证的真实脚本（此前仅在 E3 harness，未进入 E0-E2 台账，本阶段补全登记）。
        add(CommunityCandidateRecord(
            candidateId = "juhe", name = "聚合接口音源 (juhe)", aliases = listOf("聚合 juice", "lerd"),
            repositoryUrl = PDONE_BASE,
            downloadUrl = "$PDONE_BASE/juhe/latest.js",
            sha256 = "f7a661f01af7ea23035d5fac3b89d7c756372fc8a64bbfd649918f8a101cbf33",
            fileSize = 994, sourceType = CommunitySourceType.AGGREGATOR,
            status = CommunityAuditStatus.FETCHED,
            evidence = "F1 登记：pdone 聚合接口脚本（994B）。初始化顶层即请求 init.conf（init 载荷来自服务器），" +
                "空 allowedHosts 导致初始化失败（SSRF 门禁生效）。musicUrl 走 303 响应体内二次动态 URL，" +
                "静态不可审计。仅授权 init 域名，二次 URL 未审不授权。真实探测 init.conf=200 但动态端点不可信。",
        ))
        add(CommunityCandidateRecord(
            candidateId = "animemusic", name = "AnimeMusic 音源", aliases = listOf("动漫音源"),
            repositoryUrl = PDONE_BASE,
            downloadUrl = "$PDONE_BASE/animemusic/latest.js",
            sha256 = "cb26455f3d08be3d9fa034740a8d4bf186caf6c4200493c096026a6e2c3d0fa8",
            fileSize = 4134, sourceType = CommunitySourceType.STANDALONE,
            status = CommunityAuditStatus.FETCHED,
            evidence = "F1 登记：pdone 动漫音源脚本（4134B）。UPDATE_ENABLE=true，初始化触发 checkUpdate，" +
                "空 allowedHosts 下被拒（门禁生效）。仅声明 musicUrl。真实探测端点返回 code=500「不支持的平台」，" +
                "响应约 9.8s；不升级验证等级，暂不接入。",
        ))
        // G1：另两个声称实现 search 的候选（来源/许可见 evidence；产品无 search 调用链，均未接入）。
        add(CommunityCandidateRecord(
            candidateId = "suyin", name = "溯音音源 v1", aliases = listOf("溯音"),
            repositoryUrl = PDONE_BASE, downloadUrl = "$PDONE_BASE/suyin/latest.js",
            version = "v1", sha256 = "d10c9c28823b5c2ce4e3fef3b25b8ff16d2d165bd0883e2b866900ef7c0dc0ee",
            fileSize = 17656, license = null, sourceType = CommunitySourceType.STANDALONE,
            status = CommunityAuditStatus.LX_RUNTIME_LOAD_PASSED,
            lxSimulatedPlatforms = listOf("tx", "wy", "kw", "mg"),
            declaredHosts = listOf("oiapi.net", "api.xcvts.cn"),
            evidence = "G1：pdone 官方 suyin/latest.js（17656B，作者竹佀，QQ群 1078955749）。" +
                "inited 声明 ['musicUrl','search']；脚本 case 'search'→handleSearch 真实实现（kw/mg），" +
                "经 oiapi.net/api.xcvts.cn 第三方聚合接口。隔离 load+initialize 通过（空 allowedHosts，LOADED）；" +
                "未做真实 search 调用。合规缺口：pdone 无 LICENSE；第三方 API 授权不明；" +
                "LX 协议无 search action、产品无调用链。未接入。",
        ))
        add(CommunityCandidateRecord(
            candidateId = "ciallo", name = "Ciallo 网易解析", aliases = listOf("Ciallo~"),
            repositoryUrl = "https://github.com/guoyue2010/lxmusic-",
            downloadUrl = "https://raw.githubusercontent.com/guoyue2010/lxmusic-/main/V2603/" +
                "%E4%B8%80%E8%88%AC-%E6%94%AF%E6%8C%81%E5%8D%95%E5%B9%B3%E5%8F%B0FLAC%E6%88%96%E5%A4%9A%E5%B9%B3%E5%8F%B0320k/Ciallo~.js",
            version = "0721 opt", sha256 = "fd16333bcf630f2fe92142e2cb6c8d7480331180ea5c4249a3e4080f5b95ac83",
            fileSize = 5141, license = "Apache-2.0", sourceType = CommunitySourceType.STANDALONE,
            status = CommunityAuditStatus.LX_RUNTIME_LOAD_PASSED,
            lxSimulatedPlatforms = listOf("wy"), declaredHosts = listOf("api.s0o1.com"),
            evidence = "G1：guoyue2010/lxmusic-（Apache-2.0）Ciallo~.js（5141B，作者玥然OvO）。" +
                "inited 声明 ['musicUrl','search']；case 'search'→searchMusic 走 api.s0o1.com。" +
                "隔离 load+initialize 通过（LOADED）。真实探测：API msg 参数可用、返回 data 数组，" +
                "但脚本只解析 data.data.id（单对象）→ search 真实返回空列表（脚本自身 bug）。" +
                "另声明 hires/atmos/master 非标准音质标签。未接入。",
        ))
        add(CommunityCandidateRecord(
            candidateId = "mygo", name = "MyGO 音源",
            sourceType = CommunitySourceType.STANDALONE, status = CommunityAuditStatus.UNVERIFIABLE,
            evidence = "未定位到可验证的原作者仓库/原始脚本。「全平台母带」为宣传声明，无复核数据，" +
                "不得写入产品能力。不伪造来源/SHA。",
        ))
        add(CommunityCandidateRecord(
            candidateId = "lingchuan", name = "聆川",
            sourceType = CommunitySourceType.STANDALONE, status = CommunityAuditStatus.UNVERIFIABLE,
            evidence = "Web 检索未定位到可验证的官方来源/脚本/版本记录，不伪造。",
        ))
        add(CommunityCandidateRecord(
            candidateId = "miyin", name = "弥音",
            sourceType = CommunitySourceType.STANDALONE, status = CommunityAuditStatus.UNVERIFIABLE,
            evidence = "Web 检索未定位到可验证的官方来源/脚本/版本记录，不伪造。",
        ))
        add(CommunityCandidateRecord(
            candidateId = "chunriying", name = "春日影",
            sourceType = CommunitySourceType.STANDALONE, status = CommunityAuditStatus.UNVERIFIABLE,
            evidence = "Web 检索未定位到可验证的官方来源/脚本/版本记录（与动漫同名易混），不伪造。",
        ))
        add(CommunityCandidateRecord(
            candidateId = "lanyin", name = "澜音",
            sourceUrl = "hebijunge/musicfree-plugins 订阅站提及（CeruMusic 澜音插件）",
            repositoryUrl = "https://github.com/hebijunge/musicfree-plugins",
            sourceType = CommunitySourceType.SUBSCRIPTION_SET, status = CommunityAuditStatus.DISCOVERED,
            evidence = "在 MusicFree 订阅站以「澜音 CeruMusic 插件」出现，需展开具体插件清单并评估 MusicFree→LX 适配。" +
                "不把订阅集合当作单一音源，也不默认其可信。",
        ))
        add(CommunityCandidateRecord(
            candidateId = "xiaoxiongmao", name = "小熊猫",
            sourceUrl = "lxmusic-source-all 合集（README 提及）",
            sourceType = CommunitySourceType.TOKEN_CONFIG, status = CommunityAuditStatus.QUARANTINED,
            evidence = "历史 LX 验证发现从 jsdelivr/GitHub **远程加载第二段 JS** → QUARANTINE_API_REVIEW；" +
                "可能需要用户 Token。不硬编码/不外传 Token，不在 AI 对话索取真实凭据，不上传清单服务器。",
        ))
        add(CommunityCandidateRecord(
            candidateId = "feicai-gongshe", name = "废材公社", aliases = listOf("废材公社 内部源"),
            repositoryUrl = XZH_BASE, downloadUrl = "$XZH_BASE/%E5%BA%9F%E6%9D%90%E5%85%AC%E7%A4%BE%20%E5%86%85%E9%83%A8%E6%BA%90.js",
            sha256 = "176ea2309a6fd17bb38323e6508b2df02da48bfa63fe8779a5378bea0dd80d6d",
            fileSize = 18463, sourceType = CommunitySourceType.TOKEN_CONFIG,
            status = CommunityAuditStatus.QUARANTINED,
            evidence = "xzh767 仓库「废材公社 内部源」（18463B）。静态无 BLOCK，但标为可能需要用户 Token；" +
                "12 个域名需确认数据流。QUARANTINE：仅可设计本地凭据入口，不硬编码/不外传/不索要在 AI 对话。",
        ))

        // ===== D. MusicFree 插件生态（订阅集合，不逐一当作音源） =====
        add(CommunityCandidateRecord(
            candidateId = "musicfree-z-series", name = "Z 系列插件合集",
            sourceUrl = "社区声称 14 个插件（未找到可验证的官方发布页）",
            sourceType = CommunitySourceType.SUBSCRIPTION_SET, status = CommunityAuditStatus.UNVERIFIABLE,
            evidence = "未定位到可验证的「Z 系列 14 插件」官方清单与源文件；订阅站提及的「种子 zz.js」为另一来源。" +
                "不把 14 个插件默认可信，不逐一下载未验证文件。待提供官方清单后展开。",
        ))
        add(CommunityCandidateRecord(
            candidateId = "yuanli-decompiled", name = "元力菌 SVIP 音源反编译版",
            sourceUrl = "元力音乐.json: https://13413.kstore.vip/yuanli/元力音乐.json（第三方聚合引用）",
            sourceType = CommunitySourceType.DECOMPILED, status = CommunityAuditStatus.BLOCKED,
            evidence = "反编译版本 + SVIP 定位 + 依赖 13413.kstore.vip（长青同域，历史 BLOCK）；" +
                "无法确认代码来源/许可证/修改情况；SVIP 不等于可绕过会员。BLOCK，禁止接入。",
        ))
        add(CommunityCandidateRecord(
            candidateId = "yunyun-music", name = "云云音乐",
            sourceType = CommunitySourceType.STANDALONE, status = CommunityAuditStatus.UNVERIFIABLE,
            evidence = "Web 检索未定位到可验证的「云云音乐」LX 官方脚本/仓库（MusicFree 侧有「云云」类描述但协议不同）。" +
                "不伪造来源/SHA。",
        ))
        add(CommunityCandidateRecord(
            candidateId = "musicfree-subscription-hebijunge", name = "MusicFree 插件订阅站(hebijunge 57)",
            repositoryUrl = "https://github.com/hebijunge/musicfree-plugins",
            sourceUrl = "https://hebijunge.github.io/musicfree-plugins/",
            sourceType = CommunitySourceType.SUBSCRIPTION_SET, status = CommunityAuditStatus.DISCOVERED,
            evidence = "订阅站声称 57 个插件（plugins.json，约 643KB），另有澜音 CeruMusic 插件集合。" +
                "插件为 MusicFree API，≠ LX API；需适配层，不可一键批量安装未审插件；" +
                "站点自述逐条 sha256 核对（342 次请求）为其自身声明，未经本仓复核。见 bundles 表。",
        ))

        // ===== E. 聚合/全能型（重点：StellarWave） =====
        add(CommunityCandidateRecord(
            candidateId = "stellarwave", name = "星澜聚合音源 (StellarWave)",
            repositoryUrl = "https://github.com/lick563/Xinglan-aggregate-sound-sources",
            downloadUrl = "$SHELLSEC_BASE/stellarwave/%E6%98%9F%E6%BE%9C%E8%81%9A%E5%90%88%E9%9F%B3%E6%BA%90%20(StellarWave).js",
            sha256 = "d186346cec8f813dc447bebcc4d5a29a5ad41f62c90102edb196d67cc870eaf2",
            fileSize = 74386, sourceType = CommunitySourceType.AGGREGATOR,
            status = CommunityAuditStatus.BLOCKED,
            staticFindings = mapOf("card-key" to 2),
            evidence = "发布页声明 v3.1.1.1 共 87 后端（QQ26/网易19/酷我15/酷狗15/咪咕12），v4.0.0 合并墨澜框架，" +
                "并发 Fallback+LRU 缓存；但静态命中 card-key（注释含具体卡密 6C1F-53W0-GRKI-EVFG，" +
                "及「填卡密解锁仅认证用户音源」），存在访问控制边界问题。" +
                "「99.9%+ 成功率」无复核数据，仅为宣传。BLOCK 待逐后端拆解与卡密机制确认。",
        ))

        // ===== F. K6.2 新增登记：此前未入台账、用户点名的候选 =====
        add(CommunityCandidateRecord(
            candidateId = "music-downloader-v6", name = "音乐下载器 V6", aliases = listOf("音乐下载器_v6"),
            repositoryUrl = "https://github.com/guoyue2010/lxmusic-",
            downloadUrl = "https://raw.githubusercontent.com/guoyue2010/lxmusic-/main/V260504/" +
                "%E7%AC%AC%E4%B8%80%E6%89%B9%E6%AC%A1/%E9%9F%B3%E4%B9%90%E4%B8%8B%E8%BD%BD%E5%99%A8%20v6.js",
            version = "v6", sha256 = "4c3db594211ec21b9f7acd226eeb295752e146f3527617c85448540072b46b05",
            fileSize = 1822744, license = "Apache-2.0", sourceType = CommunitySourceType.STANDALONE,
            status = CommunityAuditStatus.BLOCKED,
            staticFindings = mapOf("oversized" to 1),
            evidence = "K6.2 来源调查：原 shellsec 清单未收录；在可验证合集仓库 guoyue2010/lxmusic-（Apache-2.0）" +
                "的 V260504/第一批次/ 找到同名文件（1,822,744B），V260620/V260714/V260716 推荐目录重复出现。" +
                "上游**没有发布 SHA**，当前 sha256 是本仓实际下载计算值，只能算来源未核验。" +
                "静态扫描因超过 SourceStaticPolicy 默认 1MB 上限直接判 oversized BLOCKED，未逐行审计。" +
                "不执行、不安装、不接入。",
        ))
    }

    /** 聚合/订阅集合拆解台账（E4 的详细展开留给后续阶段，此处先登记可核实的结构）。 */
    val bundles: List<CommunityBundleRecord> = listOf(
        CommunityBundleRecord(
            bundleId = "stellarwave-backends", name = "星澜后端清单",
            sourceUrl = "https://github.com/lick563/Xinglan-aggregate-sound-sources/releases",
            claimedCount = 87, verifiedCount = 0, status = CommunityAuditStatus.BLOCKED,
            evidence = "E4 拆解 v3.1.1.1 发布页：声明 87 后端（QQ26/网易19/酷我15/酷狗15/咪咕12），" +
                "Fallback=并发前3+顺序其余、LRU(TTL6h/容量300)、音质降级链。" +
                "🚨 阻断证据：QQ越权后端内嵌完整 Cookie(qm_keyst/uin/pgv_pvid)，" +
                "三重策略含 platform=23 绕过、CgiGetHotVkey，明确用于提升 VIP/付费歌曲获取成功率——" +
                "属访问控制绕过，与'不绕会员/付费墙'红线冲突；残像解锁 jymaster 母带、yuafeng 需 apikey。" +
                "不写成 87 个已验证音源，不接入任何越权后端。",
            children = listOf("FFAPI", "QQ越权(内嵌Cookie/platform=23绕过)", "ygking", "残像(jymaster)",
                "星海酷我", "yunmge", "星海酷狗", "念心", "yuafeng(apikey)", "星海咪咕"),
        ),
        CommunityBundleRecord(
            bundleId = "musicfree-57", name = "MusicFree 插件订阅(hebijunge)",
            sourceUrl = "https://hebijunge.github.io/musicfree-plugins/plugins.json",
            claimedCount = 57, verifiedCount = 57, status = CommunityAuditStatus.DISCOVERED,
            evidence = "E4 实际下载 plugins.json（11029B，sha256 6b642083b759ca773…c61edb3），" +
                "解析出 57 个插件（name/url/version 三字段），claimed=verified=57（仅指清单条目数，" +
                "不代表插件已下载/审查/可用）。覆盖 QQ/酷我/酷狗/咪咕/网易/B站/喜马拉雅及大量 DJ 类。" +
                "插件为 MusicFree 协议（≠LX API），需格式转换/API 适配/QuickJS 兼容/权限与许可证评估；" +
                "本阶段未逐一下载插件正文、未批量安装。",
            children = listOf("QQ音乐 v1.9.26", "酷我音乐 v1.9.24", "酷狗音乐 v1.9.24", "咪咕音乐 v1.9.20",
                "网易云音乐 v1.9.27", "汽水音乐 v1.9.23", "B站 v1.1.4", "喜马拉雅 v1.2.1",
                "Jamendo v1.0.2", "聚合 v1.9.19", "JOOX音乐 v1.1.3", "…共57项（详见审查报告）"),
        ),
        CommunityBundleRecord(
            bundleId = "z-series-14", name = "Z 系列插件合集(声称 14)",
            sourceUrl = null, claimedCount = 14, verifiedCount = 0, status = CommunityAuditStatus.UNVERIFIABLE,
            evidence = "未找到可验证的 14 插件官方清单，无法展开，不伪造插件名/SHA。",
        ),
        CommunityBundleRecord(
            bundleId = "yuanli-plugins", name = "元力菌插件/反编译",
            sourceUrl = "https://13413.kstore.vip/yuanli/元力音乐.json",
            claimedCount = null, verifiedCount = 0, status = CommunityAuditStatus.BLOCKED,
            evidence = "依赖历史 BLOCK 域名 13413.kstore.vip，SVIP 定位，反编译来源不明，许可证未知。禁止接入。",
        ),
    )

    /** 按 id 查候选（大小写不敏感）。 */
    fun find(id: String): CommunityCandidateRecord? =
        candidates.firstOrNull { it.candidateId.equals(id, ignoreCase = true) }

    /** 全量候选数。 */
    val totalCount: Int get() = candidates.size

    /** 按状态统计。 */
    fun countByStatus(status: CommunityAuditStatus): Int = candidates.count { it.status == status }

    /**
     * 用 SHA256 去重：同 SHA 的不同 id 视为同一实际文件。
     * 返回 sha -> 该 sha 对应的所有 candidateId（仅 sha 非空者）。
     */
    fun duplicateGroupsBySha(): Map<String, List<String>> =
        candidates.filter { it.sha256 != null }
            .groupBy { it.sha256!! }
            .filterValues { it.size > 1 }
            .mapValues { (_, records) -> records.map { it.candidateId } }
}
