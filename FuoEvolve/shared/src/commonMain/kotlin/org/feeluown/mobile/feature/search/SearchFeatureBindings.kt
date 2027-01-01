package org.feeluown.mobile

import kotlinx.coroutines.CoroutineScope

typealias SearchFeatureController = SearchFeatureOwner<MusicTrack, ProviderSearchResults>
typealias SearchUiState = SearchFeatureState<MusicTrack, ProviderSearchResults>

/** Preserves the existing application-facing state constructor while ownership lives in :feature:search. */
@Suppress("FunctionName")
fun SearchUiState(
    query: String = "",
    searchScope: SearchScope = SearchScope.All,
    selectedSearchProviderId: String? = null,
    searchResults: List<MusicTrack> = emptyList(),
    providerSearchResults: ProviderSearchResults = ProviderSearchResults(),
    providerSearchTab: ProviderSearchTab = ProviderSearchTab.Comprehensive,
    isLoading: Boolean = false,
    message: String? = null,
): SearchUiState = SearchFeatureState(
    providerSearchResults = providerSearchResults,
    query = query,
    searchScope = searchScope,
    selectedSearchProviderId = selectedSearchProviderId,
    searchResults = searchResults,
    providerSearchTab = providerSearchTab,
    isLoading = isLoading,
    message = message,
)

/** Composition-root binding from application repositories to the physical Search feature module. */
fun createSearchFeatureController(
    providerRepository: ProviderSearchRepository,
    localRepository: LocalMusicRepository,
    scope: CoroutineScope,
    providerIdsForSearch: () -> List<String>,
    providerExists: (String) -> Boolean,
    openSearch: () -> Unit,
    onPreferencesChanged: (SearchScope, String?) -> Unit,
    initialState: SearchUiState = SearchUiState(),
): SearchFeatureController = createSearchFeatureOwner(
    providerRepository = SearchProviderRepository { keyword, providerId ->
        providerRepository.searchAll(keyword, providerId)
    },
    localRepository = SearchLocalRepository(localRepository::search),
    resultOperations = AppSearchResultOperations,
    scope = scope,
    providerIdsForSearch = providerIdsForSearch,
    providerExists = providerExists,
    openSearch = openSearch,
    onPreferencesChanged = onPreferencesChanged,
    failureMessage = { throwable, providerId ->
        throwable.providerFailureOrNull(providerId)?.userMessage
            ?: throwable.toUserFacingMessage("搜索失败，请稍后重试")
    },
    initialState = initialState,
)

/** Keeps Recognition -> Search integration primitive at the physical feature boundary. */
fun SearchFeatureController.searchRecognizedSong(song: RecognizedSong) {
    searchRecognitionResult(song.title, song.artists)
}

/**
 * K6.14 生产来源能力注册表。
 *
 * 只把当前新安装默认启用的来源声明为可解析播放且提供完整曲目；其他来源仍按保守声明处理，
 * 用户显式开启后如果实际具备能力，可在后续专项按真实证据补充注册。这里不改变默认集合，
 * 也不把“搜索命中”或“HTTP 200”当作播放能力。
 */
