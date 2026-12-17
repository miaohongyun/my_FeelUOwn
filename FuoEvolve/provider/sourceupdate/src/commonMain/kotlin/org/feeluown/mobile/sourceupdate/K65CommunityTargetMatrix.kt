package org.feeluown.mobile.sourceupdate

/** K6.5：13 个产品目标的当前接入状态。 */
enum class K65TargetState {
    /** 已有独立 Provider，通过必要真实网络验证并进入默认启用集合。 */
    DEFAULT_ENABLED,

    /** 已有真实 Provider，但只覆盖部分能力（例如 30 秒试听），不默认启用。 */
    REGISTERED_PARTIAL,

    /** 尚无真实独立实现：保留目标，不创建空壳 Provider，不默认启用。 */
    NOT_IMPLEMENTED,
}

/** K6.5：分层验证证据；HTTP 206 不等于真实播放。 */
enum class K65VerificationLevel {
    MOCK_TESTS,
    REAL_SEARCH,
    REAL_URL_RESOLVE,
    REAL_AUDIO_RESPONSE,
    /** 本机 ffmpeg 实际解码若干秒；不等于 App 播放器或真机播放。 */
    REAL_DECODE,
    /** App 播放器真机持续播放与网络切换恢复。 */
    DEVICE_PLAYBACK,
}

/**
 * 一个 K6.5 产品目标的接入记录。
 *
 * 设计原则：
 * - 13 个目标一个都不能删；
 * - 历史脚本 BLOCKED / SOURCE_NOT_FOUND 只作为历史状态记录，不复用其会员绕过/卡密/混淆/凭据；
 * - 不同目标不得共享同一曲库接口冒充多个来源；
 * - 没有真实实现的记录 providerId 必须为 null，禁止空壳 Provider。
 */
data class K65TargetRecord(
    val targetId: String,
    val displayName: String,
    val historicalCandidateId: String?,
    val historicalStatus: AdmissionStatus?,
    val upstreamPublicationVerified: Boolean,
    val independentSource: String?,
    val providerId: String?,
    val providerDisplayName: String?,
    val state: K65TargetState,
    val implementationSummary: String,
    val verification: Set<K65VerificationLevel>,
    val defaultEligible: Boolean,
    val coverageNote: String,
    val blockers: List<String>,
    val nextStep: String,
)

/**
 * K6.5 13 个目标接入矩阵（代码化单一事实来源）。
 *
 * 报告、测试与后续阶段都以本表为准，避免文档口径与代码状态漂移。
 */
object K65CommunityTargetMatrix {

    const val TARGET_COUNT = 13

