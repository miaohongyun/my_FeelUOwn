# K6.16 下载与离线数据一致性

## 1. 审计结论

K6.15 已完成下载索引损坏备份、原子写、流式 ID3、写入字节校验与 `reconcileStorage()`（文件存在索引缺失补回、索引存在文件缺失标记失败、临时文件清理）。本阶段发现剩余缺口：`AndroidOfflineAwareDownloadRepository.syncCompletedAssets()` 只做单向 upsert，不清理残留离线资产，也不处理完成任务变为失败/取消后的资产一致性。

## 2. 双向对账

新增 `OfflineAssetReconciliation.kt` 纯逻辑，生产与 JVM 测试共用：

- 只把 `status=Completed` 且 `completedUri` 非空的任务视为有效资产来源；
- 按稳定 `offlineAssetId` 精确 upsert，不按标题或 URI 模糊匹配；
- 任务不再是 Completed、文件已确认不存在、或 `completedUri` 改变时，精确移除旧资产；
- `availableUris` 为空表示无法检查文件存在性，此时只按任务集合对账，不因检查失败误删；
- 对账只操作本仓库生成的离线资产记录，不删除任何用户本地音乐文件。

同时修复 `deleteTask(deleteFile=false)` 与资产对账的交互：仅移除任务但保留下载记录与实体文件时，通过 `retainedAssetIds` 保留其离线资产关联；`deleteFile=true` 或 `deleteDownloaded()` 时移除关联。

## 3. 权限与失败语义

- `evaluateDownloadPermission()` 仍是下载权限唯一业务入口，所有下载路径先检查；
- `reconcileStorage()` 把文件不存在/FLAC 校验失败的任务标为 `Failed` 并提示"下载文件不存在或 FLAC 文件校验失败，请重试"，失败任务不显示为下载完成；
- `deleteDownloaded()` 仅对下载记录或 `sourceType=Downloaded` 的曲目删除实体文件，不误删用户其他本地音乐。

## 4. 测试证据

`OfflineAssetReconciliationTest`（10 项）：新完成资产 upsert、文件在索引缺失恢复、索引在文件缺失清理、失败/暂停任务不保留完成资产、删除任务清理残留、completedUri 变更替换、稳定资产不误删、多 Provider 不互相覆盖、空白 completedUri 不算完成。

日志：`docs/evidence/k6-16/android-unit-tests.log`。

## 5. 未做/边界

- 真实网络完整下载落盘、断点续传真机验证留 K6.18。
- 未做设备存储满、MediaStore pending 写入失败的实测；本阶段验证的是对账语义与既有失败路径测试。
