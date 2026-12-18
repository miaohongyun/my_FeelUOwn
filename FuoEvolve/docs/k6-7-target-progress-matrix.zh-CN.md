# K6.7 13 目标进展矩阵报告

日期：2026-12-18
工作分支：`work/android-community-discovery`
代码化单一事实来源：`provider/sourceupdate/.../K67TargetProgressMatrix.kt`

## 1. 总结

| 指标 | 数值 |
|---|---:|
| 13 个目标总数 | 13 |
| 已默认启用（DEFAULT_ENABLED）目标 | 8 |
| 已注册未默认（REGISTERED_NOT_DEFAULT）目标 | 0 |
| 未实现（NOT_IMPLEMENTED）目标 | 5 |
| K6.7 新增完整独立 Provider | 4 |
| K6.7 新增默认启用 Provider | 4 |
| K6.7 覆盖的未完成目标 | 3（玉宁熙、Fish-Music、统一音乐源） |
| 当前默认启用 Provider 总数 | **15** |
| 当前默认搜索顺序 Provider 总数 | 17 |
| 13 目标矩阵内已注册社区替代 Provider | 12（含 `nianxin-preview` 与 `fish-music-openverse`） |
| 生产组合 Provider 总数 | 20（含原生、LX、Jamendo、Audiomack 等） |
| 历史候选默认资格 `defaultEligibleIds()` | 空 |
| 历史候选默认可执行 `defaultExecutableIds()` | 空 |

**本轮新增 4 个完整独立 Provider，完成 3 个此前未完成目标：**

1. `changqing-internetarchive`（长青中文增强，Internet Archive，默认启用）
2. `tongyi-wikimedia`（统一音乐源替代，Wikimedia Commons，默认启用，**仅本机代理取证**）
3. `yuningxi-incompetech`（玉宁熙替代，Incompetech，默认启用，本机直连）
4. `fish-music-openmusicarchive`（Fish-Music 替代，Open Music Archive，默认启用，本机直连）

另有 `fish-music-openverse`（Openverse 聚合检索）已注册但**不默认启用**：本机直连失败，经本机代理匿名检索中文关键词返回 `result_count=0`（此前亦遇到 HTTP 429 限流），未通过验收。

## 2. 13 个目标逐项状态

| # | 目标 | 展示名 | 历史准入状态 | K6.7 阶段 | 已注册 Provider | 默认启用 Provider | 真实来源 | 网络证据 | 说明 |
|---:|---|---|---|---|---|---|---|---|---|
| 1 | `changqing` | 长青 | `STATIC_BLOCKED` | `DEFAULT_ENABLED` | `changqing-independent`、`changqing-fma`、`changqing-internetarchive` | 同左 3 个 | Audius API v1、Free Music Archive、Internet Archive | 本机直连（Audius/FMA）+ 本机代理（Internet Archive，remote=127.0.0.1） | 新增 IA 中文/民族音乐条目；排除 `jamendo-*` 镜像；不覆盖历史商业曲库 |
| 2 | `stellarwave` | 星澜 | `STATIC_BLOCKED` | `DEFAULT_ENABLED` | `stellarwave-independent` | `stellarwave-independent` | ccMixter API | 本机直连 | 逐曲 CC 许可；中文关键词几乎为空 |
| 3 | `yuanli-decompiled` | 元力菌 | `SOURCE_NOT_FOUND` | `DEFAULT_ENABLED` | `yuanli-independent` | `yuanli-independent` | open.audio（Funkwhale）API v2 | 本机直连 | 逐曲 CC 字段；中文/古筝/古风为 0 |
| 4 | `nianxin` | 念心 | `SOURCE_NOT_FOUND` | `DEFAULT_ENABLED` | `nianxin-scottbuckley`、`nianxin-preview` | `nianxin-scottbuckley` | Scott Buckley 开放音乐库（完整曲目）、Apple iTunes Search（30 秒试听） | 本机直连 | `nianxin-preview` 仅试听，不默认启用，不冒充完整曲目 |
| 5 | `qdy` | 全豆要 | `STATIC_BLOCKED` | `DEFAULT_ENABLED` | `qdy-opengameart` | `qdy-opengameart` | OpenGameArt 作品页 | 本机直连 | 逐作品 CC 许可；排除预览地址 |
| 6 | `yuningxi` | LX-玉宁熙 | `STATIC_BLOCKED` | `DEFAULT_ENABLED` | `yuningxi-incompetech` | `yuningxi-incompetech` | Incompetech `pieces.json`（CC BY 4.0） | 本机直连（51.81.48.52） | 1443 首目录，含 7 首中国民族器乐；**无中文人声/歌词** |
| 7 | `fish-music` | Fish-Music | `STATIC_BLOCKED` | `DEFAULT_ENABLED` | `fish-music-openmusicarchive`、`fish-music-openverse` | `fish-music-openmusicarchive` | Open Music Archive 公开检索页；Openverse 聚合 API（仅注册） | 本机直连（178.18.126.184） | OMA 逐条 Public Domain/标准 CC，**不含中文曲目**；Openverse 空结果/429 未验收 |
| 8 | `tongyi` | 统一音乐源 | `SOURCE_NOT_FOUND` | `DEFAULT_ENABLED` | `tongyi-wikimedia` | `tongyi-wikimedia` | Wikimedia Commons `Category:Chinese traditional music` | **本机代理（remote=127.0.0.1）** | 中文传统音乐历史录音（Public domain）；本机直连失败，不得写成直连或大陆可用 |
| 9 | `molan` | 墨澜音乐源 | `STATIC_BLOCKED` | `NOT_IMPLEMENTED` | 无 | 无 | 无 | 无 | 历史脚本 39,490 处 `_0x` + 控制流扁平化 + 疑似截断；无可核对上游与脚本级授权 |
| 10 | `xinghai` | 星海音乐源 | `SOURCE_NOT_FOUND` | `NOT_IMPLEMENTED` | 无 | 无 | 无 | 无 | 原地址 404、同名镜像体积不同；历史线索含卡密机制，禁止复现 |
| 11 | `suyin` | 溯音 | `STATIC_BLOCKED` | `NOT_IMPLEMENTED` | 无 | 无 | 无 | 无 | 历史脚本内嵌第三方 API Key（已脱敏），无脚本级授权，缺少自有授权接口 |
| 12 | `music-downloader-v6` | 音乐下载器 V6 | `STATIC_BLOCKED` | `NOT_IMPLEMENTED` | 无 | 无 | 无 | 无 | 历史脚本 59,199 处 `_0x` + 2 处会员绕过；无上游来源与 LICENSE |
| 13 | `yiyin` | 忆音 | `STATIC_NEEDS_REVIEW` | `NOT_IMPLEMENTED` | 无 | 无 | 无 | 无 | 唯一缺口为 `music.3e0.cn` 域名授权；域名控制者与服务端重定向未确认 |

