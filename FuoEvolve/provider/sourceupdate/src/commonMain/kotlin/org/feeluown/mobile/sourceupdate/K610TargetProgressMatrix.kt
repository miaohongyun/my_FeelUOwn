package org.feeluown.mobile.sourceupdate

/**
 * K6.10 13 个目标进展矩阵（代码化单一事实来源）。
 *
 * 复用 K6.7 枚举与记录类型，只定义 K6.10 阶段快照：
 * - 忆音 / 星海在 K6.10 权利准入规则下真实可播放为 0，标为 [K67TargetStage.PARTIAL]，
 *   不再计为完整目标，也不进入新安装默认启用集合；Provider 与默认顺序仍保留，
 *   老用户已启用的配置不被改写，默认搜索中降权（见 AppSettings.searchProviderIdsForFeature）；
 * - IA 权利模型把 CC0 / PDM / CC BY 与依据来源分开，PDM 不再等于下载许可；
 * - 墨澜仍无合格独立来源与本项目凭据，保持 NOT_IMPLEMENTED；
 * - 溯音 / V6 在 K6.10 找到通过自发布核实的逐曲内容，V6 完成真实下载落盘闭环。
 *
 * 所有网络证据均为本机直连或本机代理（remote=127.0.0.1），不声称 Android 播放器或中国大陆网络验收。
 */
object K610TargetProgressMatrix {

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

    /** PARTIAL 目标只有搜索与元数据/权利隔离证据，没有真实可播放音频。 */
    private val partialEvidence = setOf(
        K67Verification.MOCK_TESTS,
        K67Verification.REAL_SEARCH,
    )

