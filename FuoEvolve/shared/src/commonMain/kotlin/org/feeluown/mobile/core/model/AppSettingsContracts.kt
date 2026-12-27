package org.feeluown.mobile

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable

@Serializable
enum class LyricFontSize(
    val label: String,
) {
    Small("小"),
    Medium("中"),
    Large("大"),
}

@Serializable
enum class ThemeMode(
    val label: String,
) {
    System("跟随系统"),
    Light("亮色"),
    Dark("暗色"),
}

@Serializable
enum class ThemeColorScheme(
    val label: String,
) {
    Dynamic("系统动态"),
    ExpressiveDefault("Expressive 默认"),
    FuoGreen("青绿"),
    OceanBlue("海蓝"),
    Violet("紫罗兰"),
    Rose("蔷薇"),
    Amber("琥珀"),
}

@Serializable
enum class ThemePaletteStyle(
    val label: String,
) {
    TonalSpot("Tonal Spot"),
    Neutral("Neutral"),
    Vibrant("Vibrant"),
    Expressive("Expressive"),
    Rainbow("Rainbow"),
    FruitSalad("FruitSalad"),
    Monochrome("Monochrome"),
    Fidelity("Fidelity"),
    Content("Content"),
}

@Serializable
enum class ThemeColorSpec(
    val label: String,
) {
    Material3_2021("Material 3 (2021)"),
    Expressive_2025("Expressive (2025)"),
}

@Serializable
enum class DesktopVideoDecodeMode(
    val label: String,
    val description: String,
) {
    HardwareCompatible("兼容模式", "默认模式，优先保证画面正常"),
    HardwareDirect("性能模式", "减少画面复制，部分设备可能不兼容"),
    Software("软件解码", "使用 CPU 解码，用于硬件解码绿屏或兼容性问题"),
}

