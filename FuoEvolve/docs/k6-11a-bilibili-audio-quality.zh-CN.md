# K6.11-A 任务 A：B 站 Hi-Res 音频能力验证报告

## 1. 结论

在本次可公开观察、未使用 Cookie/会员凭据、未绕过权限的样本中：

- 匿名请求 `view` 与 `playurl` 可以取得普通 DASH 独立音频流。
- 实际观察到的音频档位只有 `30216`、`30232`、`30280`，编码均为 AAC（`mp4a.40.2`）。
- 未取得 `30250`、`30251` 或 `dash.flac.audio` 的完整音频文件。
- `flac.display=true` 不能作为无损证据；多个视频出现该标志但 `flac.audio=[]`。
- 本机 ffmpeg 可以解码下载得到的 AAC 音轨，也可以在带 `User-Agent` 与 `Referer` 的情况下流式解码；无 `Referer` 时返回 403。
- 这**不是** Android/iOS/Desktop App 播放器验收，也不是中国大陆直连验收。
- 因未取得完整无损文件，**不能声称完成 FLAC/Hi-Res 无损验证**。

## 2. 样本与方法

主样本：

| 字段 | 值 |
|---|---|
| BV 号 | `BV1f9yZz4EKP` |
| 标题 | `4KHDR_DolbyVision_Hi_Res_Test 杜比视界无损音质测试场 作品号4DD23-D2.61124 From 8K满血` |
| UP 主 | `8K满血` |
| aid / cid | `117671299386031` / `44028006237` |
| 证据 | `docs/evidence/k6-11a/view-BV1f9yZz4EKP.json`、`playurl-BV1f9yZz4EKP.json` |

辅助样本：

- `BV1oTCjYsEmt`：`flac.display=true`，但 `flac.audio=[]`；多组 `fnval`（16/272/528/1040/2064/4048）均未取得 FLAC 音轨。
- `BV1huaG6qE8y`：标题含“Hi-Res无损”，但 `playurl` 只返回 `durl`，无 `dash.audio`/`dash.flac`，说明标题不能作为音质证据。
- 24 位原创音乐候选视频：`C01`–`C24` 的 `playurl` 均只返回 `30216/30232/30280` AAC。

所有网络请求均通过本机代理完成，不是中国大陆家庭网络直连。未使用用户 Cookie、Token、SESSDATA 或会员凭据。

## 3. 实测档位

`BV1f9yZz4EKP` 的 `dash.audio`：

| 档位 | 声明 codecs | 声明 bandwidth | 实际编码 | 采样率 | 声道 | 实际码率 | 时长 | 文件大小 |
|---|---:|---:|---|---:|---:|---:|---:|---:|
| `30216` | `mp4a.40.2` | 66,521 | AAC | 48 kHz | 2 | 65,426 bit/s | 8.256 s | 68,714 B |
| `30232` | `mp4a.40.2` | 122,424 | AAC | 48 kHz | 2 | 132,051 bit/s | 8.256 s | 126,406 B |
| `30280` | `mp4a.40.2` | 201,891 | AAC | 48 kHz | 2 | 223,446 bit/s | 8.256 s | 208,416 B |

`format.bit_rate` 分别为 66,583、122,486、201,953 bit/s。原始证据见：

- `audio30216.m4s` / `audio30216.ffprobe.json`
- `audio30232.m4s` / `audio30232.ffprobe.json`
- `audio30280.m4s` / `audio30280.ffprobe.json`

`bits_per_sample` 为 `0`，ffprobe 未报告位深；不能推导为 24bit。

## 4. FLAC / Dolby / 30250 / 30251

对全部已保存 `playurl` 证据汇总：

- 观察到的音频 ID 仅：`30216`、`30232`、`30280`。
- 非空 `dash.flac.audio` 文件数：**0**。
- `dash.dolby.audio` 为空。
- 未取得 `30250` 或 `30251` 完整音频文件。

汇总证据：`docs/evidence/k6-11a/audio-quality-summary.json`。

因此：

- 不能把 `flac.display=true` 计为无损。
- 不能把标题中的“Hi-Res/无损”计为无损。
- 不能把 AAC 重封装为 `.flac` 计为无损。
- 不能把 48 kHz/24bit 重采样文件计为母带。

## 5. 地址过期、权限变化与错误处理

- DASH URL 带 `deadline` 参数，属于短期有效的播放地址，不是稳定音源 URL。
- 直接 Range 请求返回 `HTTP/1.1 206 Partial Content`，`Content-Type: video/mp4`，`Content-Range: bytes 0-15/208416`；证据：`audio30280-range.headers`。
- 无 `Referer` 的 ffmpeg 流式请求返回 `403 Forbidden`；证据：`audio30280-ffmpeg-stream.log`。
- 加入 `User-Agent: Mozilla/5.0` 与 `Referer: https://www.bilibili.com` 后，ffmpeg 退出码为 0；证据：`audio30280-ffmpeg-stream-referer.log`、`audio30280-ffmpeg-recheck.log`、`audio30280-ffmpeg-recheck.exit`。
- 无效/不可访问 BV 样本返回 `code=-400`；证据：`view-deleted.json`。该结果仅说明可识别失败，未证明具体删除原因。

生产接入若存在，也必须把 403、地址过期、权限变化视为失败并终止，不能用缓存的旧地址继续请求。

## 6. 播放验收边界

已完成：

- 本机下载完整 AAC 音轨并用 ffprobe 验证。
- 本机 ffmpeg 解码 AAC 音轨。
- 本机 ffmpeg 带合法请求头流式解码。

未完成：

- Android App 播放器验收。
- iOS App 播放器验收。
- Desktop App 内嵌播放器验收。
- 中国大陆家庭 Wi-Fi / 移动数据验收。
- 大会员音质、杜比或 FLAC 权限验证。

## 7. 判定

**高音质音轨证据：部分成立（普通 AAC DASH 成立，FLAC/Hi-Res 不成立）。**

不能据此建立“B 站高音质无损音源”生产 Provider。若未来要进入授权曲库，应由作者提供原始 FLAC/WAV 文件或明确授权的 CDN 地址，并以实际音频数据重新验证。
