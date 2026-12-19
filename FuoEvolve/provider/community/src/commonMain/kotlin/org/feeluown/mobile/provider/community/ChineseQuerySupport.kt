package org.feeluown.mobile.provider.community

/**
 * K6.7：中文检索词归一化与相关性辅助。
 *
 * 这里不引入 OCR/拼音库，也不把机器翻译当作事实来源；只维护一张可审计的小别名表，
 * 用于把用户常见中文关键词补充成公开曲库更容易识别的简体、繁体、英文或拼音词。
 * 所有扩展词只用于查询上游，返回结果的标题、艺人、来源和许可仍保留上游原始值。
 */
object ChineseQuerySupport {

    private val ALIASES: Map<String, List<String>> = mapOf(
        "中文" to listOf("中文", "漢語", "Chinese", "Mandarin"),
        "汉语" to listOf("汉语", "漢語", "Chinese", "Mandarin"),
        "漢語" to listOf("漢語", "汉语", "Chinese", "Mandarin"),
        "普通话" to listOf("普通话", "普通話", "Mandarin"),
        "普通話" to listOf("普通話", "普通话", "Mandarin"),
        "中文音乐" to listOf("中文音乐", "Chinese music", "中文 音乐"),
        "音乐" to listOf("音乐", "音樂", "music"),
        "音樂" to listOf("音樂", "音乐", "music"),
        "歌曲" to listOf("歌曲", "song", "vocal"),
        "古风" to listOf("古风", "古風", "Chinese style", "gufeng"),
        "古風" to listOf("古風", "古风", "Chinese style", "gufeng"),
        "古筝" to listOf("古筝", "古箏", "guzheng", "zheng"),
        "古箏" to listOf("古箏", "古筝", "guzheng", "zheng"),
        "二胡" to listOf("二胡", "erhu"),
        "琵琶" to listOf("琵琶", "pipa"),
        "笛子" to listOf("笛子", "dizi", "bamboo flute"),
        "中国" to listOf("中国", "中國", "China", "Chinese"),
        "中國" to listOf("中國", "中国", "China", "Chinese"),
        // K6.8：中文流行检索常用的歌手艺名与繁简别名。扩展词只用于查询上游，
        // 返回结果的标题、艺人、来源和许可仍保留上游原始值，不把别名当作版权或身份事实。
        "王菲" to listOf("王菲", "王菲", "Faye Wong"),
        "faye wong" to listOf("Faye Wong", "王菲"),
        "wang fei" to listOf("王菲", "Faye Wong"),
        "彭羚" to listOf("彭羚", "Cass Phang"),
        "cass phang" to listOf("Cass Phang", "彭羚"),
        "peng ling" to listOf("彭羚", "Cass Phang"),
        "张学友" to listOf("张学友", "張學友", "Jacky Cheung"),
        "張學友" to listOf("張學友", "张学友", "Jacky Cheung"),
        "zhang xue you" to listOf("张学友", "張學友", "Jacky Cheung"),
        "qing hua ci" to listOf("青花瓷"),
        "yu sheng" to listOf("余生"),
        "余忠平" to listOf("余忠平", "Yu Zhongping"),
        "粤语" to listOf("粤语", "粵語", "Cantonese", "Cantopop"),
        "粵語" to listOf("粵語", "粤语", "Cantonese", "Cantopop"),
        "国语" to listOf("国语", "國語", "Mandarin", "Mandopop"),
        "國語" to listOf("國語", "国语", "Mandarin", "Mandopop"),
        "流行" to listOf("流行", "Pop", "Mandopop", "Cantopop"),
    )

    /**
     * 生成去重且保序的查询词列表；原词永远排第一，后续才是可审计别名。
     */
    fun expand(query: String, maxTerms: Int = 6): List<String> {
        val original = query.trim()
        if (original.isEmpty()) return emptyList()
        val linked = ALIASES[original].orEmpty() + ALIASES[original.lowercase()].orEmpty()
        val pinyin = pinyinFallback(original)
        val result = linked(original, linked + pinyin)
        return result.take(maxTerms.coerceAtLeast(1))
    }

    /**
     * 用上游字段计算很轻的相关性分数；只用于排序，不作为许可或可用性证据。
     */
    fun relevanceScore(query: String, vararg fields: String?): Int {
        val needles = (listOf(query.trim()) + expand(query).drop(1))
            .filter { it.length >= 2 }
            .map { it.lowercase() }
            .distinct()
        if (needles.isEmpty()) return 0
        val haystack = fields.filterNotNull().joinToString(" ").lowercase()
        return needles.sumOf { needle ->
            when {
                haystack == needle -> 12
                haystack.contains(needle) -> 6
                else -> 0
            }
        }
    }

    /** 判断文本里是否含中日韩表意文字，用于把中文内容与纯英文器乐区分开。 */
    fun hasCjk(text: String): Boolean = text.any { it.code in 0x3400..0x9FFF || it.code in 0xF900..0xFAFF }

    /** 只对少量明确词条提供拼音降级；未知词不臆造拼音，避免错误扩大查询。 */
    private fun pinyinFallback(query: String): List<String> = when (query) {
        "晴天" -> listOf("qing tian")
        "稻香" -> listOf("dao xiang")
        "青花瓷" -> listOf("qing hua ci")
        "夜曲" -> listOf("ye qu")
        "告白气球" -> listOf("gao bai qi qiu")
        else -> emptyList()
    }

    private fun linked(original: String, candidates: List<String>): List<String> =
        buildList {
            add(original)
            candidates.forEach { candidate ->
                if (candidate.isNotBlank() && none { it.equals(candidate, ignoreCase = true) }) add(candidate)
            }
        }
}