fun createProductionSourceCapabilityRegistry(): SourceCapabilityRegistry = SourceCapabilityRegistry(
    // K6.24：按真实许可证/能力逐源声明。商业平台与主中文聚合源的版权许可未核实，
    // canProvideLicenseInfo = false；完整曲目判定在候选级结合试听标记与时长护栏兜底。
    DEFAULT_ENABLED_PROVIDER_IDS.map { providerId ->
        // K6.25-C：能力按真实解析能力逐源声明，不再把全部默认源硬编码成 HEALTHY/完整可播。
        // 主聚合经多后端池可解析完整曲目；原生 netease/qqmusic 匿名仅部分非 VIP 曲目可解析，
        // VIP 需登录或跨源后端池；bilibili 为视频源，不能保证完整音轨。
        when (providerId) {
            PRIMARY_CHINESE_AGGREGATE_PROVIDER_ID -> SourceCapabilityDeclaration(
                providerId = providerId,
                canSearch = true,
                canProvideMetadata = true,
                canResolvePlayback = true,
                canProvideFullTrack = true,
                canProvideHighQuality = true,
                canProvideLicenseInfo = false,
                healthStatus = SourceHealthStatus.UNKNOWN,
            )
            "netease", "qqmusic" -> SourceCapabilityDeclaration(
                providerId = providerId,
                canSearch = true,
                canProvideMetadata = true,
                canResolvePlayback = true,
                canProvideFullTrack = false,
                canProvideHighQuality = false,
                canProvideLicenseInfo = false,
                healthStatus = SourceHealthStatus.UNKNOWN,
            )
            "bilibili" -> SourceCapabilityDeclaration(
                providerId = providerId,
                canSearch = true,
                canProvideMetadata = true,
                canResolvePlayback = true,
                canProvideFullTrack = false,
                canProvideHighQuality = false,
                canProvideLicenseInfo = false,
                healthStatus = SourceHealthStatus.UNKNOWN,
            )
            else -> SourceCapabilityDeclaration(
                providerId = providerId,
                canSearch = true,
                canProvideMetadata = true,
                canResolvePlayback = true,
                canProvideFullTrack = true,
                canProvideHighQuality = false,
                canProvideLicenseInfo = false,
                healthStatus = SourceHealthStatus.UNKNOWN,
            )
        }
    } + listOf(
        // 已知 30 秒试听来源：可解析但不是完整曲目，统一路由不得把它们当完整播放候选。
        SourceCapabilityDeclaration(
            providerId = "nianxin-preview",
            canSearch = true,
            canProvideMetadata = true,
            canResolvePlayback = true,
            canProvideFullTrack = false,
            healthStatus = SourceHealthStatus.UNKNOWN,
        ),
        SourceCapabilityDeclaration(
            providerId = "apple-music-preview",
            canSearch = true,
            canProvideMetadata = true,
            canResolvePlayback = true,
            canProvideFullTrack = false,
            healthStatus = SourceHealthStatus.UNKNOWN,
        ),
        // 移出默认启用集但保留生产注册的 CC/开放目录源：用户手动开启后可正常搜索与解析，
        // 逐作品许可在曲目级 TrackLicense 表达，这里按开放目录声明 canProvideLicenseInfo = true。
        *K624_OPT_IN_OPEN_CATALOG_PROVIDER_IDS.map { providerId ->
            SourceCapabilityDeclaration(
                providerId = providerId,
                canSearch = true,
                canProvideMetadata = true,
                canResolvePlayback = true,
                canProvideFullTrack = true,
                canProvideLicenseInfo = true,
                healthStatus = SourceHealthStatus.UNKNOWN,
            )
        }.toTypedArray(),
        // K6.19/K6.20：其余聚合壳默认不启用；能力注册允许手动开启时正常解析，
        // 高音质声明未获无损证据、许可未核实，故保守声明。
        SourceCapabilityDeclaration(
            providerId = "quandouya-aggregate",
            canSearch = true,
            canProvideMetadata = true,
            canResolvePlayback = true,
            canProvideFullTrack = true,
            canProvideHighQuality = false,
            canProvideLicenseInfo = false,
            canDownload = false,
            healthStatus = SourceHealthStatus.UNKNOWN,
        ),
        SourceCapabilityDeclaration(
            providerId = "publicweb-aggregate",
            canSearch = true,
            canProvideMetadata = true,
            canResolvePlayback = true,
            canProvideFullTrack = true,
            canProvideHighQuality = false,
            canProvideLicenseInfo = false,
            canDownload = false,
            healthStatus = SourceHealthStatus.UNKNOWN,
        ),
        // K6.10 权利隔离的历史替代源：保留手动开启能力，不默认启用。
        SourceCapabilityDeclaration(
            providerId = "yiyin-chinesepop",
            canSearch = true,
            canProvideMetadata = true,
            canResolvePlayback = true,
            canProvideFullTrack = true,
            canProvideLicenseInfo = false,
            healthStatus = SourceHealthStatus.UNKNOWN,
        ),
        SourceCapabilityDeclaration(
            providerId = "xinghai-historical",
            canSearch = true,
            canProvideMetadata = true,
            canResolvePlayback = true,
            canProvideFullTrack = true,
            canProvideLicenseInfo = false,
            healthStatus = SourceHealthStatus.UNKNOWN,
        ),
    ),
)

