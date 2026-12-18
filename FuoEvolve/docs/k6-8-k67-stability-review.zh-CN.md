# K6.8 · K6.7 四个新增 Provider 稳定性复核报告

复核对象：`changqing-internetarchive`、`tongyi-wikimedia`、`yuningxi-incompetech`、`fish-music-openmusicarchive`（P3 要求逐项 10 项检查）。K6.7 代码已通过 P0 独立复核（见 `k6-8-k67-review.zh-CN.md`），本节聚焦稳定性与许可/下载门禁。

## 1. 逐 Provider 复核结论

| 检查项 | changqing-internetarchive | tongyi-wikimedia | yuningxi-incompetech | fish-music-openmusicarchive |
|---|---|---|---|---|
| 来源身份 | `source-identity:internet-archive:{id}` | `source-identity:commons:{pageId}` | `source-identity:incompetech:{isrc/fileName}` | `source-identity:openmusicarchive:{audioPath}` |
| 搜索/详情重取 | advancedsearch → metadata / 播放前 metadata 重取 | MediaWiki category+search / `pageids` 重取 | pieces.json / 按文件名重取 | POST 表单检索 / POST 重取 |
| UA/Referer | 显式 UA（搜索/重取/音频 payload） | 显式 UA（修复默认 Java UA 403） | 站点可匿名访问 | 显式 UA |
| 403/404/429/5xx/超时 | 非 2xx→Upstream、超时→Network；有限重试 2 次 | 同上；429 如实记录未写成成功 | 同上 | 同上 |
| 重定向/Range | 静态 URL + UA，Range 206 `audio/mpeg` | upload.wikimedia.org Range 206 `audio/mpeg`（曾遇临时 429） | 直连 Range 206 `application/octet-stream` | 直连 Range 206 `audio/mpeg` |
| 默认启用但实际不可用 | 无（代理下可用；直连失败已如实标注） | 无（代理下可用；音频 Range 临时 429 已记录） | 无（本机直连可用） | 无（本机直连可用） |
| 仅搜索可用音频失败 | 无 | 无 | 无 | 无 |
| 重复曲库 | 与 K6.8 中文流行/78rpm 内容隔离；排除 jamendo-* | Commons 独占 | Incompetech 独占 | OMA 独占 |
| 许可误判 | 逐条 licenseurl → CC/PD；解析失败不认定授权 | 逐文件 extmetadata | 站点 FAQ CC BY 4.0 | 逐条 License: 字段 |
| 下载绕过 | `downloadLicense=false`/UNKNOWN | 同 | 同 | 同 |

## 2. 稳定性复核要点

- **Wikimedia Commons UA 403 已在 K6.7 修复**：生产搜索、`pageids` 重取与音频 payload 均带显式 User-Agent；本阶段复核生产代码与 Mock 回归测试确认修复仍在（`K67PlaybackStabilityTest`、`K67CommunitySearchToPlaybackFlowTest`）。
- **上游限流如实处理**：K6.7 验收中 Commons 音频复跑曾返回 HTTP 429（`tongyi-wikimedia-audio: Range HTTP=429`），如实记录为失败，未伪装成功；有限重试不会无限打上游。
- **Internet Archive 直连失败**：本机直连 archive.org 超时；K6.7 与 K6.8 所有 IA 证据均为代理（remote=127.0.0.1），标注一致。
- **Incompetech / OMA 直连可用**：本机直连（`--noproxy '*'`）Range 206 与 10 秒解码通过，Content-Type 分别为 `application/octet-stream`（Incompetech，已在报告注明）与 `audio/mpeg`。
- **无空壳/无半可用**：四个 Provider 搜索、重取、音频响应、解码链路完整；K6.7 全量测试与本阶段 K6.8 全量测试均覆盖失败分类与搜索→播放流程。

## 3. 结论

K6.7 四个新增 Provider 通过稳定性复核：来源身份可识别、重取流程完整、错误分类正确、Range/重定向可用、无重复曲库、许可不误判、下载默认拒绝。未发现"默认启用但实际不可用"或"仅搜索可用"的情况；上游限流/直连失败均已如实标注，不写成成功或大陆网络可用。
