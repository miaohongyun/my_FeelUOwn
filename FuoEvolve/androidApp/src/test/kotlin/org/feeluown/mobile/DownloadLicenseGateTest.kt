package org.feeluown.mobile

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.io.File
import java.net.URI
import java.nio.file.Files
import org.junit.After
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** K6.22-E 下载许可门禁矩阵与包装层 fail-closed 测试。 */
@OptIn(ExperimentalCoroutinesApi::class)
class DownloadLicenseGateTest {
    private val tempDirs = mutableListOf<File>()

    @After
    fun cleanUp() {
        tempDirs.forEach { it.deleteRecursively() }
    }

    private fun newTempDir(): File =
        Files.createTempDirectory("license-gate").toFile().also { tempDirs += it }

    private fun baseLicense(
        status: DownloadPermissionStatus = DownloadPermissionStatus.ALLOWED_PERSONAL,
        evidence: String? = "archive-api:official-download",
        type: String = "CC0 1.0",
        downloadLicense: Boolean = true,
        personalCopyAllowed: Boolean = true,
        platformDownloadAllowed: Boolean = true,
        playLicense: Boolean = true,
        attribution: String? = null,
        commercialUseAllowed: Boolean = false,
        reason: String? = null,
    ) = TrackLicense(
        licenseType = type,
        licenseUrl = null,
        attribution = attribution,
        playLicense = playLicense,
        downloadLicense = downloadLicense,
        commercialUseAllowed = commercialUseAllowed,
        derivativesAllowed = false,
        redistributionAllowed = false,
        personalCopyAllowed = personalCopyAllowed,
        platformDownloadAllowed = platformDownloadAllowed,
        downloadPermissionStatus = status,
        downloadPermissionEvidence = evidence,
        downloadPermissionReason = reason,
    )

    private fun track(license: TrackLicense?) = MusicTrack(
        id = "archive:t1",
        title = "测试曲目",
        artists = "作者",
        album = "专辑",
        source = "archive",
        sourceType = TrackSourceType.Provider,
        providerId = "archive",
        license = license,
    )

    @Test
    fun nullLicenseAndUnknownStatusAreDenied() {
        assertFalse(isStrictDownloadAllowed(track(null)))
        val unknown = track(baseLicense(status = DownloadPermissionStatus.UNKNOWN))
        val decision = evaluateStrictDownloadPermission(unknown)
        assertFalse(decision.allowed)
        assertEquals(DownloadPermissionStatus.UNKNOWN, decision.status)
        assertTrue(!decision.reason.isNullOrBlank())
    }

    @Test
    fun playOnlyPermissionIsNotDownloadPermission() {
        val streamOnly = track(
            baseLicense(
                status = DownloadPermissionStatus.ALLOWED_PERSONAL,
                downloadLicense = false,
                personalCopyAllowed = false,
                platformDownloadAllowed = false,
                playLicense = true,
                reason = "仅可在线播放",
            ),
        )
        assertFalse(isStrictDownloadAllowed(streamOnly))
        assertTrue(streamOnly.license!!.playLicense)
    }

    @Test
    fun bypassLoginOrMembershipRequirementIsDenied() {
        val memberBypass = track(
            baseLicense(
                status = DownloadPermissionStatus.UNKNOWN,
                platformDownloadAllowed = false,
                personalCopyAllowed = false,
                downloadLicense = false,
                reason = "需会员登录后由官方渠道下载，禁止绕过登录限制",
            ),
        )
        assertFalse(isStrictDownloadAllowed(memberBypass))

        val memberDenied = track(
            baseLicense(
                status = DownloadPermissionStatus.DENIED,
                downloadLicense = false,
                personalCopyAllowed = false,
                platformDownloadAllowed = false,
                reason = "会员专享且来源禁止下载",
            ),
        )
        val deniedDecision = evaluateStrictDownloadPermission(memberDenied)
        assertFalse(deniedDecision.allowed)
        assertEquals(DownloadPermissionStatus.DENIED, deniedDecision.status)
    }

