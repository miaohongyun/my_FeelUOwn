package org.feeluown.mobile.lossless

import org.feeluown.mobile.AudioQualityPolicy
import org.feeluown.mobile.DownloadQualityResolver
import org.feeluown.mobile.MusicTrack
import org.feeluown.mobile.PlaybackPayload
import org.feeluown.mobile.PlaybackProviderPort
import org.feeluown.mobile.PlaybackUnifiedRouteDiagnosticPort
import org.feeluown.mobile.PlaybackUnifiedRouteSnapshot
import org.feeluown.mobile.UnavailablePlaybackPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.time.TimeSource

/**
 * K6.31 FIX-K631-3：无损增强等待的内部软预算必须小于播放服务 8s 硬超时。
 *
 * 原实现串行先跑原音源解析（1–4s）再等默认 10s 无损，外层 8s `withTimeoutOrNull` 到点会把
 * 已解析好的原音源一起取消并抛「音频资源加载超时」；后台无损会话随后失败又写入 10 分钟退避，
 * 造成「首点 8s 超时、重搜 1–2s 秒开」的假象。预留 1s 安全余量确保总能把原音源交还 Service。
 */
internal const val PLAYBACK_RESOLVE_SOFT_BUDGET_MS = 7_000L

/** 原音源已就绪时，无损额外等待不足该下限就不值得拖延起播，直接放原音源。 */
internal const val MIN_LOSSLESS_EXTRA_WAIT_MS = 1_200L

/**
 * 计算本次无损增强允许阻塞等待的最大毫秒数（0 表示只尝试已就绪结果，不阻塞）。
 *
 * - [hasOriginalPayload] 为 true：无损只是增强，等待预算取 `configuredWaitMs` 与剩余软预算的较小值，
 *   且小于 [minExtraWaitMs] 时归零，保证立即返回原音源；
 * - [hasOriginalPayload] 为 false：原解析失败，无损是唯一可用来源，允许用满剩余软预算尝试，
 *   预算耗尽后也能把原始解析异常（如 NO_SOURCE）而非外层泛化超时抛回上层。
 */
internal fun losslessPlaybackWaitBudgetMs(
    elapsedBaseMs: Long,
    hasOriginalPayload: Boolean,
    configuredWaitMs: Long,
    totalSoftBudgetMs: Long = PLAYBACK_RESOLVE_SOFT_BUDGET_MS,
    minExtraWaitMs: Long = MIN_LOSSLESS_EXTRA_WAIT_MS,
): Long {
    val remainingMs = (totalSoftBudgetMs - elapsedBaseMs.coerceAtLeast(0L)).coerceAtLeast(0L)
    val bounded = minOf(configuredWaitMs.coerceAtLeast(0L), remainingMs)
    return if (hasOriginalPayload && bounded < minExtraWaitMs) 0L else bounded
}

/**
 * 播放链路装饰器：先走原音源解析，再尝试用开放曲库中匹配的 FLAC 候选替换。
 * FLAC 容器/频谱检查属于质量筛查，不构成对原始无损母带的证明。
 *
 * - 原音源已经是 FLAC / 本地文件时直接返回，不做额外网络请求；
 * - 原音源解析失败（例如无会员）时，只要开放曲库找到无损就仍然可以播放；
 * - 找不到无损且原音源也失败时，把原始异常抛回去，保留原有的跳过/智能替换逻辑。
 */
