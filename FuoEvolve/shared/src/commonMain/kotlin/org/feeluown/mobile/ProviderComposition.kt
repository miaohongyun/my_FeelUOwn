package org.feeluown.mobile

import org.feeluown.mobile.provider.bilibili.BilibiliProviderFactory
import org.feeluown.mobile.provider.changqing.ChangqingIndependentProviderFactory
import org.feeluown.mobile.provider.community.ChangqingFmaProviderFactory
import org.feeluown.mobile.provider.community.ChangqingInternetArchiveProviderFactory
import org.feeluown.mobile.provider.community.FishMusicOpenMusicArchiveProviderFactory
import org.feeluown.mobile.provider.community.FishMusicOpenverseProviderFactory
import org.feeluown.mobile.provider.community.SuyinAudioMusicProviderFactory
import org.feeluown.mobile.provider.community.V6LegalDownloadProviderFactory
import org.feeluown.mobile.provider.community.NianxinFullProviderFactory
import org.feeluown.mobile.provider.community.NianxinPreviewProviderFactory
import org.feeluown.mobile.provider.community.QdyOpenGameArtProviderFactory
import org.feeluown.mobile.provider.community.TongyiWikimediaProviderFactory
import org.feeluown.mobile.provider.community.XinghaiHistoricalProviderFactory
import org.feeluown.mobile.provider.community.YiyinChinesePopProviderFactory
import org.feeluown.mobile.provider.community.YuningxiIncompetechProviderFactory
import org.feeluown.mobile.provider.community.StellarwaveIndependentProviderFactory
import org.feeluown.mobile.provider.community.YuanliIndependentProviderFactory
import org.feeluown.mobile.provider.core.KotlinMusicProvider
import org.feeluown.mobile.provider.core.KotlinProviderFactory
import org.feeluown.mobile.provider.core.ProviderCredentialStore
import org.feeluown.mobile.provider.core.ProviderRuntimeDependencies
import org.feeluown.mobile.provider.core.network.ProviderHttpClient
import org.feeluown.mobile.provider.jamendo.JamendoProviderFactory
import org.feeluown.mobile.provider.musicfree.AudiomackProviderFactory
import org.feeluown.mobile.provider.lx.EmptyLxInstalledScriptSource
import org.feeluown.mobile.provider.lx.LxInstalledScriptSource
import org.feeluown.mobile.provider.lx.LxScriptProviderFactory
import org.feeluown.mobile.provider.modeb.ModeBProviderFactory
import org.feeluown.mobile.provider.netease.NeteaseProviderFactory
import org.feeluown.mobile.provider.qqmusic.QQMusicProviderFactory
import org.feeluown.mobile.provider.publicweb.PublicWebProviderFactory
import org.feeluown.mobile.provider.quandouya.QuandouyaProviderFactory
import org.feeluown.mobile.provider.stellarwave.StellarWaveProviderFactory
import org.feeluown.mobile.provider.ytmusic.YtMusicProviderFactory

/**
 * 目录驱动的音源依赖。
 *
 * 两个字段都不给默认实现"假装能用"的值：
 * - 没有脚本仓库时 LX Provider 只是空壳（搜索为空、解析返回 null），不会报错；
 * - 没有 Jamendo client_id 时该 Provider 静默返回空，不伪造结果。
 */
class DynamicProviderDependencies(
    val scriptSource: LxInstalledScriptSource = EmptyLxInstalledScriptSource,
    val jamendoClientId: () -> String? = { null },
)

/** Single compile-time composition point that knows concrete provider plugins. */
internal object ProviderComposition {

    /**
     * 顺序即优先级（设计文档 9）：原生 Provider → 已审核 LX 脚本 → 开放曲库。
     * 搜索结果按 provider 顺序合并，因此这个列表同时决定了"先给谁的结果"。
     */
    private val staticFactories: List<KotlinProviderFactory> = listOf(
        NeteaseProviderFactory,
        QQMusicProviderFactory,
        BilibiliProviderFactory,
        YtMusicProviderFactory,
        ModeBProviderFactory,
        // J2 单一试点：Audiomack 社区来源。故意置于末尾且不在 DEFAULT_ENABLED_PROVIDER_IDS，
        // 不抢占既有来源优先级、不默认启用；用户显式开启后才进入搜索。
        AudiomackProviderFactory,
    )