@Serializable
data class AppSettings(
    /** K6.25-D：新装零配置直达主界面搜索，不再强制 3 页初始设置；设置页仍可手动进入新手引导。 */
    val onboardingCompleted: Boolean = true,
    val homeSection: HomeSection = HomeSection.Recommend,
    val mineSection: MineSection = MineSection.Playlists,
    val playlistFilter: PlaylistFilter = PlaylistFilter.All,
    val localMusicViewMode: LocalMusicViewMode = LocalMusicViewMode.All,
    val excludedLocalMusicDirectoryIds: Set<String> = emptySet(),
    val includedLocalMusicDirectoryIds: Set<String> = emptySet(),
    val localMusicMinDurationSeconds: Int = DEFAULT_LOCAL_MUSIC_MIN_DURATION_SECONDS,
    val searchScope: SearchScope = SearchScope.All,
    val selectedSearchProviderId: String? = null,
    val selectedSettingsProviderId: String? = null,
    val providerLoginMode: ProviderLoginMode = ProviderLoginMode.WebView,
    val providerCookieInputs: Map<String, String> = emptyMap(),
    val providerHeaderInputs: Map<String, ProviderHeaderInput> = emptyMap(),
    val enabledProviderIds: Set<String> = DEFAULT_ENABLED_PROVIDER_IDS,
    val providerOrderIds: List<String> = DEFAULT_PROVIDER_ORDER_IDS,
    val searchProviderIds: Set<String> = emptySet(),
    val recommendProviderIds: Set<String> = emptySet(),
    val exploreProviderIds: Set<String> = emptySet(),
    val mineProviderIds: Set<String> = emptySet(),
    val playbackReportingProviderIds: Set<String> = emptySet(),
    val audioCacheLimitMb: Int = DEFAULT_AUDIO_CACHE_LIMIT_MB,
    val imageCacheLimitMb: Int = DEFAULT_IMAGE_CACHE_LIMIT_MB,
    val downloadParallelism: Int = DEFAULT_DOWNLOAD_PARALLELISM,
    /** 播放/下载时自动到开放曲库寻找 FLAC 候选并执行质量筛查。 */
    val losslessEnhanceEnabled: Boolean = true,
    /** 播放当前歌曲时提前准备下一首的无损音源，避免每首都等待。 */
    val losslessPrefetchEnabled: Boolean = true,
    /** 仅在 Wi-Fi 下预取，避免移动网络消耗大量流量。 */
    val losslessPrefetchWifiOnly: Boolean = true,
    /** 首次播放时等待无损音源的最长秒数，超时先用原音源并后台继续。 */
    val losslessPlaybackWaitSeconds: Int = 10,
    /** Jamendo 开放曲库的 client_id；内置默认值，留空保存则停用该来源。 */
    val jamendoClientId: String = DEFAULT_JAMENDO_CLIENT_ID,
    /** 是否启用 Navidrome / Subsonic 自建音乐源。 */
    val subsonicEnabled: Boolean = false,
    /** Subsonic 服务地址，例如 https://demo.navidrome.org 。 */
    val subsonicServerUrl: String = "",
    val subsonicUsername: String = "",
    val subsonicPassword: String = "",
    val wifiAudioQualityPolicy: AudioQualityPolicy = DEFAULT_WIFI_AUDIO_QUALITY_POLICY,
    val cellularAudioQualityPolicy: AudioQualityPolicy = DEFAULT_CELLULAR_AUDIO_QUALITY_POLICY,
    val unavailablePlaybackPolicy: UnavailablePlaybackPolicy = DEFAULT_UNAVAILABLE_PLAYBACK_POLICY,
    val smartReplacementProviderIds: Set<String> = emptySet(),
    val smartReplacementMinScore: Double = DEFAULT_SMART_REPLACEMENT_MIN_SCORE,
    val smartReplacementSelections: Map<String, SmartReplacementSelection> = emptyMap(),
    val lyricsAssociations: Map<String, String> = emptyMap(),
    val lyricsAlignmentOffsetsMs: Map<String, Long> = emptyMap(),
    val pauseOnOtherAppPlayback: Boolean = DEFAULT_PAUSE_ON_OTHER_APP_PLAYBACK,
    val desktopVideoDecodeMode: DesktopVideoDecodeMode = DesktopVideoDecodeMode.HardwareCompatible,
    val lyricFontSize: LyricFontSize = LyricFontSize.Small,
    val statusBarLyricsEnabled: Boolean = false,
    val bydInstrumentLyricsEnabled: Boolean = false,
    val bluetoothLyricsEnabled: Boolean = false,
    val themeMode: ThemeMode = ThemeMode.System,
    val themeColorScheme: ThemeColorScheme = ThemeColorScheme.Dynamic,
    val themePaletteStyle: ThemePaletteStyle = ThemePaletteStyle.Expressive,
    val themeColorSpec: ThemeColorSpec = ThemeColorSpec.Expressive_2025,
    val dynamicCoverColorEnabled: Boolean = false,
    val waveformAnimationDisabled: Boolean = false,
    val appUpdateChannel: AppUpdateChannel = AppUpdateChannel.Stable,
    val autoCheckAppUpdates: Boolean = true,
    /** 是否允许自动检查受控音源目录并安装通过门禁的脚本更新。 */
    val sourceAutoUpdateEnabled: Boolean = DEFAULT_SOURCE_AUTO_UPDATE_ENABLED,
    /** 正常检查间隔（小时）；失败时另有 1/4/12/24 小时的退避。 */
    val sourceUpdateIntervalHours: Int = DEFAULT_SOURCE_UPDATE_INTERVAL_HOURS,
    /** 目录拉取策略。首版只有 hybrid：主地址 → 镜像 → 上次成功缓存。 */
    val sourceMirrorPolicy: String = DEFAULT_SOURCE_MIRROR_POLICY,
    /**
     * 最近一次成功加载的目录版本，仅用于设置页展示。
     * 真正的安装状态以 `sources/index.json` 为准，这里不回读做决策。
     */
    val sourceCatalogVersion: Long? = null,
    /** 已安装脚本版本快照，同样只作展示镜像，不参与安装判断。 */
    val installedScriptVersions: Map<String, String> = emptyMap(),
    /** 用户手动隔离的脚本 ID：即使目录重新批准也不会自动启用。 */
    val quarantinedScriptIds: Set<String> = emptySet(),
    val playlistPlaybackStatsVersion: Int = 0,
    val playlistPlaybackStats: Map<String, PlaylistPlaybackStat> = emptyMap(),
    /**
     * 音源默认集迁移版本：老用户升级时把本版本新增的默认音源补入 enabledProviderIds，
     * 只补一次；之后用户可自由关闭。见 migrateProviderDefaults。
     */
    val providerDefaultsMigrationVersion: Int = 0,
    /**
     * K6.24 零配置中文默认源收敛的一次性迁移版本；默认 0 代表尚未执行。
     * 目标版本见 [PROVIDER_PRESET_MIGRATION_VERSION]，迁移规则见 [migrateProviderPreset]。
     */
    val providerPresetMigrationVersion: Int = 0,
    /**
     * 用户是否显式控制过音源启用集合（K6.2.2）。
     *
     * - `false`：从未显式设置过，首次安装允许用默认集初始化；
     * - `true`：已显式设置，[enabledProviderIds] **完全以持久化值为准**，
     *   包括**空集合**（用户关掉了全部音源）。
     *
     * 引入这个标记的原因：以前用「集合是否为空」判断用户有没有配置过，
     * 导致「用户关掉全部音源」和「从未配置」在数据上无法区分，重启就把默认集塞回去。
     */
    val providerSelectionUserControlled: Boolean = false,
    /**
     * 用户**显式关闭**过的音源 id（K6.2.2）。
     *
     * 与 [enabledProviderIds] 的区别：那个是「当前启用什么」，这个是「用户明确说过不要什么」。
     * 用于阻止脚本安装、目录刷新等自动化路径把用户关掉的音源重新打开。
     */
    val userDisabledProviderIds: Set<String> = emptySet(),
    /**
     * 最近一次设置快照损坏后的恢复结果（K6.2.3）；`null` 表示没有发生过恢复。
     *
     * 持久化是为了让恢复过程可追溯：恢复成功后写回「迁移版本 + 恢复结果」，
     * 而不是静默用默认值覆盖掉用户的选择。
     */
    val settingsRecoveryOutcome: SettingsRecoveryOutcome? = null,
    /** 最近一次设置恢复使用的恢复版本（K6.2.3）；`0` 表示没有恢复记录。 */
    val settingsRecoveryVersion: Int = 0,
)

