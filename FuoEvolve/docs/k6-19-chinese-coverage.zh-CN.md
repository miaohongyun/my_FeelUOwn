# K6.19 任务 E：中文曲库搜索与播放覆盖率实测

> 基线：`work/android-community-discovery` HEAD `5100a44d276368a12e2533c38161d88d1303ccf6`，K6.18 报告与证据保持不变。
> 证据：`docs/evidence/k6-19/chinese-query-set.csv`（112 条固定查询）、`coverage-cases.csv`（112 行逐条 9 项记录点）、`coverage-summary.json`、`stream-decode-evidence.json`、`upstream-probe-summary.json`。
> **测试环境**：桌面真实网络（经代理出网，非中国大陆直连），Node 22 公开接口探测 + `curl --noproxy '*'` Range + `ffprobe`/`ffmpeg` 8.1-full_build。**不是 Android 真机出声验收，不得据此声称完成真机听音。**

## 1. 结论先行（回答终极产品标准）

以「普通中国用户能否更容易找到自己想听的中文歌曲并稳定听到完整歌曲」衡量：

- **能搜到**：112 条固定中文查询中，四平台公开搜索接口全部成功返回（112/112，100%），**92 条（82.1%）**在至少一个平台命中严格身份匹配的预期歌曲（歌名 + 歌手 + 版本，排除同名/翻唱/Live/Remix 混淆）。
- **能稳定听到完整歌曲：远未达成**。在 92 条身份命中的查询中，只有 **57 条（50.9% 命中内 / 50.9% 全集）**通过真实 Range 音频流校验（`STREAM_VERIFIED`）；其余 55 条因上游风控、限流或服务不可用未能解析出可播放完整音频。
- **有效独立播放上游仅 2 个**（`gdstudio-api-php`、`vkeys-api`），且本批量实测中 **`gdstudio-api-php` 全程 0 成功**（53 次 521 + 50 次 Cloudflare 429），57 条全部依赖 `vkeys-api`；`vkeys-api` 同时对 34 条查询返回「账号被风控」/「未知错误」。
- **质量证据**：本批量 57 条均为 `STREAM_VERIFIED`；全流解码 `DECODE_VERIFIED` 仅在固定对照曲「平凡之路」上完成（3 个完整曲目样本 + 1 个隔离试听样本）；**无 `LOSSLESS_VERIFIED` 记录**，gdstudio 的 flac 仅记 `LOSSLESS_FORMAT_ONLY`。
- **产品判定：中文现代流行曲库真实可播放与稳定性仍 NO-GO**，星澜与全豆要已作为独立适配器进入实际接入，但受合规可用后端数量与上游稳定性限制，尚不能让普通用户「稳定听到完整歌曲」。

## 2. E1 固定中文测试集

`docs/evidence/k6-19/chinese-query-set.csv`：112 条（UTF-8 BOM），列 `caseId,category,query,expectedTitle,expectedArtist,expectedVersion,versionStrict,notes`，每条保存预期歌曲身份、歌手、版本。覆盖：

| 类别 | 覆盖内容 |
| --- | --- |
| 华语流行经典 | 周杰伦、陈奕迅、朴树、Beyond、王菲、张国荣、张学友等经典曲目 |
| 近年中文流行 | 近年热歌、影视主题曲、选秀/综艺翻唱易混淆曲目 |
| 男/女歌手、组合乐队 | 五月天、苏打绿、邓紫棋、李健、赵雷、毛不易等 |
| 普通话/粤语/方言民族 | 粤语经典、《火红的萨日朗》等民族歌曲 |
| 搜索方式 | 歌手名、专辑名、歌曲名、繁体（「張學友」）、无歌手纯曲名 |
| 混淆场景 | 同名歌曲、翻唱、现场版、Remix、DJ、伴奏、片段（strict 版本门禁） |

身份匹配规则：`norm(标题)` 与 `norm(歌手)` 双向包含，且 `versionStrict=true` 的查询拒绝含 `live/现场/翻唱/remix/伴奏/片段/DJ/改编/演唱会/纯音乐/cover/acoustic/demo` 等版本冲突标记的候选；Unicode 转义（如 `\u0026`）先解码再比对。宁可判未命中，也不把同名错误歌曲算作命中。

