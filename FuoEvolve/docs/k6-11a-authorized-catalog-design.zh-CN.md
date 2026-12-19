# K6.11-A 任务 D：独立高音质授权曲库方案设计

## 1. 设计原则

本方案不依赖 B 站视频流、社区非官方接口、Cookie、会员凭据或短期签名播放地址。

曲库的唯一可信来源是：

1. 作者/权利人直接提供的原始音频文件；或
2. 作者/权利人明确授权给本项目的稳定 CDN 地址；或
3. 未来官方开放平台新增且本项目获得授权的音乐播放接口。

所有权限必须分开表达：

- `permissionToStream`
- `permissionToCache`
- `permissionToDownload`

任一权限未取得即为 `false`，不得从播放许可推导缓存或下载许可。

## 2. 曲目数据模型

| 字段 | 类型 | 必填 | 说明 |
|---|---|---|---|
| `trackId` | string | 是 | 本项目内稳定唯一 ID，不使用 BV 号 |
| `title` | string | 是 | 曲目名 |
| `artist` | string | 是 | 艺人或创作者署名 |
| `album` | string | 否 | 专辑/EP/单曲集 |
| `cover` | string | 否 | 封面 URL，需可长期访问 |
| `duration` | number | 是 | 秒，来自实际音频文件 |
| `source` | string | 是 | 授权来源类型：`AUTHOR_FILE` / `AUTHOR_CDN` / `OFFICIAL_API` |
| `originalAudioUrl` | string | 条件必填 | 作者授权的稳定地址；短期签名 URL 不得入库 |
| `codec` | string | 是 | ffprobe `codec_name`，如 `flac`/`wav`/`alac`/`aac` |
| `sampleRate` | number | 是 | Hz，来自实际音频文件 |
| `bitDepth` | number\|null | 是 | 位深；有损编码可为 null，不得伪造 |
| `bitrate` | number | 是 | bit/s，来自实际音频文件 |
| `fileSize` | number | 是 | 字节，来自实际音频文件 |
| `license` | string | 是 | 授权标识；UNKNOWN 不得入库 |
| `rightsHolder` | string | 是 | 词曲/录音/表演等权利主体，可多主体 |
| `attribution` | string | 条件必填 | 署名文案；要求署名时必须提供 |
| `permissionToStream` | boolean | 是 | 是否授权 App 内播放 |
| `permissionToCache` | boolean | 是 | 是否授权缓存 |
| `permissionToDownload` | boolean | 是 | 是否授权下载 |
| `verifiedAt` | ISO-8601 | 是 | 最近一次权利与音频核验时间 |

建议补充审计字段：

| 字段 | 说明 |
|---|---|
| `sourcePageUrl` | 发现页面，仅用于溯源，不作为音源 |
| `authorizationDocumentId` | 书面授权/邮件/合同本地审计 ID |
| `licenseEvidenceUrl` | 授权证据链接或内部路径 |
| `licenseScope` | 平台、地域、期限、用途 |
| `attributionRequired` | 是否必须署名 |
| `nonCommercialOnly` | 是否仅限非商业 |
| `noDerivatives` | 是否禁止改编 |
| `sha256` | 原始文件哈希 |
| `transcodeChain` | 转码链；有损转码历史必须记录 |
| `reencoded` | 是否重新编码 |
| `qualityTier` | `LOSSLESS` / `HI_RES` / `LOSSY` |
| `masterProvenance` | 母带来源证据，区分“作者直供”与“重采样/转码” |
| `status` | `CANDIDATE` / `CONTACTED` / `RIGHTS_VERIFIED` / `AUDIO_VERIFIED` / `ACTIVE` / `REJECTED` |

## 3. 状态机

```text
CANDIDATE
  -> CONTACTED
  -> RIGHTS_VERIFIED
  -> AUDIO_VERIFIED
  -> ACTIVE
```

任意阶段失败进入 `REJECTED`，并记录原因：

