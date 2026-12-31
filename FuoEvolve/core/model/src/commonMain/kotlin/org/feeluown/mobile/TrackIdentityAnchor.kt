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
    /** K6.29-B2：标题匹配分（0~0.5），供排序层直接加权使用。 */
    val titleScore: Double = 0.0,
    /** K6.29-B2：标题是否达到绑定级匹配（精确相等或满足严格子串规则，非模糊 token）。 */
    val titleMatched: Boolean = false,
    /** K6.29-B2：候选规范化标题是否精确等于锚点目标标题键之一。 */
    val titleExact: Boolean = false,
    /** K6.29-B2：标题级版本 kinds 是否与锚点期望版本 kinds 冲突（不受专辑名干扰）。 */
    val versionConflict: Boolean = false,
    /** K6.29-B2：有效歌手是否与锚点歌手集合匹配（锚点 artistKeys 为空时恒为 false）。 */
    val artistMatched: Boolean = false,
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
    /**
     * K6.26-B：查询词含多个 token 时纯词法无法确定哪一段是歌名，这里保存全部候选歌名键
     * （单 token 查询与曲目元数据锚点为空，退化为只用 [normalizedTitle]）。
     */
    val titleCandidates: Set<String> = emptySet(),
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
        // K6.27-B1：剔除「等于候选规范化标题」的歌手 key（歌名撞歌手字段，如 title=告白气球/artist=告白气球），
        // 有效歌手集合为空时不再给中性匹配，避免歌名成为歌手的通行证。
        val validArtistKeys = effectiveArtistKeysOf(title, artists)
        val annotationCover = SongVersionMatcher.isCoverAnnotation(title, artists)
        // K6.29-B2：版本冲突只看歌曲标题本身：专辑叫《演唱会》不代表里面每首都是 Live 录音，
        // 与 isBindable 的语义保持一致，避免误杀录音室版本。
        val candidateVersions = SongVersionMatcher.kindsOf(title) +
            if (annotationCover) setOf(SongVersionKind.COVER) else emptySet()

        val titleScore = strictTitleScore(candidateTitle)
        val titleMatched = titleScore >= 0.4
        val titleExact = titleCandidates.ifEmpty { setOf(normalizedTitle) }.contains(candidateTitle)

        val artistMatched: Boolean
        val artistScore: Double
        if (artistKeys.isEmpty()) {
            // K6.26-B：未确认歌手锚点（如只搜「晴天」）时统一给中性分（0.4 权重的一半），
            // 且 artistMatched 恒为 false —— 绝不把“未知歌手”当成“歌手匹配的原唱”加分；
            // 排序层通过跨平台共识自举出有效歌手锚点后再走下方精确分支。
            artistScore = NEUTRAL_ARTIST_SCORE
            artistMatched = false
        } else {
        val intersection = effectiveArtistIntersection(title, artists)
        when {
            intersection.isNotEmpty() && artistKeys == validArtistKeys -> {
                    artistScore = 0.4
                    artistMatched = true
                }
                intersection.isNotEmpty() -> {
                    artistScore = 0.35
                    artistMatched = true
                }
                else -> {
                    // K6.27-B1：有效歌手为空或交集为空一律不匹配，杜绝「歌手=歌名」或「陌生主名沾边即过」。
                    artistScore = 0.0
                    artistMatched = false
                }
            }
        }

        val coverByArtist = artistKeys.isNotEmpty() &&
            effectiveArtistIntersection(title, artists).isEmpty() &&
            !isEnsembleArtist(artists)
        val compilationEntry = isCompilationOrMultiArtistEntry(title, artists, artistKeys)
        val isCoverMismatch = annotationCover || coverByArtist || compilationEntry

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
            append(",titleExact=$titleExact")
        }
        return AnchorMatchResult(
            score = score,
            isIdentityMatch = identityMatch,
            isCoverMismatch = isCoverMismatch,
            reason = reason,
            titleScore = titleScore,
            titleMatched = titleMatched,
            titleExact = titleExact,
            versionConflict = versionConflict,
            artistMatched = artistMatched,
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
        // K6.29-B2：跨平台 ID 绑定只接受精确 0.5 或严格子串 0.45，token 0.3 一律不允许，
        // 杜绝同歌手不同歌互绑（如《岁月神偷》/金玟岐绑到《腻味》/金玟岐）。
        if (strictTitleScore(candidateTitle) < 0.45) return false
        if (SongVersionMatcher.isCoverAnnotation(title, artists)) return false
        // K6.27-B1：合辑/直播剪辑/多陌生主名串一律不得绑定进干净原唱的跨平台 ID 组。
        if (isCompilationOrMultiArtistEntry(title, artists, artistKeys)) return false
        val candidateArtists = effectiveArtistKeysOf(title, artists)
        if (artistKeys.isNotEmpty() && candidateArtists.isEmpty() && !isEnsembleArtist(artists)) return false
        if (artistKeys.isNotEmpty() && candidateArtists.isNotEmpty()) {
            if (artistKeys.intersect(candidateArtists).isEmpty() && !isEnsembleArtist(artists)) return false
        }
        // K6.29-B2：跨平台绑定要求标题级版本族一致：录音室锚点只绑录音室候选
        // （不带 LIVE/REMIX/COVER/变体/伴奏/变速/Demo 等），专辑名不参与比较。
        // REMASTER 与 LANGUAGE_VARIANT 暂不放进硬拒绝集，避免误杀官方重制版专辑同录音；
        // 时长 max(3s,2%) 门禁会拦下不同录音。
        val relevantKinds = setOf(
            SongVersionKind.COVER, SongVersionKind.LIVE, SongVersionKind.INSTRUMENTAL,
            SongVersionKind.KARAOKE, SongVersionKind.REMIX, SongVersionKind.VERSION_VARIANT,
            SongVersionKind.DEMO, SongVersionKind.ACOUSTIC, SongVersionKind.SPEED_CHANGED,
        )
        val anchorRelevant = versionKinds.intersect(relevantKinds)
        val candidateRelevant = SongVersionMatcher.kindsOf(title).intersect(relevantKinds)
        if (anchorRelevant != candidateRelevant) return false
        if (expectedDurationMs != null && durationMs != null && expectedDurationMs > 0 && durationMs > 0) {
            val delta = abs(expectedDurationMs - durationMs)
            val threshold = maxOf(3_000L, (expectedDurationMs * 0.02).toLong())
            if (delta > threshold) return false
        }
        return true
    }

    /**
     * K6.27-B1：本锚点与候选的有效歌手交集（供 [match]、排序层与 runner 原唱判定共用，杜绝双标）。
     *
     * 先剔除候选中「等于候选自身规范化标题」的歌手 key（歌名撞歌手字段），再与锚点歌手集合求交，
     * 避免 `title=告白气球 / artist=告白气球` 靠歌名成为歌手通行证。
     */
    fun effectiveArtistIntersection(hitTitle: String, hitArtist: String): Set<String> =
        artistKeys.intersect(effectiveArtistKeysOf(hitTitle, hitArtist))

    /** 标题匹配分：相等 0.5；严格子串 0.45；token 交集按比例 0~0.3（match 与 isBindable 共用）。 */
    private fun strictTitleScore(candidateTitle: String): Double {
        if (candidateTitle.isBlank()) return 0.0
        val candidates = titleCandidates.ifEmpty { setOf(normalizedTitle) }
        return candidates.maxOfOrNull { titleScoreAgainst(it, candidateTitle) } ?: 0.0
    }

    /** 单个目标标题键与候选标题的相似度（0~0.5）；收紧子串，堵死 2 字歌名撞别歌。 */
    private fun titleScoreAgainst(anchorTitle: String, candidateTitle: String): Double {
        if (anchorTitle.isBlank() || candidateTitle.isBlank()) return 0.0
        if (anchorTitle == candidateTitle) return 0.5
        // 子串加分仅允许较短串 >=4 字且长度占比 >=60%，杜绝「夜曲」⊂「月半小夜曲」、
        // 「后来」⊂「后来的我们」这类 2 字核心词撞别歌。
        val shorter = minOf(anchorTitle.length, candidateTitle.length)
        val longer = maxOf(anchorTitle.length, candidateTitle.length)
        if (shorter >= 4 && shorter.toDouble() / longer.toDouble() >= 0.6 &&
            (anchorTitle.contains(candidateTitle) || candidateTitle.contains(anchorTitle))
        ) {
            return 0.45
        }
        val anchorTokens = anchorTitle.split(' ').filter { it.isNotBlank() }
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

        /** K6.26-B：未确认歌手锚点的中性歌手分（占总分 0.4 权重的一半）。 */
        private const val NEUTRAL_ARTIST_SCORE = 0.2

        /** K6.26-B：查询词里的修饰噪音词，不参与歌名/歌手锚点。 */
        private val QUERY_NOISE_WORDS = listOf(
            "在线播放", "在线听", "完整版", "无损音乐", "无损", "原唱", "音乐", "免费听",
            "免费", "试听", "歌曲", "下载", "高品质", "高音质", "正版", "mp3", "flac",
        )

        /** K6.26-B：括号内出现这些版本/场景词时不视为歌手别名（忽略大小写）。 */
        private val ALIAS_BLACKLIST_REGEX = Regex(
            "翻唱|原唱|伴奏|现场|版|钢琴|纯音乐|吉他|弦乐|剪辑|片段|铃声|女声|男声|童声|变速|加速|降调|升调" +
                "|(?i)(?:^|[^a-z])(?:live|cover|remix|dj|demo)(?:[^a-z]|$)",
        )

        /** K6.26-B：尾部括号结构 `主名(别名)` / `主名（别名）`。 */
        private val TRAILING_BRACKET_REGEX = Regex("^(.+?)\\s*[（(]\\s*([^()（）]+?)\\s*[）)]\\s*$")

        /**
         * K6.26-B：从用户搜索词构造身份锚点（纯本地词法，不联网）。
         *
         * 支持 `晴天 周杰伦`、`周杰伦 晴天`、`周杰伦-晴天`、`晴天 - 周杰伦`、`晴天(周杰伦)`、
         * `周杰伦 晴天 原唱` 等写法：剔除噪音词后把剩余 token 同时作为候选歌名与候选歌手 key
         * （多词组合生成 2~3 词 n-gram，兼容英文多词歌名/歌手）；单 token（如只搜 `晴天`）时
         * `artistKeys` 保持为空，由排序层通过跨平台共识自举歌手锚点。
         */
        fun fromQuery(query: String): TrackIdentityAnchor {
            val trimmed = query.trim()
            if (trimmed.isEmpty()) {
                return TrackIdentityAnchor(normalizedTitle = "", artistKeys = emptySet())
            }
            val versionKinds = SongVersionMatcher.kindsOf(query)
            // 1) 「歌名(歌手)」或「歌名(原唱 XXX)」括号结构：括号内是歌手或原唱注记时直接拆分。
            val bracket = TRAILING_BRACKET_REGEX.matchEntire(trimmed)
            if (bracket != null) {
                val main = bracket.groupValues[1].trim()
                val inner = bracket.groupValues[2].trim()
                val innerIsAnnotation = inner.startsWith("原唱")
                val innerLooksArtist = inner.length in 2..20 &&
                    SongVersionMatcher.kindsOf(inner).isEmpty() &&
                    !ALIAS_BLACKLIST_REGEX.containsMatchIn(inner)
                if (main.isNotBlank() && inner.isNotBlank() && (innerIsAnnotation || innerLooksArtist)) {
                    val titleKey = CatalogTextNormalizer.normalizeTitle(main)
                    val artistText = if (innerIsAnnotation) {
                        SongVersionMatcher.originalArtistAnnotation("（$inner）").orEmpty()
                            .ifBlank { inner.removePrefix("原唱").trim(':', '：', ' ') }
                    } else {
                        inner
                    }
                    val keys = artistKeysOf(artistText)
                    if (titleKey.isNotBlank() && keys.isNotEmpty()) {
                        return TrackIdentityAnchor(
                            normalizedTitle = titleKey,
                            artistKeys = keys,
                            expectedDurationMs = null,
                            versionKinds = versionKinds,
                            titleCandidates = setOf(titleKey),
                        )
                    }
                }
            }
            // 2) 空白 / 连字符分隔的多 token 查询。
            val tokens = splitQueryTokens(trimmed)
                .filter { !isNoiseToken(it) && CatalogTextNormalizer.normalizeText(it).isNotBlank() }
            if (tokens.isEmpty()) {
                val fallback = CatalogTextNormalizer.normalizeTitle(query)
                return TrackIdentityAnchor(fallback, emptySet(), null, versionKinds)
            }
            val normalizedTokens = tokens
                .map { CatalogTextNormalizer.normalizeText(it) }
                .filter { it.isNotBlank() }
            if (normalizedTokens.isEmpty()) {
                val fallback = CatalogTextNormalizer.normalizeTitle(query)
                return TrackIdentityAnchor(fallback, emptySet(), null, versionKinds)
            }
            if (normalizedTokens.size == 1) {
                val title = CatalogTextNormalizer.normalizeTitle(tokens.first())
                    .ifBlank { normalizedTokens.first() }
                return TrackIdentityAnchor(title, emptySet(), null, versionKinds)
            }
            // 多 token：无法纯词法判断哪一段是歌名/歌手，全部 token 及其 2~3 词组合同时作为
            // 候选歌名与候选歌手 key（候选歌手需与其中之一有交集，翻唱歌手不会交集）。
            val titleCandidates = LinkedHashSet<String>()
            val artistKeys = LinkedHashSet<String>()
            titleCandidates += normalizedTokens
            tokens.forEach { token -> artistKeys += artistKeysOf(token) }
            for (size in 2..3) {
                if (normalizedTokens.size < size) break
                for (start in 0..normalizedTokens.size - size) {
                    val joined = normalizedTokens.subList(start, start + size).joinToString(" ")
                    if (joined.isNotBlank()) {
                        titleCandidates += joined
                        artistKeys += joined
                    }
                }
            }
            artistKeys.removeAll { it.isBlank() }
            return TrackIdentityAnchor(
                normalizedTitle = normalizedTokens.first(),
                artistKeys = artistKeys,
                expectedDurationMs = null,
                versionKinds = versionKinds,
                titleCandidates = titleCandidates,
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
                // K6.29-B2：版本只看标题，专辑名不参与版本冲突（与 match/isBindable 统一）。
                versionKinds = SongVersionMatcher.kindsOf(title) +
                    if (annotationCover) setOf(SongVersionKind.COVER) else emptySet(),
            )
        }

        fun fromTrack(track: MusicTrack): TrackIdentityAnchor = fromMetadata(
            title = track.originalTitle ?: track.title,
            artists = track.originalArtists ?: track.artists,
            album = track.originalAlbum ?: track.album,
            durationMs = track.durationMs,
        )

        /**
         * 多歌手拆分归一化：分隔符、繁简、全半角统一，返回去重后的歌手集合。
         *
         * K6.26-B：对 `主名(别名)` 形式且括号内为 2..20 字、不含版本/场景黑名单词的片段，
         * 同时提取主名与别名 key（如 `冯沁苑(买辣椒也用券)` → `冯沁苑`、`买辣椒也用券` 与原串整体）；
         * 含版本词（Live/翻唱/伴奏/DJ 等）的括号不拆别名，只保留原串整体 key，防止被当成原唱通行证。
         */
        fun artistKeysOf(artists: String): Set<String> {
            if (artists.isBlank()) return emptySet()
            val keys = LinkedHashSet<String>()
            ARTIST_SPLIT_REGEX.split(artists).forEach { rawPiece ->
                val piece = rawPiece.trim()
                if (piece.isBlank()) return@forEach
                val wholeKey = CatalogTextNormalizer.normalizeText(piece)
                if (wholeKey.isNotBlank()) keys += wholeKey
                val bracket = TRAILING_BRACKET_REGEX.matchEntire(piece) ?: return@forEach
                val alias = bracket.groupValues[2].trim()
                // 仅 2..20 字符且不含版本/场景词才视为歌手别名。
                if (alias.length !in 2..20) return@forEach
                if (ALIAS_BLACKLIST_REGEX.containsMatchIn(alias)) return@forEach
                val mainKey = CatalogTextNormalizer.normalizeText(bracket.groupValues[1])
                val aliasKey = CatalogTextNormalizer.normalizeText(alias)
                if (mainKey.isNotBlank()) keys += mainKey
                if (aliasKey.isNotBlank()) keys += aliasKey
            }
            return keys
        }

        /** K6.26-B：按空白与连字符拆分查询词；紧贴中文两侧的 `-` 也视为分隔符。 */
        private fun splitQueryTokens(query: String): List<String> {
            val dashNormalized = query.replace(Regex("\\s+[-—–~]\\s+"), " ")
                .replace('—', ' ').replace('–', ' ')
            val builder = StringBuilder(dashNormalized.length)
            dashNormalized.forEachIndexed { index, ch ->
                val betweenCjk = ch == '-' && index > 0 && index < dashNormalized.lastIndex &&
                    isCjkChar(dashNormalized[index - 1]) && isCjkChar(dashNormalized[index + 1])
                builder.append(if (betweenCjk) ' ' else ch)
            }
            return builder.toString().split(Regex("\\s+")).map { it.trim() }.filter { it.isNotBlank() }
        }

        /** K6.26-B：判断字符是否属于 CJK 统一表意文字区（用于识别紧贴中文两侧的 `-` 分隔符）。 */
        private fun isCjkChar(ch: Char): Boolean = ch.code in 0x4E00..0x9FFF

        /** K6.26-B：判断 token 是否全部由查询噪音词构成（如 `原唱`、`完整版`、`无损音乐`）。 */
        private fun isNoiseToken(token: String): Boolean {
            val normalized = CatalogTextNormalizer.normalizeText(token)
            if (normalized.isBlank()) return true
            var remaining = normalized
            QUERY_NOISE_WORDS.forEach { word ->
                remaining = remaining.replace(CatalogTextNormalizer.normalizeText(word), "")
            }
            return remaining.isBlank()
        }

        private fun isEnsembleArtist(artists: String): Boolean {
            val lower = artists.lowercase()
            return ENSEMBLE_MARKERS.any { lower.contains(it) }
        }

        /**
         * K6.27-B1：有效歌手 key 集合——剔除「等于候选规范化标题」的歌手 key。
         *
         * 歌名撞歌手字段（如 `title=告白气球, artist=告白气球`）时，规范化标题会成为歌手 key，
         * 若不过滤，则任意以歌名当歌手的条目都能靠这一 key 通过歌手交集门禁。
         */
        fun effectiveArtistKeysOf(title: String, artists: String): Set<String> {
            val candidateTitle = CatalogTextNormalizer.normalizeTitle(title)
            return artistKeysOf(artists).filterNot { it == candidateTitle }.toSet()
        }

        /**
         * K6.27-B1：判断候选是否为「多歌手合辑 / 直播剪辑 / 串烧 / 陌生主名串」条目。
         *
         * 判定规则（满足任一即判为合辑条目，不得绑定进干净原唱的跨平台 ID 组）：
         * 1. 标题或歌手串命中合辑/串烧/直播特征词（`直播|串烧|合辑|合集|每晚\d+点|翻自|cover[:：]`）；
         * 2. 歌手串按分隔符拆出 ≥2 个独立片段，且存在片段的规范化主 key 不在锚点有效歌手交集里
         *    （典型如 `Jxbb;刘若英`、`船长—每晚8点弹唱直播,孙燕姿`、`吃一颗糖,房东的猫`：
         *    陌生主名排前、原唱名挂后）。
         *
         * 豁免：群星/合唱（[isEnsembleArtist]）或 `feat./ft./featuring` 明确标注且主歌手片段在锚点内
         * 的真合唱，不按合辑一刀切死。
         *
         * @param title 候选标题
         * @param artists 候选歌手串
         * @param anchorArtistKeys 目标锚点的歌手 key 集合（为空时不做多歌手异主名判定，只查特征词）
         */
        fun isCompilationOrMultiArtistEntry(
            title: String,
            artists: String,
            anchorArtistKeys: Set<String>,
        ): Boolean {
            if (isEnsembleArtist(artists)) return false
            val combined = "$title $artists"
            if (COMPILATION_FEATURE_REGEX.containsMatchIn(combined)) return true
            val pieces = ARTIST_SPLIT_REGEX.split(artists)
                .map { it.trim() }
                .filter { it.isNotBlank() }
            if (pieces.size < 2 || anchorArtistKeys.isEmpty()) return false
            // feat./ft./featuring 真合唱且主歌手片段在锚点内时豁免。
            if (FEAT_MARKER_REGEX.containsMatchIn(artists)) {
                val primaryKey = CatalogTextNormalizer.normalizeText(pieces.first())
                if (primaryKey.isNotBlank() && anchorArtistKeys.contains(primaryKey)) return false
            }
            val effectiveIntersection = anchorArtistKeys.intersect(effectiveArtistKeysOf(title, artists))
            // 只要有一个独立片段的规范化主 key 不在有效歌手交集里，即判为陌生主名串/合辑。
            return pieces.any { piece ->
                val key = CatalogTextNormalizer.normalizeText(piece)
                key.isNotBlank() && !effectiveIntersection.contains(key)
            }
        }

        /** K6.27-B1：合辑/串烧/直播剪辑特征词（忽略大小写）。 */
        private val COMPILATION_FEATURE_REGEX = Regex(
            "(?i)直播|弹唱直播|串烧|合辑|合集|每晚\\d+点|翻自|cover[:：]",
        )

        /** K6.27-B1：多人真合唱标记（feat./ft./featuring）。 */
        private val FEAT_MARKER_REGEX = Regex("(?i)\\b(?:feat\\.?|ft\\.?|featuring)\\b")

        private val ARTIST_SPLIT_REGEX =
            Regex("(?i)\\s*(?:、|/|\\\\|,|，|&|；|;| feat\\.?\\s+| ft\\.?\\s+| featuring\\s+)\\s*")
    }
}