    @Test
    fun sourceExplicitDenialIsNeverOverriddenByFlags() {
        val conflicting = track(
            baseLicense(
                status = DownloadPermissionStatus.DENIED,
                downloadLicense = true,
                personalCopyAllowed = true,
                platformDownloadAllowed = true,
            ),
        )
        assertFalse(isStrictDownloadAllowed(conflicting))
    }

    @Test
    fun incompleteEvidenceOrLicenseTypeIsRejectedByStrictGate() {
        // 统一基础判断在这些条件下本身可能放行，严格门禁进一步要求证据与类型完整。
        val missingEvidence = track(baseLicense(evidence = null))
        assertTrue(evaluateDownloadPermission(missingEvidence).allowed)
        assertFalse(isStrictDownloadAllowed(missingEvidence))

        val blankEvidence = track(baseLicense(evidence = "   "))
        assertFalse(isStrictDownloadAllowed(blankEvidence))

        val unknownType = track(baseLicense(type = "UNKNOWN"))
        assertFalse(isStrictDownloadAllowed(unknownType))

        val blankType = track(baseLicense(type = "  "))
        assertFalse(isStrictDownloadAllowed(blankType))
    }

    @Test
    fun conditionalNonCommercialRequiresNonCommercialAndAttribution() {
        val missingAttribution = track(
            baseLicense(
                status = DownloadPermissionStatus.CONDITIONAL_NONCOMMERCIAL,
                attribution = null,
            ),
        )
        assertFalse(isStrictDownloadAllowed(missingAttribution))

        val commercial = track(
            baseLicense(
                status = DownloadPermissionStatus.CONDITIONAL_NONCOMMERCIAL,
                attribution = "作者署名",
                commercialUseAllowed = true,
            ),
        )
        assertFalse(isStrictDownloadAllowed(commercial))

        val validConditional = track(
            baseLicense(
                status = DownloadPermissionStatus.CONDITIONAL_NONCOMMERCIAL,
                attribution = "作者署名",
                commercialUseAllowed = false,
            ),
        )
        assertTrue(isStrictDownloadAllowed(validConditional))
    }

    @Test
    fun fullyLicensedAndEvidenceBackedTrackIsAllowed() {
        val allowed = track(baseLicense())
        val decision = evaluateStrictDownloadPermission(allowed)
        assertTrue(decision.allowed)
        assertEquals(DownloadPermissionStatus.ALLOWED_PERSONAL, decision.status)
        assertTrue(canDownloadTrack(allowed))
    }

    private class FakeGateway : OfflineAssetStoreGateway {
        private val items = linkedMapOf<String, OfflineAsset>()
        override fun all(): List<OfflineAsset> = items.values.toList()
        override fun findById(assetId: String): OfflineAsset? = items[assetId]
        override fun findByLocalUri(localUri: String): OfflineAsset? = items.values.firstOrNull { it.localUri == localUri }
        override fun findByTrack(track: MusicTrack): OfflineAsset? =
            items[offlineAssetId(track)] ?: items.values.firstOrNull { it.providerTrackId == track.id }
        override fun upsert(asset: OfflineAsset) { items[asset.id] = asset }
        override fun remove(assetId: String) { items.remove(assetId) }
        override fun removeByLocalUri(localUri: String) {
            items.values.filter { it.localUri == localUri }.map { it.id }.toList().forEach(items::remove)
        }
    }

    private class FakeDownloadRepository : DownloadRepository {
        override val states = MutableStateFlow<Map<String, DownloadState>>(emptyMap())
        override val tasks = MutableStateFlow<List<DownloadTask>>(emptyList())
        val downloadedIds = mutableListOf<String>()
        val payloadDownloadedIds = mutableListOf<String>()
        val resumedIds = mutableListOf<String>()
        val retriedIds = mutableListOf<String>()
        override suspend fun load() = Unit
        override suspend fun download(track: MusicTrack) { downloadedIds += track.id }
        override suspend fun download(track: MusicTrack, payload: PlaybackPayload) {
            payloadDownloadedIds += track.id
        }
        override suspend fun resume(taskId: String) { resumedIds += taskId }
        override suspend fun retry(taskId: String) { retriedIds += taskId }
        override suspend fun deleteDownloaded(track: MusicTrack) = Unit
    }

