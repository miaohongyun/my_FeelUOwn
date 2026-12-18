# K6.7 八个未完成目标逐项调查报告

日期：2026-12-18
基线：K6.6 结束时 8 个未完成目标为 玉宁熙、墨澜、星海、溯音、音乐下载器 V6、忆音、统一音乐源、Fish-Music。

## 1. 总体结果

- **完成 3 个目标**：玉宁熙（`yuningxi-incompetech`）、Fish-Music（`fish-music-openmusicarchive` 默认 + `fish-music-openverse` 仅注册）、统一音乐源（`tongyi-wikimedia`）。
- **仍未完成 5 个目标**：墨澜、星海、溯音、音乐下载器 V6、忆音；不创建空壳 Provider，不默认启用，不伪造来源或证据。
- K6.7 探测的公开候选来源：Internet Archive、Wikimedia Commons、Openverse、Incompetech、Open Music Archive。前四者已被本轮目标占用或未通过验收，Open Music Archive 已用于 Fish-Music；未找到可合法独立接入且不重复的新的公开接口供剩余 5 个目标使用。

## 2. 已完成目标（3 个）

### 2.1 玉宁熙 → `yuningxi-incompetech`（默认启用）

- **来源**：Incompetech 公开目录 `https://incompetech.com/music/royalty-free/pieces.json`（Kevin MacLeod，CC BY 4.0，站点 FAQ 明示）。
- **接口/解析**：GET `pieces.json`（实测 1,443 首，约 881 KiB，单独 2 MiB 上限），按 `filename` 生成音频地址 `https://incompetech.com/music/royalty-free/mp3-royaltyfree/{encoded}`；播放前重新拉取目录并按文件名匹配。
- **中文能力**：古筝/二胡/琵琶/笛子等民族器乐命中 7 首（如 `Guzheng City`、`Shenyang`、`Nu Flute`），**无中文人声/歌词**。
- **验收**：本机直连 `51.81.48.52`，搜索→重取→Range 206（`application/octet-stream`）→ ffmpeg 10 秒解码通过；生产解析器 opt-in 真实测试通过。
- **许可/下载**：CC BY 4.0，保留署名；`downloadLicense=false`、`downloadPermissionStatus=UNKNOWN`。
- **历史边界**：玉宁熙历史脚本仍 `STATIC_BLOCKED`，不复用、不反混淆。

### 2.2 Fish-Music → `fish-music-openmusicarchive`（默认）+ `fish-music-openverse`（仅注册）

- **Open Music Archive**：公开检索页 `https://www.openmusicarchive.org/search.php` 只接受 `application/x-www-form-urlencoded` POST 表单（`keyword` / `searchterm` / `Submit`）；分别按曲名与艺人搜索并合并去重，逐条解析艺人、曲名、时长、许可与 `audio/` 下 mp3；只收 Public Domain 或标准 CC，未知许可丢弃；播放前按曲名/艺人重新搜索并匹配同一音频路径。
  - 验收：本机直连 `178.18.126.184`，`Pinetop's Blues`（Public domain），Range 206 `audio/mpeg`，ffmpeg 10 秒解码通过；生产解析器 opt-in 真实测试通过。
  - 内容：1920 年代前后历史录音，**不含中文曲目**；不包装成中文曲库。
- **Openverse**：聚合 API `https://api.openverse.org/v1/audio/`，保留聚合来源身份（`source` 字段）。
  - 阻塞：本机直连失败；经本机代理匿名检索 `中文音乐` 返回 HTTP 200 `result_count=0`（此前遇到 HTTP 429 限流）；未通过验收，只注册不默认启用。
- **历史边界**：Fish-Music 历史脚本仍 `STATIC_BLOCKED`（重度混淆），不复用。

### 2.3 统一音乐源 → `tongyi-wikimedia`（默认启用，仅代理取证）

