package org.feeluown.mobile

import kotlinx.serialization.Serializable

/** K6.22-A 个人音乐库身份证据等级；只描述身份确定性，不代表版权或许可状态。 */
@Serializable
enum class LibraryIdentityEvidenceLevel {
    ISRC,
    AUDIO_FINGERPRINT,
    OFFICIAL_RELEASE_ID,
    NORMALIZED_METADATA,
    SOURCE_SCOPED_FALLBACK,
}

/** K6.22-A 统一身份解析结果：录音级身份用于收藏/歌单归并，播放资源身份区分来源与试听。 */
@Serializable
data class LibraryTrackIdentity(
    val recordingKey: String,
    val playbackResourceKey: String,
    val evidenceLevel: LibraryIdentityEvidenceLevel,
    val versionKinds: Set<SongVersionKind>,
    val isPreview: Boolean,
    val evidence: List<String>,
)

/**
 * K6.22-A 面向个人音乐库的统一身份解析器。
 *
 * 在既有 [StableCatalogIdentityResolver] / [RecordingIdentityMatcher] 之上提供
 * 收藏、歌单、播放历史可直接持久化使用的确定性字符串键：
 * - 优先级：ISRC > 音频指纹 > 官方发行标识 > 严格归一化标题+全歌手集合+版本组合 > 来源级回退；
 * - [recordingKey] 不含 Provider 原始 ID 与专辑是否缺失，因此跨来源同一录音可稳定归并；
 * - [playbackResourceKey] 包含 providerId/trackId/是否试听，确保试听片段与完整音源、
 *   不同 Provider 的播放资源身份永不混淆；
 * - 标题或歌手缺失时不做模糊猜测，直接回退到来源级键，避免误合并。
 *
 * 任务书概念映射（直接复用既有模型，不另建重复类型）：
 * - TrackEdition ↔ [RecordingVersion] / [SongVersionKind]（由 [LibraryTrackIdentity.versionKinds] 表达）；
 * - IdentityEvidence ↔ [RecordingIdentity] + [StableCatalogIdentity]，本类用 [LibraryIdentityEvidenceLevel] 分级；
 * - CanonicalTrackId ↔ [CanonicalTrack.canonicalTrackId] 或本类的 [LibraryTrackIdentity.recordingKey]；
 * - ProviderTrackId ↔ [SourceTrackRef.trackId]，只参与 [playbackResourceKeyFor] 或来源级回退，绝不单独充当全局录音键。
 */
object LibraryTrackIdentityResolver {
    /**
     * 计算录音级统一身份键（供收藏、歌单、历史跨来源归并使用）。
     * 试听片段与完整曲目若属于同一录音，返回同一录音键；播放资源差异由 playbackResourceKey 表达。
     */
    fun recordingKeyFor(
        title: String,
        artists: String,
        album: String? = null,
        isrc: String? = null,
        audioFingerprint: String? = null,
        officialReleaseId: String? = null,
        providerId: String? = null,
        trackId: String? = null,
    ): String = resolve(
        title = title,
        artists = artists,
        album = album,
        isrc = isrc,
        audioFingerprint = audioFingerprint,
        officialReleaseId = officialReleaseId,
        providerId = providerId,
        trackId = trackId,
    ).recordingKey

    /** 计算播放资源级身份键（区分来源、Provider 内曲目 ID 与试听片段）。 */
    fun playbackResourceKeyFor(
        providerId: String?,
        trackId: String?,
        isPreview: Boolean = false,
    ): String {
        val safeProvider = providerId?.trim().orEmpty().ifBlank { "unknown" }
        val safeTrack = trackId?.trim().orEmpty().ifBlank { "unknown" }
        return "lib-play-${hash("$safeProvider|$safeTrack|preview=$isPreview")}"
    }

    /** 从播放模型 [MusicTrack] 计算统一身份；智能换源曲目以原始用户曲目身份为准。 */
    fun ofTrack(track: MusicTrack, isPreview: Boolean = false): LibraryTrackIdentity {
        val effectiveProviderId = track.providerId ?: track.source
        val effectiveTrackId = track.originalId ?: track.id
        val effectiveTitle = track.originalTitle ?: track.title
        val effectiveArtists = track.originalArtists ?: track.artists
        val effectiveAlbum = track.originalAlbum ?: track.album
        return resolve(
            title = effectiveTitle,
            artists = effectiveArtists,
            album = effectiveAlbum,
            providerId = effectiveProviderId,
            trackId = effectiveTrackId,
            isPreview = isPreview,
        )
    }