    @Test
    fun offlineAwareWrapperBlocksUnauthorizedEntryPointsEvenIfDelegateWouldAccept() = runTest {
        val dir = newTempDir()
        val delegate = FakeDownloadRepository()
        val gateway = FakeGateway()
        val wrapper = AndroidOfflineAwareDownloadRepository(
            delegate = delegate,
            assetStore = gateway,
            scope = backgroundScope,
            isOfflineUriAvailable = { uri -> File(URI(uri)).isFile },
        )
        val unknownTrack = track(license = null)
        val evidenceMissing = track(baseLicense(evidence = null)).copy(id = "archive:no-evidence")
        val authorized = track(baseLicense())
        val payload = PlaybackPayload(
            url = "https://cdn.invalid/audio.mp3",
            title = "t", artists = "a", album = "b", source = "archive",
        )

        wrapper.download(unknownTrack)
        wrapper.download(unknownTrack, payload)
        wrapper.download(evidenceMissing)
        assertTrue(delegate.downloadedIds.isEmpty())
        assertTrue(delegate.payloadDownloadedIds.isEmpty())

        wrapper.download(authorized)
        wrapper.download(authorized, payload)
        assertEquals(listOf(authorized.id), delegate.downloadedIds)
        assertEquals(listOf(authorized.id), delegate.payloadDownloadedIds)

        // 恢复/重试同样复核许可：旧快照任务无证据或未知许可不得直接续传。
        delegate.tasks.value = listOf(
            DownloadTask(id = "t-unknown", track = unknownTrack.copy(id = "t-unknown"), status = DownloadTaskStatus.Paused, createdAt = 1L),
            DownloadTask(id = "t-no-ev", track = evidenceMissing, status = DownloadTaskStatus.Failed, createdAt = 1L),
            DownloadTask(id = "t-ok", track = authorized, status = DownloadTaskStatus.Paused, createdAt = 1L),
        )
        wrapper.resume("t-unknown")
        wrapper.retry("t-no-ev")
        assertTrue(delegate.resumedIds.isEmpty())
        assertTrue(delegate.retriedIds.isEmpty())

        wrapper.resume("t-ok")
        assertEquals(listOf("t-ok"), delegate.resumedIds)
        runCurrent()
    }

    @Test
    fun offlineAwareWrapperReconcilesDeletedDiskFilesEvenWhenAllAreMissing() = runTest {
        val dir = newTempDir()
        val audio = File(dir, "a.mp3").apply { writeBytes(byteArrayOf(0x49, 0x44, 0x33, 3, 0, 0, 0, 0, 0, 0) + ByteArray(64)) }
        val uri = audio.toURI().toString()
        val delegate = FakeDownloadRepository()
        val gateway = FakeGateway()
        val authorized = track(baseLicense())
        gateway.upsert(
            OfflineAsset(
                id = offlineAssetId(authorized),
                providerTrackId = authorized.id,
                providerId = authorized.providerId,
                providerName = null,
                source = authorized.source,
                title = authorized.title,
                artists = authorized.artists,
                album = authorized.album,
                localUri = uri,
                fileSize = audio.length(),
            ),
        )
        delegate.tasks.value = listOf(
            DownloadTask(
                id = authorized.id,
                track = authorized,
                status = DownloadTaskStatus.Completed,
                createdAt = 1L,
                completedUri = uri,
                totalBytes = audio.length(),
            ),
        )
        val wrapper = AndroidOfflineAwareDownloadRepository(
            delegate = delegate,
            assetStore = gateway,
            scope = backgroundScope,
            isOfflineUriAvailable = { candidate -> File(URI(candidate)).isFile },
        )
        assertTrue(audio.delete())
        wrapper.load()
        runCurrent()

        assertTrue(gateway.all().isEmpty(), "全部磁盘文件被删时也不能因空集合误判为跳过检查")
    }
}