- 权利人无法核实；
- 授权范围不足；
- 仅授权翻唱/二次创作，不授权 App 播放；
- 仅提供短期播放地址；
- 音频数据不符合声明；
- 存在有损转码历史却声明无损/Hi-Res；
- 要求会员、登录、付费或绕过访问控制。

## 4. 音质判定

### 4.1 有损

出现以下任一情况即为 `LOSSY`：

- `codec` 为 `aac`、`mp3`、`opus`、`vorbis` 等有损编码；
- 原始来源为 B 站 DASH `30216/30232/30280`；
- 有损文件重封装为 `.flac` 扩展名；
- 转码链中存在有损步骤。

### 4.2 无损

`LOSSLESS` 至少满足：

- ffprobe 实测 `codec_name` 为 `flac`/`wav`/`alac`/`aiff` 等无损编码；
- 未发现历史有损转码；
- 文件哈希与作者提供文件一致；
- 位深、采样率、时长、码率来自文件本身，不来自标题或页面文案。

### 4.3 Hi-Res

`HI_RES` 在 `LOSSLESS` 基础上还需满足：

- `sampleRate >= 96000` 或 `bitDepth >= 24`；
- 有 `masterProvenance` 证明是作者直供母带或明确标注的 Hi-Res 母带；
- 不是 44.1/48 kHz 16bit 上重采样得到的 96 kHz/24bit 文件；
- 不是 AAC/MP3 转 FLAC。

仅有 FLAC 扩展名、仅有权属声明、仅有“Hi-Res”标题，均不得判为 Hi-Res。

## 5. 权限判定

```text
UNKNOWN / 未联系 / 拒绝 / 范围不明 -> 全部 false
仅授权播放 -> permissionToStream=true，其余 false
仅授权缓存 -> permissionToCache=true，其余 false
明确授权下载 -> 三项均按证据分别设置
NC/ND 限制 -> 保留限制字段，不改变“是否授权”的事实判断
```

严格规则：

- `permissionToStream=true` 不得推导 `permissionToCache=true`。
- `permissionToCache=true` 不得推导 `permissionToDownload=true`。
- B 站视频页面可访问不代表授权。
- 评论区下载链接不代表 App 分发授权。
- “开放授权翻唱”不代表 App 播放/缓存/下载授权。
- “未取得原始音源”不得写入 `ACTIVE` 曲库。

## 6. 入库流水线

1. **发现**：记录候选账号、作品、视频链接、发布时间、账号 mid。
2. **联系**：保存联系记录与授权意向，不臆测授权。
3. **权利核验**：确认词曲、录音、表演、声库/形象等权利主体。
4. **授权核验**：书面确认播放/缓存/下载、平台、地域、期限、署名、是否商用、是否改编。
5. **文件接收**：优先接收原始 FLAC/WAV；记录 SHA-256。
6. **音频实测**：ffprobe 读取编码、采样率、位深、码率、时长、文件大小。
7. **转码审计**：发现 AAC/MP3 历史即降为 `LOSSY`。
8. **试入库**：`status=AUDIO_VERIFIED`，默认不启用。
9. **端到端播放**：Android/Desktop 播放通过后再考虑 `ACTIVE`。
10. **持续复核**：到期、撤权、文件失效、权利争议时立即下线。

## 7. Provider 接入约束

- 新 Provider 必须使用 `trackId` 作为稳定标识。
- 播放地址必须是作者授权的稳定地址或本地缓存文件。
- 不得从 B 站 `playurl` 动态取流作为生产音源。
- 不得携带用户 Cookie/Token。
- 不得因 403/地址过期自动重试到未审查重定向。
- 下载入口必须调用统一 `evaluateDownloadPermission()` 等价逻辑。
- 未授权曲目不得进入默认搜索与默认启用集合。

## 8. 当前状态

截至 K6.11-A：

- 24 位/组候选均已发现并核验平台账号。
- 书面授权：0。
- 原始音源：0。
- Hi-Res 母带：0。
- `ACTIVE` 曲目：0。

因此，本方案是可执行的目录设计，不是已完成曲库。
