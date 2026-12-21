# K6.15 本地音乐库与歌单完整性

## 1. 本地音乐

- 生产仓库：`AndroidIndexedLocalMusicRepository`（SQLite 增量索引）+ `AndroidCoalescingLocalMusicRepository`（合并重复刷新）。
- 扫描器：`AndroidLocalAudioInspector` 流式读取并计算 SHA-256，不把整首歌读入内存。
- 权限变化：`MainActivity` 在 ON_RESUME 重新检查音频权限并调用 `appUiGraph.localMusic.onPermissionChange(...)`。
- 本地曲目在统一搜索里以 `LOCAL_USER_SELECTED` 信任级别出现，状态文案为“可播放（本地）”，播放时优先解析本地来源，不自动切到在线来源。

## 2. 本地歌单新增能力

- `LocalPlaylist.isFavorite`、`LocalPlaylistTrack.localUri` 字段。
- `.fuo` 头部新增 `favorite = true`；本地文件曲目编码为 `fuo://local/songs/<hex(localUri)>`，非法 hex 计入 `skippedLineCount` 并跳过，不删除歌单其他行。
- 仓库能力：`rename`（保留 fileName/ID）、`moveTrack`（按当前顺序移动并原子写）、`setFavorite`。
- UI：歌单详情顶栏新增收藏/取消收藏、重命名、调整顺序；本地文件曲目不打开 Provider 歌手/专辑页。
- 生产绑定：`LocalPlaylistFeatureFactory` 支持把 `TrackSourceType.LocalMediaStore` 且 `localUri` 非空的曲目加入本地歌单；Provider 来源规则保持不变。

## 3. 数据关联安全

- 重命名只改 title，不改 fileName 与 ID，避免歌单关联丢失。
- 移动顺序基于当前歌单顺序计算目标下标，不修改播放队列中的既有条目。
- 本地曲目与下载曲目分别使用 `local:` 前缀与下载记录，避免错误关联。
- 导入预览保留 `isFavorite`，损坏行跳过并计数，用户可见跳过数量。

## 4. 测试

- `LocalPlaylistFileCodecTest`：`favorite` 与本地文件曲目往返、非法本地标识跳过。
- `FileBackedLocalPlaylistRepositoryTest`：重命名、收藏、排序、本地 URI 重新加载后保留。
- `UnifiedCatalogSearchAdapterTest`：本地歌曲在统一搜索中解析到本地真实来源。
- 日志：`docs/evidence/k6-15/all-tests.log`、`android-unit-tests.log`。

## 5. 未做

- 首页“我的-收藏”聚合入口尚未与歌单 `isFavorite` 联动筛选。
- 权限撤销后的大文件扫描取消、重复文件/损坏文件处理、移动/删除后的索引一致性仍需设备侧专项。
- 不自动删除用户本地音乐、歌单或下载文件。
