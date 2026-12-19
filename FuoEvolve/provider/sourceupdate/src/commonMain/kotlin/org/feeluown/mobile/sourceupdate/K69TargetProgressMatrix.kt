package org.feeluown.mobile.sourceupdate

/**
 * K6.9 13 个目标进展矩阵（代码化单一事实来源）。
 *
 * 复用 K6.7 / K6.8 的阶段、证据与记录类型，只定义 K6.9 快照：
 * - 溯音完成 `suyin-audiomusic`（Internet Archive audio_music 公有领域馆藏）；
 * - 音乐下载器 V6 完成合法路径 `music-downloader-v6-legal`（Internet Archive opensource_audio 公有领域逐曲下载）；
 * - 墨澜仍无可核实授权的独立替代来源，保留 NOT_IMPLEMENTED 和阻塞证据；
 * - K6.8 忆音/星海来源在 K6.9 增加版权链准入隔离，不等于历史脚本被放行。
 */
object K69TargetProgressMatrix {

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
        k68("changqing"),
        k68("stellarwave"),
        k68("yuanli-decompiled"),
        k68("nianxin"),
        k68("qdy"),
        k68("yuningxi"),
        k68("fish-music"),
        k68("tongyi"),
        k68("xinghai").copy(
            coverageNote = "Internet Archive 78rpm 中文历史录音馆藏；K6.9 起版权链不明或含保留权利声明的条目被隔离，不进入普通播放结果；本机代理取证，不等于大陆直连",
        ),
        K67TargetProgressRecord(
            targetId = "suyin",
            displayName = "溯音",
            historicalCandidateId = "suyin",
            historicalStatus = CommunityAdmissionLedger.statusOf("suyin"),
            providerIds = listOf("suyin-audiomusic"),
            defaultEnabledProviderIds = listOf("suyin-audiomusic"),
            independentSources = listOf(
                "Internet Archive audio_music 馆藏（https://archive.org，Public Domain Mark / CC0，独立于中文流行与 opensource_audio 馆藏）",
            ),
            stage = K67TargetStage.DEFAULT_ENABLED,
            verification = verifiedDesktop,
            networkEvidence = EVIDENCE_PROXY,
            coverageNote = "Internet Archive audio_music馆藏中的明确公有领域音频；不复制历史溯音脚本、不复用历史 Key；仅开放播放，不把播放许可推导为下载许可",
            blockers = emptyList(),
            nextStep = "最终验收专项执行 Android 播放器与中国大陆网络；继续寻找有中文内容的开放馆藏",
        ),
        K67TargetProgressRecord(
            targetId = "music-downloader-v6",
            displayName = "音乐下载器 V6",
            historicalCandidateId = "music-downloader-v6",
            historicalStatus = CommunityAdmissionLedger.statusOf("music-downloader-v6"),
            providerIds = listOf("music-downloader-v6-legal"),
            defaultEnabledProviderIds = listOf("music-downloader-v6-legal"),
            independentSources = listOf(
                "Internet Archive opensource_audio 馆藏（https://archive.org，仅 Public Domain Mark / CC0 且逐曲核实）",
            ),
            stage = K67TargetStage.DEFAULT_ENABLED,
            verification = verifiedDesktop,
            networkEvidence = EVIDENCE_PROXY,
            coverageNote = "独立实现合法下载能力：不复用历史 V6 字节，不绕过会员/付费/DRM；只对明确公有领域单曲写入逐曲下载许可，UNKNOWN 仍拒绝；下载证据保存来源、作者、许可 URL、署名、原始文件名与证据页",
            blockers = emptyList(),
            nextStep = "最终验收专项验证真实下载文件与署名展示；继续扩大有明确下载授权的开放曲库",
        ),
        k68("yiyin").copy(
            coverageNote = "Internet Archive 带许可的现代中文人声流行；K6.9 起商业录音版权链不明时隔离为 RIGHTS_UNVERIFIED，不进入普通播放结果；本机代理取证，不等于大陆直连",
        ),
        k68("molan").copy(
            blockers = listOf(
                "Freesound 官方 API 需要独立 API Key，当前无自有授权凭据；且主要是音效素材，不能冒充完整歌曲库",
                "Library of Congress JSON API 无 Key 可查询，但样本 audio 资源均带 rights_restricted=true/保留权利文本，不能作为普通播放来源",
                "Smithsonian Open Access / Openverse 匿名接口分别需要 Key 或遇到 429 / 当日搜索额度耗尽，无法在当前阶段完成真实搜索与音频验收",
                "历史脚本 STATIC_BLOCKED，不得执行、复制、反混淆或复用其域名和凭据",
            ),
            nextStep = "申请自有 Freesound / Smithsonian API Key 并核实逐曲许可；或找到不重复的授权音乐目录后再实现",
        ),
    )

    private fun k68(targetId: String): K67TargetProgressRecord =
        K68TargetProgressMatrix.byTargetId(targetId)
            ?: error("K6.8 matrix missing target: $targetId")

    fun byTargetId(targetId: String): K67TargetProgressRecord? = records.firstOrNull { it.targetId == targetId }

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
