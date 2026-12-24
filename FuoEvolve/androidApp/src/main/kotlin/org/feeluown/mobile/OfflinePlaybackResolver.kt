package org.feeluown.mobile

import java.io.File
import java.io.FileInputStream
import java.net.URI

/** 本地 URI 磁盘探测结果（不依赖 Android ContentResolver，Android 调用方可注入自己的探针）。 */
data class LocalUriInspection(
    val exists: Boolean,
    val sizeBytes: Long? = null,
    val headerBytes: ByteArray? = null,
)

/** 纯 JVM 的本地文件 / file URI 探测：返回真实存在性、大小与前 64 字节头部。 */
fun inspectLocalFileUri(uri: String): LocalUriInspection {
    val file = toLocalFileOrNull(uri) ?: return LocalUriInspection(exists = false)
    if (!file.isFile) return LocalUriInspection(exists = false)
    val header = runCatching {
        FileInputStream(file).use { input ->
            val buffer = ByteArray(64)
            var offset = 0
            while (offset < buffer.size) {
                val read = input.read(buffer, offset, buffer.size - offset)
                if (read < 0) break
                offset += read
            }
            buffer.copyOf(offset)
        }
    }.getOrNull()
    return LocalUriInspection(exists = true, sizeBytes = file.length(), headerBytes = header)
}

private fun toLocalFileOrNull(uri: String): File? = runCatching {
    when {
        uri.startsWith("file:") -> File(URI(uri))
        !uri.contains("://") -> File(uri)
        else -> null
    }
}.getOrNull()

/** 离线资产索引端口：便于用真实内存/持久化实现做一致性测试，也可适配 AndroidOfflineAssetStore。 */
interface OfflineAssetIndexPort {
    fun all(): List<OfflineAsset>
    fun upsert(asset: OfflineAsset)
    fun remove(assetId: String)
    fun removeByLocalUri(localUri: String)
}

/** 简单内存资产索引实现。 */
class InMemoryOfflineAssetIndex(initial: List<OfflineAsset> = emptyList()) : OfflineAssetIndexPort {
    private val items = linkedMapOf<String, OfflineAsset>().apply { initial.forEach { put(it.id, it) } }
    override fun all(): List<OfflineAsset> = items.values.toList()
    override fun upsert(asset: OfflineAsset) {
        items[asset.id] = asset
    }
    override fun remove(assetId: String) {
        items.remove(assetId)
    }
    override fun removeByLocalUri(localUri: String) {
        items.values.filter { it.localUri == localUri }.map { it.id }.toList().forEach(items::remove)
    }
}

/** 离线在播状态：AVAILABLE 可播、NOT_DOWNLOADED 无离线副本/未下载、CORRUPTED 文件损坏可重下。 */
enum class OfflinePlaybackStatus {
    AVAILABLE,
    NOT_DOWNLOADED,
    CORRUPTED,
}

data class OfflinePlaybackResolution(
    val status: OfflinePlaybackStatus,
    val playableUri: String? = null,
    val localTrack: MusicTrack? = null,
    val reason: String? = null,
    val canRedownload: Boolean = false,
)

/** 收藏或歌单条目解析结果：原始 [item] 原样保留，只派生离线播放状态。 */
data class OfflineCollectionEntry<Item>(
    val item: Item,
    val resolution: OfflinePlaybackResolution,
)

/**
 * K6.22-E 离线播放解析器。
 *
 * - 优先命中条目自身的 `localUri`（校验存在性、大小与音频头完整性），再按 `offlineAssetId` 或
 *   来源内曲目身份（source/providerId + track.id）匹配已提交离线资产；
 * - 命中不到或磁盘文件被用户删除 → [OfflinePlaybackStatus.NOT_DOWNLOADED]（无离线副本），绝不删条目；
 * - 文件存在但大小不符或文件头损坏/HTML 冒充 → [OfflinePlaybackStatus.CORRUPTED] 且允许重新下载。
 */