/** K6.24 从新装默认集移出、但保留注册且允许用户手动开启的 CC/开放目录源。 */
val K624_OPT_IN_OPEN_CATALOG_PROVIDER_IDS = setOf(
    "modeb", "jamendo",
    "changqing-independent", "stellarwave-independent", "yuanli-independent",
    "changqing-fma", "nianxin-scottbuckley", "qdy-opengameart",
    "changqing-internetarchive", "tongyi-wikimedia",
    "yuningxi-incompetech", "fish-music-openmusicarchive",
    "suyin-audiomusic", "music-downloader-v6-legal",
)

/**
 * K6.13 组合根入口：创建统一曲库搜索服务。
 *
 * 复用现有 ProviderSearchRepository / LocalMusicRepository；能力声明由调用方显式注册，
 * 未注册来源保持保守不可播放。该服务不修改既有 SearchFeature 的全关语义与偏好设置。
 */
fun createUnifiedCatalogSearchService(
    providerRepository: ProviderSearchRepository,
    localRepository: LocalMusicRepository,
    capabilities: SourceCapabilityRegistry,
    scope: CoroutineScope,
    providerIdsForSearch: () -> List<String>,
    enabledProviderIds: () -> Set<String>? = { null },
    scopeProvider: () -> SearchScope = { SearchScope.All },
    selectedProviderId: () -> String? = { null },
    timeoutMillis: Long = 12_000L,
    qualityResolver: (MusicTrack) -> QualityEvidence = { QualityEvidence() },
): UnifiedCatalogSearchService = UnifiedCatalogSearchService(
    providerRepository = providerRepository,
    localRepository = localRepository,
    capabilities = capabilities,
    providerIdsForSearch = providerIdsForSearch,
    enabledProviderIds = enabledProviderIds,
    scopeProvider = scopeProvider,
    selectedProviderId = selectedProviderId,
    scope = scope,
    timeoutMillis = timeoutMillis,
    qualityResolver = qualityResolver,
)

/**
 * K6.24 / K6.25-A 主搜索跨源同曲合并：同一录音室原曲在网易/QQ/聚合等多个来源命中时只展示一条。
 *
 * 合并键采用 [LibraryTrackIdentityResolver.ofTrack] 的 [LibraryTrackIdentity.recordingKey]
 * （规范化标题 + 全歌手集合 + 版本组合，ISRC 优先），保证 Live/演唱会、DJ/Remix、伴奏、
 * 翻唱、Explicit 等不同版本不误并；再用时长差与版本兼容性做二次护栏（差超过 30s 且一方 < 60s、
 * 或 [SongVersionMatcher.conflicts] 判冲突时不合并）。
 * 每组保留一条主展示 [MusicTrack]：按「身份匹配分 + 可解析后端覆盖度 + 来源优先级」排序，
 * 主聚合排在前面是因为它覆盖多平台后端，而不是硬编码 +30 把它的翻唱也顶上去；
 * `bilibili` 等非录音室视频源排最后。空标题/空歌手回退到来源级键，不做模糊猜测。
 */
