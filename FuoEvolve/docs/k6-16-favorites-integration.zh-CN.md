# K6.16 收藏体系统一与首页联动

## 1. 审计结论

K6.15 已让本地歌单具备 `isFavorite` 并支持 `.fuo` 持久化，但首页"我的－收藏"筛选只展示 Provider 收藏歌单，本地歌单收藏在首页不可见，形成入口分散。

同时，项目原有歌曲收藏、Provider 歌单收藏、本地歌单收藏分属不同 ID 空间，缺少明确类型契约，容易把歌单收藏误计为歌曲收藏。

## 2. 数据契约

新增 `FavoriteCatalog.kt`：

- `FavoriteResourceType`：`Song / Playlist / LocalPlaylist`，不同类型 ID 不混用；
- `FavoriteEntry`：收藏条目，`type + id` 构成唯一键，标题只用于展示；
- `localPlaylistFavorites()` 只返回 `isFavorite=true` 的本地歌单，按稳定 `id` 去重；
- `groupByType()` 分区展示，`keyOf()` 生成唯一键避免重复写入。

## 3. UI 联动

`MineOwnerPlaylists` 在 `PlaylistFilter.FavoritePlaylists` 下：

- 保留原有 Provider 收藏歌单区（不改原有 Provider 收藏功能）；
- 新增"收藏的本地歌单"分区，展示本地收藏条目，点击打开对应本地歌单；
- 两侧均为空时显示"暂无收藏，可在歌单中点击收藏"。

由于收藏状态直接读取本地歌单仓库的 `isFavorite`，重命名不改引用、删除后自动消失、取消收藏后即时消失、重启后由 `.fuo` 头部 `favorite = true` 恢复，无需维护独立收藏索引，也不会重复创建记录。

## 4. 测试证据

`FavoriteCatalogTest`（7 项）：收藏后出现、取消后消失、重命名保留稳定 ID、删除后消失、重复 ID 去重、歌曲/歌单/本地歌单类型与键分离、Provider 与本地收藏分区不混淆。

日志：`docs/evidence/k6-16/shared-tests.log`（如未单独生成，见 `all-tests.log`）。

## 5. 未做/边界

- 首页"我的－收藏"仍以歌单筛选入口呈现，未新增独立全局收藏页面；本阶段不重构 Compose 导航。
- 歌曲收藏仍由各 Provider 原有能力负责，本阶段只建立类型契约，不新增跨 Provider 歌曲收藏索引。
