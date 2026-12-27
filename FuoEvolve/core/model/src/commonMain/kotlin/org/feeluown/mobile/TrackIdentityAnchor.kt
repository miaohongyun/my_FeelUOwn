package org.feeluown.mobile

import kotlin.math.abs

/**
 * K6.25-A 身份锚点匹配结果。
 *
 * - [score]：0~1 的综合相关度（标题 0~0.5 + 歌手 0~0.4 + 时长 0~0.1）；
 * - [isIdentityMatch]：标题、歌手、版本、时长四项全部通过，才算是目标原唱录音；
 * - [isCoverMismatch]：候选歌手与锚点歌手无交集（或标题带他人原唱标注），判为翻唱；
 * - [reason]：可观测的判定依据，供日志/证据/测试断言使用。
 */
data class AnchorMatchResult(
    val score: Double,
    val isIdentityMatch: Boolean,
    val isCoverMismatch: Boolean,
    val reason: String,
)

/**
 * K6.25-A 目标身份锚点：从用户搜索词或用户点击的曲目生成，供搜索排序、
 * 跨平台 `platformIds` 绑定门禁、跨源智能替换防翻唱共用。
 *
 * 设计原则：
 * - 纯 Kotlin、无 IO、可确定性单测；
 * - 用户搜索词明确带歌手名时（如「周杰伦 晴天」），歌手匹配权重最高；
 * - 翻唱判定只看歌手集合是否有交集与标题「原唱 XXX」标注，不依赖标题相似度；
 * - 版本标记（Live/伴奏/Remix/翻唱等）不一致直接判为非同一录音。
 */
