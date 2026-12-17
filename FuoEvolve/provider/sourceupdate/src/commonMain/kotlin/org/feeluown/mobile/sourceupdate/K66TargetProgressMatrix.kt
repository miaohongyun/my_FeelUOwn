package org.feeluown.mobile.sourceupdate

/** K6.6：13 个目标在持续接入阶段的状态。 */
enum class K66TargetStage {
    /** 已有完整曲目 Provider，通过真实搜索 / 重取 / 音频响应 / 本机解码，并进入默认启用集合。 */
    DEFAULT_ENABLED,

    /** 只有试听片段等部分能力，不默认启用。 */
    PARTIAL_PREVIEW_ONLY,

    /** 保留目标，尚无真实独立 Provider；不创建空壳，不默认启用。 */
    NOT_IMPLEMENTED,
}

/** K6.6：分层验证证据；设备与大陆网络必须单独确认。 */
enum class K66Verification {
    MOCK_TESTS,
    REAL_SEARCH,
    REAL_URL_RESOLVE,
    REAL_AUDIO_RESPONSE,
    REAL_DECODE,
    ANDROID_PLAYER,
    MAINLAND_NETWORK,
}

/**
 * K6.6 一个目标的最新进展记录。
 *
 * 同一目标可以拥有多个独立 Provider（例如长青由 Audius + FMA 聚合，念心由完整曲目
 * Provider + 独立试听 Provider 组成），但每个 Provider 必须使用彼此不同的真实来源，
 * 并在结果中保留实际来源身份。
 */
data class K66TargetProgressRecord(
    val targetId: String,
    val displayName: String,
    val historicalCandidateId: String,
    val historicalStatus: AdmissionStatus,
    val providerIds: List<String>,
    /** 进入默认启用集合的 Provider；试听等部分能力 Provider 只注册不列入这里。 */
    val defaultEnabledProviderIds: List<String>,
    val independentSources: List<String>,
    val stage: K66TargetStage,
    val verification: Set<K66Verification>,
    val coverageNote: String,
    val blockers: List<String>,
    val nextStep: String,
)

/**
 * K6.6 13 个目标进展矩阵（代码化单一事实来源）。
 *
 * 与 K6.5 的 `K65CommunityTargetMatrix` 区分：K6.5 是阶段快照，K6.6 记录持续接入后的最新状态。
 * 历史候选准入状态仍以 `CommunityAdmissionLedger` 为准，未因替代实现而放宽。
 */
object K66TargetProgressMatrix {

    const val TARGET_COUNT = 13

    private val verified = setOf(
        K66Verification.MOCK_TESTS,
        K66Verification.REAL_SEARCH,
        K66Verification.REAL_URL_RESOLVE,
        K66Verification.REAL_AUDIO_RESPONSE,
        K66Verification.REAL_DECODE,
    )