## 3. E2 搜索与播放分开评价（9 项记录点）

逐条结果见 `coverage-cases.csv`，列含义对应任务 E2：

| # | 记录点 | CSV 列 | 实测结果 |
| --- | --- | --- | --- |
| 1 | 搜索请求是否成功 | `searchRequestOk` / `searchPlatformsOk` | 112/112 查询至少一个平台成功；四平台各 112/112 |
| 2 | 是否找到正确歌曲 | `foundCorrectSong` | 92/112 严格身份命中 |
| 3 | 歌曲身份是否匹配 | `identityMatchedPlatforms` | 逐平台命中：tx 91、kg 79、wy 78、kw 66（多平台并集 92） |
| 4 | 是否获得可解析播放结果 | `playbackResolved` | 57/112 |
| 5 | 是否完整曲目而非试听片段 | `fullTrackNotPreview` | 57 条解析结果均经 Content-Range 总字节数与声明元数据校验为完整曲目；试听后端（oiapi 30s、vkeys v2 25kbps）已隔离 |
| 6 | 能否实际获取音频数据 | `audioDataFetched` | 57/57，均实际读取 1024 字节音频 + `audio/mpeg` Content-Type + `Content-Range` 总长度 |
| 7 | 音频可解码并持续读取 | `decodeVerified` | 本批量为 `false`（未逐条全流解码）；固定对照曲 3 完整曲目样本 `ffmpeg` 全流解码 rc=0，见 `stream-decode-evidence.json` |
| 8 | 质量是否有可靠证据 | `qualityEvidenceLevel` | 57 条为 `STREAM_VERIFIED`；对照曲 3 样本为 `DECODE_VERIFIED`；无 `LOSSLESS_VERIFIED` |
| 9 | 失败分类 | `failureKind` / `failureDetail` | `CredentialOrRisk` 34、`NoIdentityMatch` 20、`NoCompliantBackend` 1 |

**不把 HTTP 200/206、播放器 READY 或仅返回一个 URL 作为真实播放成功依据**：本批量播放成功必须同时满足「URL 通过 `AggregateUrlPolicy.validateOrUpgradeAudioUrl()` 审核 CDN 白名单 + HTTPS」与「Range 请求实际返回 1024 字节音频载荷（`audio/mpeg`）且 `Content-Range` 给出完整曲目总长度」。单条 `Content-Range` 样例：`bytes 0-1023/12042645`（脱敏，不含 URL query）。

## 4. E3 统一对照与有效独立来源去重

| 对照对象 | 搜索能力 | 播放解析能力 | 本批量实测结果 | 有效独立上游 |
| --- | --- | --- | --- | --- |
| 星澜适配器 `stellarwave-aggregate` | `AggregatePlatformSearch`（wy/tx/kw/kg 四平台） | `gdstudio-wy`、`vkeys-v3-tx` | 搜索 92 条身份命中；播放成功 57 条（全部来自 `vkeys-v3-tx`） | `gdstudio-api-php` + `vkeys-api` = 2 |
| 全豆要适配器 `quandouya-aggregate` | 独立来源链搜索入口（复用公开平台搜索） | `qdy-gdstudio-wy` | 与星澜共享 `gdstudio-api-php` 底层；本批量 gdstudio 因 521/429 未成功解析 | **与星澜同源去重，不新增独立上游** |
| 现有已接入来源（19 默认） | 各自注册搜索 | 各自解析 | 未默认启用星澜/全豆要；既有来源中文现代流行真实可播放仍为 0（沿用 K6.18 结论） | 不计入本批量新增 |
| Jamendo / Internet Archive / Navidrome / WebDAV | 适用授权/本地范围 | 适用授权/本地范围 | 仅在其适用曲目范围内比较，不覆盖现代中文商业流行 | 与本批量中文查询不重叠 |