    /**
     * 完整参数解析。
     *
     * [officialReleaseId] 仅在 [officialReleaseEvidenceVerified] 为 true（即有可靠官方发行证据）时参与全局键；
     * 未经核实的发行号或平台内部专辑 ID 不会把曲目绑到全局录音键上。[additionalVersionKinds] 用于合入
     * 结构化版本字段（如 [RecordingVersion.kinds]），避免标签只存在于结构化字段时被漏判。
     */
    fun resolve(
        title: String,
        artists: String,
        album: String? = null,
        isrc: String? = null,
        audioFingerprint: String? = null,
        officialReleaseId: String? = null,
        providerId: String? = null,
        trackId: String? = null,
        isPreview: Boolean = false,
        additionalVersionKinds: Set<SongVersionKind> = emptySet(),
        officialReleaseEvidenceVerified: Boolean = true,
    ): LibraryTrackIdentity {
        val normalizedIsrc = normalizeIsrc(isrc)
        val fingerprint = audioFingerprint?.trim()?.takeIf { it.isNotEmpty() }
        val releaseId = officialReleaseId?.trim()?.takeIf {
            officialReleaseEvidenceVerified && it.isNotEmpty()
        }
        val cleanTitle = stripPromotionalSuffixes(title)
        // K6.25-A：标题带「(原唱 XXX)」且标注歌手与条目歌手不一致时，按翻唱版本处理，
        // 避免他人翻唱被归并进原唱的录音身份。
        val annotationCover = if (SongVersionMatcher.isCoverAnnotation(title, artists)) {
            setOf(SongVersionKind.COVER)
        } else {
            emptySet()
        }
        val versionKinds = SongVersionMatcher.kindsOf(title, album) + additionalVersionKinds + annotationCover
        val playbackKey = playbackResourceKeyFor(providerId, trackId, isPreview)
        val normalizedTitle = CatalogTextNormalizer.normalizeTitle(cleanTitle)
        val artistKey = artistSetKey(artists)

        val pair: Pair<String, LibraryIdentityEvidenceLevel> = when {
            normalizedIsrc != null ->
                "lib-rec-isrc-${hash(normalizedIsrc)}" to LibraryIdentityEvidenceLevel.ISRC
            fingerprint != null ->
                "lib-rec-fp-${hash(fingerprint)}" to LibraryIdentityEvidenceLevel.AUDIO_FINGERPRINT
            releaseId != null ->
                "lib-rec-rel-${hash(releaseId)}" to LibraryIdentityEvidenceLevel.OFFICIAL_RELEASE_ID
            normalizedTitle.isNotBlank() && artistKey.isNotBlank() -> {
                val versionKey = versionKinds.sortedBy { it.name }.joinToString(",") { it.name }
                val material = "$normalizedTitle|$artistKey|$versionKey"
                "lib-rec-meta-${hash(material)}" to LibraryIdentityEvidenceLevel.NORMALIZED_METADATA
            }
            else -> playbackKey.replace("lib-play-", "lib-rec-src-") to
                LibraryIdentityEvidenceLevel.SOURCE_SCOPED_FALLBACK
        }

        val evidence = buildList {
            add("level=${pair.second.name}")
            add("versionKinds=${versionKinds.sortedBy { it.name }.joinToString(",")}")
            when (pair.second) {
                LibraryIdentityEvidenceLevel.ISRC -> add("isrc=$normalizedIsrc")
                LibraryIdentityEvidenceLevel.AUDIO_FINGERPRINT -> add("fingerprint=present")
                LibraryIdentityEvidenceLevel.OFFICIAL_RELEASE_ID -> {
                    add("official_release_id=$releaseId")
                    add("official_release_evidence=verified")
                }
                LibraryIdentityEvidenceLevel.NORMALIZED_METADATA -> {
                    add("normalized_title=$normalizedTitle")
                    add("artist_set=$artistKey")
                }
                LibraryIdentityEvidenceLevel.SOURCE_SCOPED_FALLBACK -> Unit
            }
            if (cleanTitle != title) add("promotional_suffix_removed")
            if (officialReleaseId?.isNotBlank() == true && !officialReleaseEvidenceVerified) {
                add("official_release_evidence_unverified_ignored")
            }
            if (album.isNullOrBlank()) add("album_missing_downgraded")
            if (pair.second == LibraryIdentityEvidenceLevel.SOURCE_SCOPED_FALLBACK) {
                add("title_or_artist_missing_source_fallback")
            }
        }
        return LibraryTrackIdentity(
            recordingKey = pair.first,
            playbackResourceKey = playbackKey,
            evidenceLevel = pair.second,
            versionKinds = versionKinds,
            isPreview = isPreview,
            evidence = evidence,
        )
    }

