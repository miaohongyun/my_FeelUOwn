package org.feeluown.mobile.sourceupdate

/** K6.7：13 个目标在持续接入阶段的最新状态。 */
enum class K67TargetStage {
    /** 已有完整曲目 Provider，通过桌面真实搜索 / 重取 / 音频响应 / 解码，并进入默认启用集合。 */
    DEFAULT_ENABLED,

    /** 已有真实生产 Provider 与代理取证，但证据不完整或上游限流；只注册、不默认启用。 */
    REGISTERED_NOT_DEFAULT,

    /**
     * K6.10：已有真实独立 Provider 与桌面搜索/元数据证据，但在当前权利准入规则下
     * 真实可播放为 0（条目被权利隔离）。目标与 Provider 保留，不能计为完整目标；
     * 新安装不再默认启用，默认搜索降权，找到可核实授权内容后再提升优先级。
     */
    PARTIAL,

    /** 保留目标，尚无真实独立 Provider；不创建空壳，不默认启用。 */
    NOT_IMPLEMENTED,
}

/** K6.7：分层验证证据；设备与大陆网络必须单独确认，不得写入。 */
enum class K67Verification {
    MOCK_TESTS,
    REAL_SEARCH,
    REAL_URL_RESOLVE,
    REAL_AUDIO_RESPONSE,
    REAL_DECODE,
    ANDROID_PLAYER,
    MAINLAND_NETWORK,
}

/**
 * K6.7 一个目标的最新进展记录。
 *
 * 同一目标可以拥有多个独立 Provider，但每个 Provider 必须使用彼此不同的真实来源，
 * 并在结果中保留实际来源身份；未通过本阶段桌面验收的 Provider 只注册、不默认启用。
 */
data class K67TargetProgressRecord(
    val targetId: String,
    val displayName: String,
    val historicalCandidateId: String,
    val historicalStatus: AdmissionStatus,
    val providerIds: List<String>,
    /** 进入默认启用集合的 Provider；只注册未验收的 Provider 不列入这里。 */
    val defaultEnabledProviderIds: List<String>,
    val independentSources: List<String>,
    val stage: K67TargetStage,
    val verification: Set<K67Verification>,
    /** 真实网络取证方式：本机直连或本机代理，明确区分，不写成中国大陆网络。 */
    val networkEvidence: String,
    val coverageNote: String,
    val blockers: List<String>,
    val nextStep: String,
)

/**
 * K6.7 13 个目标进展矩阵（代码化单一事实来源）。
 *
 * 与 K6.6 矩阵的关系：K6.6 矩阵保留为阶段快照；K6.7 矩阵记录本轮新增来源、许可复核、
 * 默认配置 v4 与 8 个未完成目标的最新进展。历史候选准入状态仍以 `CommunityAdmissionLedger`
 * 为准，未因替代实现而放宽。
 */
object K67TargetProgressMatrix {

    const val TARGET_COUNT = 13
    const val EVIDENCE_DIRECT = "本机直连"
    const val EVIDENCE_PROXY = "本机代理（remote=127.0.0.1）"
    const val EVIDENCE_DIRECT_AND_PROXY = "本机直连（Audius/FMA）+ 本机代理（Internet Archive）"
    const val EVIDENCE_NONE = "无"

    private val verifiedDesktop = setOf(
        K67Verification.MOCK_TESTS,
        K67Verification.REAL_SEARCH,
        K67Verification.REAL_URL_RESOLVE,
        K67Verification.REAL_AUDIO_RESPONSE,
        K67Verification.REAL_DECODE,
    )

