package org.feeluown.mobile.provider.changqing

import io.ktor.client.HttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import org.feeluown.mobile.DownloadPermissionStatus
import org.feeluown.mobile.MusicTrack
import org.feeluown.mobile.PlaybackPayload
import org.feeluown.mobile.ProviderCapabilities
import org.feeluown.mobile.ProviderFailure
import org.feeluown.mobile.ProviderFailureKind
import org.feeluown.mobile.ProviderInfo
import org.feeluown.mobile.ProviderSearchResults
import org.feeluown.mobile.TrackLicense
import org.feeluown.mobile.provider.core.BaseKotlinProvider
import org.feeluown.mobile.provider.core.KotlinMusicProvider
import org.feeluown.mobile.provider.core.KotlinProviderFactory
import org.feeluown.mobile.provider.core.ProviderCredentialStore
import org.feeluown.mobile.provider.core.ProviderRuntimeDependencies
import org.feeluown.mobile.provider.core.network.ProviderHttpClient

/**
 * 长青独立替代 Provider（K6.5 整改后使用 Audius 公开 API）。
 *
 * 这不是长青历史 JS 的 Kotlin 移植，也不读取其混淆逻辑、会员绕过逻辑或硬编码凭据。
 * K6.5 修正了 K6.4 的曲库重复问题：不再调用 Jamendo（与既有 `jamendo` Provider 重复），
 * 改用独立的 Audius 公开曲库接口。
 *
 * 产品能力限定为：在合法公开曲库里搜索、取详情、重取播放地址并映射统一模型。
 * 它无法重建长青历史商业曲库；UI/报告必须把结果标成“长青替代 · 开放曲库”，不得冒充同曲库。
 */
