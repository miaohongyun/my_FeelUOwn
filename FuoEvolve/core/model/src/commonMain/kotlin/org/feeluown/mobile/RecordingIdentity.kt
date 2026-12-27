package org.feeluown.mobile

import kotlin.math.abs

/** 中文曲库文本归一化；原始标题/艺术家始终由调用方保留用于展示。 */
object CatalogTextNormalizer {
    fun normalizeTitle(value: String): String {
        val base = SongVersionMatcher.stripTrailingVersionMarkers(value)
        val withoutFeat = FEAT_PATTERN.replace(base, " ")
        return normalizeText(withoutFeat)
    }

    fun normalizeArtist(value: String): String {
        val primary = value
            .lowercase()
            .substringBefore(" feat")
            .substringBefore(" ft")
            .substringBefore(" featuring")
            .split('/', ',', '&', ';', '、', '·')
            .map(::normalizeText)
            .firstOrNull { it.isNotBlank() }
            .orEmpty()
        return primary.ifBlank { normalizeText(value) }
    }

    fun normalizeAlbum(value: String?): String = normalizeText(value.orEmpty())

    fun normalizeText(value: String): String {
        if (value.isBlank()) return ""
        val builder = StringBuilder(value.length)
        value.forEach { raw ->
            val code = raw.code
            val converted = when {
                code in FULLWIDTH_ASCII_START..FULLWIDTH_ASCII_END ->
                    (code - FULLWIDTH_OFFSET).toChar()
                code == IDEOGRAPHIC_SPACE -> ' '
                else -> raw
            }
            val simplified = TRADITIONAL_TO_SIMPLIFIED[converted] ?: converted
            val lower = simplified.lowercaseChar()
            if (lower.isLetterOrDigit()) builder.append(lower) else builder.append(' ')
        }
        return builder.toString().trim().replace(Regex("\\s+"), " ")
    }

    fun textSimilarity(left: String, right: String): Double {
        if (left.isBlank() || right.isBlank()) return 0.0
        if (left == right) return 1.0
        if (left.length >= 4 && right.length >= 4 && (left.contains(right) || right.contains(left))) {
            return 0.92
        }
        val leftTokens = left.split(' ').filter(String::isNotBlank).toSet()
        val rightTokens = right.split(' ').filter(String::isNotBlank).toSet()
        if (leftTokens.isEmpty() || rightTokens.isEmpty()) return 0.0
        val intersection = leftTokens.intersect(rightTokens).size
        val union = leftTokens.union(rightTokens).size
        return if (union == 0) 0.0 else intersection.toDouble() / union
    }

    private const val FULLWIDTH_ASCII_START = 0xFF01
    private const val FULLWIDTH_ASCII_END = 0xFF5E
    private const val FULLWIDTH_OFFSET = 0xFEE0
    private const val IDEOGRAPHIC_SPACE = 0x3000
    private val FEAT_PATTERN = Regex("(?i)\\s*[\\(（\\[【]?\\s*(feat\\.?|ft\\.?|featuring)\\b.*$")

    /** 覆盖曲库常见繁简差异的最小确定性映射；不宣称完整 OpenCC。 */
    private val TRADITIONAL_TO_SIMPLIFIED: Map<Char, Char> = mapOf(
        '愛' to '爱', '礙' to '碍', '罷' to '罢', '備' to '备', '貝' to '贝', '筆' to '笔',
        '邊' to '边', '變' to '变', '標' to '标', '別' to '别', '參' to '参', '場' to '场',
        '長' to '长', '陳' to '陈', '稱' to '称', '聲' to '声', '聽' to '听', '樂' to '乐',
        '葉' to '叶', '專' to '专', '輯' to '辑', '蕭' to '萧',
        '會' to '会', '國' to '国', '語' to '语', '臺' to '台', '灣' to '湾', '廣' to '广',
        '東' to '东', '門' to '门', '風' to '风', '雲' to '云', '夢' to '梦', '遠' to '远',
        '還' to '还', '開' to '开', '關' to '关', '點' to '点', '樣' to '样', '讓' to '让',
        '給' to '给', '從' to '从', '對' to '对', '錯' to '错', '誰' to '谁', '嗎' to '吗',
        '兒' to '儿', '裡' to '里', '裏' to '里', '當' to '当', '經' to '经', '歷' to '历',
        '錄' to '录', '製' to '制', '現' to '现', '說' to '说', '這' to '这', '個' to '个',
        '來' to '来', '時' to '时', '間' to '间', '過' to '过', '後' to '后', '麼' to '么',
        '為' to '为', '與' to '与', '無' to '无', '張' to '张', '劉' to '刘', '楊' to '杨',
        '黃' to '黄', '趙' to '赵', '吳' to '吴', '鄭' to '郑', '鄧' to '邓', '麗' to '丽',
        '華' to '华', '傑' to '杰', '倫' to '伦', '飛' to '飞', '車' to '车',
        '書' to '书', '寫' to '写', '讀' to '读', '請' to '请', '謝' to '谢',
        '親' to '亲', '寶' to '宝', '島' to '岛', '線' to '线', '網' to '网',
        '數' to '数', '碼' to '码', '視' to '视', '頻' to '频', '畫' to '画',
        '麵' to '面', '隻' to '只', '雙' to '双', '幾' to '几',
        '萬' to '万', '億' to '亿', '兩' to '两', '歲' to '岁', '淚' to '泪',
        '傷' to '伤', '癡' to '痴', '戀' to '恋', '願' to '愿',
        '記' to '记', '憶' to '忆', '懷' to '怀', '擁' to '拥',
        '離' to '离', '尋' to '寻', '問' to '问', '彈' to '弹',
    )
}

