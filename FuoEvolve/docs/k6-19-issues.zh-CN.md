# K6.19 缺陷、风险与阻塞问题记录

## 1. 说明

本阶段在「不等待 K6.18 真机条件」的边界内，用自动化测试、Mock 网络、真实公开接口探测、桌面流验证推进星澜与全豆要首批接入及中文曲库覆盖提升。以下问题分为：**产品级阻塞（BLOCKER）**、**上游稳定性与合规风险（RISK）**、**已知遗留问题（KI）**。本阶段未发现新的 P0/P1 代码缺陷；但真实播放稳定性与中文现代流行曲库覆盖仍未达标，不能宣布产品 GO。

## 2. 产品级阻塞（BLOCKER）

### BLOCKER-01：合规可用播放上游仅 2 个，且批量可用率约 50.9%

| 字段 | 内容 |
| --- | --- |
| 严重级别 | 阻塞（产品核心目标） |
| 影响 | 终极目标「普通中国用户能找到想听的中文歌曲并稳定听到完整歌曲」 |
| 证据 | `docs/evidence/k6-19/coverage-cases.csv`、`coverage-summary.json`、`upstream-probe-summary.json` |
| 事实 | 112 条固定中文查询中，搜索身份命中 92 条，但真实 Range 流校验通过仅 57 条；57 条全部依赖 `vkeys-api` 单一上游；`gdstudio-api-php` 在批量中 0 成功（53 次 521 + 50 次 429） |
| 根因 | 星澜与全豆要原脚本中的其余后端涉及内嵌凭据、卡密、会员/VIP/SVIP 绕过、明文 HTTP + 裸 IP、试听片段或不可达，按合规边界全部隔离；仅 2 个无凭据合规后端可接入，且两者稳定性均受上游风控与限流制约 |
| 结论 | 「接入两个聚合项目」≠「解决曲库稳定性」；需自有合法授权曲库或正规开放授权来源，不能靠聚合第三方无凭据接口达成稳定播放 |

### BLOCKER-02：无真实无损 provenance 证据

| 字段 | 内容 |
| --- | --- |
| 严重级别 | 阻塞（高音质目标） |
| 影响 | 「在有可靠音源的情况下，提供真实可核实的高音质选择」 |
| 证据 | `docs/evidence/k6-19/stream-decode-evidence.json` |
| 事实 | gdstudio `br=740` 返回 FLAC 16bit/44.1kHz、全流解码通过，可记 `DECODE_VERIFIED` + `LOSSLESS_FORMAT_ONLY`；但无母带来源独立证据，不得升级为 `LOSSLESS_VERIFIED`；vkeys 高音质档位（9/10）触发 `110001 账号被风控`，仅 `quality=8`（320k mp3）可用 |
| 结论 | 不把 `flac`/`hires`/`master` 字符串当真实无损证据；真实高音质选择仍无可靠来源 |

### BLOCKER-03：无 Android 真机与中国大陆直连网络

| 字段 | 内容 |
| --- | --- |
| 严重级别 | 阻塞（环境，继承 K6.18） |
| 影响 | 真机出声验收、中国大陆手机网络验收 |
| 事实 | 本阶段按任务边界不要求真机；桌面真实网络经代理出网，非中国大陆直连，非 Android 真机出声。K6.18 的 BLOCKED/NO-GO 记录保持原样 |
| 结论 | 本阶段不声称完成 Android 真机出声验收；整体产品维持 NO-GO |

## 3. 上游稳定性与合规风险（RISK）

### RISK-01：`vkeys-api` 风控导致批量近半失败
- 实测 112 条查询中，vkeys 返回 `code=110001 账号被风控无法获取` 49 次、`code=110000 HTTP客户端异常` 10 次、`code=2 上游读超时` 2 次，仅 57 次成功。
- 适配器已实现连续失败冷却（`failureCooldownThreshold=2`，30s→5min 指数退避），但上游整体风控时冷却只能减少请求风暴，无法恢复可用率。
- 高音质档位（quality=9/10）此前即触发风控，已固定仅用 quality=8。

### RISK-02：`gdstudio-api-php` Cloudflare 521 / 429
- 单曲探测阶段稳定返回 320k mp3 / flac 完整曲目，但批量 112 条查询中 521（源站不可用）53 次、429（Cloudflare 1015 限流）50 次，0 成功。
- 上游仅 `source=netease` 可用，`tencent`/`kuwo`/`kugou` 返回 400；不能宣称多平台解析能力。
- 与星澜 `gdstudio-wy`、全豆要 `qdy-gdstudio-wy`、已拒绝的 `fishapi-signed` 同源，必须按 `upstreamKey=gdstudio-api-php` 去重，避免误算独立来源数。