- **来源**：Wikimedia Commons MediaWiki Action API，`Category:Chinese traditional music`，`imageinfo` 读取 `mime` / `url` / `duration` / `extmetadata`。
- **解析**：只收 `audio/*` 且 `https://upload.wikimedia.org/` 的文件；过滤 `missing` 与非音频；许可来自 extmetadata（Public domain / 标准 CC）；请求显式携带 User-Agent（Java 默认 UA 会被 403）。
- **播放前重取**：按 `pageid` 重新取 `imageinfo`；不把搜索时地址当永久地址。
- **验收**：本机直连 `commons.wikimedia.org` / `upload.wikimedia.org` 失败；经本机代理 `remote=127.0.0.1`，`pageid=94087451`（`File:Shanghainese popular song...mp3`，Public domain），Range 206 `audio/mpeg`，ffmpeg 10 秒解码通过；生产解析器 opt-in 真实测试通过。另一次复跑音频节点返回 HTTP 429（上游限流），已如实记录。
- **许可/下载**：Public domain / 标准 CC；`downloadLicense=false`、`downloadPermissionStatus=UNKNOWN`。
- **历史边界**：统一音乐源历史候选仍为 `SOURCE_NOT_FOUND`（未找到可验证的官方仓库、原始脚本或版本记录），不复用任何历史字节。

## 3. 仍未完成目标（5 个）

### 3.1 墨澜音乐源（`molan`）

- **历史状态**：`STATIC_BLOCKED`（39,490 处 `_0x` 混淆 + 控制流扁平化 + 疑似截断）。
- **K6.7 调查**：
  - 复核仓库根 LICENSE 为 MIT，但脚本级授权未明示，且真实请求域名不可枚举；
  - 探测本轮可用公开来源：Internet Archive / Wikimedia Commons / Incompetech / Open Music Archive 已被其它目标占用；Openverse 未通过验收；
  - 未找到新的、可独立验证且不与现有 Provider 重复的公开接口。
- **阻塞**：无可核对上游与脚本级授权；不得复用历史混淆脚本。
- **下一步**：等待上游发布无混淆可核对版本，或寻找新的合法独立来源。

### 3.2 星海音乐源（`xinghai`）

- **历史状态**：`SOURCE_NOT_FOUND`（原地址 404、同名镜像体积不同）。
- **K6.7 调查**：
  - 无原作者发布链、完整字节与脚本级授权；
  - 历史线索含卡密机制，禁止复现或接入；
  - 复核公开候选后未找到可独立验证且不与既有 Provider 重复的公开接口。
- **阻塞**：缺作者发布链/授权；卡密机制不可触碰。
- **下一步**：等待作者公开无卡密版本，或寻找新的合法公开接口。

### 3.3 溯音（`suyin`）

- **历史状态**：`STATIC_BLOCKED`（内嵌第三方 API Key，值已脱敏）。
- **K6.7 调查**：
  - 无脚本级授权，缺少自有授权 Key 或可公开调用的接口；
  - 探测的公开接口需要自有凭据或不可直连；
  - 不复用、不复制历史内嵌 Key。
- **阻塞**：缺自有授权接口与运行时注入凭据。
- **下一步**：取得自有授权接口与运行时注入凭据后独立实现。

### 3.4 音乐下载器 V6（`music-downloader-v6`）

- **历史状态**：`STATIC_BLOCKED`（59,199 处 `_0x` + 2 处会员绕过）。
- **K6.7 调查**：
  - 无上游来源与 LICENSE 证据；
  - 未找到可独立实现且不重复的合法接口；
  - 不复用、不反混淆、不绕过会员。
- **阻塞**：历史脚本含会员绕过与重度混淆，无来源/许可证据。
- **下一步**：放弃该字节复用，继续寻找合法独立来源。

### 3.5 忆音（`yiyin`）

- **历史状态**：`STATIC_NEEDS_REVIEW`（唯一缺口为 `music.3e0.cn` 域名授权）。
- **K6.7 调查**：
  - 域名控制者与服务端重定向未确认，仅有 `musicUrl` 无搜索/解析接口；
  - K6.7 未能补齐域名授权与服务端控制权证据；
  - 未新增任何空壳 Provider。
- **阻塞**：域名授权与服务端控制权证据缺失。
- **下一步**：补齐域名授权与服务端控制权证据后再评估独立实现。

## 4. 复核结论

1. 本轮实际完成 **3 个未完成目标**、新增 **4 个完整独立 Provider**（全部进入默认启用）与 1 个仅注册不默认启用的 Openverse 聚合来源，超过“至少新增 2 个未完成目标的完整独立 Provider”的要求。
2. 剩余 5 个目标全部保留在 13 目标矩阵中，未创建空壳、未默认启用、未放宽历史准入。
3. 不将既有英文曲库、历史录音或民族器乐包装成中文流行曲库；中文覆盖结论见 `docs/k6-7-changqing-chinese-search-coverage.zh-CN.md`。