/**
 * 设置快照损坏后的恢复结果（K6.2.3）。
 *
 * 优先级：备份快照 > 旧版本存储 > 保守重置。
 * 只有前两者算「恢复成功」；[RESET_CONSERVATIVE] 表示无法恢复用户意图，
 * 此时不启用任何音源，并在界面上明确提示用户。
 */
enum class SettingsRecoveryOutcome {
    /** 从最近一次成功写入的备份快照恢复。 */
    RESTORED_FROM_BACKUP,
    /** 从旧版本存储（Android SharedPreferences / iOS NSUserDefaults）恢复。 */
    RESTORED_FROM_LEGACY,
    /** 无备份也无旧设置：按保守策略重置，未启用任何音源。 */
    RESET_CONSERVATIVE,
}

/** 设置恢复逻辑的版本号（K6.2.3 引入）。 */
const val CURRENT_SETTINGS_RECOVERY_VERSION = 1

/** 设置损坏且无法恢复用户启用意图时的提示文案（面向普通用户，不含内部术语）。 */
const val SETTINGS_RECOVERY_NOTICE_CONSERVATIVE =
    "设置文件已损坏，且没有可用的备份。为避免误用，所有音源已暂时关闭；请到设置中重新选择要使用的音源。"

/** 从备份恢复后的提示文案。 */
const val SETTINGS_RECOVERY_NOTICE_BACKUP =
    "设置文件已损坏，已从最近的备份恢复。请检查音源与播放设置是否符合预期。"

/** 从旧版本设置恢复后的提示文案。 */
const val SETTINGS_RECOVERY_NOTICE_LEGACY =
    "设置文件已损坏，已从旧版本设置恢复。请检查音源与播放设置是否符合预期。"

@Serializable
data class PlaylistPlaybackStat(
    val playCount: Long = 0,
    val lastPlayedAtMillis: Long = 0,
)

data class YtMusicOAuthFlowUiState(
    val userCode: String,
    val verificationUrl: String,
    val verificationUrlWithCode: String,
    val statusMessage: String = "请在浏览器中完成授权",
    val browserOpened: Boolean = false,
)

const val DEFAULT_AUDIO_CACHE_LIMIT_MB = 512
const val DEFAULT_IMAGE_CACHE_LIMIT_MB = 128
const val DEFAULT_DOWNLOAD_PARALLELISM = 2

/** 内置 Jamendo client_id；个人使用，留空保存可停用该来源。 */
const val DEFAULT_JAMENDO_CLIENT_ID = "5ace5988"

const val DEFAULT_SOURCE_AUTO_UPDATE_ENABLED = true
const val DEFAULT_SOURCE_UPDATE_INTERVAL_HOURS = 24
const val DEFAULT_SOURCE_MIRROR_POLICY = "hybrid"
/** 允许的检查间隔范围：小于 1 小时会触发上游限流，超过一周等于放弃更新。 */
const val MIN_SOURCE_UPDATE_INTERVAL_HOURS = 1
const val MAX_SOURCE_UPDATE_INTERVAL_HOURS = 168

/**
 * Default sources for a fresh installation. QQ Music and Bilibili complement NetEase
 * for Chinese-language discovery; YouTube Music remains opt-in because availability
 * and network reachability vary substantially by region.
 *
 * "modeb" is the personal multi-source router (Radio Paradise FLAC / Radio Browser live radios).
 * It is enabled by default so the local build can search "flac"/"电台" and play real streams
 * out of the box; on ordinary keyword searches its search() returns no tracks and makes no
 * network call, so it does not pollute normal discovery results.
 *
 * "lxscript" is deliberately absent from the default set: with an empty catalog it can only
 * return nothing, and showing an always-empty source in search would be noise. It is switched on
 * automatically the first time the controlled catalog actually installs an approved script
 * (see SourceUpdateHost).
 *
 * "jamendo" is now enabled by default (product decision 2026-11-19): the app must be useful
 * out of the box for family members without visiting Settings. Its results are clearly labelled
 * "开放曲库" in search/detail/player (see sourceLabel / TrackLicenseInfo), so open-catalog tracks
 * are never presented as the commercial original. Users can still disable it in Settings.
 *
 * "ytmusic" stays opt-in because availability and network reachability vary by region.
 */
