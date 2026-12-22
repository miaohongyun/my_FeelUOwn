# K6.16 缺陷修复记录（修复前后关键差异）

| 编号 | 文件/方法 | 修复前 | 修复后 | 依据 |
| --- | --- | --- | --- | --- |
| A1 | `DownloadFileSupport.backupCorrupt` | 先删除同名 `.corrupt` 再改名，旧备份被覆盖 | 唯一 `.corrupt.<timestamp>.<n>`，旧备份保留；改名失败原文件不丢并返回 FAILED | `DownloadFileSupportTest` |
| A2 | `DownloadFileSupport.id3v2TagLength` | 超长标签被 `coerceAtMost(file.length())`，整首音频可能被当旧标签跳过 | 校验版本/标志/footer/synchsafe/声明长度，异常返回 0，音频主体保留 | `DownloadFileSupportTest` |
| A3 | `DownloadFileSupport.replaceFile` | 兜底先删除目标文件再重命名临时文件 | `ATOMIC_MOVE` → `REPLACE_EXISTING` → 备份恢复，绝不先删唯一原文件；返回实际替换方式 | `DownloadFileSupportTest` |
| B1 | `IndexedLocalMusicDatabase.onUpgrade` / `LocalMusicDatabase.onUpgrade` | 直接 DROP 三张表重建，用户本地索引被清空 | 标准 SQLite 迁移端口逐列补齐，幂等、不 DROP、事务失败回滚 | `LocalMusicMigrationTest` |
| B2 | `AndroidIndexedLocalMusicRepository.refreshDatabase` | 权限被拒时以空集合调用 `syncIndex`，清空全部本地索引 | 权限拒绝转明确异常，保留既有索引；取消扫描也不写库 | `LocalMusicIndexSyncPolicyTest` + 代码审计 |
| B3 | `syncIndex` | 以列表方式遍历 changedRecords，无统一去重 | `LocalMusicIndexSyncPolicy.reconcile` 按 media_id 删除、按 localUri 去重，禁止按标题合并 | `LocalMusicIndexSyncPolicyTest` |
| C | `MineOwnerPlaylists` | 首页收藏只显示 Provider 收藏歌单 | 新增本地歌单收藏分区，类型契约 `FavoriteCatalog` 防止跨类型混淆 | `FavoriteCatalogTest` |
| D | `SearchHistoryPolicy` / `SearchScreen` | 历史规则内联在 Composable，不可测；结果列表不保存滚动位置 | 规则抽成纯对象；滚动位置 rememberSaveable；加载中不叠加空态 | `SearchHistoryPolicyTest` / `UnifiedCatalogSearchAdapterTest` |
| E | `CrossProviderPlaybackFailover` | 本地/下载文件失败会切到在线；异常文案带 `cause.message`；试听可当完整曲目 | 本地/下载不切在线；文案不回显内部异常；短试听保守拒绝 | `CrossProviderPlaybackFailoverTest` |
| F | `AndroidOfflineAwareDownloadRepository.syncCompletedAssets` | 只 upsert，不清理残留资产 | 双向对账，清理失败/删除/URI 变更的资产；保留文件语义同步 | `OfflineAssetReconciliationTest` |
| G | `CatalogSearchMerger.merge` | O(n²) 两两比较 + 重复规范化 + 排序键重复计算 | 预计算 + 确定性分桶 + 排序键预计算；600 候选 3095ms → 495ms | `CatalogSearchMergerOptimizationTest` / `K615PerformanceEvidenceTest` |
| H | 用户可见文案 | 搜索页出现"统一曲库"等内部术语，加载中与空态叠加 | 改为"搜索结果/为你找到的歌曲/全部歌曲/正在查找歌曲…"，加载中不显示空态 | 代码审计 + 全量测试 |