fun mergeLogicalSearchTracks(ordered: List<MusicTrack>, query: String = ""): List<MusicTrack> {
    data class Group(
        val key: String,
        val representative: MusicTrack,
        val durationMs: Long?,
        val versionKinds: Set<SongVersionKind>,
    )
    val groups = LinkedHashMap<String, Group>()
    for (track in ordered) {
        val isPreview = track.providerTags.contains("preview-only")
        val identity = LibraryTrackIdentityResolver.ofTrack(track, isPreview = isPreview)
        // 标题或歌手缺失时走来源级回退键，避免把不同来源的空元数据曲目误合并。
        // 试听片段与完整曲目永不并入同一展示条目。
        val key = identity.recordingKey
        val existing = groups[key]
        if (existing == null) {
            groups[key] = Group(key, track, track.durationMs, identity.versionKinds)
            continue
        }
        val existingIsPreview = existing.representative.providerTags.contains("preview-only")
        // 版本兼容护栏：即使 recordingKey 相同（如 ISRC 归组），Live/伴奏/翻唱/试听也不得并进原唱完整曲。
        val versionConflict = SongVersionMatcher.conflicts(existing.versionKinds, identity.versionKinds)
        // 时长护栏：两者时长都已知且差异过大（一方 < 60s 且差值 > 30s）时不合并。
        val left = existing.durationMs
        val right = track.durationMs
        val durationConflict = left != null && right != null &&
            kotlin.math.abs(left - right) > 30_000L &&
            (left < 60_000L || right < 60_000L)
        if (versionConflict || durationConflict || isPreview != existingIsPreview) {
            val splitKey = "$key|split=${track.id}"
            groups[splitKey] = Group(splitKey, track, right, identity.versionKinds)
            continue
        }
        if (searchTrackPriority(track) > searchTrackPriority(existing.representative)) {
            groups[key] = Group(key, track, right ?: left, identity.versionKinds)
        }
    }
    // K6.31 FIX-K631-2：Live/伴奏/Cover 与原唱 recordingKey 不同属不同组，组内优先级选代表不会压后跨组变体。
    // 组间按展示优先级稳定降序排列（sortedByDescending 为稳定排序），同分保持上游插入顺序。
    val representatives = groups.values.map { it.representative }
    // K6.31 FIX-K631-2b / F-1：用户显式搜索版本词（如「遇见 Live」「晴天 DJ 版」「xxx 伴奏」）时，
    // 优先展示匹配该版本意图的候选；仅当查询词尾部确有版本标记时才启用，避免英文歌名
    // （如 `Live Forever`、`Cover Me`）被整词匹配误判为版本意图。无标记时保持原唱纯度重排。
    val requestedKinds = explicitQueryVersionKinds(query)
    if (requestedKinds.isEmpty()) {
        return representatives.sortedByDescending { searchTrackPriority(it) }
    }
    return representatives.sortedByDescending { track ->
        val kinds = LibraryTrackIdentityResolver.ofTrack(track).versionKinds
        val requestedBonus = if (kinds.containsAll(requestedKinds)) 100 else 0
        requestedBonus + searchTrackPriority(track)
    }
}

/** K6.31 F-1：中文版本后缀（紧贴歌名、不带空格也比照尾词标记）。长后缀排前优先匹配。 */
private val TRAILING_CJK_VERSION_SUFFIXES = listOf(
    "现场版", "伴奏", "翻唱", "现场", "混音", "纯音乐", "不插电",
)

/**
 * K6.31 F-1：判断查询词是否**明确在尾部指定了某版本**，返回对应版本集合。
 *
 * 不复用整串 [SongVersionMatcher.kindsOf]：拉丁版本词为整词匹配，
 * `Live Forever` / `Cover Me` / `Solo` 这类英文歌名会被误判成“用户要现场版/翻唱版”，
 * 反而把原唱压后。本函数只认三类尾部标记：
 * 1. 末尾括号注记：`遇见 (Live)`、`晴天(Live 版)`、`富士山下（伴奏）` → 取最后一个括号内的版本集合；
 * 2. 末尾空格分隔尾词：`遇见 Live`、`晴天 DJ`、`遇见 Live 版`（末尾 `版` 并入前一尾词）→ 取尾词版本集合；
 *    `Live Forever` 尾词是 `Forever`，`Cover Me` 尾词是 `Me`，均不命中，保持原唱纯度重排；
 *    单独一个英文词（如 `Live`、`Solo`）视为歌名本身，不判为版本意图；
 * 3. 单个中文 token 的紧贴后缀：`晴天伴奏`、`晴天现场版` → 需前缀仍有歌名主体（整串长度大于后缀）。
 *
 * 都不命中返回空集合，由调用方走原唱纯度重排。
 */
