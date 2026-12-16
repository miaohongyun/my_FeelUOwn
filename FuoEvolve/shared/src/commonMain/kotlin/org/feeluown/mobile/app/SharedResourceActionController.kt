package org.feeluown.mobile

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** 分享链接需要用户确认的临时使用提示（K6.2.3）。 */
data class SharedResourceProviderPrompt(
    val providerId: String,
    val providerName: String,
    val message: String,
)

interface SharedResourceActionPort {
    val feedback: StateFlow<String?>
    /** 分享链接指向用户已关闭音源时的确认提示；无待确认时为 null（K6.2.3）。 */
    val providerPrompt: StateFlow<SharedResourceProviderPrompt?>
    fun open(text: String)
    fun dismissFeedback(feedback: String)
    /** 用户同意临时打开一次：不修改永久启用偏好（K6.2.3）。 */
    fun confirmTemporaryUse() = Unit
    /** 用户拒绝/取消：不做任何修改（K6.2.3）。 */
    fun declineProviderPrompt() = Unit
}

object NoOpSharedResourceActionPort : SharedResourceActionPort {
    override val feedback: StateFlow<String?> = MutableStateFlow(null)
    override val providerPrompt: StateFlow<SharedResourceProviderPrompt?> = MutableStateFlow(null)
    override fun open(text: String) = Unit
    override fun dismissFeedback(feedback: String) = Unit
}

/** 分享链接访问某个音源时的判定（K6.2.3）。 */
enum class ShareProviderAccess {
    /** 已经启用：直接打开。 */
    ALREADY_ENABLED,
    /** 用户从未关闭过该来源：沿用原有自动启用行为。 */
    AUTO_ENABLE_ALLOWED,
    /** 用户明确关闭过：不得静默永久启用，需用户确认后临时打开一次。 */
    TEMPORARY_USE_REQUIRES_CONSENT,
}

/**
 * 判定分享链接能否直接打开/自动启用目标音源（K6.2.3）。
 *
 * 用户明确关闭过的来源（含「显式关闭全部音源」）一律走临时使用确认，
 * 不允许被分享链接静默永久加入 `enabledProviderIds`。
 */
fun decideShareProviderAccess(settings: AppSettings, providerId: String): ShareProviderAccess = when {
    providerId in settings.enabledProviderIds -> ShareProviderAccess.ALREADY_ENABLED
    settings.isProviderDisabledByUser(providerId) -> ShareProviderAccess.TEMPORARY_USE_REQUIRES_CONSENT
    else -> ShareProviderAccess.AUTO_ENABLE_ALLOWED
}

/**
 * 分享链接的「临时使用」确认状态机（K6.2.3）。
 *
 * 只负责提示与一次性打开回调，**不接触任何持久化设置**：
 * 用户同意临时使用时不会写入 `enabledProviderIds`，用户拒绝时更不会。
 */
internal class ShareProviderConsentGate(
    private val onTemporaryOpen: (ShareResourceRef) -> Unit,
    private val onFeedback: (String) -> Unit,
) {
    private val mutablePrompt = MutableStateFlow<SharedResourceProviderPrompt?>(null)
    val prompt: StateFlow<SharedResourceProviderPrompt?> = mutablePrompt.asStateFlow()
    private var pending: ShareResourceRef? = null

    fun request(resource: ShareResourceRef) {
        pending = resource
        mutablePrompt.value = SharedResourceProviderPrompt(
            providerId = resource.providerId,
            providerName = resource.providerName,
            message = "「${resource.providerName}」已被你关闭。是否仅本次临时打开？不会更改你的音源设置。",
        )
    }

    fun confirmTemporaryUse() {
        val resource = pending ?: return
        // 先消费 pending，避免重复点击/重复确认造成二次打开。
        pending = null
        mutablePrompt.value = null
        val result = runCatching { onTemporaryOpen(resource) }
        result
            .onSuccess { onFeedback("已临时打开「${resource.providerName}」，未更改音源设置") }
            .onFailure { throwable ->
                val message = throwable.providerFailureOrNull(resource.providerId)?.userMessage
                    ?: throwable.message
                    ?: "资源打开失败"
                onFeedback(message)
            }
    }

    fun decline() {
        val resource = pending
        pending = null
        mutablePrompt.value = null
        if (resource != null) {
            onFeedback("已取消打开「${resource.providerName}」，音源保持关闭")
        }
    }
}

fun createSharedResourceActionPort(
    providerRegistry: ProviderRegistryRepository,
    providerCatalog: ProviderCatalogFeatureController,
    providerDetails: ProviderDetailOwners,
    searchController: SearchFeatureController,
    settingsRepository: AppSettingsRepository,
    scope: CoroutineScope,
    onProviderConfigurationChanged: () -> Unit = {},
): SharedResourceActionPort = DefaultSharedResourceActionController(
    providerRegistry = providerRegistry,
    providerCatalog = providerCatalog,
    providerDetails = providerDetails,
    searchController = searchController,
    settingsRepository = settingsRepository,
    scope = scope,
    onProviderConfigurationChanged = onProviderConfigurationChanged,
)

