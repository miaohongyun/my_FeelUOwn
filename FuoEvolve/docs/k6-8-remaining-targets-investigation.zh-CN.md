# K6.8 · 墨澜/星海/溯音/V6/忆音逐项调查报告

本阶段对 K6.7 遗留的 5 个目标逐项核查历史项目/原作者/发布渠道、公开 API/授权曲库、音频真实性、与现有 Provider 的重复性及技术限制。结果：**星海、忆音完成独立实现**（详见各目标）；墨澜、溯音、V6 保留目标并记录具体阻塞。

## 1. 墨澜音乐源（`molan`）— STATIC_BLOCKED — 未实现

- **历史**：脚本 STATIC_BLOCKED（39,490 处 `_0x` 混淆 + 控制流扁平化 + 疑似截断）；仓库根 MIT 不等于脚本级授权；真实请求域名不可枚举。
- **本阶段调查**：探测 Musopen（网页 Cloudflare 403、API 404）、FreePD（连接超时）、Pixabay（Cloudflare 403）、SoundCloud（无公开搜索 API/需 client_id）、 Smithsonian（需 API key）、LOC（有音频但主题过滤后 0 条、rights 归第三方）、ccMixter/OGA/OMA/IA/Commons（均已被其它目标占用或限流）。
- **音频真实性**：无可独立核验、未被占用的中文公开曲库。
- **结论**：保持 `NOT_IMPLEMENTED`，不创建空壳，不复用历史脚本。
- **下一步**：等待上游发布无混淆可核对版本，或出现新的合法独立来源。

## 2. 星海音乐源（`xinghai`）— SOURCE_NOT_FOUND — **本阶段完成**

- **历史**：无原作者发布链、完整字节与脚本级授权；历史线索含卡密机制，禁止复现。
- **本阶段实现**：`xinghai-historical`（Internet Archive 78rpm 馆藏中文历史录音）。
  - 真实来源：`advancedsearch.php` 查询 `collection:78rpm AND licenseurl:* AND subject:Chinese`，`/metadata/{identifier}` 展开音频；
  - 音频真实性：张锐《光明行》(`53196-2`) CC BY-NC-ND 4.0，Range 206 `audio/x-wav`/`audio/flac`，ffmpeg 10s 解码通过（本机代理）；
  - 排除重复：曲库内容为 78rpm 历史唱片/民族器乐/戏曲，与 K6.8 中文流行、K6.7 民族器乐语境互不相同。
- **边界**：历史星海仍 `SOURCE_NOT_FOUND`，未复用卡密记忆，不使用历史凭据；网络证据为代理、非直连/大陆网络；下载 UNKNOWN 拒绝。

## 3. 溯音（`suyin`）— STATIC_BLOCKED — 未实现

- **历史**：脚本 STATIC_BLOCKED（内嵌第三方 API Key，值已脱敏），无脚本级授权。
- **本阶段调查**：无自有授权 Key，公开接口需凭据或不可直连；用户规则要求"不复制历史凭据"，故不得使用内嵌 Key。
- **结论**：保持 `NOT_IMPLEMENTED`。**下一步**：取得自有授权接口并通过 `ProviderCredentialStore` 运行时注入后独立实现。

## 4. 音乐下载器 V6（`music-downloader-v6`）— STATIC_BLOCKED — 未实现

- **历史**：脚本 STATIC_BLOCKED（59,199 处 `_0x` + 2 处会员绕过）；无上游来源与 LICENSE 证据。
- **本阶段**：单独调查，未因 BLOCKED 直接删除产品目标；未找到可独立实现且不与现有 Provider 重复的合法接口。
- **结论**：保持 `NOT_IMPLEMENTED`。会员绕过逻辑不得复用；下载许可门禁继续对所有在线来源默认拒绝。
- **下一步**：放弃该字节复用，寻找合法独立来源。

## 5. 忆音（`yiyin`）— STATIC_NEEDS_REVIEW — **本阶段完成**

- **历史**：唯一缺口为 `music.3e0.cn` 域名授权；域名控制者与服务端重定向未确认，仅有 musicUrl、无搜索/解析接口。
- **本阶段实现**：`yiyin-chinesepop`（Internet Archive 带 CC 许可现代中文人声流行）。
  - 真实来源：`subject:(Mandopop/Cantopop/C-pop) AND licenseurl:*`，匹配 title/creator/subject；
  - 音频真实性：余忠平《余生》(`YuZhongping-YuSheng-2026`) CC BY 4.0，Range 206 `audio/mpeg`，ffmpeg 10s 解码通过（本机代理）；
  - 不复用历史域名/脚本/凭据，历史状态仍 `STATIC_NEEDS_REVIEW`。
- **边界**：仅覆盖带 CC 许可的上传曲目，不是历史忆音曲库或主流商业中文曲库。

## 6. 汇总

| 目标 | 历史状态 | K6.8 阶段 | 本阶段结论 |
|---|---|---|---|
| 墨澜 | STATIC_BLOCKED | NOT_IMPLEMENTED | 多来源探测均不可用/被占用，保留阻塞 |
| 星海 | SOURCE_NOT_FOUND | **DEFAULT_ENABLED** | 新增 IA 78rpm 中文历史录音 Provider |
| 溯音 | STATIC_BLOCKED | NOT_IMPLEMENTED | 需自有授权凭据，保留阻塞 |
| V6 | STATIC_BLOCKED | NOT_IMPLEMENTED | 单独调查，无合法独立来源，保留目标 |
| 忆音 | STATIC_NEEDS_REVIEW | **DEFAULT_ENABLED** | 新增 IA 中文流行 Provider |

13 目标全部保留；本阶段完成 2 个（星海、忆音），累计 10 个 DEFAULT_ENABLED、3 个 NOT_IMPLEMENTED。所有未实现目标均有具体阻塞证据，无空壳 Provider、无历史脚本复用、无凭据复用。