### RISK-03：上游许可证与条款未核实
- `pdone/lx-music-source` 仓库无 license 字段，`xinglan/latest.js` 头部自称 MIT；`lick563/Xinglan-aggregate-sound-sources` 仓库根无脚本且 GitHub 识别 GPL-3.0 与 README MIT 矛盾。
- 两个合规后端均为第三方公开接口，服务条款未核实，随时可能风控/限流/下线。
- 处置：不复制脚本代码、不移植混淆运行时、不复用内嵌凭据；只按公开接口行为独立实现合规部分，保守声明 `ThirdPartyPublicUnverified`。

### RISK-04：搜索身份匹配的严格门禁导致 20 条未命中
- 112 条查询中 20 条未命中严格身份匹配，主要是「歌手名/专辑名」型查询（如「周杰伦」「叶惠美」「范特西」）、繁体/同音歌手（「张學友」vs「张学友」）、以及明确要求翻唱/Remix 但版本标记冲突的场景。
- 这是**有意保守**：宁可判未命中，也不把同名错误歌曲或 Live/翻唱/Remix 当成用户想听的 studio 原版。后续如支持歌手/专辑浏览，应走独立的歌手/专辑搜索入口，而非放宽歌曲身份匹配。

## 4. 已知遗留问题（KI，继承 K6.18）

| 编号 | 问题 | 本阶段处置 |
| --- | --- | --- |
| KI-01 | `network_security_config.xml` 的 `cleartextTrafficPermitted=true`（局域网/投屏保留） | 未收窄、未放宽；需真机+局域网验收后再处理 |
| KI-02 | 墨澜 `molan` 仍 `NOT_IMPLEMENTED` | 本阶段不涉及；需自有 Freesound/Smithsonian API Key 或新授权目录 |
| KI-03 | 现代中文流行真实可播放覆盖主要依赖不稳定第三方接口 | 本阶段新增 2 个合规适配器与 57/112 实测，但稳定性未达标（见 BLOCKER-01） |
| KI-04 | 下载许可 UNKNOWN 默认拒绝 | 新适配器保守声明 `canDownload=false`、`canProvideLicenseInfo=false`，未放宽门禁 |

## 5. 合规边界自检（全部满足）

| 约束 | 状态 |
| --- | --- |
| 两个项目建立独立适配器，不混成「大聚合源」 | PASS：`provider/stellarwave` 与 `provider/quandouya` 独立模块、独立台账、独立工厂 |
| 保留来源/后端/质量/失败原因/运行统计 | PASS：`AggregateBackendSpec`/`Health`/`Attempt`/`Result` |
| 不因单后端失效判整个聚合源不可用，也不因单成功宣布可用 | PASS：调度器按后端健康独立评估 |
| 共同底层 API/域名/运营方去重 | PASS：`upstreamKey` 去重，`gdstudio-api-php` 只计 1 |
| 不只接入一个演示接口 | PASS：逐后端台账 + 隔离清单 + 多平台搜索 + 调度/冷却/合并 |
| 不破解会员/VIP/SVIP/付费/试听；不复制凭据/卡密/Cookie/Token/Key | PASS：高风险路径全部隔离，未执行/移植历史脚本 |
| 不为过静态扫描删除规则/隐藏代码/改名 | PASS：未改动任何检测规则 |
| 不把试听当完整曲目 | PASS：oiapi 30s、vkeys v2 25kbps 均隔离 |
| 不把 `flac`/`hires`/`master` 当真实无损 | PASS：仅记 `LOSSLESS_FORMAT_ONLY`，无 `LOSSLESS_VERIFIED` |
| 不放宽 TLS/SSRF/重定向/私有 IP/敏感日志策略 | PASS：`network_security_config.xml` 未改，`AggregateUrlPolicy` 等价或更严格 |
| 新 Provider 不默认启用、不回补用户关闭设置 | PASS：只注册，不在 `DEFAULT_ENABLED_PROVIDER_IDS` / `DEFAULT_PROVIDER_ORDER_IDS` |
| 证据不含真实播放 URL query / vkey / 凭据 | PASS：所有证据文件脱敏 |
