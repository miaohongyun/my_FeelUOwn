package org.feeluown.mobile.provider.community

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
 * 长青目标第二独立来源 Provider（K6.6）：Free Music Archive 开放曲库。
 *
 * 长青目标现在由两个彼此独立的 Provider 聚合：
 * - `changqing-independent`：Audius 公开 API；
 * - `changqing-fma`：Free Music Archive 公开页面（本类）。
 *
 * 两者端点、解析器、许可模型与曲库完全不同，不共享任何接口；搜索结果保留各自
 * `providerId` 与来源标签，不把 FMA 曲目伪装成 Audius 或长青历史商业曲库。
 * 本 Provider 不读取、不执行长青历史 JS，也不复用其任何逻辑。
 */
class ChangqingFmaProvider(
    providerCredentials: ProviderCredentialStore,
    httpClient: HttpClient,
) : BaseKotlinProvider(
    http = ProviderHttpClient(httpClient),
    credentials = providerCredentials,
    id = ID,
    name = NAME,
    info = INFO,
    capabilities = CAPABILITIES,
    features = emptyList(),
) {

    private val api = FmaCatalogApi(httpClient)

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

    override suspend fun resolve(track: MusicTrack, qualityPolicy: String): PlaybackPayload? {
        val pageUrl = track.providerUrl?.takeIf { it.isNotBlank() } ?: return null
        var fresh: FmaTrack? = null
        for (attempt in 1..TRACK_BY_ID_MAX_ATTEMPTS) {
            try {
                fresh = api.trackByPageUrl(pageUrl)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                fresh = null
            }
            if (fresh?.audioUrl?.isNotBlank() == true) break
            if (attempt < TRACK_BY_ID_MAX_ATTEMPTS) delay(TRACK_BY_ID_RETRY_DELAY_MS)
        }
        val resolved = fresh?.takeIf { it.audioUrl.isNotBlank() } ?: return null
        return PlaybackPayload(
            url = resolved.audioUrl,
            title = resolved.name.ifBlank { track.title },
            artists = resolved.artist.ifBlank { track.artists },
            album = resolved.album.ifBlank { track.album },
            coverUrl = track.coverUrl,
            durationMs = resolved.durationSeconds?.times(1000L) ?: track.durationMs,
            source = ID,
            audioQuality = QUALITY_LABEL,
            providerName = NAME,
        )
    }

    private fun CommunityFailure.toProviderFailure(): ProviderFailure? = when (this) {
        CommunityFailure.None -> null
        CommunityFailure.Network -> ProviderFailure(kind = ProviderFailureKind.Network, providerId = ID)
        CommunityFailure.RateLimited -> ProviderFailure(kind = ProviderFailureKind.RateLimited, providerId = ID)
        CommunityFailure.Upstream -> ProviderFailure(
            kind = ProviderFailureKind.UpstreamContractChanged,
            providerId = ID,
        )
    }

    private fun FmaTrack.toMusicTrack(): MusicTrack {
        val license = standardLicense
        return track(
            identifier = id,
            title = name.ifBlank { "Untitled" },
            artists = artist.ifBlank { "Free Music Archive Artist" },
            album = album,
            durationMs = durationSeconds?.times(1000L),
            providerUrl = pageUrl,
        ).copy(
            providerTags = buildList {
                add(TAG)
                add(SOURCE_TAG)
                add(OPEN_CATALOG_TAG)
                add("target:changqing")
                add("coverage:open-catalog-alternative")
                add("source-identity:fma")
                add("license:see-track-page")
                license?.let { add("cc:${it.code}") }
            },
            license = TrackLicense(
                licenseType = license?.let { ccLicenseDisplayName(it.code) } ?: "UNKNOWN",
                licenseUrl = license?.url,
                attribution = "Free Music Archive：$artist - $name；具体许可与署名要求以曲目页为准",
                // 搜索结果页不展示逐曲许可；未核实前只允许在线播放，不视为可下载。
                playLicense = true,
                downloadLicense = false,
                commercialUseAllowed = license != null && "NC" !in license.code,
                derivativesAllowed = license != null && "ND" !in license.code,
                redistributionAllowed = license != null,
                licenseVerifiedAt = null,
                licenseSource = license?.let { "fma-track-page:license_url" } ?: "fma-search:license-not-fetched",
                personalCopyAllowed = false,
                platformDownloadAllowed = false,
                downloadPermissionStatus = DownloadPermissionStatus.UNKNOWN,
                downloadPermissionEvidence = pageUrl,
                downloadPermissionReason = "FMA 搜索结果页不提供逐曲许可，需打开曲目页核实；项目下载授权未确认",
            ),
        )
    }

    companion object {
        const val ID = "changqing-fma"
        const val NAME = "长青替代 · Free Music Archive 开放曲库"
        const val TAG = "changqing-fma"
        const val SOURCE_TAG = "fma"
        const val OPEN_CATALOG_TAG = "open-catalog"
        const val QUALITY_LABEL = "fma-mp3"

        const val TRACK_BY_ID_MAX_ATTEMPTS = 3
        const val TRACK_BY_ID_RETRY_DELAY_MS = 300L

        val INFO = ProviderInfo(providerId = ID, providerName = NAME)
        val CAPABILITIES = ProviderCapabilities(providerId = ID, providerName = NAME)
    }
}

class ChangqingFmaProviderFactory : KotlinProviderFactory {
    override val providerId: String = ChangqingFmaProvider.ID
    override val info: ProviderInfo = ChangqingFmaProvider.INFO

    override fun create(dependencies: ProviderRuntimeDependencies): KotlinMusicProvider =
        ChangqingFmaProvider(
            providerCredentials = dependencies.credentials,
            httpClient = dependencies.http.client,
        )
}