    val records: List<K67TargetProgressRecord> = listOf(
        K67TargetProgressRecord(
            targetId = "changqing",
            displayName = "长青",
            historicalCandidateId = "changqing",
            historicalStatus = CommunityAdmissionLedger.statusOf("changqing"),
            providerIds = listOf("changqing-independent", "changqing-fma", "changqing-internetarchive"),
            defaultEnabledProviderIds = listOf(
                "changqing-independent", "changqing-fma", "changqing-internetarchive",
            ),
            independentSources = listOf(
                "Audius 公开 API v1（https://api.audius.co/v1）",
                "Free Music Archive 公开页面（https://freemusicarchive.org）",
                "Internet Archive 公开搜索与元数据（https://archive.org）",
            ),
            stage = K67TargetStage.DEFAULT_ENABLED,
            verification = verifiedDesktop,
            networkEvidence = EVIDENCE_DIRECT_AND_PROXY,
            coverageNote = "Audius 中文歌手部分命中但排序噪声大；FMA 中文仅“中国”少量田野录音（CC BY-NC-SA 4.0）；" +
                "新增 Internet Archive 开放许可中文/民族音乐条目（CC0 校园民歌、古筝/二胡/琵琶/笛子器乐等），" +
                "已排除 jamendo-* 镜像；仍不覆盖长青历史商业曲库，也不把器乐或翻唱包装成原版中文流行曲库",
            blockers = emptyList(),
            nextStep = "最终验收专项执行 Android 播放器与中国大陆网络；继续补充中文流行人声公开来源",
        ),
        K67TargetProgressRecord(
            targetId = "stellarwave",
            displayName = "星澜",
            historicalCandidateId = "stellarwave",
            historicalStatus = CommunityAdmissionLedger.statusOf("stellarwave"),
            providerIds = listOf("stellarwave-independent"),
            defaultEnabledProviderIds = listOf("stellarwave-independent"),
            independentSources = listOf("ccMixter 公开查询 API（https://ccmixter.org/api/query）"),
            stage = K67TargetStage.DEFAULT_ENABLED,
            verification = verifiedDesktop,
            networkEvidence = EVIDENCE_DIRECT,
            coverageNote = "ccMixter 社区逐曲 CC 许可曲目，许可复核仍以逐曲查询字段为准；中文关键词几乎为空（仅 3 条，含 1 条 CC0 人声）；不覆盖星澜历史商业曲库",
            blockers = emptyList(),
            nextStep = "最终验收专项执行 Android 播放器与中国大陆网络",
        ),
        K67TargetProgressRecord(
            targetId = "yuanli-decompiled",
            displayName = "元力菌",
            historicalCandidateId = "yuanli-decompiled",
            historicalStatus = CommunityAdmissionLedger.statusOf("yuanli-decompiled"),
            providerIds = listOf("yuanli-independent"),
            defaultEnabledProviderIds = listOf("yuanli-independent"),
            independentSources = listOf("open.audio（Funkwhale）公开 API v2（https://open.audio/api/v2）"),
            stage = K67TargetStage.DEFAULT_ENABLED,
            verification = verifiedDesktop,
            networkEvidence = EVIDENCE_DIRECT,
            coverageNote = "CC 许可社区音乐，许可复核确认逐曲 CC 字段与下载门禁不变；中文/古筝/古风关键词均为 0；不覆盖元力菌历史聚合曲库",
            blockers = emptyList(),
            nextStep = "最终验收专项执行 Android 播放器与中国大陆网络",
        ),
        K67TargetProgressRecord(
            targetId = "nianxin",
            displayName = "念心",
            historicalCandidateId = "nianxin",
            historicalStatus = CommunityAdmissionLedger.statusOf("nianxin"),
            providerIds = listOf("nianxin-scottbuckley", "nianxin-preview"),
            defaultEnabledProviderIds = listOf("nianxin-scottbuckley"),
            independentSources = listOf(
                "Scott Buckley 开放音乐库（CC BY 4.0，完整曲目）",
                "Apple iTunes Search API（30 秒官方试听，独立预览能力）",
            ),
            stage = K67TargetStage.DEFAULT_ENABLED,
            verification = verifiedDesktop,
            networkEvidence = EVIDENCE_DIRECT,
            coverageNote = "Scott Buckley 许可复核为曲目正文 CC BY 4.0，完整曲目默认启用；Apple 试听独立保留且不默认启用，不冒充完整曲目；中文流行完整曲目仍未覆盖",
            blockers = emptyList(),
            nextStep = "最终验收专项执行 Android 播放器与中国大陆网络；继续寻找中文完整曲目合法来源",
        ),
        K67TargetProgressRecord(
            targetId = "qdy",
            displayName = "全豆要",
            historicalCandidateId = "qdy",
            historicalStatus = CommunityAdmissionLedger.statusOf("qdy"),
            providerIds = listOf("qdy-opengameart"),
            defaultEnabledProviderIds = listOf("qdy-opengameart"),
            independentSources = listOf("OpenGameArt 公开作品页（https://opengameart.org，逐作品 CC 许可）"),
            stage = K67TargetStage.DEFAULT_ENABLED,
            verification = verifiedDesktop,
            networkEvidence = EVIDENCE_DIRECT,
            coverageNote = "OpenGameArt 社区游戏/器乐音频，许可复核确认逐作品 CC 链接与排除预览地址逻辑不变；不覆盖全豆要历史曲库",
            blockers = emptyList(),
            nextStep = "最终验收专项执行 Android 播放器与中国大陆网络",
        ),
        K67TargetProgressRecord(
            targetId = "yuningxi",
            displayName = "LX-玉宁熙",
            historicalCandidateId = "yuningxi",
            historicalStatus = CommunityAdmissionLedger.statusOf("yuningxi"),
            providerIds = listOf("yuningxi-incompetech"),
            defaultEnabledProviderIds = listOf("yuningxi-incompetech"),
            independentSources = listOf("Incompetech 公开曲目目录 pieces.json（https://incompetech.com，CC BY 4.0）"),
            stage = K67TargetStage.DEFAULT_ENABLED,
            verification = verifiedDesktop,
            networkEvidence = EVIDENCE_DIRECT,
            coverageNote = "Incompetech 1443 首制作音乐，本机直连验证含中国民族器乐作品（Guzheng City / Shenyang / Ripples / Nu Flute / Tea Roots / Cattails，古筝/二胡/琵琶/扬琴/笛子），" +
                "无中文人声或歌词；许可来自站点 FAQ 明示 CC BY 4.0；不覆盖玉宁熙历史曲库",
            blockers = emptyList(),
            nextStep = "最终验收专项执行 Android 播放器与中国大陆网络；继续寻找中文人声公开来源",
        ),
        K67TargetProgressRecord(
            targetId = "fish-music",
            displayName = "Fish-Music",
            historicalCandidateId = "fish-music",
            historicalStatus = CommunityAdmissionLedger.statusOf("fish-music"),
            providerIds = listOf("fish-music-openmusicarchive", "fish-music-openverse"),
            defaultEnabledProviderIds = listOf("fish-music-openmusicarchive"),
            independentSources = listOf(
                "Open Music Archive 公开检索页（https://www.openmusicarchive.org，逐条 Public Domain / CC BY-SA 4.0）",
                "Openverse 公开音频聚合 API（https://api.openverse.org，仅注册不默认启用）",
            ),
            stage = K67TargetStage.DEFAULT_ENABLED,
            verification = verifiedDesktop,
            networkEvidence = EVIDENCE_DIRECT,
            coverageNote = "Open Music Archive 为 1920 年代前后历史录音，逐条解析许可（Public Domain 或 CC BY-SA 4.0），本机直连验证通过，不含中文曲目；" +
                "Openverse 本机直连失败，经本机代理匿名检索中文关键词返回 result_count=0（此前亦遇到 HTTP 429 限流），未通过验收，只注册不默认启用，不计作独立中文曲库",
            blockers = emptyList(),
            nextStep = "最终验收专项执行 Android 播放器与中国大陆网络；取得 Openverse 合规凭据或恢复匿名配额后再评估",
        ),
        K67TargetProgressRecord(
            targetId = "tongyi",
            displayName = "统一音乐源",
            historicalCandidateId = "tongyi",
            historicalStatus = CommunityAdmissionLedger.statusOf("tongyi"),
            providerIds = listOf("tongyi-wikimedia"),
            defaultEnabledProviderIds = listOf("tongyi-wikimedia"),
            independentSources = listOf("Wikimedia Commons MediaWiki Action API（https://commons.wikimedia.org，中文传统音乐分类与音频元数据）"),
            stage = K67TargetStage.DEFAULT_ENABLED,
            verification = verifiedDesktop,
            networkEvidence = EVIDENCE_PROXY,
            coverageNote = "Category:Chinese traditional music 含 1901 年 Laufer 蜡筒翻录的中国戏曲/民乐 MP3（Public domain），" +
                "经本机代理完成搜索、pageid 重取、Range 206 与 10 秒本机解码；分类下多数文件为图片/视频，已按 audio/* MIME 过滤；" +
                "本机直连 commons.wikimedia.org / upload.wikimedia.org 仍失败，不得写成直连或中国大陆可用",
            blockers = emptyList(),
            nextStep = "最终验收专项验证中国大陆网络与 Android 播放器；继续补充更多中文音频分类并清理噪声",
        ),
        K67TargetProgressRecord(
            targetId = "molan",
            displayName = "墨澜音乐源",
            historicalCandidateId = "molan",
            historicalStatus = CommunityAdmissionLedger.statusOf("molan"),
            providerIds = emptyList(),
            defaultEnabledProviderIds = emptyList(),
            independentSources = emptyList(),
            stage = K67TargetStage.NOT_IMPLEMENTED,
            verification = emptySet(),
            networkEvidence = EVIDENCE_NONE,
            coverageNote = "目标保留，未接入",
            blockers = listOf(
                "历史脚本 STATIC_BLOCKED（39,490 处 _0x + 控制流扁平化 + 疑似截断），不得复用",
                "仓库根 MIT 不等于脚本级授权，真实请求域名不可枚举",
                "K6.7 复核的 Incompetech / Open Music Archive / Internet Archive / Wikimedia Commons / Openverse 已被其它目标占用、限流或直连不可达",
            ),
            nextStep = "等待上游发布无混淆可核对版本，或寻找新的合法独立来源",
        ),
        K67TargetProgressRecord(
            targetId = "xinghai",
            displayName = "星海音乐源",
            historicalCandidateId = "xinghai",
            historicalStatus = CommunityAdmissionLedger.statusOf("xinghai"),
            providerIds = emptyList(),
            defaultEnabledProviderIds = emptyList(),
            independentSources = emptyList(),
            stage = K67TargetStage.NOT_IMPLEMENTED,
            verification = emptySet(),
            networkEvidence = EVIDENCE_NONE,
            coverageNote = "目标保留，未接入",
            blockers = listOf(
                "无原作者发布链、完整字节与脚本级授权",
                "历史线索含卡密机制，禁止复现或接入",
                "K6.7 未找到可独立验证且不与既有 Provider 重复的公开接口",
            ),
            nextStep = "等待作者公开无卡密版本，或寻找新的合法公开接口",
        ),
        K67TargetProgressRecord(
            targetId = "suyin",
            displayName = "溯音",
            historicalCandidateId = "suyin",
            historicalStatus = CommunityAdmissionLedger.statusOf("suyin"),
            providerIds = emptyList(),
            defaultEnabledProviderIds = emptyList(),
            independentSources = emptyList(),
            stage = K67TargetStage.NOT_IMPLEMENTED,
            verification = emptySet(),
            networkEvidence = EVIDENCE_NONE,
            coverageNote = "目标保留，未接入",
            blockers = listOf(
                "历史脚本 STATIC_BLOCKED（内嵌第三方 API Key，值已脱敏），不得复制或复用",
                "无脚本级授权，缺少自有授权 Key 或可公开调用的接口",
                "K6.7 探测的公开接口需要自有凭据或不可直连",
            ),
            nextStep = "取得自有授权接口与运行时注入凭据后独立实现",
        ),
        K67TargetProgressRecord(
            targetId = "music-downloader-v6",
            displayName = "音乐下载器 V6",
            historicalCandidateId = "music-downloader-v6",
            historicalStatus = CommunityAdmissionLedger.statusOf("music-downloader-v6"),
            providerIds = emptyList(),
            defaultEnabledProviderIds = emptyList(),
            independentSources = emptyList(),
            stage = K67TargetStage.NOT_IMPLEMENTED,
            verification = emptySet(),
            networkEvidence = EVIDENCE_NONE,
            coverageNote = "目标保留，未接入",
            blockers = listOf(
                "历史脚本 STATIC_BLOCKED（59,199 处 _0x + 2 处会员绕过），不得复用或反混淆",
                "无上游来源与 LICENSE 证据",
                "K6.7 未找到可独立实现且不重复的合法接口",
            ),
            nextStep = "放弃该字节复用，继续寻找合法独立来源",
        ),
        K67TargetProgressRecord(
            targetId = "yiyin",
            displayName = "忆音",
            historicalCandidateId = "yiyin",
            historicalStatus = CommunityAdmissionLedger.statusOf("yiyin"),
            providerIds = emptyList(),
            defaultEnabledProviderIds = emptyList(),
            independentSources = emptyList(),
            stage = K67TargetStage.NOT_IMPLEMENTED,
            verification = emptySet(),
            networkEvidence = EVIDENCE_NONE,
            coverageNote = "目标保留，未接入",
            blockers = listOf(
                "历史脚本 STATIC_NEEDS_REVIEW，唯一缺口为 music.3e0.cn 域名授权",
                "域名控制者与服务端重定向未确认，仅有 musicUrl 无搜索/解析接口",
                "K6.7 未能补齐域名授权与服务端控制权证据",
            ),
            nextStep = "补齐域名授权与服务端控制权证据后再评估独立实现",
        ),
    )