    val records: List<K66TargetProgressRecord> = listOf(
        K66TargetProgressRecord(
            targetId = "changqing",
            displayName = "长青",
            historicalCandidateId = "changqing",
            historicalStatus = CommunityAdmissionLedger.statusOf("changqing"),
            providerIds = listOf("changqing-independent", "changqing-fma"),
            defaultEnabledProviderIds = listOf("changqing-independent", "changqing-fma"),
            independentSources = listOf(
                "Audius 公开 API v1（https://api.audius.co/v1）",
                "Free Music Archive 公开页面（https://freemusicarchive.org）",
            ),
            stage = K66TargetStage.DEFAULT_ENABLED,
            verification = verified,
            coverageNote = "两个独立开放曲库聚合；Audius 支持部分中文歌手检索，FMA 以英文/器乐为主；不覆盖长青历史商业曲库",
            blockers = emptyList(),
            nextStep = "完成 Android 播放器 / 中国大陆 Wi-Fi 与移动数据播放验收",
        ),
        K66TargetProgressRecord(
            targetId = "stellarwave",
            displayName = "星澜",
            historicalCandidateId = "stellarwave",
            historicalStatus = CommunityAdmissionLedger.statusOf("stellarwave"),
            providerIds = listOf("stellarwave-independent"),
            defaultEnabledProviderIds = listOf("stellarwave-independent"),
            independentSources = listOf("ccMixter 公开查询 API（https://ccmixter.org/api/query）"),
            stage = K66TargetStage.DEFAULT_ENABLED,
            verification = verified,
            coverageNote = "ccMixter 社区逐曲 CC 许可曲目；不覆盖星澜历史商业曲库；中文关键词返回空",
            blockers = emptyList(),
            nextStep = "完成 Android 播放器 / 中国大陆网络播放验收",
        ),
        K66TargetProgressRecord(
            targetId = "yuanli-decompiled",
            displayName = "元力菌",
            historicalCandidateId = "yuanli-decompiled",
            historicalStatus = CommunityAdmissionLedger.statusOf("yuanli-decompiled"),
            providerIds = listOf("yuanli-independent"),
            defaultEnabledProviderIds = listOf("yuanli-independent"),
            independentSources = listOf("open.audio（Funkwhale）公开 API v2（https://open.audio/api/v2）"),
            stage = K66TargetStage.DEFAULT_ENABLED,
            verification = verified,
            coverageNote = "CC 许可社区音乐；不覆盖元力菌历史聚合曲库；中文关键词返回空",
            blockers = emptyList(),
            nextStep = "完成 Android 播放器 / 中国大陆网络播放验收",
        ),
        K66TargetProgressRecord(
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
            stage = K66TargetStage.DEFAULT_ENABLED,
            verification = verified,
            coverageNote = "Scott Buckley 提供完整曲目并默认启用；Apple 试听仍独立保留且不默认启用，不冒充完整曲目",
            blockers = emptyList(),
            nextStep = "完成 Android 播放器 / 中国大陆网络播放验收；继续寻找覆盖中文流行曲的合法完整来源",
        ),
        K66TargetProgressRecord(
            targetId = "qdy",
            displayName = "全豆要",
            historicalCandidateId = "qdy",
            historicalStatus = CommunityAdmissionLedger.statusOf("qdy"),
            providerIds = listOf("qdy-opengameart"),
            defaultEnabledProviderIds = listOf("qdy-opengameart"),
            independentSources = listOf("OpenGameArt 公开作品页（https://opengameart.org，逐作品 CC 许可）"),
            stage = K66TargetStage.DEFAULT_ENABLED,
            verification = verified,
            coverageNote = "OpenGameArt 社区游戏/器乐音频，逐作品 CC0/CC-BY 等许可；不覆盖全豆要历史曲库",
            blockers = emptyList(),
            nextStep = "完成 Android 播放器 / 中国大陆网络播放验收",
        ),
        K66TargetProgressRecord(
            targetId = "yuningxi",
            displayName = "LX-玉宁熙",
            historicalCandidateId = "yuningxi",
            historicalStatus = CommunityAdmissionLedger.statusOf("yuningxi"),
            providerIds = emptyList(),
            defaultEnabledProviderIds = emptyList(),
            independentSources = emptyList(),
            stage = K66TargetStage.NOT_IMPLEMENTED,
            verification = emptySet(),
            coverageNote = "目标保留，未接入；不使用历史混淆脚本",
            blockers = listOf(
                "历史脚本 STATIC_BLOCKED（字符串表 + 控制流扁平化混淆），不得反混淆复用",
                "Gitee 上游访问被拒绝，无法核对原作者、版本与脚本级授权",
                "K6.6 已探测公开开放曲库，未找到与既有来源互不重复且可独立验证的公开接口",
            ),
            nextStep = "取得可访问的未混淆版本与明确授权，或寻找新的合法公开接口",
        ),
        K66TargetProgressRecord(
            targetId = "molan",
            displayName = "墨澜音乐源",
            historicalCandidateId = "molan",
            historicalStatus = CommunityAdmissionLedger.statusOf("molan"),
            providerIds = emptyList(),
            defaultEnabledProviderIds = emptyList(),
            independentSources = emptyList(),
            stage = K66TargetStage.NOT_IMPLEMENTED,
            verification = emptySet(),
            coverageNote = "目标保留，未接入",
            blockers = listOf(
                "历史脚本 STATIC_BLOCKED（39,490 处 _0x + 控制流扁平化 + 疑似截断），不得复用",
                "仓库根 MIT 不等于脚本级授权，真实请求域名不可枚举",
                "K6.6 探测的可独立实现来源已被其它目标占用或不可直连",
            ),
            nextStep = "等待上游发布无混淆可核对版本，或寻找新的合法独立来源",
        ),
        K66TargetProgressRecord(
            targetId = "xinghai",
            displayName = "星海音乐源",
            historicalCandidateId = "xinghai",
            historicalStatus = CommunityAdmissionLedger.statusOf("xinghai"),
            providerIds = emptyList(),
            defaultEnabledProviderIds = emptyList(),
            independentSources = emptyList(),
            stage = K66TargetStage.NOT_IMPLEMENTED,
            verification = emptySet(),
            coverageNote = "目标保留，未接入",
            blockers = listOf(
                "无原作者发布链、完整字节与脚本级授权",
                "历史线索含卡密机制，禁止复现或接入",
                "K6.6 未找到可独立验证且不与既有 Provider 重复的公开接口",
            ),
            nextStep = "等待作者公开无卡密版本，或寻找新的合法公开接口",
        ),
        K66TargetProgressRecord(
            targetId = "suyin",
            displayName = "溯音",
            historicalCandidateId = "suyin",
            historicalStatus = CommunityAdmissionLedger.statusOf("suyin"),
            providerIds = emptyList(),
            defaultEnabledProviderIds = emptyList(),
            independentSources = emptyList(),
            stage = K66TargetStage.NOT_IMPLEMENTED,
            verification = emptySet(),
            coverageNote = "目标保留，未接入",
            blockers = listOf(
                "历史脚本 STATIC_BLOCKED（内嵌第三方 API Key，值已脱敏），不得复制或复用",
                "无脚本级授权，缺少自有授权 Key 或可公开调用的接口",
                "K6.6 探测的公开接口需要自有凭据或不可直连",
            ),
            nextStep = "取得自有授权接口与运行时注入凭据后独立实现",
        ),
        K66TargetProgressRecord(
            targetId = "music-downloader-v6",
            displayName = "音乐下载器 V6",
            historicalCandidateId = "music-downloader-v6",
            historicalStatus = CommunityAdmissionLedger.statusOf("music-downloader-v6"),
            providerIds = emptyList(),
            defaultEnabledProviderIds = emptyList(),
            independentSources = emptyList(),
            stage = K66TargetStage.NOT_IMPLEMENTED,
            verification = emptySet(),
            coverageNote = "目标保留，未接入",
            blockers = listOf(
                "历史脚本 STATIC_BLOCKED（59,199 处 _0x + 2 处会员绕过），不得复用或反混淆",
                "无上游来源与 LICENSE 证据",
                "K6.6 未找到可独立实现且不重复的合法接口",
            ),
            nextStep = "放弃该字节复用，继续寻找合法独立来源",
        ),
        K66TargetProgressRecord(
            targetId = "yiyin",
            displayName = "忆音",
            historicalCandidateId = "yiyin",
            historicalStatus = CommunityAdmissionLedger.statusOf("yiyin"),
            providerIds = emptyList(),
            defaultEnabledProviderIds = emptyList(),
            independentSources = emptyList(),
            stage = K66TargetStage.NOT_IMPLEMENTED,
            verification = emptySet(),
            coverageNote = "目标保留，未接入",
            blockers = listOf(
                "历史脚本 STATIC_NEEDS_REVIEW，唯一缺口为 music.3e0.cn 域名授权",
                "域名控制者与服务端重定向未确认，仅有 musicUrl 无搜索/解析接口",
                "K6.6 未能补齐域名授权与服务端控制权证据",
            ),
            nextStep = "补齐域名授权与服务端控制权证据后再评估独立实现",
        ),
        K66TargetProgressRecord(
            targetId = "tongyi",
            displayName = "统一音乐源",
            historicalCandidateId = "tongyi",
            historicalStatus = CommunityAdmissionLedger.statusOf("tongyi"),
            providerIds = emptyList(),
            defaultEnabledProviderIds = emptyList(),
            independentSources = emptyList(),
            stage = K66TargetStage.NOT_IMPLEMENTED,
            verification = emptySet(),
            coverageNote = "目标保留，未接入",
            blockers = listOf(
                "未找到可验证的原作者、版本记录与脚本字节",
                "无可独立使用的公开 API 或授权接口",
                "K6.6 未找到新的合法独立来源",
            ),
            nextStep = "先补齐可核验来源，或寻找新的合法公开接口",
        ),
        K66TargetProgressRecord(
            targetId = "fish-music",
            displayName = "Fish-Music",
            historicalCandidateId = "fish-music",
            historicalStatus = CommunityAdmissionLedger.statusOf("fish-music"),
            providerIds = emptyList(),
            defaultEnabledProviderIds = emptyList(),
            independentSources = emptyList(),
            stage = K66TargetStage.NOT_IMPLEMENTED,
            verification = emptySet(),
            coverageNote = "目标保留，未接入",
            blockers = listOf(
                "历史脚本 STATIC_BLOCKED（47,587 处 _0x），无未混淆授权版本",
                "@homepage 指向客户端仓库而非音源作者仓库",
                "K6.6 未找到可独立验证且不与既有 Provider 重复的公开接口",
            ),
            nextStep = "等待上游未混淆版本或明确授权，或寻找新的合法公开接口",
        ),
    )

    fun byTargetId(targetId: String): K66TargetProgressRecord? = records.firstOrNull { it.targetId == targetId }

    /** 当前默认启用集合对应的 K6.6 Provider（应与 DEFAULT_ENABLED_PROVIDER_IDS 中的替代源一致）。 */
    fun defaultEnabledProviderIds(): Set<String> =
        records.filter { it.stage == K66TargetStage.DEFAULT_ENABLED }
            .flatMap { it.defaultEnabledProviderIds }
            .toSet()

    /** 所有已注册 Provider（含不默认启用的 30 秒试听）。 */
    fun registeredProviderIds(): Set<String> = records.flatMap { it.providerIds }.toSet()

    fun implementedTargetCount(): Int = records.count { it.stage == K66TargetStage.DEFAULT_ENABLED }

    fun incompleteRecords(): List<K66TargetProgressRecord> =
        records.filter { it.stage == K66TargetStage.NOT_IMPLEMENTED }
}
