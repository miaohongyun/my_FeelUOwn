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
 * 星澜替代独立 Provider（K6.5）。
 *
 * 星澜历史脚本因卡密、内嵌凭据与许可证冲突处于 STATIC_BLOCKED，禁止复用；
 * 这里使用 ccMixter 公开 API 提供独立替代能力。它不是星澜历史曲库的等价物，
 * 曲目均来自 ccMixter 社区并按逐曲 CC 许可标注。
 */
class StellarwaveIndependentProvider(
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

    private val api = CcMixterCatalogApi(httpClient)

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
        var fresh: CcMixterTrack? = null
        for (attempt in 1..TRACK_BY_ID_MAX_ATTEMPTS) {
            try {
                fresh = api.trackById(identifier)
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
            album = "",
            coverUrl = track.coverUrl,
            durationMs = resolved.durationSeconds?.times(1000L) ?: track.durationMs,
            source = ID,
            // ccMixter 音频端点对无 Referer 请求返回 403；把站内 Referer 透传给播放器。
            headers = mapOf("Referer" to CcMixterCatalogApi.AUDIO_REFERER),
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

    private fun CcMixterTrack.toMusicTrack(): MusicTrack {
        val license = standardLicense
        return track(
            identifier = id,
            title = name.ifBlank { "Untitled" },
            artists = artist.ifBlank { "ccMixter Artist" },
            album = "",
            durationMs = durationSeconds?.times(1000L),
            providerUrl = pageUrl.takeIf { it.isNotBlank() },
        ).copy(
            providerTags = buildList {
                add(TAG)
                add(SOURCE_TAG)
                add(OPEN_CATALOG_TAG)
                add("coverage:open-catalog-alternative")
                license?.let { add("cc:${it.code}") }
                if (licenseUrl.isNotBlank()) add("license-url:$licenseUrl")
            },
            license = TrackLicense(
                licenseType = license?.let { ccLicenseDisplayName(it.code) }
                    ?: licenseName.ifBlank { "UNKNOWN" },
                licenseUrl = license?.url ?: licenseUrl.takeIf { it.isNotBlank() },
                attribution = "ccMixter：$artist - $name" +
                    (license?.let { "，遵循 ${ccLicenseDisplayName(it.code)}" } ?: ""),
                playLicense = license != null || licenseUrl.isNotBlank(),
                downloadLicense = false,
                commercialUseAllowed = license != null && "NC" !in license.code,
                derivativesAllowed = license != null && "ND" !in license.code,
                redistributionAllowed = license != null,
                licenseVerifiedAt = null,
                licenseSource = "ccmixter-api:license_url",
                personalCopyAllowed = false,
                platformDownloadAllowed = false,
                downloadPermissionStatus = DownloadPermissionStatus.UNKNOWN,
                downloadPermissionEvidence = licenseUrl.takeIf { it.isNotBlank() },
                downloadPermissionReason = "ccMixter 作品许可已标注，但本项目下载方式的平台授权尚未逐曲核实",
            ),
        )
    }

    companion object {
        const val ID = "stellarwave-independent"
        const val NAME = "星澜替代 · ccMixter 开放曲库"
        const val TAG = "stellarwave-independent"
        const val SOURCE_TAG = "ccmixter"
        const val OPEN_CATALOG_TAG = "open-catalog"
        const val QUALITY_LABEL = "ccmixter-mp3"

        const val TRACK_BY_ID_MAX_ATTEMPTS = 3
        const val TRACK_BY_ID_RETRY_DELAY_MS = 300L

        val INFO = ProviderInfo(providerId = ID, providerName = NAME)
        val CAPABILITIES = ProviderCapabilities(providerId = ID, providerName = NAME)
    }
}

class StellarwaveIndependentProviderFactory : KotlinProviderFactory {
    override val providerId: String = StellarwaveIndependentProvider.ID
    override val info: ProviderInfo = StellarwaveIndependentProvider.INFO

    override fun create(dependencies: ProviderRuntimeDependencies): KotlinMusicProvider =
        StellarwaveIndependentProvider(
            providerCredentials = dependencies.credentials,
            httpClient = dependencies.http.client,
        )
}
