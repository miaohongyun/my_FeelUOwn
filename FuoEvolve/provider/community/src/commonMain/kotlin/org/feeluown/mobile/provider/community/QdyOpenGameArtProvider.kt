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
 * 全豆要目标独立替代 Provider（K6.6）：OpenGameArt 开放曲库。
 *
 * 全豆要历史脚本处于 STATIC_BLOCKED（会员绕过），禁止复用；本 Provider 使用
 * OpenGameArt 公开页面（CC0 / CC-BY 等逐作品许可）提供独立替代能力，不冒充全豆要历史曲库。
 * 搜索结果只含标题与详情页；播放前必须重新取作品页，从最新页面解析音频地址与许可。
 */
class QdyOpenGameArtProvider(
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

    private val api = OpenGameArtCatalogApi(httpClient)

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
        val slug = (track.providerId ?: track.id).removePrefix("$ID:").takeIf { it.isNotBlank() }
            ?: return null
        var fresh: OpenGameArtTrack? = null
        for (attempt in 1..TRACK_BY_ID_MAX_ATTEMPTS) {
            try {
                fresh = api.trackBySlug(slug)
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
            artists = resolved.author.ifBlank { track.artists },
            album = "",
            coverUrl = track.coverUrl,
            durationMs = track.durationMs,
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

    private fun OpenGameArtSearchItem.toMusicTrack(): MusicTrack = track(
        identifier = slug,
        title = name.ifBlank { "Untitled" },
        artists = "OpenGameArt 社区",
        album = "",
        providerUrl = pageUrl,
    ).copy(
        providerTags = buildList {
            add(TAG)
            add(SOURCE_TAG)
            add(OPEN_CATALOG_TAG)
            add("target:qdy")
            add("coverage:open-catalog-alternative")
            add("source-identity:opengameart")
            add("license:see-item-page")
        },
        license = TrackLicense(
            licenseType = "UNKNOWN",
            licenseUrl = null,
            attribution = "OpenGameArt：逐作品许可（CC0 / CC-BY 等）以作品页为准",
            // 搜索页不展示许可；未打开作品页前只允许在线播放，不视为可下载。
            playLicense = true,
            downloadLicense = false,
            commercialUseAllowed = false,
            derivativesAllowed = false,
            redistributionAllowed = false,
            licenseVerifiedAt = null,
            licenseSource = "opengameart-search:license-not-fetched",
            personalCopyAllowed = false,
            platformDownloadAllowed = false,
            downloadPermissionStatus = DownloadPermissionStatus.UNKNOWN,
            downloadPermissionEvidence = pageUrl,
            downloadPermissionReason = "OpenGameArt 搜索结果页不提供逐作品许可，需打开作品页核实；项目下载授权未确认",
        ),
    )

    companion object {
        const val ID = "qdy-opengameart"
        const val NAME = "全豆要替代 · OpenGameArt 开放曲库"
        const val TAG = "qdy-opengameart"
        const val SOURCE_TAG = "opengameart"
        const val OPEN_CATALOG_TAG = "open-catalog"
        const val QUALITY_LABEL = "opengameart-audio"

        const val TRACK_BY_ID_MAX_ATTEMPTS = 3
        const val TRACK_BY_ID_RETRY_DELAY_MS = 300L

        val INFO = ProviderInfo(providerId = ID, providerName = NAME)
        val CAPABILITIES = ProviderCapabilities(providerId = ID, providerName = NAME)
    }
}

class QdyOpenGameArtProviderFactory : KotlinProviderFactory {
    override val providerId: String = QdyOpenGameArtProvider.ID
    override val info: ProviderInfo = QdyOpenGameArtProvider.INFO

    override fun create(dependencies: ProviderRuntimeDependencies): KotlinMusicProvider =
        QdyOpenGameArtProvider(
            providerCredentials = dependencies.credentials,
            httpClient = dependencies.http.client,
        )
}