/**
 * K6.24 零配置中文默认源收敛：新装用户只启用少而精的中文有效来源。
 *
 * - `stellarwave-aggregate`（用户可见名「在线音乐」）：承载统一中文后端池的主中文聚合源；
 * - `netease`、`qqmusic`：保留原生歌单、歌词、已登录 Cookie 时的官方高音质与免费曲直连；
 * - `bilibili`：排序靠后，仅作特殊补充。
 *
 * 原先默认启用的 `modeb`、`jamendo` 及 12 个 CC 开放目录替代源不再默认启用，
 * 但保留生产注册、默认顺序与老用户既有启用配置，用户可在来源设置里手动开启。
 * v1..v6 的分段迁移常量保持不变，老用户的既有启用集合由新的
 * [migrateProviderPreset] 一次性收敛，不被逐段迁移改写。
 */
val DEFAULT_ENABLED_PROVIDER_IDS = setOf(
    "stellarwave-aggregate", "netease", "qqmusic", "bilibili",
)
val DEFAULT_PROVIDER_ORDER_IDS = listOf(
    "stellarwave-aggregate", "netease", "qqmusic", "bilibili",
    "lxscript", "ytmusic", "modeb", "jamendo",
    "changqing-independent", "stellarwave-independent", "yuanli-independent",
    "changqing-fma", "nianxin-scottbuckley", "qdy-opengameart",
    "changqing-internetarchive", "tongyi-wikimedia",
    "yuningxi-incompetech", "fish-music-openmusicarchive",
    "yiyin-chinesepop", "xinghai-historical",
    "suyin-audiomusic", "music-downloader-v6-legal",
    "quandouya-aggregate", "publicweb-aggregate",
)

/**
 * One-time provider-defaults migration. When an upgrading user's persisted
 * providerDefaultsMigrationVersion is below [CURRENT_PROVIDER_DEFAULTS_MIGRATION_VERSION],
 * the newly-defaulted [PROVIDER_DEFAULTS_ADDED_IN_V1] ids are added to their enabled set once,
 * then the version is bumped and written back. New installs already get the full default set,
 * so they skip this. The user remains free to disable any provider afterwards.
 */
const val CURRENT_PROVIDER_DEFAULTS_MIGRATION_VERSION = 6
val PROVIDER_DEFAULTS_ADDED_IN_V1 = setOf("jamendo")

/**
 * K6.5 v2 一次性迁移新增的默认音源。
 *
 * 只包含已完成真实搜索、URL 重取与音频响应验证的独立替代 Provider；
 * 试听片段 / 未完成目标不在此列，避免把未验收能力默认塞给老用户。
 */
val PROVIDER_DEFAULTS_ADDED_IN_V2 = setOf(
    "changqing-independent", "stellarwave-independent", "yuanli-independent",
)

/**
 * K6.6 v3 一次性迁移新增的默认音源。
 *
 * - `changqing-fma`：长青目标第二独立来源（Free Music Archive）；
 * - `nianxin-scottbuckley`：念心目标完整曲目替代（Scott Buckley，CC BY 4.0）；
 * - `qdy-opengameart`：全豆要目标独立替代（OpenGameArt，逐作品 CC 许可）。
 *
 * 30 秒试听 `nianxin-preview` 仍不在此列。
 */
val PROVIDER_DEFAULTS_ADDED_IN_V3 = setOf(
    "changqing-fma", "nianxin-scottbuckley", "qdy-opengameart",
)

/**
 * K6.7 v4 一次性迁移新增的默认音源。
 *
 * - `changqing-internetarchive`：长青中文增强（Internet Archive，CC0 中国器乐/校园民歌等）；
 * - `tongyi-wikimedia`：统一音乐源替代（Wikimedia Commons，中文历史录音，逐文件 Public domain / CC）；
 * - `yuningxi-incompetech`：玉宁熙替代（Incompetech，CC BY 4.0，含中国民族器乐作品）；
 * - `fish-music-openmusicarchive`：Fish-Music 替代（Open Music Archive，逐条 Public Domain / 标准 CC 录音）。
 *
 * 四者均已完成桌面真实搜索、URL 重取、Range 206 与本机解码验证；其中 Internet Archive 与
 * Wikimedia Commons 经由本机代理（remote=127.0.0.1），不得表述为直连或中国大陆网络成功。
 * 因匿名检索中文关键词返回空结果（result_count=0，此前亦遇到 HTTP 429 限流）未通过验收的
 * `fish-music-openverse` 不在此列。
 */
val PROVIDER_DEFAULTS_ADDED_IN_V4 = setOf(
    "changqing-internetarchive", "tongyi-wikimedia",
    "yuningxi-incompetech", "fish-music-openmusicarchive",
)

