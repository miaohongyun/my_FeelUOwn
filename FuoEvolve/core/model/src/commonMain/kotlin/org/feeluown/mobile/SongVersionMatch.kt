package org.feeluown.mobile

import kotlinx.serialization.Serializable

/**
 * 同一首歌的不同录音/编曲版本。
 *
 * 版本信息既可能出现在标题里（`晴天 (Live)`），也可能只出现在专辑名或平台标签里
 * （专辑《演唱会》、B 站投稿标签「翻唱」）。跨音源匹配必须把这些标记看成
 * 「换了一版录音」，而不是同一首歌的细微差异。
 */
@Serializable
enum class SongVersionKind(val label: String) {
    LIVE("现场 / Live"),
    COVER("翻唱 / Cover"),
    REMIX("混音 / Remix"),
    INSTRUMENTAL("伴奏 / Instrumental"),
    ACOUSTIC("不插电 / Acoustic"),
    DEMO("小样 / Demo"),
    KARAOKE("卡拉 OK"),
    SOLO("独唱 / Solo"),
    SPEED_CHANGED("变速版"),
    REMASTER("重制版"),
    LANGUAGE_VARIANT("语言版本"),
    /** K6.29-B1：非录音室标准原唱的人声/编曲变体（女声版、童声版、深情版、乐团版、重生版等）；用户明确搜索该版本时除外。 */
    VERSION_VARIANT("改编 / 人声变体"),
}

/**
 * 中英文版本标记的统一识别器。
 *
 * 设计约束：
 * - 只做「有没有某种版本标记」的判断，不猜测版本之间的相似度；
 * - 拉丁标记按整词匹配，避免 `delivery`、`album` 这类单词里的 `live` 被误判；
 * - 中文标记按子串匹配，同时覆盖简繁与常见日文写法；
 * - 纯 Kotlin 实现，Android / Windows / iOS 使用同一套规则。
 */
object SongVersionMatcher {
    /** 合并多段文本（标题、专辑、平台标签）里的版本标记。 */
    fun kindsOf(texts: Iterable<String?>): Set<SongVersionKind> {
        val normalized = texts
            .filterNotNull()
            .map(::normalize)
            .filter(String::isNotBlank)
            .joinToString(" ")
        if (normalized.isBlank()) return emptySet()
        return buildSet {
            LATIN_MARKERS.forEach { (kind, pattern) ->
                if (pattern.containsMatchIn(normalized)) add(kind)
            }
            CJK_MARKERS.forEach { (kind, marker) ->
                if (normalized.contains(marker)) add(kind)
            }
        }
    }

    /** 合并多段文本（标题、专辑、平台标签）里的版本标记。 */
    fun kindsOf(vararg texts: String?): Set<SongVersionKind> = kindsOf(texts.asIterable())

    /**
     * 请求版本与候选版本是否冲突。
     *
     * 这里是**双向**校验：候选多出一个版本标记要被拒绝（普通版不能拿 Live 顶替），
     * 候选少一个请求中的版本标记同样要被拒绝（请求 Live 不能拿录音室版顶替）。
     */
    fun conflicts(
        requested: Set<SongVersionKind>,
        candidate: Set<SongVersionKind>,
    ): Boolean = requested != candidate

    /**
     * 排序用的版本一致性等级：3 完全一致，1 一侧没有标记，0 明确冲突。
     *
     * 与 [conflicts] 的区别：排序只在多个候选之间挑「更可能正确」的那个，
     * 允许一侧没有版本信息时降级保留，最终取舍由调用方决定。
     */
    fun rank(
        requested: Set<SongVersionKind>,
        candidate: Set<SongVersionKind>,
    ): Int = when {
        requested == candidate -> 3
        requested.isEmpty() && candidate.isNotEmpty() -> 0
        requested.isNotEmpty() && candidate.isEmpty() -> 1
        requested.intersect(candidate).isNotEmpty() -> 1
        else -> 0
    }

    /**
     * K6.25-A：提取标题中的「原唱 XXX」标注里的歌手名。
     *
     * 覆盖 `(原唱 周杰伦)`、`（原唱：周杰伦）`、`[原唱 周杰伦]`、`【原唱】` 等写法。
     * 返回 null 表示标题没有原唱标注；返回空字符串表示只有 `【原唱】` 标记但未写歌手。
     */
    fun originalArtistAnnotation(title: String): String? {
        val match = ORIGINAL_ARTIST_ANNOTATION.find(title) ?: return null
        return match.groupValues[1].trim().trim(':', '：', '-', '—').trim()
    }

    /** K6.25-A：剥离标题中的「原唱 XXX」括号注记，保留其余内容用于展示。 */
    fun stripOriginalArtistAnnotation(title: String): String {
        if (title.isBlank()) return title
        val stripped = ORIGINAL_ARTIST_ANNOTATION.replace(title, "").trim()
        return stripped.ifBlank { title }
    }

