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
 * 念心部分替代 Provider（K6.5）：Apple 30 秒官方试听片段。
 *
 * 念心历史脚本原地址 404、版本不一致且无脚本级授权，不能复用；这里提供一个
 * **只含 30 秒试听**的独立实现，帮助用户搜索与试听，但不能算作完整曲目播放。
 *
 * 因此：
 * - 名称明确写“30 秒试听”，不冒充完整曲库；
 * - 注册进生产组合但不进入默认启用集合（partial，不满足完整播放验收）；
 * - 下载许可明确为 DENIED（官方仅提供在线试听，不提供下载）。
 */
class NianxinPreviewProvider(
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

    private val api = ItunesPreviewApi(httpClient)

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
        var fresh: ItunesPreviewTrack? = null
        for (attempt in 1..TRACK_BY_ID_MAX_ATTEMPTS) {
            try {
                fresh = api.trackById(identifier)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                fresh = null
            }
            if (fresh?.previewUrl?.isNotBlank() == true) break
            if (attempt < TRACK_BY_ID_MAX_ATTEMPTS) delay(TRACK_BY_ID_RETRY_DELAY_MS)
        }
        val resolved = fresh?.takeIf { it.previewUrl.isNotBlank() } ?: return null
        return PlaybackPayload(
            url = resolved.previewUrl,
            title = resolved.name.ifBlank { track.title },
            artists = resolved.artist.ifBlank { track.artists },
            album = resolved.album.ifBlank { track.album },
            coverUrl = resolved.artworkUrl.takeIf { it.isNotBlank() } ?: track.coverUrl,
            durationMs = PREVIEW_DURATION_MS,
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

    private fun ItunesPreviewTrack.toMusicTrack(): MusicTrack = track(
        identifier = id,
        title = name.ifBlank { "Untitled" },
        artists = artist.ifBlank { "Apple Music Artist" },
        album = album,
        coverUrl = artworkUrl.takeIf { it.isNotBlank() },
        // 只播放 30 秒试听，因此时长如实显示为试听片段长度，不冒充完整曲目时长。
        durationMs = PREVIEW_DURATION_MS,
        providerUrl = pageUrl.takeIf { it.isNotBlank() },
    ).copy(
        providerTags = buildList {
            add(TAG)
            add(SOURCE_TAG)
            add(PREVIEW_TAG)
            add("coverage:preview-30s")
        },
        license = TrackLicense(
            licenseType = "PREVIEW-ONLY",
            licenseUrl = pageUrl.takeIf { it.isNotBlank() },
            attribution = "Apple iTunes Search API 提供的 30 秒官方试听片段",
            playLicense = true,
            downloadLicense = false,
            commercialUseAllowed = false,
            derivativesAllowed = false,
            redistributionAllowed = false,
            licenseVerifiedAt = null,
            licenseSource = "itunes-search-api:previewUrl",
            personalCopyAllowed = false,
            platformDownloadAllowed = false,
            downloadPermissionStatus = DownloadPermissionStatus.DENIED,
            downloadPermissionEvidence = pageUrl.takeIf { it.isNotBlank() },
            downloadPermissionReason = "仅提供 30 秒官方试听片段，不提供完整曲目与下载",
        ),
    )

    companion object {
        const val ID = "nianxin-preview"
        const val NAME = "念心替代 · Apple 30 秒试听"
        const val TAG = "nianxin-preview"
        const val SOURCE_TAG = "itunes-preview"
        const val PREVIEW_TAG = "preview-only"
        const val QUALITY_LABEL = "preview-30s-aac"
        const val PREVIEW_DURATION_MS = 30_000L

        const val TRACK_BY_ID_MAX_ATTEMPTS = 3
        const val TRACK_BY_ID_RETRY_DELAY_MS = 300L

        val INFO = ProviderInfo(providerId = ID, providerName = NAME)
        val CAPABILITIES = ProviderCapabilities(providerId = ID, providerName = NAME)
    }
}

class NianxinPreviewProviderFactory : KotlinProviderFactory {
    override val providerId: String = NianxinPreviewProvider.ID
    override val info: ProviderInfo = NianxinPreviewProvider.INFO

    override fun create(dependencies: ProviderRuntimeDependencies): KotlinMusicProvider =
        NianxinPreviewProvider(
            providerCredentials = dependencies.credentials,
            httpClient = dependencies.http.client,
        )
}
