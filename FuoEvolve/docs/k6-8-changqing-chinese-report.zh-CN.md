# K6.8 · 长青中文曲库调查与覆盖报告

## 1. 结论

**取得可量化突破**：Internet Archive 上存在带明确 CC 许可的**现代中文人声流行歌曲**，本阶段新增独立来源 `yiyin-chinesepop`（忆音目标替代），完成真实搜索 → 详情重取 → Range 206 → 本机 ffmpeg 10 秒解码验证。这是首个在仓库中可播放、有明确许可、含真实中文歌手作品的来源。

必须同时声明的限制：

- 网络证据为**本机代理**（`remote=127.0.0.1`），本机直连 archive.org 失败；**不等于中国大陆网络可用**。
- 覆盖范围有限：命中的是上传者以 CC 许可发布的中文流行录音（王菲、彭羚、余忠平《余生》等），**不是**主流商业中文曲库，也不覆盖长青历史商业曲库。
- 不含需要会员/付费/登录/DRM 的内容；未使用任何历史脚本凭据。

## 2. 现有来源中文能力实测（P1 要求逐项测量）

用现有生产查询（`InternetArchiveCatalogApi.buildSearchUrl`，语境词含 Mandopop/C-pop、只匹配 title/subject）经本机代理实测：

| 查询 | 现有生产查询命中 | 说明 |
|---|---|---|
| 余生 | 0 | 带 CC BY 4.0 的《余生》存在，但 creator 字段未被匹配 |
| 王菲 | 0 | 同上，中文歌手名不匹配 |
| 青花瓷 | 0 | 开放授权库确无该商业曲目，不应伪造 |
| 校園民歌 | 1 | CC0，K6.7 已覆盖 |

Audius / FMA（K6.6 复核结论，本阶段未重新测量其商铺曲库）：中文歌手/部分歌名有噪声结果、拼音命中为 0；FMA 中文仅少量田野录音。**主流中文流行在开放授权曲库中整体稀缺**，这与本阶段实测一致。

## 3. 带 CC 许可中文流行的发现证据

通过 IA `advancedsearch.php` 查询 `mediatype:audio AND subject:(mandopop OR cantopop) AND licenseurl:*` 实测（经代理）：

| 条目 | 艺人/内容 | 许可 | 音频 |
|---|---|---|---|
| `YuZhongping-YuSheng-2026` | 余忠平《余生》（粵語流行，4 个 MP3 版本） | **CC BY 4.0** | 余生-正式版.mp3，Range 206 `audio/mpeg`，ffmpeg 10s ✓ |
| `faye-wong-lovers-strangers-1999.09.09` | 王菲《只愛陌生人》（24 首，含「開到荼蘼」「當時的月亮」） | CC BY-NC-ND 4.0 | MP3/FLAC 齐备 |
| `cassphang_ihavemyworld_1` | 彭羚《我有我天地》 | CC BY-NC-ND 4.0 | 16 首 VBR MP3 |

**版权纪律**：王菲/彭羚等商业录音由上传者标注 CC，版权归属存疑，本阶段保留其条目与原始许可字段但不把它包装成"版权方官方授权"；验证用的主条目是创作者本人署名、CC BY 4.0 的《余生》。所有条目 `downloadLicense=false`、`UNKNOWN`，下载一律拒绝。

关键发现——现有查询为何漏掉这些内容：

1. `CHINESE_MUSIC_CONTEXT` 只有 `Mandopop`/`C-pop`，缺 `Cantopop`（《余生》《彭羚》都是 Cantopop）；
2. termClause 只匹配 `title`/`subject`，不匹配 `creator`，而中文歌手名常在 creator 字段。

## 4. 新增来源实现

- `ChinesePopCatalogApi.kt`：检索 `subject:(Mandopop/Cantopop/C-pop) AND licenseurl:*`，匹配 title/creator/subject，排除 jamendo-* 镜像、macOS `._` 分叉文件与 derivative 转码，逐条解析 CC/公有领域许可；播放前重取。
- `YiyinChinesePopProvider.kt`（`yiyin-chinesepop`）：独立 ID/注册/来源身份标签 `coverage:chinese-pop-vocal`，保留原始标题/艺人/许可，署名写入 `license.attribution`；下载 UNKNOWN 默认拒绝。
- 中文别名扩展（`ChineseQuerySupport.kt`）：新增王菲/Faye Wong、彭羚/Cass Phang、张学友/Jacky Cheung、粵語/Cantopop 等中英文艺名与繁简映射；别名只用于查询，不改写结果身份。

## 5. 去重、版本区分与相关性

- 相关性：复用 `ChineseQuerySupport.relevanceScore`，精确命中 12 分、包含 6 分，score=0 的条目不进入结果（不因上游返回就填充命中数）。
- 版本区分：同一 identifier 下多个文件（如「余生-正式版 / 备选 / 版本二」）以 `identifier::fileName` 为唯一 ID 分别保留，不合并、不伪装成不同歌曲。
- 去重：`distinctBy { it.id }`；跨 Provider 曲库为 IA 中文流行 / IA 78rpm 历史录音 / K6.7 民族器乐，内容互不相同。

## 6. 失败分类与证据边界

- 无结果、网络失败、上游限流（429）、接口异常分别记录，不混为一谈；HTTP 非 2xx 归类 `UpstreamContractChanged`，DNS/超时归类 `Network`。
- 本阶段固定测试集与 Precision@5 见 `k6-8-chinese-precision-report.zh-CN.md`；真实网络原始证据见 `k6-8-real-network-report.zh-CN.md`。
- 主流中文流行（如「青花瓷」「稻香」）在开放授权库中确实无曲目，报告如实记为 0，不用器乐/素材/30 秒试听填充。
