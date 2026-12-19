# K6.9 · 墨澜音乐源调查报告

## 1. 目标状态

- 目标：墨澜音乐源（`molan`），**保留在 13 目标矩阵中，不删除、不改名**。
- 历史候选：`STATIC_BLOCKED`（K6.3 离线完整审计）。
- K6.9 阶段状态：`NOT_IMPLEMENTED`，未创建空壳 Provider，未加入默认配置。

## 2. 历史来源核查

- 历史脚本为 `STATIC_BLOCKED`：存在大量 `_0x` 混淆与控制流扁平化，仓库根目录 MIT 许可不能等同于脚本级授权。
- 历史脚本中的域名、Key、Token 均不可复用；本阶段未执行、复制、反混淆或读取其凭据。
- 没有可核验的官方公开 API 文档或域名控制证据。

## 3. 候选来源调查

| 候选 | 官方入口/接口 | 认证与条款 | 曲库内容 | 结论 |
|---|---|---|---|---|
| Freesound | 官方 API（需 API Key） | 需独立申请 Key；条款含非商业/署名等限制 | 主要是音效、环境声、素材，不是完整歌曲库 | 无自有授权 Key；且不能把音效库冒充完整音乐库。不实现 |
| Library of Congress JSON API | `loc.gov/...?fo=json` 公开可查询，无需 Key | 条目级 `rights_restricted` / 权利声明需逐条判断 | 历史录音、广播、民俗音乐等 | 抽样 `audio` 结果均带 `rights_restricted=true` 或保留权利文本，不能作为普通用户可播放来源；未实现 |
| Smithsonian Open Access | 官方开放数据/API | 需 API Key；只有媒体文件本身明确开放时才能用，元数据 CC0 不等于媒体授权 | 博物馆/民俗录音等 | 无自有 Key，且媒体级授权需逐条核实；未实现 |
| Openverse | `api.openverse.org` | 匿名接口限流 | 聚合 CC 音频 | 本机代理匿名检索遇 429 / 当日额度耗尽；K6.7 已注册 `fish-music-openverse` 仅注册不默认，不重复登记为墨澜 |
| Free Music Archive | 现有 `changqing-fma` 已使用 | 逐曲 CC 许可 | 独立音乐 | 与长青目标已有 Provider 重复，不能换 ID 重复登记 |
| Internet Archive 其他馆藏 | `audio_music`、`opensource_audio`、`78rpm`、`chinesepop` | 逐条许可与权利链 | 分别已被溯音、V6、星海、忆音占用 | 再用同一馆藏会构成重复曲库，不用于墨澜 |

调查命令示例（本机代理，仅查询公开接口）：

- `https://www.loc.gov/audio/?fo=json&q=Chinese` 抽样检查 `resources[].files[]` 的 `rights_restricted`；
- `https://archive.org/metadata/...` 核对馆藏与许可字段；
- `https://api.openverse.org/v1/audio/` 匿名请求（遇限流/空结果）。

## 4. 为什么没有实现

1. 没有找到与现有 Provider 曲库不同、且具有可核实授权依据的独立来源；
2. Freesound 需要自有 API Key 且定位是音效素材，不能冒充完整歌曲库；
3. Library of Congress 样本权利受限，不能进入普通播放结果；
4. Smithsonian 需要 Key，且媒体级授权未核实；
5. 历史墨澜脚本 `STATIC_BLOCKED`，不得复用其代码、域名或凭据。

## 5. 结论与下一步

- 墨澜继续保留为 `NOT_IMPLEMENTED`，阻塞证据写入 `K69TargetProgressMatrix`；
- 不添加空壳 ID，不加入默认启用，不用重复曲库或音效库充数；
- 下一步：申请自有 Freesound / Smithsonian API Key 并核实逐曲许可；或找到不重复、可核实授权的独立音乐目录后再实现完整 Provider（独立 ID、API、Factory、测试、真实搜索/解析/音频响应）。
