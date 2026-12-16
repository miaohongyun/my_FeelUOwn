package org.feeluown.mobile

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * K6.2.3 分享链接不得覆盖用户关闭选择。
 *
 * 守的是：用户明确关闭的音源，打开对应分享链接时只能「确认后临时打开一次」，
 * 不能静默永久写进 enabledProviderIds；同意或拒绝都不改持久化启用集合。
 */
class SharedResourceProviderConsentTest {

    private val userSelection = AppSettings(
        enabledProviderIds = setOf("netease"),
        providerSelectionUserControlled = true,
        userDisabledProviderIds = setOf("qqmusic"),
    )

    private fun shareRef(providerId: String) = ShareResourceRef(
        type = ShareResourceType.Song,
        providerId = providerId,
        providerName = providerId,
        identifier = "1",
        title = "测试歌曲",
    )

    @Test
    fun enabledProviderOpensDirectly() {
        assertEquals(
            ShareProviderAccess.ALREADY_ENABLED,
            decideShareProviderAccess(userSelection, "netease"),
        )
    }

    @Test
    fun userDisabledProviderRequiresConsent() {
        assertEquals(
            ShareProviderAccess.TEMPORARY_USE_REQUIRES_CONSENT,
            decideShareProviderAccess(userSelection, "qqmusic"),
            "用户明确关闭的音源不能被分享链接静默永久启用",
        )
    }

    @Test
    fun explicitlyAllDisabledRequiresConsentForEveryProvider() {
        val allOff = AppSettings(
            enabledProviderIds = emptySet(),
            providerSelectionUserControlled = true,
            userDisabledProviderIds = LEGACY_DEFAULT_ENABLED_PROVIDER_IDS,
        )
        listOf("netease", "qqmusic", "ytmusic", "lxscript").forEach { providerId ->
            assertEquals(
                ShareProviderAccess.TEMPORARY_USE_REQUIRES_CONSENT,
                decideShareProviderAccess(allOff, providerId),
                "显式关闭全部音源后，任何来源都要先征得用户同意：$providerId",
            )
        }
    }

    @Test
    fun neverDisabledProviderKeepsAutoEnableBehavior() {
        assertEquals(
            ShareProviderAccess.AUTO_ENABLE_ALLOWED,
            decideShareProviderAccess(userSelection, "ytmusic"),
            "用户从未关闭过的来源沿用原有自动启用行为",
        )
    }

    @Test
    fun confirmTemporaryUseOpensOnceAndLeavesPersistedSelectionUntouched() = runTest {
        val settingsRepository = InMemoryAppSettingsRepository(userSelection)
        val opened = mutableListOf<ShareResourceRef>()
        val feedback = mutableListOf<String>()
        val gate = ShareProviderConsentGate(
            onTemporaryOpen = { opened += it },
            onFeedback = { feedback += it },
        )
        val resource = shareRef("qqmusic")

        // 1. 用户关闭该音源后打开对应分享链接：先出确认提示，不直接打开也不改设置。
        gate.request(resource)
        assertNotNull(gate.prompt.value, "已关闭音源应弹确认提示")
        assertEquals("qqmusic", gate.prompt.value?.providerId)
        assertTrue(opened.isEmpty(), "确认前不得打开")
        assertEquals(userSelection, settingsRepository.awaitSettings(), "确认前不得修改设置")

        // 2. 用户同意临时使用：只打开一次。
        gate.confirmTemporaryUse()
        assertEquals(listOf(resource), opened)
        assertNull(gate.prompt.value, "确认后提示必须关闭")
        assertTrue(feedback.last().contains("未更改音源设置"))

        // 3. 临时操作结束后检查持久化集合：仍是关闭状态。
        val after = settingsRepository.awaitSettings()
        assertEquals(setOf("netease"), after.enabledProviderIds)
        assertTrue("qqmusic" in after.userDisabledProviderIds)

        // 4. App 重启后仍保持用户原来的关闭状态。
        val restarted = after.toPersistedSettings().toAppSettings()
        assertFalse("qqmusic" in restarted.enabledProviderIds, "重启后不得遗留永久启用状态")
        assertTrue("qqmusic" in restarted.userDisabledProviderIds)
        assertEquals(
            ShareProviderAccess.TEMPORARY_USE_REQUIRES_CONSENT,
            decideShareProviderAccess(restarted, "qqmusic"),
        )
    }

    @Test
    fun decliningKeepsProviderClosedAndNeverOpens() = runTest {
        val settingsRepository = InMemoryAppSettingsRepository(userSelection)
        val opened = mutableListOf<ShareResourceRef>()
        val feedback = mutableListOf<String>()
        val gate = ShareProviderConsentGate(
            onTemporaryOpen = { opened += it },
            onFeedback = { feedback += it },
        )
        val resource = shareRef("qqmusic")

        gate.request(resource)
        // 用户拒绝重新启用。
        gate.decline()

        assertTrue(opened.isEmpty(), "用户拒绝后不得打开资源")
        assertNull(gate.prompt.value, "拒绝后提示必须关闭")
        assertTrue(feedback.last().contains("保持关闭"))
        val after = settingsRepository.awaitSettings()
        assertEquals(setOf("netease"), after.enabledProviderIds)
        assertTrue("qqmusic" in after.userDisabledProviderIds)
        // 拒绝后再次确认也不会打开（pending 已清空）。
        gate.confirmTemporaryUse()
        assertTrue(opened.isEmpty())
    }

    @Test
    fun temporaryUseOfAllDisabledSelectionDoesNotReEnableDefaults() = runTest {
        val allOff = AppSettings(
            enabledProviderIds = emptySet(),
            providerSelectionUserControlled = true,
            userDisabledProviderIds = LEGACY_DEFAULT_ENABLED_PROVIDER_IDS,
        )
        val settingsRepository = InMemoryAppSettingsRepository(allOff)
        val opened = mutableListOf<ShareResourceRef>()
        val gate = ShareProviderConsentGate(
            onTemporaryOpen = { opened += it },
            onFeedback = {},
        )

        gate.request(shareRef("netease"))
        gate.confirmTemporaryUse()

        assertEquals(1, opened.size)
        val after = settingsRepository.awaitSettings()
        assertTrue(after.enabledProviderIds.isEmpty(), "临时打开后启用集合必须仍为空")
        assertTrue(after.isAllProvidersDisabled(), "搜索页仍应保持「所有音源都已关闭」")
    }
}
