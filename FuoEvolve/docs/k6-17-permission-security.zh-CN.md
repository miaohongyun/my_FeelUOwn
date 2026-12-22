# K6.17 权限安全修复与本地音乐索引保护

## 1. 问题根因

K6.17-A（P0）审计发现：`AndroidIndexedLocalMusicRepository.queryAudioRowsFromMediaStore()` 内部使用 `catch (_: SecurityException) { null }` 吞掉了 MediaStore 查询的权限异常。调用链如下：

1. 用户在系统设置撤销音频/媒体权限，或系统在扫描期间收回权限；
2. `ContentResolver.query()` 抛出 `SecurityException`，被内部 `catch` 吞掉并返回 `null`；
3. 外层 `refreshDatabase()` 把 `null` 当作「系统媒体库为空」，以空列表调用 `syncIndex()`；
4. 索引库中全部本地歌曲记录、目录信息、`initialized` / `layout` / `fingerprint` 元数据被清空；
5. 原本用于提示权限被拒绝的 `MediaStoreAccessDeniedException` 永远不会触发。

这不是提示文案问题，而是会**删除用户本地音乐索引**的数据安全缺陷。

## 2. 修复方案

### 2.1 查询结果端口化（`MediaStoreAudioQueryPort.kt`）

```kotlin
internal sealed interface MediaStoreAudioQueryOutcome {
    data class Rows(val rows: List<IndexedAudioRow>) : MediaStoreAudioQueryOutcome
    data object AccessDenied : MediaStoreAudioQueryOutcome
    data object QueryReturnedNull : MediaStoreAudioQueryOutcome
}

internal interface MediaStoreAudioQueryPort {
    fun queryAudioRows(): MediaStoreAudioQueryOutcome
}
```

- `MediaStoreAudioQueryExecutor` 统一把**查询阶段**与**Cursor 遍历阶段**的 `SecurityException` 转为 `AccessDenied`；
- `ContentResolver.query()` 返回 `null` 转为 `QueryReturnedNull`；
- 只有正常返回空 Cursor 才是 `Rows(emptyList())`；
- `AndroidMediaStoreAudioQueryPort` 是生产适配器，`IndexedAudioRow` 与 Android `Uri` 解耦，便于 JVM 测试。

### 2.2 索引写入边界集中（`IndexedLocalMusicStore.kt` + `LocalMusicIndexSyncCoordinator.kt`）

- `IndexedLocalMusicStore` 抽象索引库读写（读取歌曲/签名/元数据、增删改、目录替换、事务），生产实现为 `SQLiteDatabase.asIndexedLocalMusicStore()`；
- `LocalMusicIndexSyncCoordinator` 负责 `isDatabaseStale()` 与 `refreshDatabase(isActive)`：
  - `AccessDenied` 或 `QueryReturnedNull`：记录告警并直接返回既有索引，**不更新** fingerprint / `initialized` / layout / 目录；
  - 扫描被取消（`isActive() == false`）：不写入任何半成品；
  - 正常空库（`Rows(emptyList())`）：允许保存空索引（用户确实删除了全部本地音乐）；
  - 封面查询失败被 `runCatching` 隔离，不影响歌曲索引；
  - 所有删除/写入在同一事务内完成。

### 2.3 生产仓库委托

`AndroidIndexedLocalMusicRepository` 删除吞异常的 `queryAudioRowsFromMediaStore()`、`MediaStoreAccessDeniedException` 与内联 `syncIndex()`，改为委托协调器；新增 `IndexedTrackRecord.toColumnValues()` 纯列映射，`toContentValues()` 基于它构造。

## 3. 自动化验证

`androidApp/src/test/kotlin/org/feeluown/mobile/MediaStorePermissionAndIndexSyncTest.kt` 使用**真实 sqlite-jdbc** 建库与真实 `LocalMusicMigration.ensureSchema` 表结构，共 9 项：

| # | 用例 | 验证点 |
| --- | --- | --- |
| 1 | `queryStageSecurityExceptionPropagatesAsAccessDeniedAndKeepsFullIndex` | 查询抛 `SecurityException` → `AccessDenied`，索引快照（含 sha256/fileSizeBytes）、目录、fingerprint 完全不变 |
| 2 | `queryExecutorDistinguishesAllFourMediaStoreOutcomes` | 查询异常 / 遍历异常 / `null` Cursor / 正常空 Cursor / 正常歌曲 五种结果区分 |
| 3 | `cursorIterationSecurityExceptionPropagatesAsAccessDeniedAndKeepsIndex` | Cursor 遍历阶段抛 `SecurityException` 同样保留索引 |
| 4 | `queryReturnedNullKeepsIndexInsteadOfClearing` | `null` Cursor 不清空既有索引 |
| 5 | `revokedThenReauthorizedRescansAndRestoresWithoutUserReimport` | 权限撤销保留索引；重新授权后自动重新扫描并恢复，无需用户重新导入 |
| 6 | `normalEmptyCursorIsAllowedToSaveEmptyIndex` | 正常空媒体库仍可保存空索引 |
| 7 | `normalSongsAreIndexedAndFingerprintUpdated` | 正常歌曲写入与 fingerprint 更新 |
| 8 | `cancelledScanDoesNotWritePartialIndex` | 扫描取消不写部分数据 |
| 9 | `coverQueryFailureDoesNotAffectSongIndex` | 封面查询异常不影响歌曲索引 |

执行结果：`androidApp:testDebugUnitTest` 18 个测试类 117 个 testcase 全部通过（0 失败/错误/跳过），其中本类 9 项通过，XML 见 `docs/evidence/k6-17/permission-exception-tests.xml`。

## 4. 边界与未覆盖项

- 本阶段验证为 JVM + 真实 SQLite 生产迁移/写入链路，**不是 Android 真机 MediaStore 权限弹窗与系统设置撤销实测**；真机权限撤销/重新授权、系统媒体库扫描留待 K6.18 专项。
- 未修改任何用户本地音频文件；索引异常只影响索引记录，修复后不再因权限异常删除索引。
- 未新增权限、未放宽权限声明。

## 5. 结论

**P0 缺陷已修复，自动化测试通过。** 本地音乐索引在权限异常、查询返回空、扫描取消、封面查询失败等路径下均保持完整；重新授权后可自动恢复扫描。
