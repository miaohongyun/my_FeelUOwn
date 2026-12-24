package org.feeluown.mobile

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal class AndroidOfflineAwareDownloadRepository(
    private val delegate: DownloadRepository,
    private val assetStore: OfflineAssetStoreGateway,
    scope: CoroutineScope,
    // K6.22-E：包装层同样执行 fail-closed 门禁，防止替换 delegate 实现时绕开逐曲许可。
    override val downloadAuthorization: (MusicTrack) -> DownloadPermissionDecision = ::evaluateStrictDownloadPermission,
    private val isOfflineUriAvailable: ((String) -> Boolean)? = null,
) : DownloadRepository {
    private val mutableTasks = MutableStateFlow(delegate.tasks.value)
    /** K6.16-F：仅移除任务但保留文件时，保留其离线资产关联，避免与保留的下载记录不一致。 */
    private val retainedAssetIds = java.util.Collections.synchronizedSet(linkedSetOf<String>())

    override val states: StateFlow<Map<String, DownloadState>> = delegate.states
    override val tasks: StateFlow<List<DownloadTask>> = mutableTasks.asStateFlow()

    init {
        scope.launch {
            delegate.tasks.collect { tasks ->
                syncCompletedAssets(tasks)
                mutableTasks.value = tasks
            }
        }
    }

    override suspend fun load() {
        delegate.load()
        val loadedTasks = delegate.tasks.value
        syncCompletedAssets(loadedTasks)
        mutableTasks.value = loadedTasks
    }

    override suspend fun download(track: MusicTrack) {
        if (track.sourceType != TrackSourceType.Provider) return
        if (!downloadAuthorization(track).allowed) return
        delegate.download(track)
    }

    override suspend fun download(track: MusicTrack, payload: PlaybackPayload) {
        if (track.sourceType != TrackSourceType.Provider) return
        if (!downloadAuthorization(track).allowed) return
        delegate.download(track, payload)
    }

    override suspend fun updateParallelism(parallelism: Int) =
        delegate.updateParallelism(parallelism)

    override suspend fun pause(taskId: String) = delegate.pause(taskId)

    override suspend fun resume(taskId: String) {
        val task = delegate.tasks.value.firstOrNull { it.id == taskId } ?: return
        if (!downloadAuthorization(task.track).allowed) return
        delegate.resume(taskId)
    }

    override suspend fun retry(taskId: String) {
        val task = delegate.tasks.value.firstOrNull { it.id == taskId } ?: return
        if (!downloadAuthorization(task.track).allowed) return
        delegate.retry(taskId)
    }

    override suspend fun deleteTask(taskId: String, deleteFile: Boolean) {
        val targetTask = delegate.tasks.value.firstOrNull { it.id == taskId }
        val assetId = targetTask?.let { offlineAssetId(it.track) }
        delegate.deleteTask(taskId, deleteFile)
        if (deleteFile) {
            assetId?.let(retainedAssetIds::remove)
            targetTask?.completedUri?.let(assetStore::removeByLocalUri)
        } else if (assetId != null && targetTask?.status == DownloadTaskStatus.Completed) {
            // deleteFile=false 保留下载记录与实体文件，离线资产也必须保留，避免误删关联。
            retainedAssetIds.add(assetId)
        }
    }

    override suspend fun deleteDownloaded(track: MusicTrack) {
        val asset = assetStore.findByTrack(track)
        delegate.deleteDownloaded(track)
        asset?.let { assetStore.remove(it.id); retainedAssetIds.remove(it.id) }
        track.localUri?.let(assetStore::removeByLocalUri)
    }

    private fun syncCompletedAssets(tasks: List<DownloadTask>) {
        // K6.16-F / K6.22-E：双向对账，清理已删除/失败任务或文件已缺失对应的残留离线资产；
        // 配置了磁盘探针时严格按真实文件存在性对账（含全部文件被删除的空集场景）。
        val uriProbe = isOfflineUriAvailable
        val candidateUris = (tasks.mapNotNull { it.completedUri?.takeIf(String::isNotBlank) } +
            assetStore.all().map { it.localUri }).toSet()
        val availableUris = if (uriProbe != null) candidateUris.filter(uriProbe).toSet() else emptySet()
        val plan = OfflineAssetReconciliation.plan(
            tasks = tasks,
            existingAssets = assetStore.all(),
            availableUris = availableUris,
            checkAvailability = uriProbe != null,
        ) { task, localUri -> task.toOfflineAsset(localUri) }
        plan.toUpsert.forEach { asset ->
            if (assetStore.findById(asset.id) != asset) assetStore.upsert(asset)
        }
        plan.toRemoveIds.forEach { id ->
            if (id !in retainedAssetIds) assetStore.remove(id)
        }
    }

    private fun DownloadTask.toOfflineAsset(localUri: String): OfflineAsset = OfflineAsset(
        id = offlineAssetId(track),
        providerTrackId = track.id,
        providerId = track.providerId,
        providerName = track.providerName,
        source = track.source,
        title = track.title,
        artists = track.artists,
        album = track.album,
        localUri = localUri,
        coverUrl = track.coverUrl,
        durationMs = track.durationMs,
        fileSize = totalBytes ?: downloadedBytes,
        audioQuality = track.quality?.let(CatalogPresentationMapper::qualityLabel),
        createdAt = updatedAt,
    )
}