data class TrackIdentityAnchor(
    val normalizedTitle: String,
    val artistKeys: Set<String>,
    val expectedDurationMs: Long? = null,
    val versionKinds: Set<SongVersionKind> = emptySet(),
) {
    /**
     * 判断一个候选（标题/歌手/专辑/时长）是否与本锚点指向同一首原唱录音。
     */
    fun match(
        title: String,
        artists: String,
        album: String? = null,
        durationMs: Long? = null,
    ): AnchorMatchResult {
        val candidateTitle = CatalogTextNormalizer.normalizeTitle(title)
        val candidateArtistKeys = artistKeysOf(artists)
        val annotationCover = SongVersionMatcher.isCoverAnnotation(title, artists)
        val candidateVersions = SongVersionMatcher.kindsOf(title, album) +
            if (annotationCover) setOf(SongVersionKind.COVER) else emptySet()

        val titleScore = titleScore(candidateTitle)
        val titleMatched = titleScore >= 0.4

        val artistMatched: Boolean
        val artistScore: Double
        if (artistKeys.isEmpty()) {
            // 搜索词锚点：候选歌手出现在查询词里说明用户明确点了歌手；否则中性处理。
            val matchedInQuery = candidateArtistKeys.any { key ->
                key.isNotBlank() && normalizedTitle.contains(key)
            }
            when {
                candidateArtistKeys.isEmpty() -> {
                    artistScore = 0.05
                    artistMatched = true
                }
                matchedInQuery -> {
                    artistScore = 0.35
                    artistMatched = true
                }
                else -> {
                    artistScore = 0.15
                    artistMatched = true
                }
            }
        } else {
            val intersection = artistKeys.intersect(candidateArtistKeys)
            when {
                intersection.isNotEmpty() && artistKeys == candidateArtistKeys -> {
                    artistScore = 0.4
                    artistMatched = true
                }
                intersection.isNotEmpty() -> {
                    artistScore = 0.35
                    artistMatched = true
                }
                candidateArtistKeys.isEmpty() -> {
                    artistScore = 0.05
                    artistMatched = true
                }
                else -> {
                    artistScore = 0.0
                    artistMatched = false
                }
            }
        }

        val coverByArtist = artistKeys.isNotEmpty() &&
            candidateArtistKeys.isNotEmpty() &&
            artistKeys.intersect(candidateArtistKeys).isEmpty() &&
            !isEnsembleArtist(artists)
        val isCoverMismatch = annotationCover || coverByArtist

        val versionConflict = versionKinds != candidateVersions

        var durationScore = 0.05
        var durationConflict = false
        if (expectedDurationMs != null && durationMs != null && expectedDurationMs > 0 && durationMs > 0) {
            val delta = abs(expectedDurationMs - durationMs)
            val threshold = maxOf(3_000L, (expectedDurationMs * 0.02).toLong())
            when {
                delta <= threshold -> durationScore = 0.1
                delta > 15_000L -> {
                    durationScore = 0.0
                    durationConflict = true
                }
                else -> durationScore = 0.04
            }
        }

        val identityMatch = titleMatched && artistMatched && !versionConflict && !durationConflict && !isCoverMismatch
        val rawScore = (titleScore + artistScore + durationScore).coerceIn(0.0, 1.0)
        val score = if (isCoverMismatch) rawScore * 0.5 else rawScore
        val reason = buildString {
            append("title=$titleScore")
            append(",artist=$artistScore")
            append(",versionConflict=$versionConflict")
            append(",durationConflict=$durationConflict")
            append(",cover=$isCoverMismatch")
        }
        return AnchorMatchResult(
            score = score,
            isIdentityMatch = identityMatch,
            isCoverMismatch = isCoverMismatch,
            reason = reason,
        )
    }

    /**
     * K6.25-A：跨平台 `platformIds` 绑定门禁。
     *
     * 与 [match] 的差异：专辑名里附带的 Live 差异（如一张专辑叫《叶惠美 (Live)》）
     * 不应阻止同一标题、同一歌手、时长一致的跨平台条目绑定；但翻唱标注、歌手无交集、
     * 时长差超过 `max(3s, 2%)`、以及 COVER/伴奏等硬版本冲突必须拒绝。
     */
    fun isBindable(
        title: String,
        artists: String,
        album: String? = null,
        durationMs: Long? = null,
    ): Boolean {
        val candidateTitle = CatalogTextNormalizer.normalizeTitle(title)
        if (titleScore(candidateTitle) < 0.4) return false
        if (SongVersionMatcher.isCoverAnnotation(title, artists)) return false
        val candidateArtists = artistKeysOf(artists)
        if (artistKeys.isNotEmpty() && candidateArtists.isNotEmpty()) {
            if (artistKeys.intersect(candidateArtists).isEmpty() && !isEnsembleArtist(artists)) return false
        }
        val hardKinds = setOf(SongVersionKind.COVER, SongVersionKind.INSTRUMENTAL, SongVersionKind.KARAOKE)
        val anchorHard = versionKinds.intersect(hardKinds)
        val candidateHard = SongVersionMatcher.kindsOf(title, album).intersect(hardKinds)
        if (anchorHard != candidateHard) return false
        if (expectedDurationMs != null && durationMs != null && expectedDurationMs > 0 && durationMs > 0) {
            val delta = abs(expectedDurationMs - durationMs)
            val threshold = maxOf(3_000L, (expectedDurationMs * 0.02).toLong())
            if (delta > threshold) return false
        }
        return true
    }

    /** 标题匹配分：相等 0.5；互为包含 0.45；token 交集按比例 0~0.3。 */
    private fun titleScore(candidateTitle: String): Double {
        if (normalizedTitle.isBlank() || candidateTitle.isBlank()) return 0.0
        if (normalizedTitle == candidateTitle) return 0.5
        if (candidateTitle.length >= 2 &&
            (normalizedTitle.contains(candidateTitle) || candidateTitle.contains(normalizedTitle))
        ) {
            return 0.45
        }
        val anchorTokens = normalizedTitle.split(' ').filter { it.isNotBlank() }
        val candidateTokens = candidateTitle.split(' ').filter { it.isNotBlank() }
        if (anchorTokens.isEmpty() || candidateTokens.isEmpty()) return 0.0
        val intersection = anchorTokens.toSet().intersect(candidateTokens.toSet()).size
        if (intersection == 0) return 0.0
        val ratio = intersection.toDouble() / maxOf(anchorTokens.size, candidateTokens.size)
        return 0.3 * ratio
    }

    companion object {
        /** 多人合唱/群星合辑场景，不按翻唱处理。 */
        private val ENSEMBLE_MARKERS = listOf("群星", "合唱", "合辑", "various", "v.a.", "va ", "群星合唱")

        fun fromQuery(query: String): TrackIdentityAnchor {
            val normalized = CatalogTextNormalizer.normalizeTitle(query)
            return TrackIdentityAnchor(
                normalizedTitle = normalized,
                artistKeys = emptySet(),
                expectedDurationMs = null,
                versionKinds = SongVersionMatcher.kindsOf(query),
            )
        }

        fun fromMetadata(
            title: String,
            artists: String,
            album: String? = null,
            durationMs: Long? = null,
        ): TrackIdentityAnchor {
            val annotationCover = SongVersionMatcher.isCoverAnnotation(title, artists)
            return TrackIdentityAnchor(
                normalizedTitle = CatalogTextNormalizer.normalizeTitle(title),
                artistKeys = artistKeysOf(artists),
                expectedDurationMs = durationMs?.takeIf { it > 0 },
                versionKinds = SongVersionMatcher.kindsOf(title, album) +
                    if (annotationCover) setOf(SongVersionKind.COVER) else emptySet(),
            )
        }

        fun fromTrack(track: MusicTrack): TrackIdentityAnchor = fromMetadata(
            title = track.originalTitle ?: track.title,
            artists = track.originalArtists ?: track.artists,
            album = track.originalAlbum ?: track.album,
            durationMs = track.durationMs,
        )

        /** 多歌手拆分归一化：分隔符、繁简、全半角统一，返回去重后的歌手集合。 */
        fun artistKeysOf(artists: String): Set<String> {
            if (artists.isBlank()) return emptySet()
            return ARTIST_SPLIT_REGEX.split(artists)
                .map { CatalogTextNormalizer.normalizeText(it) }
                .filter { it.isNotBlank() }
                .toSet()
        }

        private fun isEnsembleArtist(artists: String): Boolean {
            val lower = artists.lowercase()
            return ENSEMBLE_MARKERS.any { lower.contains(it) }
        }

        private val ARTIST_SPLIT_REGEX =
            Regex("(?i)\\s*(?:、|/|\\\\|,|，|&|；|;| feat\\.?\\s+| ft\\.?\\s+| featuring\\s+)\\s*")
    }
}
