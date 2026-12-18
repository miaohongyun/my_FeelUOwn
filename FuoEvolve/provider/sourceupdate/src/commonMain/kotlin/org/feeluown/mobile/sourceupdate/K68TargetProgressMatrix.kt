package org.feeluown.mobile.sourceupdate

/**
 * K6.8 13 个目标进展矩阵（代码化单一事实来源）。
 *
 * 复用 K6.7 的阶段枚举 [K67TargetStage]、证据枚举 [K67Verification] 与记录类型
 * [K67TargetProgressRecord]；本对象只定义 K6.8 的阶段快照：
 * - 忆音（yiyin）新增 yiyin-chinesepop（Internet Archive 带 CC 许可现代中文人声流行）→ DEFAULT_ENABLED；
 * - 星海（xinghai）新增 xinghai-historical（Internet Archive 78rpm 中文历史录音）→ DEFAULT_ENABLED；
 * - 默认配置升级 v5（新增上述 2 个 Provider）。
 *
 * 历史候选准入状态仍以 CommunityAdmissionLedger 为准，未因替代实现而放宽；
 * defaultEligibleIds()/defaultExecutableIds() 仍恒空。
 */
object K68TargetProgressMatrix {

    const val TARGET_COUNT = 13
    const val EVIDENCE_DIRECT = K67TargetProgressMatrix.EVIDENCE_DIRECT
    const val EVIDENCE_PROXY = K67TargetProgressMatrix.EVIDENCE_PROXY
    const val EVIDENCE_DIRECT_AND_PROXY = K67TargetProgressMatrix.EVIDENCE_DIRECT_AND_PROXY
    const val EVIDENCE_NONE = K67TargetProgressMatrix.EVIDENCE_NONE

    private val verifiedDesktop = setOf(
        K67Verification.MOCK_TESTS,
        K67Verification.REAL_SEARCH,
        K67Verification.REAL_URL_RESOLVE,
        K67Verification.REAL_AUDIO_RESPONSE,
        K67Verification.REAL_DECODE,
    )

    val records: List<K67TargetProgressRecord> = listOf(
        k67("changqing"),
        k67("stellarwave"),
        k67("yuanli-decompiled"),
        k67("nianxin"),
        k67("qdy"),
        k67("yuningxi"),
        k67("fish-music"),
        k67("tongyi"),
        K67TargetProgressRecord(
            targetId = "xinghai",
            displayName = "星海音乐源",
            historicalCandidateId = "xinghai",
            historicalStatus = CommunityAdmissionLedger.statusOf("xinghai"),
            providerIds = listOf("xinghai-historical"),
            defaultEnabledProviderIds = listOf("xinghai-historical"),
            independentSources = listOf(
                "Internet Archive 78rpm 中文历史录音馆藏（https://archive.org，逐条 licenseurl）",
            ),
            stage = K67TargetStage.DEFAULT_ENABLED,
            verification = verifiedDesktop,
            networkEvidence = EVIDENCE_PROXY,
            coverageNote = "Internet Archive 78rpm 馆藏中带许可的中文历史唱片/民族器乐/戏曲（张锐《光明行》CC BY-NC-ND 4.0、LOC 中文录音 CC0 等），" +
                "与现代中文流行曲库内容互不相同；排除 jamendo-* 镜像；本机代理取证，未写成直连或中国大陆网络；" +
                "不覆盖星海历史曲库，历史候选仍 SOURCE_NOT_FOUND",
            blockers = emptyList(),
            nextStep = "最终验收专项执行 Android 播放器与中国大陆网络；继续补充可核验的中文历史录音授权",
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
            coverageNote = "目标保留，未接入；K6.8 未找到无需自有凭据且不重复的独立公开接口",
            blockers = listOf(
                "历史脚本 STATIC_BLOCKED（内嵌第三方 API Key，值已脱敏），不得复制或复用",
                "无脚本级授权，缺少自有授权 Key 或可公开调用的接口",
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
            coverageNote = "目标保留，未接入；V6 单独调查，未因历史脚本 BLOCKED 而删除目标",
            blockers = listOf(
                "历史脚本 STATIC_BLOCKED（59,199 处 _0x + 2 处会员绕过），不得复用或反混淆",
                "无上游来源与 LICENSE 证据，K6.8 未找到可独立实现且不重复的合法接口",
            ),
            nextStep = "放弃该字节复用，继续寻找合法独立来源",
        ),
        K67TargetProgressRecord(
            targetId = "yiyin",
            displayName = "忆音",
            historicalCandidateId = "yiyin",
            historicalStatus = CommunityAdmissionLedger.statusOf("yiyin"),
            providerIds = listOf("yiyin-chinesepop"),
            defaultEnabledProviderIds = listOf("yiyin-chinesepop"),
            independentSources = listOf(
                "Internet Archive 带 CC 许可的现代中文人声流行条目（https://archive.org，subject:Mandopop/Cantopop/C-pop）",
            ),
            stage = K67TargetStage.DEFAULT_ENABLED,
            verification = verifiedDesktop,
            networkEvidence = EVIDENCE_PROXY,
            coverageNote = "Internet Archive 上带明确 CC 许可的中文流行（王菲 CC BY-NC-ND 4.0、彭羚、余忠平《余生》CC BY 4.0 等），" +
                "现代中文人声流行与 78rpm 历史录音、K6.7 民族器乐语境互不相同；本机代理取证，未写成直连或中国大陆网络；" +
                "历史忆音候选仍 STATIC_NEEDS_REVIEW，本 Provider 为独立开放曲库替代，不放宽历史准入",
            blockers = emptyList(),
            nextStep = "最终验收专项执行 Android 播放器与中国大陆网络；继续补充主流中文流行授权来源",
        ),
        k67("molan"),
    )

    /** 复用 K6.7 对应目标的记录，保证未变更目标的状态与证据完全继承。 */
    private fun k67(targetId: String): K67TargetProgressRecord =
        K67TargetProgressMatrix.byTargetId(targetId)
            ?: error("K6.7 matrix missing target: $targetId")

    fun byTargetId(targetId: String): K67TargetProgressRecord? = records.firstOrNull { it.targetId == targetId }

    /** 当前默认启用集合对应的 Provider（应与 DEFAULT_ENABLED_PROVIDER_IDS 中的替代源一致）。 */
    fun defaultEnabledProviderIds(): Set<String> =
        records.filter { it.stage == K67TargetStage.DEFAULT_ENABLED }
            .flatMap { it.defaultEnabledProviderIds }
            .toSet()

    fun registeredProviderIds(): Set<String> = records.flatMap { it.providerIds }.toSet()

    fun implementedTargetCount(): Int = records.count { it.stage == K67TargetStage.DEFAULT_ENABLED }

    fun registeredNotDefaultRecords(): List<K67TargetProgressRecord> =
        records.filter { it.stage == K67TargetStage.REGISTERED_NOT_DEFAULT }

    fun incompleteRecords(): List<K67TargetProgressRecord> =
        records.filter { it.stage == K67TargetStage.NOT_IMPLEMENTED }

    fun pendingRecords(): List<K67TargetProgressRecord> =
        records.filter { it.stage != K67TargetStage.DEFAULT_ENABLED }
}
