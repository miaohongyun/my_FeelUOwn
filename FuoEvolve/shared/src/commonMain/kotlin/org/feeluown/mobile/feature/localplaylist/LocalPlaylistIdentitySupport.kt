package org.feeluown.mobile

/** 歌单条目替代线路的界面文案：本次播放使用严格替代候选时必须明确展示。 */
const val LOCAL_PLAYLIST_SUBSTITUTE_LABEL = "正在使用替代线路"

/** 标记当前播放对象是歌单来源失效后的严格替代候选；只用于本次播放，绝不写回歌单文件。 */
const val LOCAL_PLAYLIST_SUBSTITUTE_TAG = "local-playlist-substitute"

/**
 * 替代候选重搜不得查询的社区脚本、纯试听片段与历史零可播来源。
 *
 * K6.24-E（计划书 E.4）：用户已启用的中文聚合源（stellarwave/quandouya/publicweb）允许作为歌单替代候选，
 * 是否真正可选仍由严格录音身份/版本门禁与播放链预检决定；排除项只保留脚本与纯试听/零可播历史来源。
 * 不临时打开用户未启用的来源（候选查询只遍历启用集合）。
 */
val LOCAL_PLAYLIST_SUBSTITUTE_EXCLUDED_PROVIDER_IDS = setOf(
    "lxscript",
    "xinghai-historical",
    "yiyin-chinesepop",
    "nianxin-preview",
    "apple-music-preview",
)

/**
 * 取曲目真正的 Provider ID，用于和用户启用集合比较。
 *
 * 生产搜索结果的 providerId 是 `providerId:trackId` 完整资源 ID，source 才是 Provider ID；
 * 若直接拿完整资源 ID 去比对启用集合，严格候选会被全部误拒。
 */
fun MusicTrack.providerIdentity(): String {
    val fromSource = source.trim()
    if (fromSource.isNotBlank()) return fromSource
    val resource = (providerId ?: id).trim()
    return resource.substringBefore(':').trim().ifBlank { resource }
}

/** 当前曲目是否为歌单来源失效后选中的严格替代候选。 */
fun MusicTrack.isLocalPlaylistSubstitute(): Boolean =
    providerTags.any { it == LOCAL_PLAYLIST_SUBSTITUTE_TAG }

/** 歌单条目的来源解析结果：原来源可用、严格身份替代候选，或明确暂不可播。 */
sealed interface LocalPlaylistSourceResolution {
    data class OriginalAvailable(val uri: String) : LocalPlaylistSourceResolution
    data class StrictCandidate(val track: MusicTrack) : LocalPlaylistSourceResolution
    data class TemporarilyUnplayable(val reason: String) : LocalPlaylistSourceResolution
}

/** K6.22-C：歌单统一身份绑定、来源失效严格重搜与跨来源混排准入。 */
object LocalPlaylistIdentitySupport {
    const val TEMPORARY_UNPLAYABLE_REASON = "原音乐来源暂不可用，未找到身份严格匹配的替代线路，歌曲已保留在歌单中"

    /** 为旧歌单条目补齐统一录音键；标题或歌手缺失时保持 null，绝不臆造全局键。 */
    fun enrichTrack(track: LocalPlaylistTrack): LocalPlaylistTrack {
        if (!track.recordingKey.isNullOrBlank() && track.recordingKey.startsWith("lib-rec-")) return track
        if (track.providerId == LOCAL_PLAYLIST_LOCAL_PROVIDER_ID) return track
        if (track.title.isBlank() || track.artists.isBlank()) return track
        val key = LibraryTrackIdentityResolver.recordingKeyFor(
            title = track.title,
            artists = track.artists,
            album = track.album.takeIf { it.isNotBlank() },
            providerId = track.providerId,
            trackId = track.identifier,
        )
        return if (key.startsWith("lib-rec-src-")) track else track.copy(recordingKey = key)
    }

    /**
     * 原 Provider 失效时保留歌单条目，按统一录音键在用户启用来源中重搜严格完整候选；
     * 找不到明确提示暂不可播，绝不静默删除条目。
     */
    fun resolveMissingSourceCandidate(
        item: LocalPlaylistTrack,
        sourceStillAvailable: Boolean,
        enabledProviderIds: Set<String>,
        candidates: List<MusicTrack>,
    ): LocalPlaylistSourceResolution {
        if (sourceStillAvailable) {
            return LocalPlaylistSourceResolution.OriginalAvailable(item.uri)
        }
        val targetKey = enrichTrack(item).recordingKey
            ?: return LocalPlaylistSourceResolution.TemporarilyUnplayable(
                "原音乐来源暂不可用，且歌单条目缺少可用于严格匹配的歌曲信息",
            )
        val strict = candidates.firstOrNull { candidate ->
            val provider = candidate.providerIdentity()
            provider in enabledProviderIds &&
                provider !in LOCAL_PLAYLIST_SUBSTITUTE_EXCLUDED_PROVIDER_IDS &&
                !isPreviewCandidate(candidate) &&
                LibraryTrackIdentityResolver.ofTrack(candidate, isPreview = false).recordingKey == targetKey
        }
        return if (strict != null) {
            LocalPlaylistSourceResolution.StrictCandidate(strict)
        } else {
            LocalPlaylistSourceResolution.TemporarilyUnplayable(TEMPORARY_UNPLAYABLE_REASON)
        }
    }

    /** 跨来源与本地混排准入：本地/已下载曲目始终允许，在线来源必须属于用户启用集合。 */
    fun canAddTrack(track: MusicTrack, enabledProviderIds: Set<String>): Boolean = when (track.sourceType) {
        TrackSourceType.LocalMediaStore, TrackSourceType.Downloaded -> true
        TrackSourceType.Provider -> {
            val provider = track.providerIdentity()
            provider.isNotBlank() && provider in enabledProviderIds && !track.isUnavailable
        }
    }

    private fun isPreviewCandidate(track: MusicTrack): Boolean =
        track.providerTags.any { it.contains("试听", ignoreCase = true) || it.equals("preview", ignoreCase = true) } ||
            (track.durationMs != null && track.durationMs!! in 1..60_000L &&
                track.title.contains("试听", ignoreCase = true))
}
