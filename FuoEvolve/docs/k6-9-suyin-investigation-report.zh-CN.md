# K6.9 · 溯音调查报告与替代实现

## 1. 历史来源核查

- 目标：溯音（`suyin`），保留在 13 目标矩阵中。
- 历史候选状态：`STATIC_BLOCKED`（K6.3 离线完整审计）。
- 历史脚本特征：混淆脚本，内嵌第三方 API Key（审计报告中已脱敏）；无脚本级授权证据；无官方公开 API 文档或可申请的开发者接口。
- 本阶段未读取、复制、恢复、提交或使用历史脚本中的任何 Key / Token / Cookie；未执行、未反混淆历史脚本。

## 2. 替代来源选择

调查过的方向：

- 溯音历史域名/接口：无可核验官方公开 API，无法通过合法凭据注入完成接入；
- Internet Archive 其他馆藏：`chinesepop` 已被忆音使用、`78rpm` 已被星海使用、`opensource_audio` 用于 V6 合法下载；
- 最终选择 **Internet Archive `audio_music` 馆藏中明确 Public Domain Mark / CC0 的音频** 作为独立替代来源。

独立性说明：

| 维度 | 溯音替代 | 忆音（chinesepop） | 星海（78rpm） | V6（opensource_audio） |
|---|---|---|---|---|
| 馆藏/检索范围 | `collection:audio_music` | `subject:Mandopop/Cantopop/C-pop` | `collection:78rpm` | `collection:opensource_audio` |
| 许可范围 | 仅 PDM / CC0 | CC 许可 + 权利链核实 | 78rpm + 许可 | 仅 PDM / CC0 |
| 功能 | 播放 | 播放 | 播放 | 播放 + 逐曲合法下载 |
| Provider ID | `suyin-audiomusic` | `yiyin-chinesepop` | `xinghai-historical` | `music-downloader-v6-legal` |

四者馆藏、检索式、来源标签与下载策略不同，不是把同一曲库换 Provider ID。

## 3. 实现

- `SuyinAudioMusicCatalogApi`（`OpenCollectionCatalogApi.kt`）：
  - 搜索式：`collection:audio_music AND mediatype:audio AND licenseurl:* AND (licenseurl:*publicdomain* OR licenseurl:*zero*) AND format:MP3 AND (title/creator/subject 命中查询词)`；
  - 元数据解析：collection 必须包含 `audio_music`；仅接受 `CC0` / `Public Domain Mark`；含 `copyright status unknown` / `all rights reserved` 直接排除；过滤 `._` 与 derivative 文件；
  - 音频地址使用官方永久下载地址并逐跳校验；
  - 请求头带显式 `User-Agent: FeelUOwn-K6.9-SuyinAudioMusic/1.0`；超时 14 秒；429/5xx 等分类为 `Upstream`，网络异常分类为 `Network`。
- `SuyinAudioMusicProvider`（`K69NewProviders.kt`）：
  - ID `suyin-audiomusic`，名称“溯音替代 · Internet Archive audio_music 开放馆藏”；
  - 标签：`target:suyin`、`coverage:open-music-collection`、`source-identity:internet-archive-audio-music:$id`；
  - `resolve()` 播放前重取元数据（最多 2 次，250ms 间隔），并执行 URL 重定向校验；
  - 许可：`playLicense = playable`，`downloadLicense = false`，`downloadPermissionStatus = UNKNOWN`，`evaluateDownloadPermission()` 拒绝下载。
- 生产注册：`ProviderComposition` 加入 `SuyinAudioMusicProviderFactory`；默认配置 v6 加入 `suyin-audiomusic`。

## 4. 验证

### 4.1 自动化

`K69NewProvidersTest`：

- `suyin provider searches real collection model without download permission`：搜索、标签、许可、下载拒绝、`resolve()` 返回官方永久地址；
- `non public domain items never enter download catalog`：CC BY 条目不会进入 `audio_music` 结果。

`K69CommunityProviderRegistrationTest`：生产注册、默认 v6、工厂互异、矩阵与证据边界。

### 4.2 真实网络（opt-in，本机代理）

原始输出（`build/k6-9-acceptance/TEST-...K69NewProvidersRealApiTest.xml`）：

```text
[REAL][suyin-audiomusic][PROXY] id=104YouAreThePoltergeist::104.mp3 lic=Public Domain Mark 1.0
[REAL][suyin-audiomusic][PROXY] audio HTTP=206 type=audio/mpeg bytes=16
[REAL][suyin-audiomusic[PROXY]] ffmpeg decoded 10s ok
```

- 网络路径：本机代理 `127.0.0.1:7897`，`remote=127.0.0.1`，**不是直连或中国大陆网络**；
- 链路：真实搜索 → 元数据重取 → Range 206 → 本机 ffmpeg 解码 10 秒；
- 不是 Android 播放器、真机或模拟器验收。

## 5. 限制与边界

1. `audio_music` 是 Internet Archive 的开放音乐馆藏，不等于主流中文流行曲库；本阶段未在该馆藏中验证到中文流行歌曲覆盖。
2. 只接受 Public Domain Mark / CC0，覆盖范围小于全部开放许可；这是为降低授权链风险的保守选择。
3. 未做 App 下载功能验收（本 Provider 不开放下载）。
4. 未执行中国大陆网络或设备测试。

## 6. 结论

溯音目标已通过独立替代来源 `suyin-audiomusic` 完成：独立 ID、API、Factory、生产注册、默认启用、自动化测试与真实搜索/解析/Range/解码证据齐全。历史溯音脚本仍为 `STATIC_BLOCKED`，未因替代实现而放行。