    /**
     * K6.25-A：标题带「原唱 XXX」标注且标注歌手与条目歌手不一致时，判定为他人翻唱。
     *
     * `晴天 (原唱 周杰伦) - RyaVocal` 的歌手是 RyaVocal，标注原唱是周杰伦 → 翻唱；
     * `晴天 (原唱 周杰伦) - 周杰伦` 标注与歌手一致 → 不是翻唱（可能只是平台冗余注记）。
     */
    fun isCoverAnnotation(title: String, artist: String): Boolean {
        val annotation = originalArtistAnnotation(title) ?: return false
        if (annotation.isBlank()) return true
        val normalizedArtist = CatalogTextNormalizer.normalizeText(artist)
        if (normalizedArtist.isBlank()) return true
        val annotationKeys = annotation
            .split('/', ',', '、', '&', ';', '，', '；')
            .map { CatalogTextNormalizer.normalizeText(it) }
            .filter { it.isNotBlank() }
        if (annotationKeys.isEmpty()) return true
        return annotationKeys.none { key -> normalizedArtist.contains(key) || key.contains(normalizedArtist) }
    }

    /**
     * 去掉标题**末尾**的版本标记，用于判断「是不是同一首歌」。
     *
     * 只处理两种情况：
     * - 括号里只有版本信息的片段，例如 `晴天 (Live)`、`晴天【现场版】`；
     * - 结尾的版本词，例如 `晴天 Live`、`晴天现场版`。
     *
     * 刻意不动开头与中间：`Live Forever` 这类歌名里的 `Live` 属于标题本身。
     * 如果去掉后什么都不剩（歌名本身就叫 `Live`），保留原值。
     */
    fun stripTrailingVersionMarkers(value: String): String {
        if (value.isBlank()) return value
        var text = value
        BRACKET_SEGMENT_PATTERN.findAll(value).toList().asReversed().forEach { match ->
            val inner = match.groupValues[1]
            // K6.25-A：「原唱 XXX」注记不是版本标记，但同样不能进入规范化标题，
            // 否则 `晴天 (原唱 周杰伦)` 无法与 `晴天` 归到同一首歌。
            // K6.29-B1：括号内「女声/男声/童声」或影视/综艺/游戏主题曲等非版本后缀，
            // 只从规范化标题剥离，不向 kindsOf 增加版本冲突（避免把电影主题曲原唱误判成变体）。
            val innerLower = inner.lowercase()
            val bracketStrippable = kindsOf(inner).isNotEmpty() ||
                ORIGINAL_ARTIST_INNER_PATTERN.containsMatchIn(inner) ||
                BRACKET_VARIANT_INNER_KEYWORDS.any { inner.contains(it) } ||
                MEDIA_SUFFIX_KEYWORDS.any { innerLower.contains(it) }
            if (bracketStrippable) {
                val candidate = text.removeRange(match.range).trim()
                if (candidate.isNotBlank()) text = candidate
            }
        }
        var previous: String
        do {
            previous = text
            text = text.trim()
            TRAILING_MARKER_PATTERNS.forEach { pattern ->
                val stripped = trimTrailingSeparators(pattern.replace(text, ""))
                if (stripped.isNotBlank()) text = stripped
            }
        } while (text != previous && text.isNotBlank())
        return trimTrailingSeparators(text).ifBlank { value }
    }

    /** `学不会 - LIVE` 去掉 `LIVE` 后残留的分隔符也要一起清掉。 */
    private fun trimTrailingSeparators(value: String): String =
        value.trim().trimEnd(' ', '-', '–', '—', '(', '（', '[', '【', ':', '：', '·', '~')

    private fun normalize(value: String): String {
        val builder = StringBuilder(value.length)
        value.forEach { character ->
            val code = character.code
            when {
                // 全角 ASCII → 半角，保证「Ｌｉｖｅ」「（Ｌｉｖｅ）」也能识别。
                code in FULLWIDTH_ASCII_START..FULLWIDTH_ASCII_END ->
                    builder.append((code - FULLWIDTH_OFFSET).toChar())
                code == IDEOGRAPHIC_SPACE -> builder.append(' ')
                else -> builder.append(character)
            }
        }
        return builder.toString().lowercase()
    }

    private fun latinWord(value: String): Regex =
        Regex("(^|[^a-z0-9])${Regex.escape(value)}($|[^a-z0-9])")

    private fun trailingLatinMarker(value: String): Regex =
        Regex("(?i)(?:\\s+|^)${Regex.escape(value)}(?:\\s*版|\\s*version)?\\s*$")

