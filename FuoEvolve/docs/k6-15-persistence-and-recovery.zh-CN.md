# K6.15 数据持久化与异常恢复

## 1. 设置

- Android 设置使用 DataStore + `AndroidLegacySettingsLoader` 恢复旧 SharedPreferences；损坏恢复提示通过 `recoveryNotice` 展示，不静默丢失用户选择。
- 设置恢复提示文案改为统一脱敏映射，不回显内部路径或异常类名。
- 迁移规则沿用 v6 语义：新增默认源只补“未显式控制且未被关闭”的来源；用户全关保持全关，自定义集合不覆盖。

## 2. 搜索历史

- `AndroidSearchHistoryStore` 使用 `fuoevolve_search_history`，保存由 `apply()` 改为 `commit()`，避免进程异常退出后丢失最近查询。
- 损坏 JSON 在 `decodeSearchHistory` 中回退为空列表，不阻断搜索页。

## 3. 播放队列与恢复会话

- `AndroidPlaybackQueueStore` 只在 `loadCompleted` 后写快照；`flushLatest()` 同步 `commit()`。
- `AndroidPlaybackResumeStore.load()` 只在文件版本高于当前版本时丢弃，兼容旧版本缺字段；空 `requests` 或解析失败返回 null，不伪造会话。
- 位置持久化按阈值写入，不是每秒全量写盘。

## 4. 下载与离线资产

- 下载索引损坏时备份为 `.corrupt`，单条损坏跳过；三条索引（downloads/tasks/resume）继续独立保存。
- 离线资产清单改为同步 `commit()`，减少“文件在、列表里没有”的窗口。
- 资产记录补充 `audioQuality`，只记录已核验或来源声明的音质，不把格式标签冒充母带无损。

## 5. 歌单文件

- `.fuo` 使用原子写仓库；头部解析失败回退标题，损坏行跳过并计数；不覆盖用户其他歌单。
- 重命名保留 fileName/ID，排序后原子写，移动/删除文件不会自动删除歌单内容。

## 6. 未做

- 未做设备级断电/强杀进程回归；未做数据库升级失败、存储不足、权限撤销的实机验证。
- 未清理下载索引与离线资产之间所有理论残留组合；为避免误删用户数据，本阶段选择保守保留而非自动清理。
