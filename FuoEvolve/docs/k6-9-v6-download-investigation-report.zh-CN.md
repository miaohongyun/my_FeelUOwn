# K6.9 · 音乐下载器 V6 调查报告与合法实现

## 1. 历史来源核查

- 目标：音乐下载器 V6（`music-downloader-v6`），保留在 13 目标矩阵中。
- 历史候选状态：`STATIC_BLOCKED`（K6.3 离线完整审计）。
- 历史脚本证据：59,199 处 `_0x` 混淆、2 处会员绕过逻辑；无上游来源与脚本级 LICENSE 证据。
- 本阶段未执行、复制、移植、反混淆历史 V6 脚本字节，也未复用其域名、Key 或下载接口。

## 2. 独立实现路径

目标不是复刻历史 V6 的绕过能力，而是验证“合法下载”产品能力：只对明确允许下载、保存和本 App 使用的开放音频开放下载，并逐曲判断。

选择 **Internet Archive `opensource_audio` 馆藏中明确 Public Domain Mark / CC0 的单曲**：

- 独立馆藏：`collection:opensource_audio`，与溯音 `audio_music`、星海 `78rpm`、忆音 `chinesepop` 不同；
- 只接受 PDM / CC0；CC BY、BY-NC、BY-ND、UNKNOWN 等一律不进入下载曲库；
- 元数据含 `copyright status unknown` / `all rights reserved` 直接排除；
- 音频地址使用官方永久下载地址 + 主机/路径校验 + 逐跳重定向校验。

## 3. 实现

- `OpenSourceAudioDownloadCatalogApi`（`OpenCollectionCatalogApi.kt`）：
  - 搜索式：`collection:opensource_audio AND mediatype:audio AND licenseurl:* AND (licenseurl:*publicdomain* OR licenseurl:*zero*) AND format:MP3 AND (title/creator/subject 命中查询词)`；
  - `allowDownload=true` 时仅对 `CC0 / Public Domain Mark` 写入 `downloadAllowed=true`；
  - `downloadEvidence` 记录“官方永久下载地址 `archive.org/download/{identifier}` + 许可名称 + 许可 URL”；
  - 请求头 `User-Agent: FeelUOwn-K6.9-V6LegalDownload/1.0`；超时 14 秒；错误分类与溯音一致。
- `V6LegalDownloadProvider`（`K69NewProviders.kt`）：
  - ID `music-downloader-v6-legal`，名称“音乐下载器 V6 合法下载 · Internet Archive 公有领域音频”；
  - 标签：`target:music-downloader-v6`、`coverage:legal-download`、`source-identity:internet-archive-opensource-audio:$id`、`rights-status:...`、`download-license:allow|unknown`；
  - `TrackLicense`：
    - `playLicense = playable`；
    - `downloadLicense = downloadAllowed`（仅明确公有领域为 true）；
    - `downloadPermissionStatus = ALLOWED_PERSONAL`（仅明确公有领域）或 `UNKNOWN`；
    - `downloadPermissionEvidence` 保存许可、证据页、原始文件名/来源；
    - `downloadPermissionReason` 对 UNKNOWN 写明“仅明确公有领域单曲允许下载，其余 UNKNOWN 默认拒绝”；
  - 下载决策仍统一走 `evaluateDownloadPermission()`，Provider 不自行绕过；
  - 播放前重取元数据 + URL 逐跳校验，最多 2 次重试。
- 生产注册：`ProviderComposition` 加入 `V6LegalDownloadProviderFactory`；默认配置 v6 加入 `music-downloader-v6-legal`。

## 4. 验证

### 4.1 自动化

`K69NewProvidersTest`：

- `v6 provider allows only explicit public domain downloads`：标签、`download-license:allow`、许可类型 `Public Domain Mark 1.0`、`evaluateDownloadPermission(track).allowed == true`、下载证据含 `publicdomain`；
- `v6 provider rejects unknown download permission`：非本 Provider 前缀无法解析；
- `non public domain items never enter download catalog`：CC BY 条目不进入 `opensource_audio` 下载曲库。

`K69CommunityProviderRegistrationTest`：注册、默认 v6、工厂互异、矩阵。

### 4.2 真实网络（opt-in，本机代理）

原始输出（`build/k6-9-acceptance/TEST-...K69NewProvidersRealApiTest.xml`）：

```text
[REAL][music-downloader-v6-legal][PROXY] id=ElDolorDeLaAmadaPerdidaInstrumentalDanielTriunfo::El dolor de la amada perdida ( Instrumental) - Daniel Triunfo.ogg lic=Public Domain Mark 1.0
[REAL][music-downloader-v6-legal][PROXY] audio HTTP=206 type=application/ogg bytes=16
[REAL][music-downloader-v6-legal[PROXY]] ffmpeg decoded 10s ok
```

- 代理 `127.0.0.1:7897`，不是直连或中国大陆网络；
- 链路：真实搜索 → 元数据重取 → 公有领域判定 → Range 206 → ffmpeg 10 秒解码；
- 未做真实“保存到本地文件”的端到端下载验收，也未做 App 下载 UI/设备验收；本报告只证明音频可取得、许可字段与统一门禁正确。

## 5. 限制与边界

1. 只覆盖 `opensource_audio` 中明确 PDM/CC0 的单曲，不是完整音乐下载器，不提供任何受版权保护曲目的下载。
2. 真实测试样本为器乐/开放音频，不是中文流行歌曲。
3. 下载许可依据仍是上游 `licenseurl` + 馆藏；虽然限定为 Public Domain Mark / CC0，仍不等于对上传者权利链做法律审查。后续可增加人工审计白名单。
4. 未绕过会员、付费、登录、DRM、卡密；未复用历史脚本。

## 6. 结论

V6 目标已通过独立合法路径 `music-downloader-v6-legal` 完成：独立 ID、API、Factory、生产注册、默认启用、统一下载门禁、真实搜索/解析/Range/解码证据齐全。历史 V6 脚本仍 `STATIC_BLOCKED`，未因本实现被放宽。