private class DefaultSharedResourceActionController(
    private val providerRegistry: ProviderRegistryRepository,
    private val providerCatalog: ProviderCatalogFeatureController,
    private val providerDetails: ProviderDetailOwners,
    private val searchController: SearchFeatureController,
    private val settingsRepository: AppSettingsRepository,
    private val scope: CoroutineScope,
    private val onProviderConfigurationChanged: () -> Unit,
) : SharedResourceActionPort {
    private val mutableFeedback = MutableStateFlow<String?>(null)
    override val feedback: StateFlow<String?> = mutableFeedback.asStateFlow()
    private val consentGate = ShareProviderConsentGate(
        onTemporaryOpen = ::openResource,
        onFeedback = { message -> mutableFeedback.value = message },
    )
    override val providerPrompt: StateFlow<SharedResourceProviderPrompt?> = consentGate.prompt

    override fun confirmTemporaryUse() = consentGate.confirmTemporaryUse()

    override fun declineProviderPrompt() = consentGate.decline()

    override fun open(text: String) {
        if (openPlaylistMigrationNotificationLink(text)) return
        val resource = parseSharedResource(text)
        if (resource == null) {
            val query = sharedSearchQuery(text)
            if (query.isNullOrBlank()) {
                mutableFeedback.value = "无法识别分享链接"
            } else {
                searchController.searchText(query, providerId = null)
                mutableFeedback.value = "未识别为已支持音源链接，已按分享内容搜索"
            }
            return
        }
        scope.launch {
            runCatching {
                when (resolveAccess(resource.providerId)) {
                    ShareProviderAccess.ALREADY_ENABLED -> openResource(resource)
                    ShareProviderAccess.AUTO_ENABLE_ALLOWED -> {
                        enableProviderPermanently(resource.providerId)
                        openResource(resource)
                    }
                    // 用户明确关闭过：不写设置，先请求确认；确认后只临时打开一次（K6.2.3）。
                    ShareProviderAccess.TEMPORARY_USE_REQUIRES_CONSENT -> consentGate.request(resource)
                }
            }.onFailure { throwable ->
                mutableFeedback.value = throwable.providerFailureOrNull(resource.providerId)?.userMessage
                    ?: throwable.message
                    ?: "资源加载失败"
            }
        }
    }

    override fun dismissFeedback(feedback: String) {
        if (mutableFeedback.value == feedback) mutableFeedback.value = null
    }

    private suspend fun resolveAccess(providerId: String): ShareProviderAccess {
        val catalogState = providerCatalog.uiState.value
        val available = catalogState.availableProviders.ifEmpty {
            providerRegistry.initialize()
            providerRegistry.availableProviders()
        }
        if (available.none { it.providerId == providerId }) error("未找到 provider：$providerId")
        return decideShareProviderAccess(settingsRepository.awaitSettings(), providerId)
    }

    /** 仅在用户从未关闭过该来源时使用：沿用原有自动启用并持久化行为。 */
    private suspend fun enableProviderPermanently(providerId: String) {
        val settings = settingsRepository.awaitSettings()
        val enabled = settings.enabledProviderIds + providerId
        providerRegistry.updateEnabledProviders(enabled)
        settingsRepository.update { current ->
            current.copy(
                enabledProviderIds = enabled,
                // 保持 enabled 与 userDisabled 互斥（K6.2.3）。
                userDisabledProviderIds = current.userDisabledProviderIds - providerId,
            )
        }
        onProviderConfigurationChanged()
        providerCatalog.refresh()
    }

    private fun openResource(resource: ShareResourceRef) {
        when (resource.type) {
            ShareResourceType.Song -> providerDetails.track.open(resource.toPlaceholderTrack())
            ShareResourceType.Playlist -> providerDetails.playlist.open(resource.toProviderPlaylist())
            ShareResourceType.Artist,
            ShareResourceType.Album -> providerDetails.mediaItem.open(resource.toProviderMediaItem())
        }
    }

    private fun ShareResourceRef.toPlaceholderTrack(): MusicTrack {
        val trackId = toProviderTrackId()
        return MusicTrack(
            id = trackId,
            title = title,
            artists = artists,
            album = album,
            source = providerId,
            sourceType = TrackSourceType.Provider,
            providerId = trackId,
            providerName = providerName.ifBlank { providerId },
            providerUrl = providerUrl,
        )
    }
}

private fun openPlaylistMigrationNotificationLink(text: String): Boolean {
    val normalized = text.trim()
    val prefix = "fuo://playlist-migration/"
    if (!normalized.startsWith(prefix)) return false
    val payload = normalized.removePrefix(prefix)
    val taskId = payload.substringBefore('?').trim()
    val target = payload.substringAfter('?', "")
        .split('&')
        .firstNotNullOfOrNull { part ->
            val key = part.substringBefore('=')
            if (key == "target") part.substringAfter('=', "") else null
        }
        ?.takeIf(String::isNotBlank)
        ?: return true
    if (taskId.isNotBlank()) openPlaylistMigrationFromNotification(taskId, target)
    return true
}