class ChangqingIndependentProvider(
    providerCredentials: ProviderCredentialStore,
    httpClient: HttpClient,
    appName: String = ChangqingOpenCatalogApi.DEFAULT_APP_NAME,
    baseUrl: String = ChangqingOpenCatalogApi.DEFAULT_BASE_URL,
) : BaseKotlinProvider(
    http = ProviderHttpClient(httpClient),
    credentials = providerCredentials,
    id = ID,
    name = NAME,
    info = INFO,
    capabilities = CAPABILITIES,
    features = emptyList(),
) {

    private val api = ChangqingOpenCatalogApi(
        client = httpClient,
        baseUrl = baseUrl,
        appName = appName,
    )

    /**
     * 搜索 Audius 开放曲库并把失败分类映射到通用 ProviderFailure。
     *
     * 正常无匹配仍返回空列表且不携带 failure，避免把“没搜到”误报成网络错误。
     */
    override suspend fun search(keyword: String): ProviderSearchResults {
        val result = try {
            api.search(keyword)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return ProviderSearchResults(
                failure = ProviderFailure(
                    kind = ProviderFailureKind.Unknown,
                    providerId = ID,
                    technicalMessage = e.message,
                ),
            )
        }
        return ProviderSearchResults(
            tracks = result.tracks.map { it.toMusicTrack() },
            failure = result.failure.toProviderFailure(),
        )
    }

    /**
     * 重取曲目详情并生成新的流地址。
     *
     * Audius 的流地址会跳转到带时效签名的 CDN，搜索结果里的地址不能作为长期地址复用；
     * 有限重试只解决公开 API 偶发失败，不在失败时伪造链接，也不复用历史脚本凭据。
     */
    override suspend fun resolve(track: MusicTrack, qualityPolicy: String): PlaybackPayload? {
        val identifier = (track.providerId ?: track.id).removePrefix("$ID:")
        if (identifier.isBlank()) return null
        var fresh: ChangqingCatalogTrack? = null
        for (attempt in 1..TRACK_BY_ID_MAX_ATTEMPTS) {
            try {
                fresh = api.trackById(identifier)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                fresh = null
            }
            if (fresh?.streamUrl?.isNotBlank() == true && fresh.isStreamable) break
            if (attempt < TRACK_BY_ID_MAX_ATTEMPTS) delay(TRACK_BY_ID_RETRY_DELAY_MS)
        }
        val resolved = fresh?.takeIf { it.isStreamable && it.streamUrl.isNotBlank() } ?: return null
        return PlaybackPayload(
            url = resolved.streamUrl,
            title = resolved.name.ifBlank { track.title },
            artists = resolved.artist.ifBlank { track.artists },
            album = track.album,
            coverUrl = resolved.artworkUrl.takeIf { it.isNotBlank() } ?: track.coverUrl,
            durationMs = resolved.durationSeconds?.times(1000L) ?: track.durationMs,
            source = ID,
            audioQuality = QUALITY_LABEL,
            providerName = NAME,
        )
    }

    /** 把开放曲库失败原因转为通用失败，供统一搜索/播放错误提示使用。 */
    private fun ChangqingCatalogFailure.toProviderFailure(): ProviderFailure? = when (this) {
        ChangqingCatalogFailure.None -> null
        ChangqingCatalogFailure.Network -> ProviderFailure(
            kind = ProviderFailureKind.Network,
            providerId = ID,
        )
        ChangqingCatalogFailure.Upstream -> ProviderFailure(
            kind = ProviderFailureKind.UpstreamContractChanged,
            providerId = ID,
        )
    }

    /** 把 Audius 曲目映射为统一 Track，并保留来源标签与保守许可。 */
    private fun ChangqingCatalogTrack.toMusicTrack(): MusicTrack = track(
        identifier = id,
        title = name.ifBlank { "Untitled" },
        artists = artist.ifBlank { "Unknown Artist" },
        album = "",
        coverUrl = artworkUrl.takeIf { it.isNotBlank() },
        durationMs = durationSeconds?.times(1000L),
        providerUrl = shareUrl.takeIf { it.isNotBlank() },
    ).copy(
        providerTags = buildList {
            add(TAG)
            add(SOURCE_TAG)
            add(OPEN_CATALOG_TAG)
            add("coverage:open-catalog-alternative")
            add("rights:unknown-platform")
        },
        // Audius 曲目由平台用户上传，接口不提供逐曲授权文件；可播放来自 is_streamable，
        // 但下载与再分发权限未核实，必须保持保守。
        license = TrackLicense(
            licenseType = "UNKNOWN",
            licenseUrl = null,
            attribution = "长青替代实现使用 Audius 公开曲库曲目，版权与许可以平台曲目页为准",
            playLicense = isStreamable,
            downloadLicense = false,
            commercialUseAllowed = false,
            derivativesAllowed = false,
            redistributionAllowed = false,
            licenseVerifiedAt = null,
            licenseSource = "audius-api:is_streamable",
            personalCopyAllowed = false,
            platformDownloadAllowed = false,
            downloadPermissionStatus = DownloadPermissionStatus.UNKNOWN,
            downloadPermissionEvidence = shareUrl.takeIf { it.isNotBlank() },
            downloadPermissionReason = "Audius 曲目许可未逐曲声明，下载权限未核实",
        ),
    )

    companion object {
        const val ID = "changqing-independent"
        const val NAME = "长青替代 · Audius 开放曲库"
        const val TAG = "changqing-independent"
        const val SOURCE_TAG = "audius"
        const val OPEN_CATALOG_TAG = "open-catalog"
        const val QUALITY_LABEL = "audius-stream"

        const val TRACK_BY_ID_MAX_ATTEMPTS = 3
        const val TRACK_BY_ID_RETRY_DELAY_MS = 300L

        val INFO = ProviderInfo(providerId = ID, providerName = NAME)
        val CAPABILITIES = ProviderCapabilities(providerId = ID, providerName = NAME)
    }
}

/** 由应用组合注入 Audius 公开 app_name 与共享 HTTP 客户端，生产与测试走同一条链路。 */
class ChangqingIndependentProviderFactory(
    private val appName: String = ChangqingOpenCatalogApi.DEFAULT_APP_NAME,
) : KotlinProviderFactory {

    override val providerId: String = ChangqingIndependentProvider.ID
    override val info: ProviderInfo = ChangqingIndependentProvider.INFO

    override fun create(dependencies: ProviderRuntimeDependencies): KotlinMusicProvider =
        ChangqingIndependentProvider(
            providerCredentials = dependencies.credentials,
            httpClient = dependencies.http.client,
            appName = appName,
        )
}
