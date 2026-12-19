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
 * 玉宁熙目标替代来源 Provider（K6.7）：Incompetech 开放曲库（CC BY 4.0）。
 *
 * - 来源是 Kevin MacLeod 的公开制作音乐目录（`pieces.json`），不是玉宁熙历史曲库；
 * - 目录中确有中国民族器乐作品（古筝、二胡、琵琶、扬琴、笛子），但没有中文人声/歌词，
 *   因此只标注 `coverage:chinese-instruments-instrumental`，不包装成中文流行曲库；
 * - 站点 FAQ 明示全部作品为 CC BY 4.0，署名必须保留；下载权限仍为 UNKNOWN；
 * - 本 Provider 不读取、不执行任何历史 BLOCKED 脚本，也不复用其逻辑。
 */
class YuningxiIncompetechProvider(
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

    private val api = IncompetechCatalogApi(httpClient)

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
        val fileName = decodePercent(rawKey)
        var fresh: IncompetechPiece? = null
        for (attempt in 1..CATALOG_MAX_ATTEMPTS) {
            try {
                fresh = api.pieceByFileName(fileName)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                fresh = null
            }
            if (fresh != null) break
            if (attempt < CATALOG_MAX_ATTEMPTS) delay(CATALOG_RETRY_DELAY_MS)
        }
        val resolved = fresh ?: return null
        return PlaybackPayload(
            url = resolved.audioUrl,
            title = resolved.title.ifBlank { track.title },
            artists = ARTIST,
            album = ALBUM,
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

    private fun IncompetechPiece.toMusicTrack(): MusicTrack = track(
        identifier = percentEncode(fileName),
        title = title,
        artists = ARTIST,
        album = ALBUM,
        durationMs = durationSeconds?.times(1000L),
        providerUrl = pageUrl,
    ).copy(
        providerTags = buildList {
            add(TAG)
            add(SOURCE_TAG)
            add(OPEN_CATALOG_TAG)
            add("target:yuningxi")
            add("coverage:chinese-instruments-instrumental")
            add("source-identity:incompetech:${isrc.ifBlank { fileName }}")
            add("license:cc-by-4.0")
            add("cc:BY")
        },
        license = TrackLicense(
            licenseType = LICENSE_TYPE,
            licenseUrl = LICENSE_URL,
            attribution = "\"$title\" Kevin MacLeod (incompetech.com) Licensed under Creative Commons: " +
                "By Attribution 4.0 $LICENSE_URL",
            playLicense = true,
            downloadLicense = false,
            commercialUseAllowed = true,
            derivativesAllowed = true,
            redistributionAllowed = true,
            licenseVerifiedAt = null,
            licenseSource = "incompetech:faq:cc-by-4.0",
            personalCopyAllowed = false,
            platformDownloadAllowed = false,
            downloadPermissionStatus = DownloadPermissionStatus.UNKNOWN,
            downloadPermissionEvidence = pageUrl,
            downloadPermissionReason = "曲目许可为 CC BY 4.0，但项目下载授权未逐曲核验，不自动允许下载",
        ),
    )

    companion object {
        const val ID = "yuningxi-incompetech"
        const val NAME = "玉宁熙替代 · Incompetech 开放曲库"
        const val QUALITY_LABEL = "incompetech-mp3"
        const val TAG = "yuningxi-incompetech"
        const val SOURCE_TAG = "incompetech"
        const val OPEN_CATALOG_TAG = "open-catalog"
        const val ARTIST = "Kevin MacLeod"
        const val ALBUM = "Incompetech Royalty-Free Music"
        const val LICENSE_TYPE = "CC BY"
        const val LICENSE_URL = "https://creativecommons.org/licenses/by/4.0/"
        private const val CATALOG_MAX_ATTEMPTS = 2
        private const val CATALOG_RETRY_DELAY_MS = 250L

        val INFO = ProviderInfo(providerId = ID, providerName = NAME)
        val CAPABILITIES = ProviderCapabilities(providerId = ID, providerName = NAME)
    }
}

/** K6.7：玉宁熙替代来源的注册工厂。 */
object YuningxiIncompetechProviderFactory : KotlinProviderFactory {
    override val providerId: String = YuningxiIncompetechProvider.ID
    override val info: ProviderInfo = YuningxiIncompetechProvider.INFO

    override fun create(dependencies: ProviderRuntimeDependencies): KotlinMusicProvider =
        YuningxiIncompetechProvider(dependencies.credentials, dependencies.http.client)
}
