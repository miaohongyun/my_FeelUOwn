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
 * K6.9 溯音替代 Provider。
 *
 * 使用 Internet Archive `audio_music` 馆藏中明确公有领域的音频，独立 ID、独立检索式、
 * 独立来源标签；只开放播放，不把播放许可推导成下载许可。
 */
class SuyinAudioMusicProvider(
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
    private val api = SuyinAudioMusicCatalogApi(httpClient)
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
        var fresh: OpenCollectionTrack? = null
        repeat(METADATA_MAX_ATTEMPTS) { attempt ->
            try {
                fresh = api.trackByKey(rawKey)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                fresh = null
            }
            if (fresh != null) return@repeat
            if (attempt < METADATA_MAX_ATTEMPTS - 1) delay(METADATA_RETRY_DELAY_MS)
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

    private fun OpenCollectionTrack.toMusicTrack(): MusicTrack = track(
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
            add("target:suyin")
            add("coverage:open-music-collection")
            add("source-identity:internet-archive-audio-music:$id")
            add("original-file:$fileName")
            add("rights-status:${rightsStatus.name}")
            add("rights-basis:${rightsBasis.name}")
        },
        license = TrackLicense(
            licenseType = licenseInfo.displayName,
            licenseUrl = licenseInfo.url,
            attribution = "Internet Archive audio_music：$album / $name；作者 $artist；许可 ${licenseInfo.displayName}；" +
                "权利依据 $rightsBasis；$rightsEvidence；证据来源 ${rightsEvidenceRecord?.evidenceSource.orEmpty()}",
            playLicense = playable,
            downloadLicense = false,
            commercialUseAllowed = iaCommercialUseAllowed(licenseInfo, rightsBasis),
            derivativesAllowed = iaDerivativesAllowed(licenseInfo, rightsBasis),
            redistributionAllowed = playable,
            licenseVerifiedAt = rightsEvidenceRecord?.verifiedAt,
            licenseSource = "internet-archive:audio_music:licenseurl+rights-evidence",
            personalCopyAllowed = false,
            platformDownloadAllowed = false,
            downloadPermissionStatus = DownloadPermissionStatus.UNKNOWN,
            downloadPermissionEvidence = pageUrl,
            downloadPermissionReason = "audio_music 馆藏只完成公开播放核验，下载权限未逐曲核验",
        ),
    )

    companion object {
        const val ID = "suyin-audiomusic"
        const val NAME = "溯音替代 · Internet Archive audio_music 开放馆藏"
        const val QUALITY_LABEL = "开放馆藏原始音频"
        const val TAG = "suyin-audiomusic"
        const val SOURCE_TAG = "internet-archive"
        const val USER_AGENT = SuyinAudioMusicCatalogApi.USER_AGENT
        private const val METADATA_MAX_ATTEMPTS = 2
        private const val METADATA_RETRY_DELAY_MS = 250L
        val INFO = ProviderInfo(providerId = ID, providerName = NAME)
        val CAPABILITIES = ProviderCapabilities(providerId = ID, providerName = NAME)
    }
}

/** K6.9：溯音替代来源注册工厂。 */
object SuyinAudioMusicProviderFactory : KotlinProviderFactory {
    override val providerId: String = SuyinAudioMusicProvider.ID
    override val info: ProviderInfo = SuyinAudioMusicProvider.INFO
    override fun create(dependencies: ProviderRuntimeDependencies): KotlinMusicProvider =
        SuyinAudioMusicProvider(dependencies.credentials, dependencies.http.client)
}

/**
 * K6.9 音乐下载器 V6 合法路径 Provider。
 *
 * 只处理 `opensource_audio` 馆藏中明确 Public Domain Mark / CC0 的单曲；
 * 下载决策仍由统一 [org.feeluown.mobile.evaluateDownloadPermission] 依据结构化许可判断，
 * 本 Provider 只在证据充分时写入逐曲下载字段。
 */