/** 录音身份匹配器。任何单一字段（尤其标题）都不能单独触发自动合并。 */
object RecordingIdentityMatcher {
    fun identityOf(candidate: CatalogTrackCandidate): RecordingIdentity {
        val versionKinds = candidate.version.kinds + SongVersionMatcher.kindsOf(
            candidate.title,
            candidate.album,
        ) + if (SongVersionMatcher.isCoverAnnotation(
                candidate.title,
                candidate.artists.joinToString(",") { it.name },
            )
        ) setOf(SongVersionKind.COVER) else emptySet()
        return RecordingIdentity(
            isrc = normalizeIsrc(candidate.isrc),
            normalizedTitle = CatalogTextNormalizer.normalizeTitle(candidate.title),
            normalizedArtists = candidate.artists
                .map { CatalogTextNormalizer.normalizeArtist(it.name) }
                .filter(String::isNotBlank)
                .toSet(),
            album = CatalogTextNormalizer.normalizeAlbum(candidate.album).takeIf(String::isNotBlank),
            durationMs = candidate.durationMs,
            releaseDate = candidate.releaseDate?.trim()?.takeIf(String::isNotBlank),
            version = RecordingVersion(versionKinds, candidate.version.editionLabel),
            audioFingerprint = candidate.audioFingerprint?.trim()?.takeIf(String::isNotBlank),
            evidence = buildList {
                add("title=${candidate.title}")
                add("version=${versionKinds.sortedBy { it.name }}")
                candidate.isrc?.takeIf(String::isNotBlank)?.let { add("isrc=$it") }
                candidate.audioFingerprint?.takeIf(String::isNotBlank)?.let { add("fingerprint=present") }
            },
        )
    }

    fun compare(left: CatalogTrackCandidate, right: CatalogTrackCandidate): RecordingMatch =
        compare(identityOf(left), identityOf(right))