## 3. 验证证据分层

- `MOCK_TESTS`：所有 13 目标记录均具备；
- `REAL_SEARCH` / `REAL_URL_RESOLVE` / `REAL_AUDIO_RESPONSE` / `REAL_DECODE`：8 个 `DEFAULT_ENABLED` 目标具备；
- `ANDROID_PLAYER`：**无任何记录声明**（K6.7 明确禁止真机/模拟器播放测试）；
- `MAINLAND_NETWORK`：**无任何记录声明**（未做中国大陆 Wi-Fi/移动数据验收）。

## 4. 边界与未覆盖事项

1. **历史准入未放宽**：13 个历史候选的准入状态保持为 `STATIC_BLOCKED` 8 个、`STATIC_NEEDS_REVIEW` 1 个（忆音）、`SOURCE_NOT_FOUND` 4 个（元力菌、念心、星海、统一音乐源）；8 个 `DEFAULT_ENABLED` 目标中 5 个历史状态为 `STATIC_BLOCKED`、3 个为 `SOURCE_NOT_FOUND`；`defaultEligibleIds()` 与 `defaultExecutableIds()` 均为空。
2. **不默认启用**：`nianxin-preview`（30 秒试听）、`fish-music-openverse`（未通过验收）不在默认启用集合，也不在默认搜索顺序。
3. **试听边界**：只有 `nianxin-preview` 是试听能力，其余默认源均为完整曲目（按来源公开文件完整性），不把试听片段当完整曲目。
4. **下载边界**：所有 K6.7 新增 Provider 的 `downloadLicense=false`、`downloadPermissionStatus=UNKNOWN`，`canDownloadTrack()` 为 false；不把作品许可等同于 App 下载授权。
5. **证据不足**：
   - Internet Archive 与 Wikimedia Commons 只有本机代理证据（`remote=127.0.0.1`），无直连与中国大陆网络证据；
   - Openverse 匿名检索返回空结果且此前遇到 429，未通过验收；
   - 无 Android 播放器、模拟器、真机与中国大陆网络验收；
   - Incompetech 音频响应 Content-Type 为 `application/octet-stream`（按允许 octet-stream 的音频文件处理），不是 `audio/mpeg`；
   - 中文内容仍缺主流中文流行人声完整曲目，不把器乐/历史录音/翻唱包装成原版中文流行曲库。

## 5. 相关文档

- `docs/k6-7-changqing-chinese-search-coverage.zh-CN.md`
- `docs/k6-7-remaining-targets-investigation.zh-CN.md`
- `docs/k6-7-new-providers.zh-CN.md`
- `docs/k6-7-license-review.zh-CN.md`
- `docs/k6-7-real-network-report.zh-CN.md`
- `docs/k6-7-playback-failover-report.zh-CN.md`
- `docs/k6-7-test-and-build-report.zh-CN.md`
- `docs/k6-7-default-enable-migration.zh-CN.md`
- `docs/k6-7-commit-status.zh-CN.md`