/**
 * K6.8 v5 一次性迁移新增的默认音源。
 *
 * - `yiyin-chinesepop`：忆音目标替代，Internet Archive 上带 CC 许可的现代中文人声流行；
 * - `xinghai-historical`：星海目标替代，Internet Archive 78rpm 中文历史录音。
 *
 * 两者曲库内容/许可/检索语境互不相同，不是把同一曲库换名登记；均为独立 ID 与生产注册，
 * 完成桌面真实搜索、URL 重取、Range 206 与本机解码验证（本机代理 remote=127.0.0.1，
 * 未写成直连或中国大陆网络成功）。历史忆音候选仍为 STATIC_NEEDS_REVIEW、星海仍为
 * SOURCE_NOT_FOUND，本迁移不放宽任何历史准入。
 */
val PROVIDER_DEFAULTS_ADDED_IN_V5 = setOf(
    "yiyin-chinesepop", "xinghai-historical",
)

/**
 * K6.9 v6 一次性迁移新增的默认音源。
 *
 * - `suyin-audiomusic`：溯音替代，Internet Archive `audio_music` 馆藏公有领域音频；
 * - `music-downloader-v6-legal`：V6 合法下载替代，只处理逐曲核实为公有领域的音频。
 *
 * 墨澜仍无可通过授权的独立来源，保留 NOT_IMPLEMENTED，不加入空壳 ID。
 */
val PROVIDER_DEFAULTS_ADDED_IN_V6 = setOf(
    "suyin-audiomusic", "music-downloader-v6-legal",
)

/**
 * v1 迁移之前的历史默认启用集合（K6.2.3 / K6.5）。
 *
 * K6.5 后 `DEFAULT_ENABLED_PROVIDER_IDS` 已包含 v1/v2 新增源，不能再写成
 * `DEFAULT - ADDED_IN_V1`（那样会把 v2 新增源也算进历史基线）。
 * 这里固定为 v0 历史默认集，仅用于老数据推断「用户明确关闭了什么」。
 */
val LEGACY_DEFAULT_ENABLED_PROVIDER_IDS: Set<String> =
    setOf("netease", "qqmusic", "bilibili", "modeb")

/**
 * 历史版本出现过的默认启用集合（K6.2.3）。
 *
 * 依据仓库文档与常量：
 * - `{netease}`：私人改造第一阶段之前；
 * - `{netease, qqmusic, bilibili}`：第一阶段（FUOEVOLVE_PRIVATE_MUSIC_FIRST_PATCH.md）；
 * - `{netease, qqmusic, bilibili, modeb}`：v1 迁移之前（[LEGACY_DEFAULT_ENABLED_PROVIDER_IDS]）。
 *
 * 保存值恰好等于其中任一集合时，无法证明是用户手动选择还是旧代码写入的默认值，
 * 按「未显式控制」处理：允许一次性迁移补入新默认源，且不推断任何禁用项。
 */
val LEGACY_DEFAULT_ENABLED_PROVIDER_SETS: List<Set<String>> = listOf(
    setOf("netease"),
    setOf("netease", "qqmusic", "bilibili"),
    LEGACY_DEFAULT_ENABLED_PROVIDER_IDS,
    // K6.5：v1 时代默认集（v0 + jamendo），老用户升级到 v2 时允许补入 v2 新增默认源。
    LEGACY_DEFAULT_ENABLED_PROVIDER_IDS + PROVIDER_DEFAULTS_ADDED_IN_V1,
    // K6.6：v2 时代默认集（v0 + v1 + v2），老用户升级到 v3 时允许补入 v3 新增默认源。
    LEGACY_DEFAULT_ENABLED_PROVIDER_IDS + PROVIDER_DEFAULTS_ADDED_IN_V1 + PROVIDER_DEFAULTS_ADDED_IN_V2,
    // K6.7：v3 时代默认集（v0 + v1 + v2 + v3），老用户升级到 v4 时允许补入 v4 新增默认源。
    LEGACY_DEFAULT_ENABLED_PROVIDER_IDS + PROVIDER_DEFAULTS_ADDED_IN_V1 +
        PROVIDER_DEFAULTS_ADDED_IN_V2 + PROVIDER_DEFAULTS_ADDED_IN_V3,
    // K6.8：v4 时代默认集（v0 + v1 + v2 + v3 + v4），老用户升级到 v5 时允许补入 v5 新增默认源。
    LEGACY_DEFAULT_ENABLED_PROVIDER_IDS + PROVIDER_DEFAULTS_ADDED_IN_V1 +
        PROVIDER_DEFAULTS_ADDED_IN_V2 + PROVIDER_DEFAULTS_ADDED_IN_V3 + PROVIDER_DEFAULTS_ADDED_IN_V4,
    // K6.9：v5 时代默认集，老用户升级到 v6 时允许补入 v6 新增默认源。
    LEGACY_DEFAULT_ENABLED_PROVIDER_IDS + PROVIDER_DEFAULTS_ADDED_IN_V1 +
        PROVIDER_DEFAULTS_ADDED_IN_V2 + PROVIDER_DEFAULTS_ADDED_IN_V3 + PROVIDER_DEFAULTS_ADDED_IN_V4 +
        PROVIDER_DEFAULTS_ADDED_IN_V5,
)

