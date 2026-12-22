package org.feeluown.mobile

/**
 * K6.16-F：下载任务与离线资产清单的双向对账纯逻辑。
 *
 * 只按稳定 asset id 管理本仓库生成的离线资产，不触碰用户其它本地音乐；
 * 任务不再是 Completed、文件已确认不存在、或 completedUri 改变时，
 * 精确的旧 asset 会被移除，避免下载记录与实体文件不一致。
 */
internal object OfflineAssetReconciliation {
    data class Plan(
        val toUpsert: List<OfflineAsset>,
        val toRemoveIds: List<String>,
    )

    fun plan(
        tasks: List<DownloadTask>,
        existingAssets: List<OfflineAsset>,
        /** 实体文件真实存在的 localUri 集合；空集表示无法检查，此时仅按任务集合对账。 */
        availableUris: Set<String> = emptySet(),
        assetIdOf: (MusicTrack) -> String = ::offlineAssetId,
        toAsset: (DownloadTask, String) -> OfflineAsset,
    ): Plan {
        val completed = tasks.asSequence()
            .filter { it.status == DownloadTaskStatus.Completed }
            .mapNotNull { task -> task.completedUri?.takeIf(String::isNotBlank)?.let { task to it } }
            .toList()
        val activeIds = completed.mapTo(linkedSetOf()) { (task, _) -> assetIdOf(task.track) }
        val activeUris = completed.mapTo(linkedSetOf()) { (_, uri) -> uri }
        val toUpsert = completed.mapNotNull { (task, uri) ->
            if (availableUris.isEmpty() || uri in availableUris) toAsset(task, uri) else null
        }
        val toRemoveIds = existingAssets
            .filterNot { asset ->
                val matchesCompletedTask = asset.id in activeIds && asset.localUri in activeUris
                val fileAvailable = availableUris.isEmpty() || asset.localUri in availableUris
                matchesCompletedTask && fileAvailable
            }
            .map { it.id }
        return Plan(toUpsert, toRemoveIds)
    }
}