    val records: List<K67TargetProgressRecord> = listOf(
        k69("changqing").copy(
            coverageNote = "Audius / FMA 仍为独立可播放来源；K6.10 新权利规则下 IA 中文条目 lpmr-liu-fang（PDM 1.0）" +
                "因作品与录音两层依据均未核验而隔离，不进入普通播放结果；未把器乐或翻唱包装成商业中文流行原版",
        ),
        k69("stellarwave"),
        k69("yuanli-decompiled"),
        k69("nianxin"),
        k69("qdy"),
        k69("yuningxi"),
        k69("fish-music"),
        k69("tongyi"),
        k69("xinghai").copy(
            stage = K67TargetStage.PARTIAL,
            defaultEnabledProviderIds = emptyList(),
            verification = partialEvidence,
            coverageNote = "Internet Archive 78rpm 中文历史录音：真实搜索命中 9 条，复核 11 条元数据（含《光明行》53196-2 与 4 条 LOC jukebox）" +
                "全部被权利隔离——78rpm 馆藏不等于公有领域，LOC 条目仅录音制品 PD 依据、底层作品未核验；" +
                "保留历史音乐搜索能力，但不把任何条目标成已核实开放作品；真实可播放 0，本机代理取证",
            blockers = listOf(
                "78rpm 馆藏标签与 CC BY-NC-ND 保留权利条款不足以证明底层作品与录音制品均可开放播放",
                "《光明行》53196-2 为 CC BY-NC-ND 4.0 且底层作品未单独核验，按 RIGHTS_UNVERIFIED / 隔离处理",
                "LOC 4 条 jukebox 录音仅有录音制品公有领域依据（RECORDING_PD_WORK_UNVERIFIED），作品权未核验",
            ),
            nextStep = "补齐底层作品版权依据与作者/权利人授权链；核实前维持 PARTIAL 与默认搜索降权",
        ),
        k69("suyin").copy(
            coverageNote = "Internet Archive audio_music：K6.10 按 CC0 / 自发布依据逐曲核验，真实选中作者自发布 CC 条目并" +
                "通过 Range 206 与本机解码；仅开放播放，不把播放许可推导为下载许可；本机代理取证",
        ),
        k69("music-downloader-v6").copy(
            coverageNote = "Internet Archive opensource_audio：K6.10 逐曲核验 CC0 / CC BY 依据与署名条件，统一 evaluateDownloadPermission()，" +
                "真实下载落盘并校验 SHA-256 / MIME / 扩展名 / 长度 / 可解码；UNKNOWN 一律拒绝；本机代理取证",
        ),
        k69("yiyin").copy(
            stage = K67TargetStage.PARTIAL,
            defaultEnabledProviderIds = emptyList(),
            verification = partialEvidence,
            coverageNote = "Internet Archive 现代中文人声流行：真实搜索命中《余生》条目，4 个文件全部因上传者≠creator、" +
                "无作者本人发布或明确授权链而隔离为 RIGHTS_UNVERIFIED；17 条中文真实查询可播放 0；" +
                "不把搜索命中、历史录音或器乐冒充现代中文流行；本机代理取证",
            blockers = listOf(
                "YuZhongping-YuSheng-2026 仅有 CC BY 4.0 上游许可元数据，上传者 pingko2013@gmail.com 与 creator 余忠平不一致",
                "没有作者本人发布页或明确授权链，按 RIGHTS_UNVERIFIED 隔离，真实可播放 0",
                "周杰伦 / 王菲 / 彭羚 / 张学友等商业作品无开放授权来源，真实搜索明确无结果",
            ),
            nextStep = "寻找创作者本人发布或可核验授权的中文流行曲目；核实前维持 PARTIAL 与默认搜索降权",
        ),
        k69("molan").copy(
            blockers = listOf(
                "Freesound 官方 API 返回 401，本项目无自有授权凭据，且主要是音效素材，不能冒充完整歌曲库",
                "Smithsonian Open Access API 返回 403 API_KEY_MISSING，本项目无自有 Key",
                "Library of Congress JSON API 经代理出现 429 / Cloudflare 挑战页，无法稳定复现真实搜索与音频验收；" +
                    "此前单条样本虽可访问，但不足以作为稳定独立 Provider 验收",
                "Musopen / Pixabay 返回 403，Chosic / Openverse / ccMixter / Commons 中文流行条目为空或仅为音效/发音素材",
                "历史脚本 STATIC_BLOCKED，不得执行、复制、反混淆或复用其域名和凭据",
            ),
            nextStep = "申请本项目自有 Freesound / Smithsonian API Key 并核实逐曲许可；或找到不重复的授权音乐目录后再实现",
        ),
    )

    private fun k69(targetId: String): K67TargetProgressRecord =
        K69TargetProgressMatrix.byTargetId(targetId)
            ?: error("K6.9 matrix missing target: $targetId")

    fun byTargetId(targetId: String): K67TargetProgressRecord? = records.firstOrNull { it.targetId == targetId }

    /** 真实可播放已验证、可进入新安装默认启用集合的 Provider。 */
    fun defaultEnabledProviderIds(): Set<String> =
        records.filter { it.stage == K67TargetStage.DEFAULT_ENABLED }
            .flatMap { it.defaultEnabledProviderIds }
            .toSet()

    fun registeredProviderIds(): Set<String> = records.flatMap { it.providerIds }.toSet()

    fun implementedTargetCount(): Int = records.count { it.stage == K67TargetStage.DEFAULT_ENABLED }

    fun partialRecords(): List<K67TargetProgressRecord> =
        records.filter { it.stage == K67TargetStage.PARTIAL }

    fun registeredNotDefaultRecords(): List<K67TargetProgressRecord> =
        records.filter { it.stage == K67TargetStage.REGISTERED_NOT_DEFAULT }

    fun incompleteRecords(): List<K67TargetProgressRecord> =
        records.filter { it.stage == K67TargetStage.NOT_IMPLEMENTED }

    /** 尚未完整实现的目标（PARTIAL / 仅注册 / 未实现）。 */
    fun pendingRecords(): List<K67TargetProgressRecord> =
        records.filter { it.stage != K67TargetStage.DEFAULT_ENABLED }
}