/**
 * Adds newly-defaulted providers to an existing set, exactly once (idempotent).
 *
 * K6.2.3：
 * - [userDisabledProviderIds] 参与计算：用户明确禁用的来源不会被迁移重新启用；
 * - 结果里 `enabled` 与 `userDisabled` 必须互斥，冲突时以 `enabled` 为准（移出禁用名单）。
 */
fun migrateProviderDefaults(
    enabledProviderIds: Set<String>,
    fromVersion: Int,
    userControlled: Boolean = false,
    userDisabledProviderIds: Set<String> = emptySet(),
): MigratedProviderDefaults {
    val cleanDisabled = userDisabledProviderIds - enabledProviderIds
    if (fromVersion >= CURRENT_PROVIDER_DEFAULTS_MIGRATION_VERSION) {
        return MigratedProviderDefaults(enabledProviderIds, fromVersion, cleanDisabled)
    }
    // 用户已经显式控制过启用集合：不擅自补入新默认源（K6.2.2）。
    // 只推进版本号，避免每次启动重试。
    if (userControlled) {
        return MigratedProviderDefaults(
            enabledProviderIds = enabledProviderIds,
            migrationVersion = CURRENT_PROVIDER_DEFAULTS_MIGRATION_VERSION,
            userDisabledProviderIds = cleanDisabled,
        )
    }
    // 只补「对应版本新增默认源里用户没有明确禁用过」的那些（K6.2.3 / K6.5 / K6.6 / K6.7 / K6.8）。
    // 分段迁移：v0 补 v1..v6，v1 补 v2..v6，v2 补 v3..v6，v3 补 v4..v6，
    // v4 补 v5+v6，v5 补 v6，v6 不再补。
    var migratedEnabled = enabledProviderIds
    if (fromVersion < 1) {
        migratedEnabled = migratedEnabled + (PROVIDER_DEFAULTS_ADDED_IN_V1 - cleanDisabled)
    }
    if (fromVersion < 2) {
        migratedEnabled = migratedEnabled + (PROVIDER_DEFAULTS_ADDED_IN_V2 - cleanDisabled)
    }
    if (fromVersion < 3) {
        migratedEnabled = migratedEnabled + (PROVIDER_DEFAULTS_ADDED_IN_V3 - cleanDisabled)
    }
    if (fromVersion < 4) {
        migratedEnabled = migratedEnabled + (PROVIDER_DEFAULTS_ADDED_IN_V4 - cleanDisabled)
    }
    if (fromVersion < 5) {
        migratedEnabled = migratedEnabled + (PROVIDER_DEFAULTS_ADDED_IN_V5 - cleanDisabled)
    }
    if (fromVersion < 6) {
        migratedEnabled = migratedEnabled + (PROVIDER_DEFAULTS_ADDED_IN_V6 - cleanDisabled)
    }
    return MigratedProviderDefaults(
        enabledProviderIds = migratedEnabled,
        migrationVersion = CURRENT_PROVIDER_DEFAULTS_MIGRATION_VERSION,
        userDisabledProviderIds = cleanDisabled,
    )
}

data class MigratedProviderDefaults(
    val enabledProviderIds: Set<String>,
    val migrationVersion: Int,
    val userDisabledProviderIds: Set<String> = emptySet(),
)

/**
 * K6.24 零配置中文默认源收敛的一次性迁移目标版本。
 *
 * 与旧的 [CURRENT_PROVIDER_DEFAULTS_MIGRATION_VERSION]（v1..v6 逐段补入 CC 源）正交：
 * 本迁移只负责把老用户的启用集合收敛到以中文有效来源为主的新默认形态，且只执行一次。
 */
const val PROVIDER_PRESET_MIGRATION_VERSION = 2

/** K6.24 唯一内置中文聚合主源；显示名「在线音乐」，承载统一后端池。 */
const val PRIMARY_CHINESE_AGGREGATE_PROVIDER_ID = "stellarwave-aggregate"

/**
 * K6.24 一次性默认源收敛迁移（幂等，只执行一次）。
 *
 * - `providerSelectionUserControlled == false`（从未显式设置过）：启用集合直接更新为新默认启用集
 *   （经 [availableProviderIds] 过滤，缺省不过滤）；
 * - `providerSelectionUserControlled == true`（用户显式控制过）：
 *   - 启用集合非空：仅追加新的主中文聚合源 [PRIMARY_CHINESE_AGGREGATE_PROVIDER_ID] 一次，
 *     不强制打开用户已关闭的其他源，也不把用户关闭的聚合源加回；
 *   - 启用集合为空（用户显式全关）：保持空集，绝不回退默认集。
 *
 * 迁移完成即写入 [PROVIDER_PRESET_MIGRATION_VERSION]，再次启动不重复追加；
 * 即使迁移后用户手动关掉 `stellarwave-aggregate`，也不会在重启时被强行加回。
 */