    fun providerInfos(dynamic: DynamicProviderDependencies = DynamicProviderDependencies()): List<ProviderInfo> =
        factories(dynamic).map { it.info }

    fun createProviderFactories(
        http: ProviderHttpClient,
        credentials: ProviderCredentialStore,
        dynamic: DynamicProviderDependencies = DynamicProviderDependencies(),
    ): Map<String, () -> KotlinMusicProvider> {
        val dependencies = ProviderRuntimeDependencies(http = http, credentials = credentials)
        return factories(dynamic).associate { factory ->
            factory.providerId to { factory.create(dependencies) }
        }
    }

    fun createBilibiliContentProvider(
        http: ProviderHttpClient,
        credentials: ProviderCredentialStore,
    ): KotlinMusicProvider = BilibiliProviderFactory.createContentProvider(
        ProviderRuntimeDependencies(
            http = http,
            credentials = credentials,
        ),
    )

    private fun factories(dynamic: DynamicProviderDependencies): List<KotlinProviderFactory> =
        staticFactories +
            LxScriptProviderFactory(dynamic.scriptSource) +
            JamendoProviderFactory(dynamic.jamendoClientId) +
            // K6.5：长青替代改用 Audius 公开 API，不再复用 Jamendo client_id / 曲库。
            ChangqingIndependentProviderFactory() +
            // K6.5：三个彼此独立的公开来源（ccMixter / open.audio / Apple 30 秒试听）。
            // 前两个已通过真实搜索/解析/音频响应验证并进入默认启用集；试听 Provider 仅部分能力，
            // 注册但不默认启用，避免把 30 秒片段当作完整曲目交付。
            StellarwaveIndependentProviderFactory() +
            YuanliIndependentProviderFactory() +
            NianxinPreviewProviderFactory() +
            // K6.6：长青第二独立来源（FMA）、念心完整曲目替代（Scott Buckley）、
            // 全豆要独立替代（OpenGameArt）；三者来源互不相同，均已通过真实搜索/解析/音频响应验证。
            ChangqingFmaProviderFactory() +
            NianxinFullProviderFactory() +
            QdyOpenGameArtProviderFactory() +
            // K6.7：四个已完成桌面真实网络验收（搜索/重取/Range 206/本机解码）的新来源：
            // 长青中文增强 Internet Archive、统一音乐源替代 Wikimedia Commons（两者经本机代理验证）、
            // 玉宁熙替代 Incompetech、Fish-Music 替代 Open Music Archive（两者经本机直连验证）。
            ChangqingInternetArchiveProviderFactory +
            TongyiWikimediaProviderFactory +
            YuningxiIncompetechProviderFactory +
            FishMusicOpenMusicArchiveProviderFactory +
            // K6.8：两个新增独立开放曲库替代来源，均已完成桌面真实网络验收（本机代理，
            // Range 206 + 本机解码），进入默认配置 v5。忆音替代 = Internet Archive 带 CC 许可的
            // 现代中文人声流行；星海替代 = Internet Archive 78rpm 中文历史录音（曲库内容互不相同）。
            YiyinChinesePopProviderFactory +
            XinghaiHistoricalProviderFactory +
            // K6.9：溯音替代 audio_music 馆藏与 V6 合法下载 opensource_audio 馆藏；
            // 两者有独立 ID/Factory/检索式/来源标签，墨澜无合法来源不注册空壳。
            SuyinAudioMusicProviderFactory +
            V6LegalDownloadProviderFactory +
            // K6.7：Openverse 聚合检索本机直连失败，经代理匿名检索中文关键词返回空结果
            // （result_count=0，此前亦遇 HTTP 429 限流），未通过验收，只注册、不默认启用。
            FishMusicOpenverseProviderFactory +
            // K6.19：星澜 StellarWave 与全豆要 Quandouya 合规聚合适配器。
            // 各自独立模块/后端清单/来源链，均不在 DEFAULT_ENABLED_PROVIDER_IDS，
            // 用户未显式开启前不进入搜索与播放路由，也不回补默认启用集合。
            StellarWaveProviderFactory +
            QuandouyaProviderFactory +
            // K6.20：公开网络音源（xunhuisi / bileizhen / xinghai）合规聚合适配器。
            // 三个底层上游均与 K6.19 的 gdstudio/vkeys 不同；公开条款未核实 → B 类，仅注册不默认启用。
            PublicWebProviderFactory
}