internal fun explicitQueryVersionKinds(query: String): Set<SongVersionKind> {
    val trimmed = query.trim()
    if (trimmed.isEmpty()) return emptySet()
    // 全角括号/全角空格先在本地归一，避免依赖底层 normalizer 的内部实现。
    val normalized = trimmed
        .replace('（', '(')
        .replace('）', ')')
        .replace('\u3000', ' ')
    // 情形 A：末尾括号注记。
    if (normalized.endsWith(')')) {
        val open = normalized.lastIndexOf('(')
        if (open >= 0 && open < normalized.lastIndex) {
            val inner = normalized.substring(open + 1, normalized.length - 1)
            val bracketKinds = SongVersionMatcher.kindsOf(inner)
            if (bracketKinds.isNotEmpty()) return bracketKinds
        }
    }
    val tokens = normalized.split(Regex("\\s+")).filter { it.isNotEmpty() }
    // 情形 B：末尾空格分隔的尾词标记（至少两个 token，保护单英文单词歌名）。
    if (tokens.size >= 2) {
        var tail = tokens.last()
        // 「遇见 Live 版」：末尾单独的「版」与前一尾词合并后再判版本标记。
        if (tail == "版" && tokens.size >= 3) tail = tokens[tokens.size - 2] + tail
        val tailKinds = SongVersionMatcher.kindsOf(tail)
        if (tailKinds.isNotEmpty()) return tailKinds
        return emptySet()
    }
    // 情形 C：单个中文 token 的紧贴版本后缀（如「晴天伴奏」）。
    val single = tokens.singleOrNull()
    if (single != null) {
        val suffix = TRAILING_CJK_VERSION_SUFFIXES.firstOrNull { single.endsWith(it) && single.length > it.length }
        if (suffix != null) {
            val suffixKinds = SongVersionMatcher.kindsOf(suffix)
            if (suffixKinds.isNotEmpty()) return suffixKinds
        }
    }
    return emptySet()
}

/**
 * 展示优先级：数值越大越优先，用于同曲合并时挑选主展示曲目。
 *
 * K6.25-A：改由「身份纯度（无版本标记/非翻唱）+ 可解析后端覆盖度 + 短试听降权」共同决定，
 * 不再给原生 netease/qqmusic 硬编码 +20 去压过主聚合中同一首原唱。
 */
private fun searchTrackPriority(track: MusicTrack): Int {
    val identity = LibraryTrackIdentityResolver.ofTrack(track)
    val identityBonus = when {
        SongVersionMatcher.isCoverAnnotation(track.title, track.artists) ||
            SongVersionKind.COVER in identity.versionKinds -> -60
        identity.versionKinds.isNotEmpty() -> -40 // Live/伴奏/Remix 等版本降权
        else -> 15 // 录音室原唱纯度最佳
    }
    val backendCoverageBonus = when (track.source) {
        // 主聚合经 6 后端池覆盖网易/QQ/酷狗等平台，故同曲优先展示它。
        PRIMARY_CHINESE_AGGREGATE_PROVIDER_ID -> 30
        "netease", "qqmusic", "kugou" -> 20
        "kuwo" -> 10
        "bilibili" -> -30
        else -> 0
    }
    // K6.31 FIX-K631-2：时长未知（null）不代表短试听，只有已知且 <45s 才降权。
    val durationMs = track.durationMs
    val durationBonus = when {
        durationMs != null && durationMs < 45_000L -> -20 // 短试听降权
        else -> 0
    }
    return identityBonus + backendCoverageBonus + durationBonus
}

internal object AppSearchResultOperations : SearchResultOperations<MusicTrack, ProviderSearchResults> {
    override fun empty(errorMessage: String?): ProviderSearchResults = ProviderSearchResults(errorMessage = errorMessage)