fun migrateProviderPreset(
    enabledProviderIds: Set<String>,
    fromVersion: Int,
    userControlled: Boolean,
    userDisabledProviderIds: Set<String> = emptySet(),
    availableProviderIds: Set<String>? = null,
): MigratedProviderDefaults {
    if (fromVersion >= PROVIDER_PRESET_MIGRATION_VERSION) {
        return MigratedProviderDefaults(enabledProviderIds, fromVersion, userDisabledProviderIds - enabledProviderIds)
    }
    val available = availableProviderIds
    val nextEnabled = if (!userControlled) {
        val fresh = DEFAULT_ENABLED_PROVIDER_IDS - userDisabledProviderIds
        if (available != null) fresh intersect available else fresh
    } else if (enabledProviderIds.isEmpty()) {
        // 用户显式全关：保持空集，绝不回退默认集。
        emptySet()
    } else {
        // 只追加这一个新主中文聚合源一次；若用户明确禁用过则尊重其选择。
        val addMain = PRIMARY_CHINESE_AGGREGATE_PROVIDER_ID !in enabledProviderIds &&
            PRIMARY_CHINESE_AGGREGATE_PROVIDER_ID !in userDisabledProviderIds &&
            (available == null || PRIMARY_CHINESE_AGGREGATE_PROVIDER_ID in available)
        if (addMain) enabledProviderIds + PRIMARY_CHINESE_AGGREGATE_PROVIDER_ID else enabledProviderIds
    }
    return MigratedProviderDefaults(
        enabledProviderIds = nextEnabled,
        migrationVersion = PROVIDER_PRESET_MIGRATION_VERSION,
        userDisabledProviderIds = userDisabledProviderIds - nextEnabled,
    )
}

/** 老版本存储（SharedPreferences 等）迁移出的一组启用意图。 */
data class LegacyProviderSelection(
    val enabledProviderIds: Set<String>,
    val userControlled: Boolean,
    val userDisabledProviderIds: Set<String>,
)

/**
 * 把「老存储里读到的集合」翻译成启用意图（K6.2.2 / K6.2.3）。
 *
 * [saved] 为 `null` 表示**键根本不存在** —— 从未设置过，允许用默认集初始化。
 *
 * K6.2.3 修正：**键存在不等于用户主动调整过**。当前仓库历史里查不到旧版本 Android
 * 的写入代码，无法证明「每次保存任意设置是否会顺手写入默认集合」「首次启动是否会写默认集」，
 * 因此按保存内容做保守区分：
 *
 * | 老存储内容 | 推断 | 理由 |
 * |---|---|---|
 * | 缺键 | 未设置，走默认集 | 没有任何用户意图可保留 |
 * | 恰好等于某个历史默认集 | 未显式控制，允许迁移补新默认源 | 无法证明是用户手动选择还是旧代码写入的默认值 |
 * | 空集 | 显式控制，保持为空 | 无法区分「用户关光」与「旧代码异常写入空集」，保守不擅自重新启用 |
 * | 其它非空值 | 显式控制，保留选择 | 与历史默认不同，只可能是用户自定义 |
 *
 * 历史默认集见 [LEGACY_DEFAULT_ENABLED_PROVIDER_SETS]；
 * 推断禁用名单只使用 [LEGACY_DEFAULT_ENABLED_PROVIDER_IDS]，**不会把 jamendo 推断成用户禁用**。
 */
fun legacyProviderSelectionFrom(saved: Set<String>?): LegacyProviderSelection {
    if (saved == null) {
        return LegacyProviderSelection(
            enabledProviderIds = DEFAULT_ENABLED_PROVIDER_IDS,
            userControlled = false,
            userDisabledProviderIds = emptySet(),
        )
    }
    val normalized = saved.filter { it.isNotBlank() }.toSet()
    if (normalized == DEFAULT_ENABLED_PROVIDER_IDS || normalized in LEGACY_DEFAULT_ENABLED_PROVIDER_SETS) {
        // 与某个历史默认集完全一致：不认定用户显式操作过，也不推断任何禁用项。
        return LegacyProviderSelection(
            enabledProviderIds = normalized,
            userControlled = false,
            userDisabledProviderIds = emptySet(),
        )
    }
    if (normalized.isEmpty()) {
        // 保守：保持为空，并把历史默认源记为「用户明确不要」，阻止自动启用路径重新打开。
        return LegacyProviderSelection(
            enabledProviderIds = emptySet(),
            userControlled = true,
            userDisabledProviderIds = LEGACY_DEFAULT_ENABLED_PROVIDER_IDS,
        )
    }
    return LegacyProviderSelection(
        enabledProviderIds = normalized,
        userControlled = true,
        // 只把历史默认集里缺失的记为明确关闭；不推断 jamendo（v1 才加入默认）。
        userDisabledProviderIds = LEGACY_DEFAULT_ENABLED_PROVIDER_IDS - normalized,
    )
}