    fun compare(left: RecordingIdentity, right: RecordingIdentity): RecordingMatch {
        val evidence = mutableListOf<String>()
        val versionConflict = left.version.kinds != right.version.kinds
        if (versionConflict) {
            if (left.version.kinds.isNotEmpty() && right.version.kinds.isNotEmpty()) {
                return RecordingMatch(
                    status = RecordingMatchStatus.DIFFERENT_RECORDING,
                    confidence = 0.0,
                    evidence = listOf(
                        "version_conflict:${left.version.kinds.sortedBy { it.name }} vs ${right.version.kinds.sortedBy { it.name }}",
                    ),
                )
            }
            return RecordingMatch(
                status = RecordingMatchStatus.UNCERTAIN,
                confidence = 0.35,
                evidence = listOf("version_missing_on_one_side"),
            )
        }
        if (left.version.kinds.isNotEmpty()) evidence += "version_equal:${left.version.kinds.sortedBy { it.name }}"

        if (left.isrc != null && right.isrc != null) {
            if (left.isrc == right.isrc) {
                return RecordingMatch(
                    status = RecordingMatchStatus.SAME_RECORDING,
                    confidence = 0.99,
                    evidence = evidence + "isrc_equal:${left.isrc}",
                )
            }
            return RecordingMatch(
                status = RecordingMatchStatus.UNCERTAIN,
                confidence = 0.25,
                evidence = evidence + "isrc_conflict",
            )
        }
        if (left.audioFingerprint != null && right.audioFingerprint != null) {
            return if (left.audioFingerprint == right.audioFingerprint) {
                RecordingMatch(
                    status = RecordingMatchStatus.SAME_RECORDING,
                    confidence = 0.99,
                    evidence = evidence + "audio_fingerprint_equal",
                )
            } else {
                RecordingMatch(
                    status = RecordingMatchStatus.DIFFERENT_RECORDING,
                    confidence = 0.05,
                    evidence = evidence + "audio_fingerprint_conflict",
                )
            }
        }

        if (left.normalizedTitle.isBlank() || right.normalizedTitle.isBlank()) {
            return RecordingMatch(RecordingMatchStatus.UNCERTAIN, 0.2, evidence + "title_missing")
        }
        val titleScore = CatalogTextNormalizer.textSimilarity(left.normalizedTitle, right.normalizedTitle)
        if (titleScore < MIN_TITLE_SIMILARITY) {
            return RecordingMatch(RecordingMatchStatus.DIFFERENT_RECORDING, 0.1, evidence + "title_mismatch:$titleScore")
        }
        evidence += "title_similarity=$titleScore"

        if (left.normalizedArtists.isEmpty() || right.normalizedArtists.isEmpty()) {
            return RecordingMatch(RecordingMatchStatus.UNCERTAIN, 0.42, evidence + "artist_missing")
        }
        val artistScore = artistSimilarity(left.normalizedArtists, right.normalizedArtists)
        if (artistScore < MIN_ARTIST_SIMILARITY) {
            return RecordingMatch(RecordingMatchStatus.DIFFERENT_RECORDING, 0.15, evidence + "artist_mismatch:$artistScore")
        }
        evidence += "artist_similarity=$artistScore"

        var score = titleScore * 0.35 + artistScore * 0.25
        val albumScore = if (left.album != null && right.album != null) {
            CatalogTextNormalizer.textSimilarity(left.album, right.album)
        } else {
            0.0
        }
        if (albumScore >= 0.98) {
            score += 0.15
            evidence += "album_equal"
        } else if (albumScore >= 0.80) {
            score += 0.08
            evidence += "album_similar=$albumScore"
        }

        if (left.durationMs != null && right.durationMs != null && left.durationMs > 0 && right.durationMs > 0) {
            val deltaMs = abs(left.durationMs - right.durationMs)
            when {
                deltaMs <= 2_000L -> {
                    score += 0.15
                    evidence += "duration_delta_ms=$deltaMs"
                }
                deltaMs <= 8_000L -> {
                    score += 0.08
                    evidence += "duration_delta_ms=$deltaMs"
                }
                deltaMs > 20_000L -> {
                    return RecordingMatch(
                        RecordingMatchStatus.UNCERTAIN,
                        score.coerceAtMost(0.5),
                        evidence + "duration_conflict_ms=$deltaMs",
                    )
                }
            }
        }
        if (!left.releaseDate.isNullOrBlank() && !right.releaseDate.isNullOrBlank()) {
            val leftYear = left.releaseDate.take(4)
            val rightYear = right.releaseDate.take(4)
            if (leftYear == rightYear) {
                score += 0.05
                evidence += "release_year_equal"
            }
        }
        if (left.version.kinds == right.version.kinds && left.version.kinds.isNotEmpty()) score += 0.05
        score = score.coerceIn(0.0, 1.0)
        val status = when {
            score >= 0.90 && titleScore >= 0.98 && artistScore >= 0.80 ->
                RecordingMatchStatus.SAME_RECORDING
            score >= 0.80 -> RecordingMatchStatus.LIKELY_SAME_RECORDING
            score >= 0.55 -> RecordingMatchStatus.UNCERTAIN
            else -> RecordingMatchStatus.DIFFERENT_RECORDING
        }
        return RecordingMatch(status, score, evidence + "score=$score")
    }

    private fun artistSimilarity(left: Set<String>, right: Set<String>): Double {
        if (left == right) return 1.0
        val intersection = left.intersect(right)
        if (intersection.isNotEmpty()) {
            val union = left.union(right).size
            return (intersection.size.toDouble() / union.coerceAtLeast(1)).coerceAtLeast(0.80)
        }
        val leftJoined = left.sorted().joinToString(" ")
        val rightJoined = right.sorted().joinToString(" ")
        return CatalogTextNormalizer.textSimilarity(leftJoined, rightJoined)
    }

    private fun normalizeIsrc(value: String?): String? = value
        ?.trim()
        ?.uppercase()
        ?.filter { it.isLetterOrDigit() }
        ?.takeIf { it.length >= 8 }

    private const val MIN_TITLE_SIMILARITY = 0.90
    private const val MIN_ARTIST_SIMILARITY = 0.60
}
