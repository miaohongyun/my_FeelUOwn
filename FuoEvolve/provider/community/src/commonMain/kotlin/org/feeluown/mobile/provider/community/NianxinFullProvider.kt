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
 * 念心目标完整曲目替代 Provider（K6.6）：Scott Buckley 开放音乐库。
 *
 * 念心原有 `nianxin-preview` 仍保留为独立的 30 秒官方试听能力（不默认启用）；
 * 本 Provider 提供**完整曲目**的独立合法来源（CC BY 4.0），进入默认启用集。
 * 两者 providerId、展示名与标签不同，不把 30 秒试听冒充完整曲目，也不冒充念心历史曲库。
 */
class NianxinFullProvider(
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

    private val api = ScottBuckleyCatalogApi(httpClient)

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
        var fresh: ScottBuckleyTrack? = null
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

    private fun ScottBuckleyTrack.toMusicTrack(): MusicTrack {
        val license = standardLicense
        return track(
            identifier = id,
            title = name.ifBlank { "Untitled" },
            artists = artist.ifBlank { ScottBuckleyCatalogApi.ARTIST_NAME },
            album = "",
            providerUrl = pageUrl,
        ).copy(
            providerTags = buildList {
                add(TAG)
                add(SOURCE_TAG)
                add(OPEN_CATALOG_TAG)
                add("target:nianxin")
                add("coverage:open-catalog-alternative")
                add("source-identity:scottbuckley")
                add("full-track")
                license?.let { add("cc:${it.code}") }
                license?.url?.let { add("license-url:$it") }
            },
            license = if (license != null) {
                TrackLicense(
                    licenseType = ccLicenseDisplayName(license.code),
                    licenseUrl = license.url,
                    attribution = "'$name' by Scott Buckley - released under CC-BY 4.0. www.scottbuckley.com.au",
                    playLicense = true,
                    downloadLicense = false,
                    commercialUseAllowed = "NC" !in license.code,
                    derivativesAllowed = "ND" !in license.code,
                    redistributionAllowed = true,
                    licenseVerifiedAt = null,
                    licenseSource = "scottbuckley-wp:content-license-link",
                    personalCopyAllowed = false,
                    platformDownloadAllowed = false,
                    downloadPermissionStatus = DownloadPermissionStatus.UNKNOWN,
                    downloadPermissionEvidence = pageUrl,
                    downloadPermissionReason = "曲目采用 CC BY 4.0，但项目内下载方式的授权与署名展示尚未逐曲验收",
                )
            } else {
                TrackLicense(
                    licenseType = "UNKNOWN",
                    licenseUrl = null,
                    attribution = "Scott Buckley：许可见曲目页",
                    playLicense = true,
                    downloadLicense = false,
                    commercialUseAllowed = false,
                    derivativesAllowed = false,
                    redistributionAllowed = false,
                    licenseVerifiedAt = null,
                    licenseSource = "scottbuckley-wp:missing-license-link",
                    personalCopyAllowed = false,
                    platformDownloadAllowed = false,
                    downloadPermissionStatus = DownloadPermissionStatus.UNKNOWN,
                    downloadPermissionEvidence = pageUrl,
                    downloadPermissionReason = "未在曲目正文中找到 CC 许可链接，保守按未知许可处理",
                )
            },
        )
    }

    companion object {
        const val ID = "nianxin-scottbuckley"
        const val NAME = "念心替代 · Scott Buckley 开放曲库"
        const val TAG = "nianxin-scottbuckley"
        const val SOURCE_TAG = "scottbuckley"
        const val OPEN_CATALOG_TAG = "open-catalog"
        const val QUALITY_LABEL = "scottbuckley-mp3"

        const val TRACK_BY_ID_MAX_ATTEMPTS = 3
        const val TRACK_BY_ID_RETRY_DELAY_MS = 300L

        val INFO = ProviderInfo(providerId = ID, providerName = NAME)
        val CAPABILITIES = ProviderCapabilities(providerId = ID, providerName = NAME)
    }
}

class NianxinFullProviderFactory : KotlinProviderFactory {
    override val providerId: String = NianxinFullProvider.ID
    override val info: ProviderInfo = NianxinFullProvider.INFO

    override fun create(dependencies: ProviderRuntimeDependencies): KotlinMusicProvider =
        NianxinFullProvider(
            providerCredentials = dependencies.credentials,
            httpClient = dependencies.http.client,
        )
}