    /**
     * K6.29-B1：构造 CJK 版本后缀正则；若词条本身已带「版」字则直接匹配该词，否则允许可选「版」字。
     * 避免旧实现给「dj版」拼成「dj版版?」导致连「dj版」本身都剥不掉的问题。
     */
    private fun trailingCjkMarker(value: String): Regex {
        val core = Regex.escape(value)
        return if (value.endsWith("版")) Regex("${core}\\s*$") else Regex("${core}版?\\s*$")
    }

    private const val FULLWIDTH_ASCII_START = 0xFF01
    private const val FULLWIDTH_ASCII_END = 0xFF5E
    private const val FULLWIDTH_OFFSET = 0xFEE0
    private const val IDEOGRAPHIC_SPACE = 0x3000

    private val BRACKET_SEGMENT_PATTERN = Regex("[（(\\[【]([^）)\\]】]*)[）)\\]】]")

    /** K6.29-B1：括号内裸「女声/男声/童声」等修饰词，仅剥标题、不加 VERSION_VARIANT（避免误伤歌名）。 */
    private val BRACKET_VARIANT_INNER_KEYWORDS = listOf("女声", "男声", "童声")

    /** K6.29-B1：影视/综艺/游戏等非版本来源后缀，仅剥标题、不加 versionKinds。 */
    private val MEDIA_SUFFIX_KEYWORDS = listOf(
        "主题曲", "片尾曲", "插曲", "推广曲", "宣传曲", "电影", "电视剧", "影视剧", "网剧",
        "动漫", "动画", "游戏", "ost",
    )

    /** K6.29-B1：无括号裸写的 DJ 定制尾巴（如「云烟成雨 DJ 阿若版」「匆匆那年 dj版」）。 */
    private val TRAILING_DJ_TAIL_PATTERN =
        Regex("(?i)(?:\\s+|^)dj(?:\\s*[\\u4e00-\\u9fa5A-Za-z0-9]{1,8})?\\s*版?\\s*$")

    /** K6.25-A：括号内「原唱 XXX」标注识别（全角/半角括号、冒号可选）。 */
    private val ORIGINAL_ARTIST_INNER_PATTERN = Regex("^\\s*原唱\\s*[:：]?.*$")
    private val ORIGINAL_ARTIST_ANNOTATION =
        Regex("[（(\\[【]\\s*原唱\\s*[:：]?\\s*([^）)\\]】]*)[）)\\]】]")

    private val TRAILING_MARKER_PATTERNS: List<Regex> = listOf(
        "live", "cover", "remix", "instrumental", "off vocal", "off-vocal", "karaoke",
        "acoustic", "unplugged", "demo", "solo", "sped up", "speed up", "slowed",
        "remaster", "remastered", "chinese version", "english version",
        "japanese version", "korean version", "mandarin version", "cantonese version",
    ).map(::trailingLatinMarker) + listOf(
        "现场", "現場", "演唱会", "演唱會", "ライブ",
        "翻唱", "翻自", "歌ってみた", "弾いてみた",
        "混音", "重混", "dj版", "dj 版",
        "伴奏", "纯音乐", "純音樂", "カラオケ",
        "不插电", "不插電", "小样", "小樣", "独唱", "獨唱",
        "加速版", "慢速版", "降速", "倍速", "重制", "重製",
        "中文版", "国语版", "國語版", "英语版", "英語版", "日文版", "韩语版", "韓語版", "粤语版", "粵語版",
        "女声版", "男声版", "童声版", "温柔女声版", "温柔男声版", "深情版", "催泪版", "和声版",
        "氛围和声版", "乐团版", "乐队版", "重生版", "烟嗓版", "戏腔版", "抒情版", "新版", "改版",
    ).map(::trailingCjkMarker) + listOf(TRAILING_DJ_TAIL_PATTERN)

    private val LATIN_MARKERS: List<Pair<SongVersionKind, Regex>> = listOf(
        SongVersionKind.LIVE to latinWord("live"),
        SongVersionKind.COVER to latinWord("cover"),
        SongVersionKind.REMIX to latinWord("remix"),
        // K6.29-B1：DJ 作为拉丁整词覆盖「DJ 阿若版」「DJ阿若」「dj 版」；
        // 中文/空格/括号都不是 a-z0-9，因此词边界成立，普通英文词内部字母组合不会误命中。
        SongVersionKind.REMIX to latinWord("dj"),
        SongVersionKind.INSTRUMENTAL to latinWord("instrumental"),
        SongVersionKind.INSTRUMENTAL to latinWord("off vocal"),
        SongVersionKind.INSTRUMENTAL to latinWord("off-vocal"),
        SongVersionKind.KARAOKE to latinWord("karaoke"),
        SongVersionKind.ACOUSTIC to latinWord("acoustic"),
        SongVersionKind.ACOUSTIC to latinWord("unplugged"),
        SongVersionKind.DEMO to latinWord("demo"),
        SongVersionKind.SOLO to latinWord("solo"),
        SongVersionKind.SPEED_CHANGED to latinWord("sped up"),
        SongVersionKind.SPEED_CHANGED to latinWord("speed up"),
        SongVersionKind.SPEED_CHANGED to latinWord("slowed"),
        SongVersionKind.REMASTER to latinWord("remaster"),
        SongVersionKind.REMASTER to latinWord("remastered"),
        SongVersionKind.LANGUAGE_VARIANT to latinWord("chinese version"),
        SongVersionKind.LANGUAGE_VARIANT to latinWord("english version"),
        SongVersionKind.LANGUAGE_VARIANT to latinWord("japanese version"),
        SongVersionKind.LANGUAGE_VARIANT to latinWord("korean version"),
        SongVersionKind.LANGUAGE_VARIANT to latinWord("mandarin version"),
        SongVersionKind.LANGUAGE_VARIANT to latinWord("cantonese version"),
    )