    /**
     * 从既有来源候选解析统一身份，自动合入 [CatalogTrackCandidate.version] 与试听标记。
     */
    fun resolveCandidate(
        candidate: CatalogTrackCandidate,
        officialReleaseId: String? = null,
        officialReleaseEvidenceVerified: Boolean = true,
    ): LibraryTrackIdentity = resolve(
        title = candidate.title,
        artists = candidate.artists.joinToString(",") { it.name },
        album = candidate.album,
        isrc = candidate.isrc,
        audioFingerprint = candidate.audioFingerprint,
        officialReleaseId = officialReleaseId,
        providerId = candidate.source.providerId,
        trackId = candidate.source.trackId,
        isPreview = candidate.source.isPreview,
        additionalVersionKinds = candidate.version.kinds,
        officialReleaseEvidenceVerified = officialReleaseEvidenceVerified,
    )

    /**
     * 剥离标题末尾的纯宣传后缀，但保留 Live/伴奏/Remix 与国/粤/英语等真实版本标记。
     *
     * 例如 `晴天 (正式版)` → `晴天`，而 `晴天（国语版）` 与 `晴天 (Live)` 保持不变。
     */
    fun stripPromotionalSuffixes(title: String): String {
        if (title.isBlank()) return title
        var text = title
        // 循环去掉末尾连续的宣传括号（含紧邻版本括号之前的宣传括号），不动歌名中间内容。
        var changed = true
        while (changed) {
            changed = false
            val bracketMatch = TRAILING_PROMO_BRACKET_REGEX.find(text)
            if (bracketMatch != null) {
                val candidate = text.removeRange(bracketMatch.range).trimEnd()
                if (candidate.isNotBlank()) {
                    text = candidate
                    changed = true
                }
            }
            val suffixMatch = TRAILING_PROMO_SUFFIX_REGEX.find(text)
            if (suffixMatch != null) {
                val candidate = suffixMatch.groupValues[1].trim()
                if (candidate.isNotBlank()) {
                    text = candidate
                    changed = true
                }
            }
        }
        return text
    }

    /** 返回去除宣传后缀后、再经 [CatalogTextNormalizer.normalizeTitle] 归一化的标题。 */
    fun normalizeTitleWithoutPromo(title: String): String =
        CatalogTextNormalizer.normalizeTitle(stripPromotionalSuffixes(title))

    /**
     * 判断两个播放资源是否可互换播放：同一播放资源恒可互换；
     * 跨来源替换仅在两边都是完整音源（非试听）且属于同一 [LibraryTrackIdentity.recordingKey] 时允许，
     * 试听片段永远不能冒充完整音源，试听片段也不跨来源互相顶替。
     */
    fun canInterchangePlayback(
        left: LibraryTrackIdentity,
        right: LibraryTrackIdentity,
    ): Boolean {
        if (left.playbackResourceKey == right.playbackResourceKey) return true
        return !left.isPreview && !right.isPreview && left.recordingKey == right.recordingKey
    }

    /** 校验并规范化 ISRC：标准 12 位（2 位字母国家码 + 10 位字母数字）。 */
    fun normalizeIsrc(value: String?): String? {
        val cleaned = value?.trim()?.uppercase()?.filter { it.isLetterOrDigit() }.orEmpty()
        return if (cleaned.length == 12 && ISRC_REGEX.matches(cleaned)) cleaned else null
    }

    /** 多歌手集合归一化：分隔符归一、繁简与全半角归一、排序去重；避免独唱与合唱误合并。 */
    fun artistSetKey(artists: String): String {
        val tokens = ARTIST_SPLIT_REGEX.split(artists)
            .map { CatalogTextNormalizer.normalizeText(it) }
            .filter { it.isNotBlank() }
            .distinct()
            .sorted()
        return tokens.joinToString(",")
    }

    private fun hash(value: String): String {
        var left = 0xcbf29ce484222325UL
        var right = 0x9e3779b97f4a7c15UL
        value.forEach { char ->
            left = (left xor char.code.toULong()) * 0x100000001b3UL
            right = (right + char.code.toULong() + (left shl 7)) * 0x100000001b3UL
        }
        return (left.toString(16) + right.toString(16)).take(24)
    }

    private val ISRC_REGEX = Regex("[A-Z]{2}[A-Z0-9]{10}")
    private val ARTIST_SPLIT_REGEX = Regex("(?i)\\s*(?:、|/|\\\\|,|，|&|；|;| feat\\.?\\s+| ft\\.?\\s+| featuring\\s+)\\s*")
    private const val PROMO_PHRASE = "(?:正式版|完整版|官方版|官方正式版|高音质版?|高品质版?)"
    private val TRAILING_PROMO_BRACKET_REGEX =
        Regex("[（(\\[【]\\s*$PROMO_PHRASE\\s*[）)\\]】](?=\\s*(?:[（(\\[【][^）)\\]】]*[）)\\]】]\\s*)*$)")
    private val TRAILING_PROMO_SUFFIX_REGEX =
        Regex("^(.*[\\s\\-–—:：])\\s*$PROMO_PHRASE\\s*$")
}
