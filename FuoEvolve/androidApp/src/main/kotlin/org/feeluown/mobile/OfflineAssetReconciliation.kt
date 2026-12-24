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
        /** 实体文件真实存在的 localUri 集合；默认在空集且未开启 checkAvailability 时表示无法检查。 */
        availableUris: Set<String> = emptySet(),
        /** 为 true 时即使 availableUris 为空集也严格按磁盘探测结果对账（用于「全部文件被删除」场景）。 */
        checkAvailability: Boolean = false,
        assetIdOf: (MusicTrack) -> String = ::offlineAssetId,
        toAsset: (DownloadTask, String) -> OfflineAsset,
    ): Plan {
        val completed = tasks.asSequence()
            .filter { it.status == DownloadTaskStatus.Completed }
            .mapNotNull { task -> task.completedUri?.takeIf(String::isNotBlank)?.let { task to it } }
            .toList()
        val activeIds = completed.mapTo(linkedSetOf()) { (task, _) -> assetIdOf(task.track) }
        val activeUris = completed.mapTo(linkedSetOf()) { (_, uri) -> uri }
        val checkFiles = checkAvailability || availableUris.isNotEmpty()
        val toUpsert = completed.mapNotNull { (task, uri) ->
            if (!checkFiles || uri in availableUris) toAsset(task, uri) else null
        }
        val toRemoveIds = existingAssets
            .filterNot { asset ->
                val matchesCompletedTask = asset.id in activeIds && asset.localUri in activeUris
                val fileAvailable = !checkFiles || asset.localUri in availableUris
                matchesCompletedTask && fileAvailable
            }
            .map { it.id }
        return Plan(toUpsert, toRemoveIds)
    }
}