**去重结论**：星澜 `gdstudio-wy`、全豆要 `qdy-gdstudio-wy`、星澜已拒绝的 `fishapi-signed` 均指向 `music-api.gdstudio.xyz` 的 `gdstudio-api-php`，在「有效独立来源数」中只计 **1**；`vkeys-v3-tx` 指向 `api.vkeys.cn` 的 `vkeys-api`，计 **1**。因此两个适配器合计 **2 个有效独立播放上游**，而不是 3 条看似独立的线路。四个公开搜索接口是搜索来源，不计入播放解析独立来源。

## 5. E4 质量证据分级（不能只根据文件扩展）

| 等级 | 定义 | 本批量/对照曲证据 |
| --- | --- | --- |
| `DECLARED` | 后端或脚本自称支持 | 台账中 `qualitySupport` 声明（如 `gdstudio` 声明 `128k/320k/flac`），不作为成功依据 |
| `METADATA_VERIFIED` | 元数据或响应字段可核实 | `AggregateScheduler.assessQuality()` 在 `size*8/duration` 与声明码率误差 ≤10% 时给出；本批量 57 条基础上继续做了 Range 流校验，故记为更高一级 |
| `STREAM_VERIFIED` | 实际音频流已获取并检查 | **本批量 57 条**：Range 实际取得 1024 字节 `audio/mpeg` + `Content-Range` 完整曲目总长度 |
| `DECODE_VERIFIED` | 实际音频流可解码 | **固定对照曲 3 个完整曲目样本**：`gdstudio-wy 320k`（302.12s/320kbps mp3）、`gdstudio-wy 740`（302.12s/FLAC 16bit/44.1kHz）、`vkeys-v3-tx quality=8`（301.00s/320kbps mp3），`ffmpeg` 全流解码 rc=0 |
| `LOSSLESS_VERIFIED` | 有足够证据确认无损格式及实际流内容 | **0 条**。gdstudio flac 仅记 `DECODE_VERIFIED` + `LOSSLESS_FORMAT_ONLY`：容器与 FLAC 编码经 ffprobe 核实、20k/21k/21.5kHz 有低但非零能量，但无母带 provenance 独立证据，**不因 `.flac` 字符串或 `br=740` 声明升级** |

对照曲另含 1 个隔离试听样本 `oiapi-Music_163`（30.000s/128kbps mp3，decode rc=0，`fullTrack=false`）：证明「可解码」与「完整曲目」是两件事，试听一律不得标记为完整曲目。

## 6. 真实上游稳定性问题（本批量核心发现）

在 112 条批量查询、221 次后端尝试中：

| 后端 | 成功 | 失败分布 | 说明 |
| --- | --- | --- | --- |
| `gdstudio-wy`（`gdstudio-api-php`） | 0 | 521/NetworkOrApi 53、429/RateLimited 50 | Cloudflare 521（源站不可用）与 1015/429 限流；单曲探测阶段可用，批量即不可靠。适配器中已有冷却机制，但当前实现无法克服上游整体波动 |
| `vkeys-v3-tx`（`vkeys-api`） | 57 | `code=110001` 账号被风控 49、`code=110000` 未知错误 10、`code=2` 上游读超时 2 | 仅 `quality=8` 可用，高音质档位（9/10）此前即触发风控；批量下近半请求被风控拒绝 |

这直接回答了「能否稳定听到完整歌曲」：**当前合规后端在批量真实查询下的可用率约 50.9%，且单点依赖 `vkeys-api`；任何一个后端波动都会让大量用户搜到却听不到。** 接入两个聚合项目不等于解决曲库稳定性，合规开放的高质量中文音乐来源仍是根本缺口。

## 7. 与 K6.18 的关系与边界

- K6.18 的 BLOCKED/NO-GO 记录保持原样，本阶段不修改、不回填。
- 本阶段补充了「桌面真实网络 + 公开接口 + 真实音频流」维度的证据：搜索身份命中 92/112、真实流校验 57/112、对照曲全流解码 3 样本，均**不是** Android 真机出声验收。
- 未放宽 TLS/SSRF/重定向/私有 IP/敏感日志策略；所有证据文件不含真实播放 URL query、vkey、Cookie、Token、卡密或 API Key。
