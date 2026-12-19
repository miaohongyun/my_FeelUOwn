package org.feeluown.mobile.provider.community

import io.ktor.client.HttpClient
import kotlinx.coroutines.CancellationException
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
 * Fish-Music 目标的 K6.7 独立替代来源：Openverse 开放许可音频聚合检索。
 *
 * Openverse 只是公开许可媒体的检索入口，不是 Fish-Music 历史曲库；结果保留
 * `source` 身份，许可缺失或非标准许可一律不进入结果。本机直连失败，经本机代理匿名
 * 检索中文关键词返回 result_count=0（此前亦遇到 HTTP 429 限流），未通过验收；
 * 当前只注册不默认启用，等待可用检索结果与设备专项验收。
 */
class FishMusicOpenverseProvider(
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

    private val api = OpenverseAudioCatalogApi(httpClient)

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
        val id = track.id.removePrefix("$ID:")
        if (id.isBlank() || id == track.id) return null
        val fresh = try {
            api.trackById(id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        } ?: return null
        return PlaybackPayload(
            url = fresh.audioUrl,
            title = fresh.name.ifBlank { track.title },
            artists = fresh.creator.ifBlank { track.artists },
            album = track.album,
            headers = mapOf("User-Agent" to USER_AGENT),
            durationMs = fresh.durationSeconds?.times(1000L) ?: track.durationMs,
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

    private fun OpenverseAudioTrack.toMusicTrack(): MusicTrack {
        val license = standardLicense
        val licenseType = license?.let { ccLicenseDisplayName(it.code) }
            ?: licenseCode.takeIf { isPublicDomain }?.let { "Public domain mark" }
            ?: "UNKNOWN"
        return track(
            identifier = id,
            title = name,
            artists = creator,
            album = "Openverse · $source",
            durationMs = durationSeconds?.times(1000L),
            providerUrl = pageUrl,
        ).copy(
            providerTags = buildList {
                add(TAG)
                add(SOURCE_TAG)
                add("target:fish-music")
                add("coverage:openverse-cc-audio")
                add("source-identity:openverse:$source")
                add("original-id:$id")
                license?.let { add("cc:${it.code}") }
            },
            license = TrackLicense(
                licenseType = licenseType,
                licenseUrl = licenseUrl,
                attribution = "Openverse：$name；作者 $creator；聚合来源 $source；许可 $licenseType",
                playLicense = license != null || isPublicDomain,
                downloadLicense = false,
                commercialUseAllowed = license != null && "NC" !in license.code,
                derivativesAllowed = license != null && "ND" !in license.code,
                redistributionAllowed = license != null || isPublicDomain,
                licenseVerifiedAt = null,
                licenseSource = "openverse:api:license",
                personalCopyAllowed = false,
                platformDownloadAllowed = false,
                downloadPermissionStatus = DownloadPermissionStatus.UNKNOWN,
                downloadPermissionEvidence = pageUrl ?: audioUrl,
                downloadPermissionReason = "聚合结果许可不等于平台下载条款，下载权限未核验",
            ),
        )
    }

    companion object {
        const val ID = "fish-music-openverse"
        const val NAME = "Fish-Music 替代 · Openverse 开放许可音频"
        const val QUALITY_LABEL = "开放许可聚合音频"
        const val TAG = "fish-music-openverse"
        const val SOURCE_TAG = "openverse"
        const val USER_AGENT = "FeelUOwn-K6.7-Openverse-Catalog/1.0"

        val INFO = ProviderInfo(providerId = ID, providerName = NAME)
        val CAPABILITIES = ProviderCapabilities(providerId = ID, providerName = NAME)
    }
}

/** K6.7：Fish-Music 替代来源的注册工厂。 */
object FishMusicOpenverseProviderFactory : KotlinProviderFactory {
    override val providerId: String = FishMusicOpenverseProvider.ID
    override val info: ProviderInfo = FishMusicOpenverseProvider.INFO

    /** 创建生产实例；当前不默认启用，只有用户显式选择时才参与搜索。 */
    override fun create(dependencies: ProviderRuntimeDependencies): KotlinMusicProvider =
        FishMusicOpenverseProvider(dependencies.credentials, dependencies.http.client)
}
