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
 * Fish-Music 目标替代来源 Provider（K6.7）：Open Music Archive 公有领域录音。
 *
 * - 来源是 Open Music Archive 公开检索页，主要覆盖 1920 年代前后的历史录音；
 * - 逐条解析许可，只接收 Public Domain 或标准 CC（如 CC BY-SA 4.0），未知许可直接丢弃；
 * - 不含中文曲目，不能包装成中文曲库；与 `fish-music-openverse`（聚合检索，未默认启用）
 *   使用不同端点、不同解析器与不同曲库，不把同一个曲库复制成两个 Provider；
 * - 本 Provider 不读取、不执行 Fish-Music 历史 BLOCKED 脚本。
 */
class FishMusicOpenMusicArchiveProvider(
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

    private val api = OpenMusicArchiveCatalogApi(httpClient)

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
        val rawKey = track.id.removePrefix("$ID:")
        if (rawKey.isBlank() || rawKey == track.id) return null
        var fresh: OpenMusicArchiveTrack? = null
        for (attempt in 1..REFRESH_MAX_ATTEMPTS) {
            try {
                fresh = api.trackByKey(rawKey)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                fresh = null
            }
            if (fresh != null) break
            if (attempt < REFRESH_MAX_ATTEMPTS) delay(REFRESH_RETRY_DELAY_MS)
        }
        val resolved = fresh ?: return null
        return PlaybackPayload(
            url = resolved.audioUrl,
            title = resolved.title.ifBlank { track.title },
            artists = resolved.artist.ifBlank { track.artists },
            album = ALBUM,
            coverUrl = track.coverUrl,
            durationMs = resolved.durationSeconds?.times(1000L) ?: track.durationMs,
            headers = mapOf("User-Agent" to OpenMusicArchiveCatalogApi.USER_AGENT),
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

    private fun OpenMusicArchiveTrack.toMusicTrack(): MusicTrack {
        val license = standardLicense
        return track(
            identifier = api.trackKey(this),
            title = title,
            artists = artist,
            album = ALBUM,
            durationMs = durationSeconds?.times(1000L),
            providerUrl = pageUrl,
        ).copy(
            providerTags = buildList {
                add(TAG)
                add(SOURCE_TAG)
                add(OPEN_CATALOG_TAG)
                add("target:fish-music")
                add("coverage:public-domain-early-recordings")
                add("source-identity:openmusicarchive:$audioPath")
                if (isPublicDomain) add("license:public-domain") else add("license:${licenseName.lowercase().replace(' ', '-')}")
                license?.let { add("cc:${it.code}") }
            },
            license = TrackLicense(
                licenseType = licenseName,
                licenseUrl = licenseUrl,
                attribution = if (isPublicDomain) {
                    "Open Music Archive：$artist - $title；页面标注 Public Domain"
                } else {
                    "Open Music Archive：$artist - $title；许可 $licenseName，署名与相同方式共享要求见来源页"
                },
                playLicense = isPublicDomain || license != null,
                downloadLicense = false,
                commercialUseAllowed = isPublicDomain || (license != null && "NC" !in license.code),
                derivativesAllowed = isPublicDomain || (license != null && "ND" !in license.code),
                redistributionAllowed = isPublicDomain || license != null,
                licenseVerifiedAt = null,
                licenseSource = "openmusicarchive:search-page:license",
                personalCopyAllowed = false,
                platformDownloadAllowed = false,
                downloadPermissionStatus = DownloadPermissionStatus.UNKNOWN,
                downloadPermissionEvidence = pageUrl,
                downloadPermissionReason = "页面标注作品许可，但项目下载授权未逐曲核验，不自动允许下载",
            ),
        )
    }

    companion object {
        const val ID = "fish-music-openmusicarchive"
        const val NAME = "Fish-Music 替代 · Open Music Archive 公有领域录音"
        const val QUALITY_LABEL = "openmusicarchive-mp3"
        const val TAG = "fish-music-openmusicarchive"
        const val SOURCE_TAG = "open-music-archive"
        const val OPEN_CATALOG_TAG = "open-catalog"
        const val ALBUM = "Open Music Archive"
        private const val REFRESH_MAX_ATTEMPTS = 2
        private const val REFRESH_RETRY_DELAY_MS = 250L

        val INFO = ProviderInfo(providerId = ID, providerName = NAME)
        val CAPABILITIES = ProviderCapabilities(providerId = ID, providerName = NAME)
    }
}

/** K6.7：Fish-Music 替代来源的注册工厂。 */
object FishMusicOpenMusicArchiveProviderFactory : KotlinProviderFactory {
    override val providerId: String = FishMusicOpenMusicArchiveProvider.ID
    override val info: ProviderInfo = FishMusicOpenMusicArchiveProvider.INFO

    override fun create(dependencies: ProviderRuntimeDependencies): KotlinMusicProvider =
        FishMusicOpenMusicArchiveProvider(dependencies.credentials, dependencies.http.client)
}