class LosslessPlaybackProvider(
    private val delegate: PlaybackProviderPort,
    private val enhancer: LosslessEnhancer,
) : PlaybackProviderPort by delegate,
    PlaybackUnifiedRouteDiagnosticPort {
    override val unifiedRouteSnapshot =
        (delegate as? PlaybackUnifiedRouteDiagnosticPort)?.unifiedRouteSnapshot
            ?: MutableStateFlow<PlaybackUnifiedRouteSnapshot?>(null)

    override suspend fun resolve(
        track: MusicTrack,
        unavailablePolicy: UnavailablePlaybackPolicy,
        smartReplacementProviderIds: Set<String>,
        smartReplacementMinScore: Double,
        smartReplacementUseOriginalMetadata: Boolean,
        smartReplacementUseOriginalLyrics: Boolean,
    ): PlaybackPayload = resolveWithEnhancement(
        track = track,
        delegateResolve = {
            delegate.resolve(
                track = track,
                unavailablePolicy = unavailablePolicy,
                smartReplacementProviderIds = smartReplacementProviderIds,
                smartReplacementMinScore = smartReplacementMinScore,
                smartReplacementUseOriginalMetadata = smartReplacementUseOriginalMetadata,
                smartReplacementUseOriginalLyrics = smartReplacementUseOriginalLyrics,
            )
        },
    )

    /**
     * K6.25-C：显式实现 `resolveExcluding`，与 Desktop 上层策略保持一致。
     *
     * 换线场景（带 `excludedBackendKeys` 或非空 `startPositionMs`）跳过最长 10s 的
     * `losslessEnhancer` 额外搜索直接委托，避免换线时白等；正常播放仍保留无损增强。
     */
    override suspend fun resolveExcluding(
        track: MusicTrack,
        unavailablePolicy: UnavailablePlaybackPolicy,
        smartReplacementProviderIds: Set<String>,
        smartReplacementMinScore: Double,
        smartReplacementUseOriginalMetadata: Boolean,
        smartReplacementUseOriginalLyrics: Boolean,
        excludedBackendKeys: Set<String>,
        excludedCandidateTrackIds: Set<String>,
        startPositionMs: Long,
    ): PlaybackPayload {
        val directDelegate: suspend () -> PlaybackPayload = {
            delegate.resolveExcluding(
                track = track,
                unavailablePolicy = unavailablePolicy,
                smartReplacementProviderIds = smartReplacementProviderIds,
                smartReplacementMinScore = smartReplacementMinScore,
                smartReplacementUseOriginalMetadata = smartReplacementUseOriginalMetadata,
                smartReplacementUseOriginalLyrics = smartReplacementUseOriginalLyrics,
                excludedBackendKeys = excludedBackendKeys,
                excludedCandidateTrackIds = excludedCandidateTrackIds,
                startPositionMs = startPositionMs,
            )
        }
        if (excludedBackendKeys.isNotEmpty() || excludedCandidateTrackIds.isNotEmpty() || startPositionMs > 0L) {
            return directDelegate()
        }
        return resolveWithEnhancement(track, directDelegate)
    }

    private suspend fun resolveWithEnhancement(
        track: MusicTrack,
        delegateResolve: suspend () -> PlaybackPayload,
    ): PlaybackPayload {
        val startMark = TimeSource.Monotonic.markNow()
        var originalFailure: Throwable? = null
        val original = try {
            delegateResolve()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            originalFailure = error
            null
        }
        if (original != null && (enhancer.isAlreadyLossless(original) || !enhancer.isEnabled())) {
            return original
        }
        val waitBudgetMs = losslessPlaybackWaitBudgetMs(
            elapsedBaseMs = startMark.elapsedNow().inWholeMilliseconds,
            hasOriginalPayload = original != null,
            configuredWaitMs = enhancer.playbackWaitMillis(),
        )
        val enhanced = try {
            enhancer.enhanceForPlayback(track, original, maxWaitMs = waitBudgetMs)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
        if (enhanced != null) return enhanced
        original?.let { return it }
        throw originalFailure ?: IllegalStateException("无法解析播放地址：${track.title}")
    }
}

/**
 * 下载链路装饰器：最高档（无损）时优先使用开放曲库的完整校验文件。
 *
 * 用户主动下载可以多等一会儿；超时仍没有结果就回落到原解析结果，
 * 不会因为无损源不可用而让下载失败。
 */
class LosslessDownloadQualityResolver(
    private val delegate: DownloadQualityResolver,
    private val enhancer: LosslessEnhancer,
    private val timeoutMillis: Long = DOWNLOAD_LOSSLESS_TIMEOUT_MS,
) : DownloadQualityResolver {

    override suspend fun resolveWithQualityPolicy(
        track: MusicTrack,
        qualityPolicy: String,
    ): PlaybackPayload? {
        val original = try {
            delegate.resolveWithQualityPolicy(track, qualityPolicy)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
        if (!enhancer.isEnabled() || qualityPolicy != AudioQualityPolicy.Highest.policy) {
            return original
        }
        if (original.isLosslessPayload()) return original
        val entry = try {
            enhancer.findValidatedEntry(track, timeoutMillis)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        } ?: return original
        return enhancer.buildDownloadPayload(track, entry, original)
    }

    override suspend fun availableQualities(track: MusicTrack): List<String>? =
        delegate.availableQualities(track)

    private companion object {
        const val DOWNLOAD_LOSSLESS_TIMEOUT_MS = 35_000L
    }
}
