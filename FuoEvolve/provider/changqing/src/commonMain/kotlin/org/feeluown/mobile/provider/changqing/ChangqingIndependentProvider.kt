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

/**
 * 长青独立 Provider（P0 替代实现）。
 *
 * 这不是长青历史 JS 的 Kotlin 移植，也不读取其混淆逻辑、会员绕过逻辑或硬编码凭据。
 * 产品能力限定为：在合法公开曲库里搜索、取详情、重取播放地址并映射统一模型。
 * 它无法重建长青历史商业曲库；UI/报告必须把结果标成“开放曲库替代”，不得冒充同曲库。
 */
class ChangqingIndependentProvider(
    providerCredentials: ProviderCredentialStore,
    clientIdProvider: suspend () -> String?,
    httpClient: HttpClient,
) : BaseKotlinProvider(
    http = org.feeluown.mobile.provider.core.network.ProviderHttpClient(httpClient),
    credentials = providerCredentials,
    id = ID,
    name = NAME,
    info = INFO,
    capabilities = CAPABILITIES,
    features = emptyList(),
) {

    private val api = ChangqingOpenCatalogApi(httpClient, clientIdProvider)

    /**
     * 搜索开放曲库并把失败分类映射到通用 ProviderFailure。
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
     * 重取播放地址。
     *
     * 搜索结果里的 audio 链接带时效，播放前必须重新调用详情接口；有限重试只解决公开 API
     * 偶发空结果，不在失败时伪造链接、也不复用历史脚本凭据。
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
            if (!fresh?.audioUrl.isNullOrBlank()) break
            if (attempt < TRACK_BY_ID_MAX_ATTEMPTS) delay(TRACK_BY_ID_RETRY_DELAY_MS)
        }
        val resolved = fresh?.takeIf { it.audioUrl.isNotBlank() } ?: return null
        return PlaybackPayload(
            url = resolved.audioUrl,
            title = resolved.name.ifBlank { track.title },
            artists = resolved.artist.ifBlank { track.artists },
            album = resolved.album.ifBlank { track.album },
            coverUrl = resolved.imageUrl.takeIf { it.isNotBlank() } ?: track.coverUrl,
            durationMs = resolved.durationSeconds?.times(1000L) ?: track.durationMs,
            source = ID,
            audioQuality = QUALITY_LABEL,
            providerName = NAME,
        )
    }

    /** 把开放曲库失败原因转为通用失败，供统一搜索/播放错误提示使用。 */
    private fun ChangqingCatalogFailure.toProviderFailure(): ProviderFailure? = when (this) {
        ChangqingCatalogFailure.None -> null
        ChangqingCatalogFailure.MissingClientId -> ProviderFailure(
            kind = ProviderFailureKind.ContentUnavailable,
            providerId = ID,
            technicalMessage = "长青替代 Provider 缺少开放曲库 client_id",
        )
        ChangqingCatalogFailure.Network -> ProviderFailure(
            kind = ProviderFailureKind.Network,
            providerId = ID,
        )
        ChangqingCatalogFailure.Upstream -> ProviderFailure(
            kind = ProviderFailureKind.UpstreamContractChanged,
            providerId = ID,
        )
    }

    /** 把开放曲库曲目映射为统一 Track，并保留 CC 许可与替代来源标签。 */
    private fun ChangqingCatalogTrack.toMusicTrack(): MusicTrack = track(
        identifier = id,
        title = name.ifBlank { "Untitled" },
        artists = artist,
        album = album,
        coverUrl = imageUrl.takeIf { it.isNotBlank() },
        durationMs = durationSeconds?.times(1000L),
        providerUrl = shareUrl.takeIf { it.isNotBlank() },
    ).copy(
        providerTags = buildList {
            add(TAG)
            add(OPEN_CATALOG_TAG)
            standardLicense?.let { add("cc:$it") }
            if (licenseCcUrl.isNotBlank()) add("license-url:$licenseCcUrl")
            add("coverage:open-catalog-alternative")
        },
        license = TrackLicense(
            licenseType = standardLicense?.let { "CC $it" } ?: "UNKNOWN",
            licenseUrl = licenseCcUrl.takeIf { it.isNotBlank() },
            attribution = "长青替代实现使用开放曲库曲目，须遵守原始 CC 许可",
            playLicense = standardLicense != null,
            // 与 Jamendo 既有口径一致：作品许可不等于当前下载方式的平台授权。
            downloadLicense = false,
            commercialUseAllowed = standardLicense != null && "NC" !in standardLicense.orEmpty(),
            derivativesAllowed = standardLicense != null && "ND" !in standardLicense.orEmpty(),
            redistributionAllowed = standardLicense != null,
            licenseVerifiedAt = null,
            licenseSource = "changqing-independent:license_ccurl",
            personalCopyAllowed = false,
            platformDownloadAllowed = false,
            downloadPermissionStatus = DownloadPermissionStatus.UNKNOWN,
            downloadPermissionEvidence = licenseCcUrl.takeIf { it.isNotBlank() },
            downloadPermissionReason = "开放曲库 CC 许可未覆盖本项目当前下载方式的平台授权",
        ),
    )

    companion object {
        const val ID = "changqing-independent"
        const val NAME = "长青替代 · 开放曲库"
        const val TAG = "changqing-independent"
        const val OPEN_CATALOG_TAG = "open-catalog"
        const val QUALITY_LABEL = "open-catalog-mp3"

        const val TRACK_BY_ID_MAX_ATTEMPTS = 3
        const val TRACK_BY_ID_RETRY_DELAY_MS = 300L

        val INFO = ProviderInfo(providerId = ID, providerName = NAME)
        val CAPABILITIES = ProviderCapabilities(providerId = ID, providerName = NAME)
    }
}

/** 由应用组合注入开放曲库 client_id 与共享 HTTP 客户端，生产与测试走同一条链路。 */
class ChangqingIndependentProviderFactory(
    private val clientIdProvider: suspend () -> String?,
) : KotlinProviderFactory {

    override val providerId: String = ChangqingIndependentProvider.ID
    override val info: ProviderInfo = ChangqingIndependentProvider.INFO

    override fun create(dependencies: ProviderRuntimeDependencies): KotlinMusicProvider =
        ChangqingIndependentProvider(
            providerCredentials = dependencies.credentials,
            clientIdProvider = clientIdProvider,
            httpClient = dependencies.http.client,
        )
}