class OfflinePlaybackResolver(
    private val uriProbe: (String) -> LocalUriInspection = ::inspectLocalFileUri,
) {
    fun resolve(track: MusicTrack, assets: List<OfflineAsset>): OfflinePlaybackResolution {
        val candidates = linkedMapOf<String, Long?>()
        track.localUri?.takeIf { it.isNotBlank() }?.let { uri ->
            val assetAtUri = assets.firstOrNull { it.localUri == uri }
            candidates[uri] = assetAtUri?.fileSize?.takeIf { it > 0L } ?: track.fileSizeBytes?.takeIf { it > 0L }
        }
        matchingAssets(track, assets).forEach { asset ->
            if (asset.localUri !in candidates) {
                candidates[asset.localUri] = asset.fileSize.takeIf { it > 0L } ?: track.fileSizeBytes?.takeIf { it > 0L }
            }
        }

        var firstCorruptedReason: String? = null
        for ((uri, expectedSize) in candidates) {
            val inspection = runCatching { uriProbe(uri) }.getOrDefault(LocalUriInspection(false))
            if (!inspection.exists) continue
            val size = inspection.sizeBytes
            val sizeMismatch = size == null || size <= 0L || (expectedSize != null && size != expectedSize)
            if (sizeMismatch) {
                if (firstCorruptedReason == null) firstCorruptedReason = "离线文件大小与记录不符，文件可能已损坏"
                continue
            }
            val extension = uri.substringBefore('?').substringAfterLast('.', "")
            val headerOk = inspection.headerBytes?.let { header ->
                MediaFormatValidator.matchesHeaderOrAny(header, extension, size)
            } ?: true
            if (!headerOk) {
                if (firstCorruptedReason == null) firstCorruptedReason = "离线音频文件头校验失败，文件可能已损坏"
                continue
            }
            return OfflinePlaybackResolution(
                status = OfflinePlaybackStatus.AVAILABLE,
                playableUri = uri,
                localTrack = track.copy(sourceType = TrackSourceType.Downloaded, localUri = uri),
            )
        }

        if (firstCorruptedReason != null) {
            return OfflinePlaybackResolution(
                status = OfflinePlaybackStatus.CORRUPTED,
                playableUri = null,
                localTrack = null,
                reason = firstCorruptedReason,
                canRedownload = true,
            )
        }
        return OfflinePlaybackResolution(
            status = OfflinePlaybackStatus.NOT_DOWNLOADED,
            playableUri = null,
            localTrack = null,
            reason = if (candidates.isNotEmpty()) "离线文件已不存在，当前为未下载状态" else "无离线副本",
            canRedownload = true,
        )
    }

    /** 批量解析收藏/歌单列表：返回列表与原列表一一对应，绝不因未下载或文件删除而移除条目。 */
    fun <Item> resolveCollection(
        items: List<Item>,
        trackOf: (Item) -> MusicTrack,
        assets: List<OfflineAsset>,
    ): List<OfflineCollectionEntry<Item>> = items.map { item ->
        OfflineCollectionEntry(item = item, resolution = resolve(trackOf(item), assets))
    }

    private fun matchingAssets(track: MusicTrack, assets: List<OfflineAsset>): List<OfflineAsset> {
        val expectedAssetId = offlineAssetId(track)
        val expectedProviderKey = track.providerId?.takeIf { it.isNotBlank() } ?: track.source
        return assets.filter { asset ->
            val assetProviderKey = asset.providerId?.takeIf { it.isNotBlank() } ?: asset.source
            asset.id == expectedAssetId ||
                (asset.providerTrackId == track.id && assetProviderKey == expectedProviderKey)
        }.sortedByDescending { it.id == expectedAssetId }
            .distinctBy { it.localUri }
    }
}

/** 离线索引与磁盘文件对账报告。 */
data class OfflineReconciliationReport(
    val removedStaleAssetIds: List<String>,
    val upsertedAssetIds: List<String>,
    val recoveredAssetIds: List<String>,
    val tasksMarkedFailed: List<DownloadTask>,
    val orphanDiskFiles: List<File>,
)

