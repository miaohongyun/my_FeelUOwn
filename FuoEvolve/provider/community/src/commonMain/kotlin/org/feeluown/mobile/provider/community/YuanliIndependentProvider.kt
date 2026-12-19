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
 * 元力菌替代独立 Provider（K6.5）。
 *
 * 元力菌历史脚本只找到反编译版本与镜像，无原作者、版本、SHA 与许可证据；
 * 这里使用 open.audio（Funkwhale 公共实例）公开 API 提供独立替代能力。
 * 结果仅包含 CC 许可的社区音乐，不冒充元力菌历史聚合曲库。
 */
class YuanliIndependentProvider(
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

    private val api = OpenAudioCatalogApi(httpClient)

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
        val identifier = (track.providerId ?: track.id).removePrefix("$ID:")
        if (identifier.isBlank()) return null
        var fresh: OpenAudioTrack? = null
        for (attempt in 1..TRACK_BY_ID_MAX_ATTEMPTS) {
            try {
                fresh = api.trackById(identifier)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                fresh = null
            }
            if (fresh?.listenUrl?.isNotBlank() == true && fresh.isPlayable) break
            if (attempt < TRACK_BY_ID_MAX_ATTEMPTS) delay(TRACK_BY_ID_RETRY_DELAY_MS)
        }
        val resolved = fresh?.takeIf { it.isPlayable && it.listenUrl.isNotBlank() } ?: return null
        return PlaybackPayload(
            url = resolved.listenUrl,
            title = resolved.name.ifBlank { track.title },
            artists = resolved.artist.ifBlank { track.artists },
            album = resolved.album.ifBlank { track.album },
            coverUrl = resolved.coverUrl.takeIf { it.isNotBlank() } ?: track.coverUrl,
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

    private fun OpenAudioTrack.toMusicTrack(): MusicTrack {
        val cc = standardLicense
        return track(
            identifier = id,
            title = name.ifBlank { "Untitled" },
            artists = artist.ifBlank { "open.audio Artist" },
            album = album,
            coverUrl = coverUrl.takeIf { it.isNotBlank() },
            durationMs = durationSeconds?.times(1000L),
            providerUrl = "$SITE_BASE_URL/tracks/$id/",
        ).copy(
            providerTags = buildList {
                add(TAG)
                add(SOURCE_TAG)
                add(OPEN_CATALOG_TAG)
                add("coverage:open-catalog-alternative")
                cc?.let { add("cc:${it.code}") }
                cc?.url?.let { add("license-url:$it") }
            },
            license = TrackLicense(
                licenseType = cc?.let { ccLicenseDisplayName(it.code) }
                    ?: license.takeIf { it.isNotBlank() }?.uppercase()
                    ?: "UNKNOWN",
                licenseUrl = cc?.url,
                attribution = cc?.let { "open.audio：$artist - $name，遵循 ${ccLicenseDisplayName(it.code)}" }
                    ?: "open.audio 社区曲目：$artist - $name",
                playLicense = isPlayable,
                downloadLicense = false,
                commercialUseAllowed = cc != null && "NC" !in cc.code,
                derivativesAllowed = cc != null && "ND" !in cc.code,
                redistributionAllowed = cc != null,
                licenseVerifiedAt = null,
                licenseSource = "open-audio-api:license",
                personalCopyAllowed = false,
                platformDownloadAllowed = false,
                downloadPermissionStatus = DownloadPermissionStatus.UNKNOWN,
                downloadPermissionEvidence = cc?.url,
                downloadPermissionReason = "open.audio 曲目许可已标注，但本项目下载方式的平台授权尚未逐曲核实",
            ),
        )
    }

    companion object {
        const val ID = "yuanli-independent"
        const val NAME = "元力菌替代 · open.audio 开放曲库"
        const val TAG = "yuanli-independent"
        const val SOURCE_TAG = "open-audio"
        const val OPEN_CATALOG_TAG = "open-catalog"
        const val QUALITY_LABEL = "open-audio-stream"
        const val SITE_BASE_URL = OpenAudioCatalogApi.SITE_BASE_URL

        const val TRACK_BY_ID_MAX_ATTEMPTS = 3
        const val TRACK_BY_ID_RETRY_DELAY_MS = 300L

        val INFO = ProviderInfo(providerId = ID, providerName = NAME)
        val CAPABILITIES = ProviderCapabilities(providerId = ID, providerName = NAME)
    }
}

class YuanliIndependentProviderFactory : KotlinProviderFactory {
    override val providerId: String = YuanliIndependentProvider.ID
    override val info: ProviderInfo = YuanliIndependentProvider.INFO

    override fun create(dependencies: ProviderRuntimeDependencies): KotlinMusicProvider =
        YuanliIndependentProvider(
            providerCredentials = dependencies.credentials,
            httpClient = dependencies.http.client,
        )
}
