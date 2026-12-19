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
 * 星海音乐源替代实现（K6.8）：Internet Archive `78rpm` 馆藏里带许可的中文历史录音。
 *
 * 只读取公开元数据与静态音频，不执行星海历史脚本、不复用历史卡密或凭据；
 * 星海历史候选仍为 SOURCE_NOT_FOUND，本 Provider 只是独立开放曲库替代。
 * 曲库内容（早期中文唱片/民族器乐/戏曲）与 K6.8 中文流行、K6.7 民族器乐语境均不同。
 * 网络证据为本机代理（remote=127.0.0.1），不得写成直连或中国大陆网络成功。
 */
class XinghaiHistoricalProvider(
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

    private val api = ChineseHistoricalCatalogApi(httpClient)
    /** K6.9：播放链路独立关闭自动重定向，逐跳校验 Internet Archive 主机。 */
    private val audioClient = httpClient.config { followRedirects = false }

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
        var fresh: ChineseHistoricalTrack? = null
        for (attempt in 1..METADATA_MAX_ATTEMPTS) {
            try {
                fresh = api.trackByKey(rawKey)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                fresh = null
            }
            if (fresh?.audioUrl?.isNotBlank() == true) break
            if (attempt < METADATA_MAX_ATTEMPTS) delay(METADATA_RETRY_DELAY_MS)
        }
        val resolved = fresh ?: return null
        // K6.10：受控 GET 逐跳校验并固定最终存储节点地址，播放器不再自动跟随未校验重定向。
        val resolution = resolveInternetArchiveAudioUrl(
            client = audioClient,
            rawUrl = resolved.audioUrl,
            headers = mapOf("User-Agent" to USER_AGENT),
        )
        val finalUrl = (resolution as? IaAudioResolution.Allowed)?.finalUrl ?: return null
        return PlaybackPayload(
            url = finalUrl,
            urlResolvedByControlledNetwork = true,
            title = resolved.name.ifBlank { track.title },
            artists = resolved.artist.ifBlank { track.artists },
            album = resolved.album.ifBlank { track.album },
            headers = mapOf("User-Agent" to USER_AGENT),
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

    private fun ChineseHistoricalTrack.toMusicTrack(): MusicTrack {
        val license = licenseInfo.standardCc
        val licenseType = licenseInfo.displayName
        return track(
            identifier = id,
            title = name,
            artists = artist,
            album = album,
            durationMs = durationSeconds?.times(1000L),
            providerUrl = pageUrl,
        ).copy(
            providerTags = buildList {
                add(TAG)
                add(SOURCE_TAG)
                add("target:xinghai")
                add("coverage:chinese-historical-recording")
                add("source-identity:internet-archive-78rpm:$id")
                add("original-file:$fileName")
                add("rights-status:${rightsStatus.name}")
                add("rights-basis:${rightsBasis.name}")
                license?.let { add("cc:${it.code}") }
                if (licenseInfo.kind == IaLicenseKind.PUBLIC_DOMAIN_MARK) add("rights:public-domain-mark")
            },
            license = TrackLicense(
                licenseType = licenseType,
                licenseUrl = licenseInfo.url,
                attribution = "Internet Archive 78rpm：$album / $name；作者 $artist；许可 $licenseType；" +
                    "权利依据 $rightsBasis；$rightsEvidence；证据来源 ${rightsEvidenceRecord?.evidenceSource.orEmpty()}",
                playLicense = playable,
                downloadLicense = false,
                commercialUseAllowed = iaCommercialUseAllowed(licenseInfo, rightsBasis),
                derivativesAllowed = iaDerivativesAllowed(licenseInfo, rightsBasis),
                redistributionAllowed = playable,
                licenseVerifiedAt = rightsEvidenceRecord?.verifiedAt,
                licenseSource = "internet-archive:78rpm:licenseurl+rights-evidence",
                personalCopyAllowed = false,
                platformDownloadAllowed = false,
                downloadPermissionStatus = DownloadPermissionStatus.UNKNOWN,
                downloadPermissionEvidence = pageUrl,
                downloadPermissionReason = "78rpm 条目级许可与馆藏语境不等于平台下载条款，下载权限未逐曲核验",
            ),
        )
    }

    companion object {
        const val ID = "xinghai-historical"
        const val NAME = "星海音乐源替代 · Internet Archive 中文历史录音"
        const val QUALITY_LABEL = "历史录音原始音频"
        const val TAG = "xinghai-historical"
        const val SOURCE_TAG = "internet-archive"
        const val USER_AGENT = ChineseHistoricalCatalogApi.USER_AGENT
        private const val METADATA_MAX_ATTEMPTS = 2
        private const val METADATA_RETRY_DELAY_MS = 250L

        val INFO = ProviderInfo(providerId = ID, providerName = NAME)
        val CAPABILITIES = ProviderCapabilities(providerId = ID, providerName = NAME)
    }
}

/** K6.8：星海中文历史录音替代来源的注册工厂。 */
object XinghaiHistoricalProviderFactory : KotlinProviderFactory {
    override val providerId: String = XinghaiHistoricalProvider.ID
    override val info: ProviderInfo = XinghaiHistoricalProvider.INFO

    /** 创建生产实例；已完成桌面验收并进入默认启用集合，用户仍可在设置页关闭。 */
    override fun create(dependencies: ProviderRuntimeDependencies): KotlinMusicProvider =
        XinghaiHistoricalProvider(dependencies.credentials, dependencies.http.client)
}