/**
 * 离线索引与磁盘文件双向对账：
 * - 索引记录存在但磁盘文件被用户删除：清理离线资产索引，并将对应 Completed 任务降级为非完成可重下状态；
 * - 磁盘文件存在（Completed 任务记录的 completedUri 仍在）但离线资产索引未记录：补建资产索引；
 * - 磁盘目录中存在未被索引或任务引用的孤立完成文件：列入报告但不擅自删除。
 */
class OfflineIndexReconciler(
    private val uriProbe: (String) -> LocalUriInspection = ::inspectLocalFileUri,
) {
    fun reconcile(
        index: OfflineAssetIndexPort,
        tasks: List<DownloadTask>,
        downloadDirectory: File? = null,
        assetOf: (DownloadTask, String) -> OfflineAsset = ::defaultOfflineAsset,
    ): OfflineReconciliationReport {
        val existingAssets = index.all()
        val candidateUris = buildSet {
            existingAssets.forEach { add(it.localUri) }
            tasks.forEach { task -> task.completedUri?.takeIf(String::isNotBlank)?.let(::add) }
        }
        val availableUris = candidateUris.filter { uri ->
            uriProbe(uri).exists
        }.toSet()

        val plan = OfflineAssetReconciliation.plan(
            tasks = tasks,
            existingAssets = existingAssets,
            availableUris = availableUris,
            checkAvailability = true,
            toAsset = assetOf,
        )
        val existingById = existingAssets.associateBy { it.id }
        plan.toUpsert.forEach { asset -> index.upsert(asset) }
        plan.toRemoveIds.forEach { id -> index.remove(id) }

        val upsertedIds = plan.toUpsert.map { it.id }
        val recoveredIds = plan.toUpsert
            .filter { asset -> existingById[asset.id] != asset }
            .map { it.id }
        val removedIds = plan.toRemoveIds.filter { id ->
            existingById[id]?.let { it.localUri !in availableUris } ?: false
        }

        val tasksMarkedFailed = tasks.mapNotNull { task ->
            if (task.status != DownloadTaskStatus.Completed) return@mapNotNull null
            val uri = task.completedUri
            if (uri == null || uri !in availableUris) {
                task.copy(
                    status = DownloadTaskStatus.Failed,
                    completedUri = null,
                    failureMessage = "离线文件已被删除或不可用，请重新下载",
                )
            } else {
                null
            }
        }

        val orphanFiles = findOrphanDiskFiles(downloadDirectory, existingAssets, tasks, availableUris)
        return OfflineReconciliationReport(
            removedStaleAssetIds = removedIds,
            upsertedAssetIds = upsertedIds,
            recoveredAssetIds = recoveredIds,
            tasksMarkedFailed = tasksMarkedFailed,
            orphanDiskFiles = orphanFiles,
        )
    }

    private fun findOrphanDiskFiles(
        directory: File?,
        existingAssets: List<OfflineAsset>,
        tasks: List<DownloadTask>,
        availableUris: Set<String>,
    ): List<File> {
        if (directory == null || !directory.isDirectory) return emptyList()
        val referencedPaths = hashSetOf<String>()
        (existingAssets.map { it.localUri } + availableUris.toList() + tasks.mapNotNull { it.completedUri }).forEach { uri ->
            toLocalFileOrNull(uri)?.canonicalFile?.let { referencedPaths += it.path }
        }
        return directory.listFiles().orEmpty()
            .filter { file ->
                file.isFile && !file.name.endsWith(".part") && !file.name.startsWith(".") &&
                    file.canonicalFile.path !in referencedPaths
            }
            .sortedBy { it.name }
    }

    private companion object {
        fun defaultOfflineAsset(task: DownloadTask, localUri: String): OfflineAsset = OfflineAsset(
            id = offlineAssetId(task.track),
            providerTrackId = task.track.id,
            providerId = task.track.providerId,
            providerName = task.track.providerName,
            source = task.track.source,
            title = task.track.title,
            artists = task.track.artists,
            album = task.track.album,
            localUri = localUri,
            coverUrl = task.track.coverUrl,
            durationMs = task.track.durationMs,
            fileSize = task.totalBytes ?: task.downloadedBytes,
            createdAt = task.updatedAt,
        )
    }
}
