package org.feeluown.mobile.provider.community

import io.ktor.client.HttpClient
import kotlinx.coroutines.CancellationException
import org.feeluown.mobile.DownloadPermissionStatus
import org.feeluown.mobile.MusicTrack
import org.feeluown.mobile.PlaybackPayload
import org.feeluown.mobile.ProviderCapabilities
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
 * 统一音乐源目标的 K6.7 独立替代来源：Wikimedia Commons 中文传统音乐。
 *
 * 使用公开 MediaWiki API 与 `Chinese traditional music` 分类，不读取统一音乐源历史脚本，
 * 不使用登录或会员能力。已完成桌面真实搜索、重取、Range 206 与本机解码验证，
 * 但本机直连 Commons / upload.wikimedia.org 失败，证据经由本机代理（remote=127.0.0.1），
 * 不得写成直连或中国大陆网络成功；已进入默认配置 v4 默认启用集合。
 */
class TongyiWikimediaProvider(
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

    private val api = WikimediaCommonsCatalogApi(httpClient)

    override suspend fun search(keyword: String): ProviderSearchResults {
        val result = try {
            api.search(keyword)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return ProviderSearchResults(
                failure = org.feeluown.mobile.ProviderFailure(
                    kind = org.feeluown.mobile.ProviderFailureKind.Unknown,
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
        val pageId = track.id.removePrefix("$ID:")
        if (pageId.isBlank() || pageId == track.id) return null
        val fresh = try {
            api.trackByPageId(pageId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        } ?: return null
        return PlaybackPayload(
            url = fresh.audioUrl,
            title = fresh.name.ifBlank { track.title },
            artists = fresh.artist.ifBlank { track.artists },
            album = fresh.album.ifBlank { track.album },
            headers = mapOf("User-Agent" to USER_AGENT),
            durationMs = fresh.durationSeconds?.times(1000L) ?: track.durationMs,
            source = ID,
            audioQuality = QUALITY_LABEL,
            providerName = NAME,
        )
    }

    private fun CommunityFailure.toProviderFailure(): org.feeluown.mobile.ProviderFailure? = when (this) {
        CommunityFailure.None -> null
        CommunityFailure.Network -> org.feeluown.mobile.ProviderFailure(
            kind = org.feeluown.mobile.ProviderFailureKind.Network,
            providerId = ID,
        )

        CommunityFailure.RateLimited -> org.feeluown.mobile.ProviderFailure(
            kind = org.feeluown.mobile.ProviderFailureKind.RateLimited,
            providerId = ID,
        )
        CommunityFailure.Upstream -> org.feeluown.mobile.ProviderFailure(
            kind = org.feeluown.mobile.ProviderFailureKind.UpstreamContractChanged,
            providerId = ID,
        )
    }

    private fun WikimediaCommonsTrack.toMusicTrack(): MusicTrack {
        val license = standardLicense
        val licenseType = license?.let { ccLicenseDisplayName(it.code) }
            ?: licenseName?.takeIf { isPublicDomain }?.let { "Public domain" }
            ?: "UNKNOWN"
        return track(
            identifier = pageId,
            title = name,
            artists = artist,
            album = album,
            durationMs = durationSeconds?.times(1000L),
            providerUrl = pageUrl,
        ).copy(
            providerTags = buildList {
                add(TAG)
                add(SOURCE_TAG)
                add("target:tongyi")
                add("coverage:chinese-traditional-open-audio")
                add("source-identity:commons:$pageId")
                add("commons-title:$title")
                license?.let { add("cc:${it.code}") }
            },
            license = TrackLicense(
                licenseType = licenseType,
                licenseUrl = licenseUrl,
                attribution = "Wikimedia Commons：$name；作者 $artist；许可 $licenseType；文件页 $pageUrl",
                playLicense = license != null || isPublicDomain,
                downloadLicense = false,
                commercialUseAllowed = license != null && "NC" !in license.code,
                derivativesAllowed = license != null && "ND" !in license.code,
                redistributionAllowed = license != null || isPublicDomain,
                licenseVerifiedAt = null,
                licenseSource = "commons:imageinfo:extmetadata",
                personalCopyAllowed = false,
                platformDownloadAllowed = false,
                downloadPermissionStatus = DownloadPermissionStatus.UNKNOWN,
                downloadPermissionEvidence = pageUrl,
                downloadPermissionReason = "Commons 文件许可不等于 App 缓存/下载条款，下载权限未核验",
            ),
        )
    }

    companion object {
        const val ID = "tongyi-wikimedia"
        const val NAME = "统一音乐源替代 · Wikimedia Commons 中文传统音频"
        const val QUALITY_LABEL = "Commons 原始音频"
        const val TAG = "tongyi-wikimedia"
        const val SOURCE_TAG = "wikimedia-commons"
        const val USER_AGENT = WikimediaCommonsCatalogApi.USER_AGENT

        val INFO = ProviderInfo(providerId = ID, providerName = NAME)
        val CAPABILITIES = ProviderCapabilities(providerId = ID, providerName = NAME)
    }
}

/** K6.7：统一音乐源替代来源的注册工厂。 */
object TongyiWikimediaProviderFactory : KotlinProviderFactory {
    override val providerId: String = TongyiWikimediaProvider.ID
    override val info: ProviderInfo = TongyiWikimediaProvider.INFO

    /** 创建生产实例；已完成桌面验收并进入默认启用集合，用户仍可在设置页关闭。 */
    override fun create(dependencies: ProviderRuntimeDependencies): KotlinMusicProvider =
        TongyiWikimediaProvider(dependencies.credentials, dependencies.http.client)
}