/**
 * 同一音源不能既「当前启用」又「用户明确禁止自动启用」（K6.2.3）。
 *
 * 冲突时以 [AppSettings.enabledProviderIds] 为准，把冲突项从禁用名单移除。
 * 这样从旧版本迁移、恢复备份、或手工编辑过的快照都不会留下自相矛盾的状态。
 */
fun sanitizeProviderSelection(settings: AppSettings): AppSettings {
    val conflicting = settings.enabledProviderIds.intersect(settings.userDisabledProviderIds)
    if (conflicting.isEmpty()) return settings
    return settings.copy(userDisabledProviderIds = settings.userDisabledProviderIds - conflicting)
}

/**
 * 某个音源是否被用户明确关闭（K6.2.3）。
 *
 * 两种等价情况：
 * 1. 它在「明确不要」名单里；
 * 2. 用户显式关闭了全部音源（`userControlled && enabled 为空`）——此时任何未启用的音源都算被关闭。
 *
 * 自动化路径（分享链接、脚本安装）必须尊重这个判定，不能静默永久启用。
 */
fun AppSettings.isProviderDisabledByUser(providerId: String): Boolean =
    providerId !in enabledProviderIds && (
        providerId in userDisabledProviderIds ||
            (providerSelectionUserControlled && enabledProviderIds.isEmpty())
        )

/**
 * 快照损坏且无备份、无旧设置可恢复时的保守设置（K6.2.3）。
 *
 * 不猜测用户意图：
 * - 不启用任何音源（`enabled` 为空且标记为用户控制，避免归一化回退默认集）；
 * - 所有默认音源记入「用户明确关闭」名单，阻止自动化路径重新打开；
 * - 关闭音源目录自动更新，恢复失败时不自动执行社区脚本；
 * - 记录恢复结果与版本，供界面提示与审计。
 */
fun conservativeRecoverySettings(): AppSettings = AppSettings().copy(
    enabledProviderIds = emptySet(),
    providerSelectionUserControlled = true,
    userDisabledProviderIds = DEFAULT_ENABLED_PROVIDER_IDS,
    providerDefaultsMigrationVersion = CURRENT_PROVIDER_DEFAULTS_MIGRATION_VERSION,
    providerPresetMigrationVersion = PROVIDER_PRESET_MIGRATION_VERSION,
    sourceAutoUpdateEnabled = false,
    settingsRecoveryOutcome = SettingsRecoveryOutcome.RESET_CONSERVATIVE,
    settingsRecoveryVersion = CURRENT_SETTINGS_RECOVERY_VERSION,
)

data class SettingsState(
    val isLoaded: Boolean = false,
    val settings: AppSettings = AppSettings(),
    val errorMessage: String? = null,
    /**
     * 设置恢复提示（K6.2.3）。
     *
     * 仅在本次启动发生过损坏恢复时非空：用于明确告知用户设置恢复状态，
     * 避免「损坏后静默重置」让用户以为自己的音源开关无故变化。
     */
    val recoveryNotice: String? = null,
)

interface AppSettingsRepository {
    val state: StateFlow<SettingsState>
    suspend fun awaitSettings(): AppSettings
    suspend fun update(transform: (AppSettings) -> AppSettings)
    suspend fun updateThemePaletteStyle(value: ThemePaletteStyle) {
        update { settings -> settings.copy(themePaletteStyle = value) }
    }
    suspend fun updateThemeColorSpec(value: ThemeColorSpec) {
        update { settings -> settings.copy(themeColorSpec = value) }
    }
}

class InMemoryAppSettingsRepository(
    initialSettings: AppSettings = AppSettings(),
) : AppSettingsRepository {
    private val mutableState = MutableStateFlow(SettingsState(isLoaded = true, settings = initialSettings))
    override val state: StateFlow<SettingsState> = mutableState

    override suspend fun awaitSettings(): AppSettings = mutableState.value.settings

    override suspend fun update(transform: (AppSettings) -> AppSettings) {
        val current = mutableState.value.settings
        val transformed = transform(current)
        mutableState.value = SettingsState(
            isLoaded = true,
            settings = transformed.copy(
                themePaletteStyle = current.themePaletteStyle,
                themeColorSpec = current.themeColorSpec,
            ),
        )
    }

    override suspend fun updateThemePaletteStyle(value: ThemePaletteStyle) {
        val current = mutableState.value.settings
        mutableState.value = SettingsState(
            isLoaded = true,
            settings = current.copy(themePaletteStyle = value),
        )
    }

    override suspend fun updateThemeColorSpec(value: ThemeColorSpec) {
        val current = mutableState.value.settings
        mutableState.value = SettingsState(
            isLoaded = true,
            settings = current.copy(themeColorSpec = value),
        )
    }
}
