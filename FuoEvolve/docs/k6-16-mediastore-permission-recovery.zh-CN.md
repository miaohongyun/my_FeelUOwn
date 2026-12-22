# K6.16 MediaStore 权限变化与索引恢复

## 1. 审计发现的真实缺陷

`AndroidIndexedLocalMusicRepository.refreshDatabase()` 原本把 `queryAudioRows()` 的 `SecurityException` 吞掉并返回空列表，随后用空集合调用 `syncIndex()`：

- `currentMediaIds` 为空 → 删除 `tracks` 表中的所有行；
- 同时把 `initialized=1` 与新的 fingerprint 写入，让应用误以为数据库已最新。

即：用户在系统设置里撤销音频权限后，本地音乐索引会被清空，重新授权也无法恢复用户此前的元数据。

## 2. 修复行为

- `queryAudioRowsFromMediaStore()` 的 `SecurityException` 统一转成 `MediaStoreAccessDeniedException`，查询与 cursor 遍历全过程都受保护；
- `refreshDatabase()` 捕获该异常后立即返回既有索引，不写库、不改 fingerprint，并记 `AppLogger.w`；
- `isDatabaseStale()` 在权限被拒时返回 false，不会反复触发清空重扫；
- 扫描取消检查前移到 `syncIndex()` 之前，`isActive == false` 时返回既有索引，不写库；
- `AndroidLocalAudioInspector.readFully()` 增加 `isActive()` 检查，取消时不再继续读完整 256KB 文件头。

## 3. 索引一致性

新增 `LocalMusicIndexSyncPolicy.kt` 纯判定逻辑，生产与 JVM 测试共用：

- `reconcile()` 只按 `media_id` 删除已消失的媒体行；changedRecords 按 `localUri` 去重，绝不按标题合并不同文件；
- `needsInspection()` 统一判定是否需要重新流式检查；缺 `sha256` 返回 true 以触发补算，但不把旧数据标记为已验证；
- `shouldKeepExistingIndex()` 明确权限撤销/扫描取消时不得用空结果覆盖索引。

`LocalMusicIndexSyncPolicyTest`（10 项）覆盖：重复扫描不删行、删除文件只删对应 mediaId、同标题不同文件不合并、mediaId 改变新建行、重复 upsert 保留最新、下载与本地来源各自独立、缺 SHA 触发重检、已验证签名跳过重检、元数据变化触发重检、权限/取消保护。

## 4. 测试与边界

- `LocalMusicMigrationTest` 与 `LocalMusicIndexSyncPolicyTest` 全在 `androidApp/src/test`，日志见 `docs/evidence/k6-16/android-unit-tests.log`。
- 未做真机 Android 13/14 权限弹窗与系统设置撤销的实测；K6.18 真机专项需覆盖首次授权、撤销、恢复前台、扫描中撤销。
- 应用不会自动删除用户本地音乐文件；索引重建只依据 MediaStore 当前可见行，不触碰实体文件。