class V6LegalDownloadProvider(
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
    private val api = OpenSourceAudioDownloadCatalogApi(httpClient)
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
        var fresh: OpenCollectionTrack? = null
        repeat(METADATA_MAX_ATTEMPTS) { attempt ->
            try {
                fresh = api.trackByKey(rawKey)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                fresh = null
            }
            if (fresh != null) return@repeat
            if (attempt < METADATA_MAX_ATTEMPTS - 1) delay(METADATA_RETRY_DELAY_MS)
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

    private fun OpenCollectionTrack.toMusicTrack(): MusicTrack = track(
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
            add("target:music-downloader-v6")
            add("coverage:legal-download")
            add("source-identity:internet-archive-opensource-audio:$id")
            add("original-file:$fileName")
            add("rights-status:${rightsStatus.name}")
            add("rights-basis:${rightsBasis.name}")
            add(if (downloadAllowed) "download-license:allow" else "download-license:unknown")
        },
        license = TrackLicense(
            licenseType = licenseInfo.displayName,
            licenseUrl = licenseInfo.url,
            attribution = "Internet Archive opensource_audio：$album / $name；作者 $artist；原始文件 $fileName；" +
                "许可 ${licenseInfo.displayName}（${licenseInfo.url.orEmpty()}）；权利依据 $rightsBasis；$rightsEvidence",
            playLicense = playable,
            downloadLicense = downloadAllowed,
            commercialUseAllowed = downloadAllowed && iaCommercialUseAllowed(licenseInfo, rightsBasis),
            derivativesAllowed = downloadAllowed && iaDerivativesAllowed(licenseInfo, rightsBasis),
            redistributionAllowed = downloadAllowed && playable,
            licenseVerifiedAt = rightsEvidenceRecord?.verifiedAt,
            licenseSource = "internet-archive:opensource_audio:licenseurl+rights-evidence",
            personalCopyAllowed = downloadAllowed,
            platformDownloadAllowed = downloadAllowed,
            downloadPermissionStatus = if (downloadAllowed) {
                iaDownloadPermissionStatus(licenseInfo, rightsBasis)
            } else {
                DownloadPermissionStatus.UNKNOWN
            },
            downloadPermissionEvidence = if (downloadAllowed) {
                "$downloadEvidence；页面 $pageUrl；作者 $artist；原始文件 $fileName"
            } else {
                "页面 $pageUrl；权利状态 ${rightsStatus.name}；$rightsEvidence"
            },
            downloadPermissionReason = if (downloadAllowed) {
                null
            } else {
                "仅作品与录音依据充分且许可允许个人保存的条目可下载，其余 UNKNOWN 默认拒绝"
            },
        ),
    )

    companion object {
        const val ID = "music-downloader-v6-legal"
        const val NAME = "音乐下载器 V6 合法下载 · Internet Archive 公有领域音频"
        const val QUALITY_LABEL = "开放馆藏原始音频"
        const val TAG = "music-downloader-v6-legal"
        const val SOURCE_TAG = "internet-archive"
        const val USER_AGENT = OpenSourceAudioDownloadCatalogApi.USER_AGENT
        private const val METADATA_MAX_ATTEMPTS = 2
        private const val METADATA_RETRY_DELAY_MS = 250L
        val INFO = ProviderInfo(providerId = ID, providerName = NAME)
        val CAPABILITIES = ProviderCapabilities(providerId = ID, providerName = NAME)
    }
}

/** K6.9：音乐下载器 V6 合法下载来源注册工厂。 */
object V6LegalDownloadProviderFactory : KotlinProviderFactory {
    override val providerId: String = V6LegalDownloadProvider.ID
    override val info: ProviderInfo = V6LegalDownloadProvider.INFO
    override fun create(dependencies: ProviderRuntimeDependencies): KotlinMusicProvider =
        V6LegalDownloadProvider(dependencies.credentials, dependencies.http.client)
}