    val records: List<K65TargetRecord> = listOf(
        K65TargetRecord(
            targetId = "changqing",
            displayName = "长青",
            historicalCandidateId = "changqing",
            historicalStatus = CommunityAdmissionLedger.statusOf("changqing"),
            upstreamPublicationVerified = false,
            independentSource = "Audius 公开 API v1（https://api.audius.co/v1）",
            providerId = "changqing-independent",
            providerDisplayName = "长青替代 · Audius 开放曲库",
            state = K65TargetState.DEFAULT_ENABLED,
            implementationSummary = "K6.5 将长青替代从 Jamendo 迁出，改用 Audius 公开 API 搜索、详情重取与流地址解析，消除与 jamendo Provider 的曲库重复",
            verification = setOf(
                K65VerificationLevel.MOCK_TESTS,
                K65VerificationLevel.REAL_SEARCH,
                K65VerificationLevel.REAL_URL_RESOLVE,
                K65VerificationLevel.REAL_AUDIO_RESPONSE,
                K65VerificationLevel.REAL_DECODE,
            ),
            defaultEligible = true,
            coverageNote = "开放曲库替代，不覆盖长青历史商业曲库；Audius 曲目由平台用户上传，许可未逐曲声明，下载权限未核实",
            blockers = emptyList(),
            nextStep = "完成 App 播放器 / Android 真机 / 中国大陆家庭宽带与移动网络播放验收",
        ),
        K65TargetRecord(
            targetId = "stellarwave",
            displayName = "星澜",
            historicalCandidateId = "stellarwave",
            historicalStatus = CommunityAdmissionLedger.statusOf("stellarwave"),
            upstreamPublicationVerified = false,
            independentSource = "ccMixter 公开查询 API（https://ccmixter.org/api/query）",
            providerId = "stellarwave-independent",
            providerDisplayName = "星澜替代 · ccMixter 开放曲库",
            state = K65TargetState.DEFAULT_ENABLED,
            implementationSummary = "使用 ccMixter 公开 API 搜索、按 id 重取详情与 MP3 地址；音频请求透传站内 Referer 以满足源站校验",
            verification = setOf(
                K65VerificationLevel.MOCK_TESTS,
                K65VerificationLevel.REAL_SEARCH,
                K65VerificationLevel.REAL_URL_RESOLVE,
                K65VerificationLevel.REAL_AUDIO_RESPONSE,
                K65VerificationLevel.REAL_DECODE,
            ),
            defaultEligible = true,
            coverageNote = "ccMixter 社区 CC 许可曲目，不覆盖星澜历史商业曲库；仓库 GPL v3 与脚本头 MIT 冲突尚未澄清",
            blockers = emptyList(),
            nextStep = "完成 App 播放器 / Android 真机 / 中国大陆网络播放验收；上游许可证冲突继续等待澄清",
        ),
        K65TargetRecord(
            targetId = "yuanli-decompiled",
            displayName = "元力菌",
            historicalCandidateId = "yuanli-decompiled",
            historicalStatus = CommunityAdmissionLedger.statusOf("yuanli-decompiled"),
            upstreamPublicationVerified = false,
            independentSource = "open.audio（Funkwhale）公开 API v2（https://open.audio/api/v2）",
            providerId = "yuanli-independent",
            providerDisplayName = "元力菌替代 · open.audio 开放曲库",
            state = K65TargetState.DEFAULT_ENABLED,
            implementationSummary = "使用 open.audio 公开 API 搜索、按 id 重取详情与曲目级 listen_url；仅保留 music 分类且可播放的 CC 曲目",
            verification = setOf(
                K65VerificationLevel.MOCK_TESTS,
                K65VerificationLevel.REAL_SEARCH,
                K65VerificationLevel.REAL_URL_RESOLVE,
                K65VerificationLevel.REAL_AUDIO_RESPONSE,
                K65VerificationLevel.REAL_DECODE,
            ),
            defaultEligible = true,
            coverageNote = "CC 许可社区音乐，不覆盖元力菌历史聚合曲库；中文关键词覆盖有限",
            blockers = emptyList(),
            nextStep = "完成 App 播放器 / Android 真机 / 中国大陆网络播放验收；评估中文检索增强",
        ),
        K65TargetRecord(
            targetId = "nianxin",
            displayName = "念心",
            historicalCandidateId = "nianxin",
            historicalStatus = CommunityAdmissionLedger.statusOf("nianxin"),
            upstreamPublicationVerified = false,
            independentSource = "Apple iTunes Search API（30 秒官方试听）",
            providerId = "nianxin-preview",
            providerDisplayName = "念心替代 · Apple 30 秒试听",
            state = K65TargetState.REGISTERED_PARTIAL,
            implementationSummary = "使用 iTunes Search/Lookup 公开 API 搜索并解析 30 秒试听地址；仅试听片段，不是完整曲目",
            verification = setOf(
                K65VerificationLevel.MOCK_TESTS,
                K65VerificationLevel.REAL_SEARCH,
                K65VerificationLevel.REAL_URL_RESOLVE,
                K65VerificationLevel.REAL_AUDIO_RESPONSE,
                K65VerificationLevel.REAL_DECODE,
            ),
            defaultEligible = false,
            coverageNote = "试听片段替代；注册但不默认启用，不冒充完整曲库",
            blockers = listOf("仅提供 30 秒官方试听片段，不提供完整曲目，未达到完整播放验收"),
            nextStep = "寻找可提供完整曲目且可授权的合法来源后升级为完整 Provider",
        ),
        K65TargetRecord(
            targetId = "qdy",
            displayName = "全豆要",
            historicalCandidateId = "qdy",
            historicalStatus = CommunityAdmissionLedger.statusOf("qdy"),
            upstreamPublicationVerified = false,
            independentSource = null,
            providerId = null,
            providerDisplayName = null,
            state = K65TargetState.NOT_IMPLEMENTED,
            implementationSummary = "未实现独立 Provider：历史脚本含会员绕过，禁止复用",
            verification = emptySet(),
            defaultEligible = false,
            coverageNote = "目标保留，未接入；禁止用其他来源重复适配冒充",
            blockers = listOf(
                "历史脚本 STATIC_BLOCKED（会员绕过），不得复用或反混淆",
                "未找到可核验的原作者发布链与脚本级授权",
                "缺少可独立使用的完整曲库公开 API 或授权服务端",
            ),
            nextStep = "寻找合法公开接口或授权服务端；或由项目自建合法聚合后端",
        ),
        K65TargetRecord(
            targetId = "yuningxi",
            displayName = "LX-玉宁熙",
            historicalCandidateId = "yuningxi",
            historicalStatus = CommunityAdmissionLedger.statusOf("yuningxi"),
            upstreamPublicationVerified = false,
            independentSource = null,
            providerId = null,
            providerDisplayName = null,
            state = K65TargetState.NOT_IMPLEMENTED,
            implementationSummary = "未实现独立 Provider：历史脚本混淆且上游不可核对，禁止反混淆复用",
            verification = emptySet(),
            defaultEligible = false,
            coverageNote = "目标保留，未接入",
            blockers = listOf(
                "历史脚本 STATIC_BLOCKED（字符串表 + 控制流扁平化混淆）",
                "Gitee 上游访问被拒绝，无法核对原作者、版本与脚本级授权",
                "缺少可独立使用的公开接口或授权服务端",
            ),
            nextStep = "取得可访问的原作者未混淆版本与明确授权，或寻找合法替代接口",
        ),
        K65TargetRecord(
            targetId = "molan",
            displayName = "墨澜音乐源",
            historicalCandidateId = "molan",
            historicalStatus = CommunityAdmissionLedger.statusOf("molan"),
            upstreamPublicationVerified = false,
            independentSource = null,
            providerId = null,
            providerDisplayName = null,
            state = K65TargetState.NOT_IMPLEMENTED,
            implementationSummary = "未实现独立 Provider：上游 v2.3.6 字节混淆且疑似截断，禁止复用",
            verification = emptySet(),
            defaultEligible = false,
            coverageNote = "目标保留，未接入",
            blockers = listOf(
                "历史脚本 STATIC_BLOCKED（39,490 处 _0x 混淆 + 控制流扁平化 + 疑似截断）",
                "仓库根 MIT 不等于脚本级授权，且真实请求域名不可枚举",
                "缺少可独立使用的公开接口或授权服务端",
            ),
            nextStep = "等待上游发布无混淆可核对版本，或寻找合法替代接口",
        ),
        K65TargetRecord(
            targetId = "xinghai",
            displayName = "星海音乐源",
            historicalCandidateId = "xinghai",
            historicalStatus = CommunityAdmissionLedger.statusOf("xinghai"),
            upstreamPublicationVerified = false,
            independentSource = null,
            providerId = null,
            providerDisplayName = null,
            state = K65TargetState.NOT_IMPLEMENTED,
            implementationSummary = "未实现独立 Provider：卡密机制未核实且无可核对字节，禁止复现卡密",
            verification = emptySet(),
            defaultEligible = false,
            coverageNote = "目标保留，未接入",
            blockers = listOf(
                "无原作者发布链、完整字节与脚本级授权",
                "历史线索含卡密机制，禁止复现或接入",
                "缺少可独立使用的公开接口或授权服务端",
            ),
            nextStep = "等待作者公开无卡密版本，或寻找合法替代接口",
        ),
        K65TargetRecord(
            targetId = "suyin",
            displayName = "溯音",
            historicalCandidateId = "suyin",
            historicalStatus = CommunityAdmissionLedger.statusOf("suyin"),
            upstreamPublicationVerified = false,
            independentSource = null,
            providerId = null,
            providerDisplayName = null,
            state = K65TargetState.NOT_IMPLEMENTED,
            implementationSummary = "未实现独立 Provider：历史脚本内嵌第三方 API Key，禁止复制",
            verification = emptySet(),
            defaultEligible = false,
            coverageNote = "目标保留，未接入",
            blockers = listOf(
                "历史脚本 STATIC_BLOCKED（内嵌第三方 API Key，值已脱敏）",
                "无脚本级授权，不得复制或复用第三方凭据",
                "缺少自有授权 Key 或可公开调用的接口",
            ),
            nextStep = "取得自有授权接口与运行时注入凭据后独立实现",
        ),
        K65TargetRecord(
            targetId = "music-downloader-v6",
            displayName = "音乐下载器 V6",
            historicalCandidateId = "music-downloader-v6",
            historicalStatus = CommunityAdmissionLedger.statusOf("music-downloader-v6"),
            upstreamPublicationVerified = false,
            independentSource = null,
            providerId = null,
            providerDisplayName = null,
            state = K65TargetState.NOT_IMPLEMENTED,
            implementationSummary = "未实现独立 Provider：历史脚本含会员绕过与混淆，禁止复用",
            verification = emptySet(),
            defaultEligible = false,
            coverageNote = "目标保留，未接入",
            blockers = listOf(
                "历史脚本 STATIC_BLOCKED（59,199 处 _0x 混淆 + 2 处会员绕过）",
                "无上游来源与 LICENSE 证据",
                "缺少可独立使用的合法接口",
            ),
            nextStep = "放弃该字节复用，仅保留合法独立 Provider 路线",
        ),
        K65TargetRecord(
            targetId = "yiyin",
            displayName = "忆音",
            historicalCandidateId = "yiyin",
            historicalStatus = CommunityAdmissionLedger.statusOf("yiyin"),
            upstreamPublicationVerified = false,
            independentSource = null,
            providerId = null,
            providerDisplayName = null,
            state = K65TargetState.NOT_IMPLEMENTED,
            implementationSummary = "未实现独立 Provider：服务端控制权、域名与接口可验证性未解决",
            verification = emptySet(),
            defaultEligible = false,
            coverageNote = "目标保留，未接入",
            blockers = listOf(
                "历史脚本 STATIC_NEEDS_REVIEW，唯一缺口为 music.3e0.cn 域名授权",
                "域名控制者与服务端重定向未确认，仅实现 musicUrl",
                "缺少可验证的搜索/解析/音频接口",
            ),
            nextStep = "补齐域名授权与服务端控制权证据后，再评估独立实现",
        ),
        K65TargetRecord(
            targetId = "tongyi",
            displayName = "统一音乐源",
            historicalCandidateId = "tongyi",
            historicalStatus = CommunityAdmissionLedger.statusOf("tongyi"),
            upstreamPublicationVerified = false,
            independentSource = null,
            providerId = null,
            providerDisplayName = null,
            state = K65TargetState.NOT_IMPLEMENTED,
            implementationSummary = "未实现独立 Provider：未找到可核验的来源与接口",
            verification = emptySet(),
            defaultEligible = false,
            coverageNote = "目标保留，未接入",
            blockers = listOf(
                "未找到可验证的原作者、版本记录与脚本字节",
                "无可独立使用的公开 API 或授权接口",
            ),
            nextStep = "先补齐可核验来源；或寻找合法替代接口",
        ),
        K65TargetRecord(
            targetId = "fish-music",
            displayName = "Fish-Music",
            historicalCandidateId = "fish-music",
            historicalStatus = CommunityAdmissionLedger.statusOf("fish-music"),
            upstreamPublicationVerified = false,
            independentSource = null,
            providerId = null,
            providerDisplayName = null,
            state = K65TargetState.NOT_IMPLEMENTED,
            implementationSummary = "未实现独立 Provider：历史脚本混淆且无未混淆授权版本，禁止反混淆复用",
            verification = emptySet(),
            defaultEligible = false,
            coverageNote = "目标保留，未接入",
            blockers = listOf(
                "历史脚本 STATIC_BLOCKED（47,587 处 _0x 混淆）",
                "无未混淆授权版本，@homepage 指向客户端仓库而非音源作者仓库",
                "缺少可独立使用的合法接口",
            ),
            nextStep = "等待上游未混淆版本或明确授权，或寻找合法替代接口",
        ),
    )

    fun byTargetId(targetId: String): K65TargetRecord? = records.firstOrNull { it.targetId == targetId }

    /** 代码矩阵里声明可默认启用的 Provider（必须与 DEFAULT_ENABLED_PROVIDER_IDS 对齐，由测试校验）。 */
    fun defaultEnabledProviderIds(): Set<String> =
        records.filter { it.state == K65TargetState.DEFAULT_ENABLED }
            .mapNotNull { it.providerId }
            .toSet()

    /** 已注册 Provider（含部分能力试听 Provider）。 */
    fun registeredProviderIds(): Set<String> =
        records.mapNotNull { it.providerId }.toSet()

    fun incompleteRecords(): List<K65TargetRecord> =
        records.filter { it.state == K65TargetState.NOT_IMPLEMENTED }
}
