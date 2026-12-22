# K6.16 本地音乐数据库迁移

## 1. 审计结论

`IndexedLocalMusicDatabase.onUpgrade()` 与 `LocalMusicDatabase.onUpgrade()` 原实现直接 `DROP TABLE tracks/directories/meta` 再 `.onCreate()`，任何版本升级都会清空用户本地索引与歌词元数据，违反"旧版本升级保留有效数据、迁移幂等、部分失败可恢复"的要求。

## 2. 迁移方案

新增 `LocalMusicMigrationSupport.kt`：定义标准 SQLite 迁移端口 `LocalMusicMigrationPort` 与 `IndexedLocalMusicSchema` / `LegacyLocalMusicSchema`，`onCreate` 与 `onUpgrade` 共用同一份表结构定义。

- 表不存在才 `CREATE TABLE IF NOT EXISTS`；表已存在则按 `PRAGMA table_info` 逐列 `ALTER TABLE ADD COLUMN` 补齐缺失字段；
- 索引统一 `CREATE INDEX IF NOT EXISTS`；
- 全程不 DROP 任何表、不删除任何行；
- 重复执行时 `alteredColumns=0 / createdTables=0`，幂等；
- Android 侧 `SQLiteOpenHelper.onUpgrade()` 本身在事务内，任一步失败整体回滚，旧版本数据保留，下次启动可重试；
- 旧行缺少 `sha256` 时补列后保持 NULL，`isDatabaseStale()` 会判定过期并在扫描时重新流式检查补算，不把旧数据错误标记为已验证。

## 3. 真实 SQLite 测试

`LocalMusicMigrationTest`（14 项）用本地缓存的 `org.xerial:sqlite-jdbc:3.51.3.0` 在 JVM 上执行真实 SQLite DDL，夹具覆盖索引库/兼容库各 v1、v2、v3 三个结构版本：

- 旧行（含中文标题、歌词、meta）升级后完整保留；
- 缺失列补齐、`sha256` 保持 NULL 不冒充已验证；
- 连续三次迁移结果幂等；
- 空库创建完整表与索引；
- 注入第 4 步失败后事务回滚，旧行与旧列集合完整保留；
- 失败后再执行成功迁移，数据仍完整；
- `directories`、`meta` 表及其中 `media_fingerprint` 值不被删除。

测试日志与数据库迁移证据：`docs/evidence/k6-16/android-unit-tests.log`。

## 4. 未做/边界

- 本阶段未做真机 Android SQLite 版本的 `onUpgrade` 实测；JVM 真实 SQLite 验证的是同一套迁移计划与 SQL。
- 版本不一致不再触发清空；旧版数据库文件名保持不变，无新文件迁移需求。
- 新增字段均 nullable 或带默认值，避免 `ALTER TABLE ADD COLUMN NOT NULL` 在旧库上失败。