    private val CJK_MARKERS: List<Pair<SongVersionKind, String>> = listOf(
        SongVersionKind.LIVE to "现场",
        SongVersionKind.LIVE to "現場",
        SongVersionKind.LIVE to "演唱会",
        SongVersionKind.LIVE to "演唱會",
        SongVersionKind.LIVE to "ライブ",
        SongVersionKind.COVER to "翻唱",
        SongVersionKind.COVER to "翻自",
        SongVersionKind.COVER to "歌ってみた",
        SongVersionKind.COVER to "弾いてみた",
        SongVersionKind.REMIX to "混音",
        SongVersionKind.REMIX to "重混",
        SongVersionKind.REMIX to "dj版",
        SongVersionKind.REMIX to "dj 版",
        SongVersionKind.INSTRUMENTAL to "伴奏",
        SongVersionKind.INSTRUMENTAL to "纯音乐",
        SongVersionKind.INSTRUMENTAL to "純音樂",
        SongVersionKind.INSTRUMENTAL to "カラオケ",
        SongVersionKind.ACOUSTIC to "不插电",
        SongVersionKind.ACOUSTIC to "不插電",
        SongVersionKind.DEMO to "小样",
        SongVersionKind.DEMO to "小樣",
        SongVersionKind.SOLO to "独唱",
        SongVersionKind.SOLO to "獨唱",
        SongVersionKind.SPEED_CHANGED to "加速版",
        SongVersionKind.SPEED_CHANGED to "慢速版",
        SongVersionKind.SPEED_CHANGED to "降速",
        SongVersionKind.SPEED_CHANGED to "倍速",
        SongVersionKind.REMASTER to "重制",
        SongVersionKind.REMASTER to "重製",
        SongVersionKind.LANGUAGE_VARIANT to "中文版",
        SongVersionKind.LANGUAGE_VARIANT to "国语版",
        SongVersionKind.LANGUAGE_VARIANT to "國語版",
        SongVersionKind.LANGUAGE_VARIANT to "英语版",
        SongVersionKind.LANGUAGE_VARIANT to "英語版",
        SongVersionKind.LANGUAGE_VARIANT to "日文版",
        SongVersionKind.LANGUAGE_VARIANT to "韩语版",
        SongVersionKind.LANGUAGE_VARIANT to "韓語版",
        SongVersionKind.LANGUAGE_VARIANT to "粤语版",
        SongVersionKind.LANGUAGE_VARIANT to "粵語版",
        // K6.29-B1：只收带「版」的完整后缀，避免把《深情》《女声》《温柔》等正常歌名判成变体；
        // 「完整版」永不入表（它通常意味着完整录音，不是变体）。
        SongVersionKind.VERSION_VARIANT to "女声版",
        SongVersionKind.VERSION_VARIANT to "男声版",
        SongVersionKind.VERSION_VARIANT to "童声版",
        SongVersionKind.VERSION_VARIANT to "温柔女声版",
        SongVersionKind.VERSION_VARIANT to "温柔男声版",
        SongVersionKind.VERSION_VARIANT to "深情版",
        SongVersionKind.VERSION_VARIANT to "催泪版",
        SongVersionKind.VERSION_VARIANT to "和声版",
        SongVersionKind.VERSION_VARIANT to "氛围和声版",
        SongVersionKind.VERSION_VARIANT to "乐团版",
        SongVersionKind.VERSION_VARIANT to "乐队版",
        SongVersionKind.VERSION_VARIANT to "重生版",
        SongVersionKind.VERSION_VARIANT to "烟嗓版",
        SongVersionKind.VERSION_VARIANT to "戏腔版",
        SongVersionKind.VERSION_VARIANT to "抒情版",
        SongVersionKind.VERSION_VARIANT to "新版",
        SongVersionKind.VERSION_VARIANT to "改版",
    )
}