    override fun tracks(results: ProviderSearchResults): List<MusicTrack> = tracksForQuery(results, "")

    override fun merge(results: List<ProviderSearchResults>): ProviderSearchResults = mergeForQuery(results, "")

    override fun tracksForQuery(results: ProviderSearchResults, query: String): List<MusicTrack> =
        mergeLogicalSearchTracks(
            buildList {
                // K6.25-A：bestMatches 不得绕过合并顺序，排在 results.tracks 之后作为补充。
                addAll(results.tracks)
                results.bestMatches.forEach { hit ->
                    if (hit is ProviderSearchHit.Track) add(hit.value)
                }
            }.distinctBy { it.id },
            query,
        )

    override fun mergeForQuery(results: List<ProviderSearchResults>, query: String): ProviderSearchResults = ProviderSearchResults(
        tracks = mergeLogicalSearchTracks(roundRobin(results.map { it.tracks }).distinctBy { it.id }, query),
        playlists = roundRobin(results.map { it.playlists }).distinctBy { it.id },
        artists = roundRobin(results.map { it.artists }).distinctBy { it.id },
        albums = roundRobin(results.map { it.albums }).distinctBy { it.id },
        videos = roundRobin(results.map { it.videos }).distinctBy { it.id },
        // K6.25-A：bestMatches 同样按逻辑录音身份跨源去重，不再按原始 platform track id 去重。
        bestMatches = mergeBestMatchHits(results.flatMap { it.bestMatches }),
        errorMessage = results.mapNotNull { it.errorMessage }
            .distinct()
            .joinToString("；")
            .takeIf(String::isNotBlank),
    )

    override fun totalCount(results: ProviderSearchResults): Int =
        tracks(results).size +
            results.playlists.size +
            results.artists.size +
            results.albums.size +
            results.videos.size

    override fun errorMessage(results: ProviderSearchResults): String? = results.errorMessage

    override fun trackId(track: MusicTrack): String = track.id
}

private fun <T> roundRobin(groups: List<List<T>>): List<T> {
    if (groups.isEmpty()) return emptyList()
    val maxSize = groups.maxOfOrNull { it.size } ?: 0
    return buildList {
        repeat(maxSize) { index ->
            groups.forEach { group -> group.getOrNull(index)?.let(::add) }
        }
    }
}

/**
 * K6.25-A：对「最佳结果」按逻辑录音身份跨源去重。
 *
 * 曲目命中采用 [LibraryTrackIdentityResolver.ofTrack] 的 [LibraryTrackIdentity.recordingKey]
 * 作为去重键，同组按 [searchTrackPriority] 选代表；歌手/专辑/歌单/视频仍按来源内 ID 去重。
 */
private fun mergeBestMatchHits(hits: List<ProviderSearchHit>): List<ProviderSearchHit> {
    val merged = LinkedHashMap<String, ProviderSearchHit>()
    hits.forEach { hit ->
        val key = if (hit is ProviderSearchHit.Track) {
            "rec:${LibraryTrackIdentityResolver.ofTrack(hit.value).recordingKey}"
        } else {
            searchHitKey(hit)
        }
        val existing = merged[key]
        if (existing == null ||
            (hit is ProviderSearchHit.Track && existing is ProviderSearchHit.Track &&
                searchTrackPriority(hit.value) > searchTrackPriority(existing.value))
        ) {
            merged[key] = hit
        }
    }
    return merged.values.toList()
}

private fun searchHitKey(hit: ProviderSearchHit): String = when (hit) {
    is ProviderSearchHit.Track -> "track:${hit.value.id}"
    is ProviderSearchHit.Artist -> "artist:${hit.value.id}"
    is ProviderSearchHit.Album -> "album:${hit.value.id}"
    is ProviderSearchHit.Playlist -> "playlist:${hit.value.id}"
    is ProviderSearchHit.Video -> "video:${hit.value.id}"
}