    fun byTargetId(targetId: String): K67TargetProgressRecord? = records.firstOrNull { it.targetId == targetId }

    /** 当前默认启用集合对应的 K6.7 Provider（应与 DEFAULT_ENABLED_PROVIDER_IDS 中的替代源一致）。 */
    fun defaultEnabledProviderIds(): Set<String> =
        records.filter { it.stage == K67TargetStage.DEFAULT_ENABLED }
            .flatMap { it.defaultEnabledProviderIds }
            .toSet()

    /** 所有已注册 Provider（含不默认启用的试听与未通过验收来源）。 */
    fun registeredProviderIds(): Set<String> = records.flatMap { it.providerIds }.toSet()

    fun implementedTargetCount(): Int = records.count { it.stage == K67TargetStage.DEFAULT_ENABLED }

    fun registeredNotDefaultRecords(): List<K67TargetProgressRecord> =
        records.filter { it.stage == K67TargetStage.REGISTERED_NOT_DEFAULT }

    fun incompleteRecords(): List<K67TargetProgressRecord> =
        records.filter { it.stage == K67TargetStage.NOT_IMPLEMENTED }

    /** 尚未默认启用的目标（含仅注册与完全未实现）。 */
    fun pendingRecords(): List<K67TargetProgressRecord> =
        records.filter { it.stage != K67TargetStage.DEFAULT_ENABLED }
}
