# K6.5 真实网络验证报告

> 阶段：K6.5 / E、F
> 工作分支：`work/android-community-discovery`
> 日期：2026-12-17
> 性质：分层记录真实网络证据。**HTTP 200/206 不等于真实播放**，本机成功不等于中国大陆家庭宽带/移动网络成功。

## 1. 验证分层定义

| 级别 | 含义 | 本阶段是否取得 |
|---|---|---|
| `MOCK_TESTS` | MockEngine 单元测试，不发真实网络请求 | 是（4 个 Provider） |
| `REAL_SEARCH` | 真实调用公开搜索接口并解析出曲目 | 是（4 个来源） |
| `REAL_URL_RESOLVE` | 按 id 重新取详情并生成新的音频地址 | 是（4 个来源） |
| `REAL_AUDIO_RESPONSE` | 对音频地址发 Range 0-15 请求，得到 206、音频 Content-Type 与 16 字节 | 是（4 个来源） |
| `REAL_DECODE` | 本机 ffmpeg 实际解码 2 秒成功 | 是（4 个来源） |
| `DEVICE_PLAYBACK` | App 播放器 / Android 真机持续播放与网络切换恢复 | **否**（无设备，仅准备脚本与清单） |

## 2. 验证环境与边界

- 主机：Windows，Git Bash，JDK 17，ffmpeg 8.1（`/d/ffmpeg-8.1-full_build/bin/ffmpeg`）；
- 真实验证测试：`FUOE_REAL_VERIFY=1` 启用，`java.net.Proxy.NO_PROXY` 直连；
- 验收脚本：`bash scripts/k6-5-acceptance.sh desktop`，curl 不传代理参数；
- **重要边界**：两次验证中 HTTP 响应的 `remote=127.0.0.1`，说明即使不显式设置代理，当前主机出口仍被本机代理 / TUN 接管。因此这些结果只能证明“当前主机网络环境可用”，**不能写成中国大陆家庭宽带或移动数据直连成功**；
- 未执行任何社区脚本；所有验证只访问各公开 API 与音频地址。

## 3. 四来源真实结果汇总

| 来源（Provider） | 搜索 | 详情重取 | 音频 Range | 本机 ffmpeg 解码 |
|---|---|---|---|---|
| Audius（`changqing-independent`） | HTTP 200，36,072 B | HTTP 200，7,352 B，id 一致 | HTTP 206，`audio/mpeg`，16 B | 2 秒成功 |
| ccMixter（`stellarwave-independent`） | HTTP 200，17,799 B | HTTP 200，2,348 B，id 一致 | HTTP 206，`audio/mpeg`，16 B（需 Referer） | 2 秒成功 |
| open.audio（`yuanli-independent`） | HTTP 200，49,909 B | HTTP 200，2,908 B，id 一致 | HTTP 206，`audio/ogg`，16 B | 2 秒成功 |
| Apple iTunes（`nianxin-preview`，仅试听） | HTTP 200，8,219 B | HTTP 200，1,943 B，id 一致 | HTTP 206，`audio/x-m4p`，16 B | 2 秒成功 |

## 4. opt-in 真实验证测试输出

运行方式：

```bash
FUOE_REAL_VERIFY=1 ./gradlew \
  :provider:changqing:desktopTest --tests "*ChangqingIndependentProviderRealApiTest*" \
  :provider:community:desktopTest --tests "*CommunityProvidersRealApiTest*" \
  --rerun-tasks --no-daemon
```

记录的测试输出（4 个用例全部通过）：

```text
[REAL][changqing] search id=937qObw name=Open Wide artist=... source=audius
[REAL][changqing] resolve id=937qObw host=api.audius.co
[REAL][changqing] audio HTTP=206 type=audio/mpeg bytes=bytes=16
[REAL][changqing] ffmpeg decoded 2s ok

[REAL][stellarwave] search id=25389 name=Reverie (small theme) license=http://creativecommons.org/licenses/by/3.0/
[REAL][stellarwave] resolve id=25389 host=ccmixter.org
[REAL][stellarwave] audio HTTP=206 type=audio/mpeg bytes=bytes=16
[REAL][stellarwave] ffmpeg decoded 2s ok

[REAL][yuanli] search id=522802 name=Fantasy Orchestral Theme & Emotional piano loop license=cc0-1.0
[REAL][yuanli] resolve id=522802 host=open.audio
[REAL][yuanli] audio HTTP=206 type=audio/ogg bytes=bytes=16
[REAL][yuanli] ffmpeg decoded 2s ok

[REAL][nianxin] search id=1441633011 name=祝我生日快樂 (無與倫比演唱會對唱版) artist=Landy Wen & Jay Chou previewOnly=true
[REAL][nianxin] resolve id=1441633011 host=audio-ssl.itunes.apple.com
[REAL][nianxin] audio HTTP=206 type=audio/x-m4p bytes=bytes=16
[REAL][nianxin] ffmpeg decoded 2s ok
```

测试源码位置：

- `provider/changqing/src/desktopTest/.../ChangqingIndependentProviderRealApiTest.kt`
- `provider/community/src/desktopTest/.../CommunityProvidersRealApiTest.kt`

要点：

- 每个用例的搜索解析、详情解析都调用**生产解析函数**（`parseSearch` / `parseTrack` / `parseLookup`），不是测试专用解析；
- 音频 Range 断言：状态码必须 206、Content-Type 必须包含 `audio/`、返回必须恰好 16 字节；
- ffmpeg 解码失败会抛断言错误；ffmpeg 不存在才打印 SKIP，不伪造成功；
- 未设置 `FUOE_REAL_VERIFY=1` 时测试直接返回并打印 SKIP，默认 Gradle 全量跑不会访问外网。

## 5. 验收脚本输出（2026-12-17 11:40:46）

运行方式：

```bash
bash scripts/k6-5-acceptance.sh desktop
# 报告：build/k6-5-acceptance/20261217-114046-desktop.txt
```

实际输出：

```text
K6.5 桌面直连验收 时间=20261217-114046 主机=unknown
说明：以下为当前主机直连结果；代理/当前主机成功不等于中国大陆家庭宽带或移动网络成功。

== 1/4 Audius（changqing-independent）==
[PASS] audius 搜索: HTTP=200 type=application/json bytes=36072 remote=127.0.0.1 dns=0.000058s total=1.446615s
audius track id=937qObw
[PASS] audius 详情重取: HTTP=200 type=application/json bytes=7352 remote=127.0.0.1
[PASS] audius 音频 Range: HTTP=206 type=audio/mpeg bytes=16 remote=127.0.0.1
[PASS] audius ffmpeg 解码 2s 成功（仅本机解码，不等于 App/真机播放）

== 2/4 ccMixter（stellarwave-independent）==
[PASS] ccmixter 搜索: HTTP=200 type=text/plain bytes=17799 remote=127.0.0.1 dns=0.000059s total=1.705784s
ccmixter upload_id=25389
[PASS] ccmixter 详情重取: HTTP=200 type=text/plain bytes=2348 remote=127.0.0.1
ccmixter audio host=ccmixter.org
[PASS] ccmixter 音频 Range: HTTP=206 type=audio/mpeg bytes=16 remote=127.0.0.1
[PASS] ccmixter ffmpeg 解码 2s 成功（仅本机解码，不等于 App/真机播放）

== 3/4 open.audio（yuanli-independent）==
[PASS] open.audio 搜索: HTTP=200 type=application/json bytes=49909 remote=127.0.0.1 dns=0.000059s total=2.273231s
open.audio track id=522802
[PASS] open.audio 详情重取: HTTP=200 type=application/json bytes=2908 remote=127.0.0.1
open.audio listen host=open.audio
[PASS] open.audio 音频 Range: HTTP=206 type=audio/ogg bytes=16 remote=127.0.0.1
[PASS] open.audio ffmpeg 解码 2s 成功（仅本机解码，不等于 App/真机播放）

== 4/4 Apple iTunes 30 秒试听（nianxin-preview，仅试听）==
[PASS] itunes 搜索: HTTP=200 type=text/javascript; charset=utf-8 bytes=8219 remote=127.0.0.1 dns=0.000064s total=0.132204s
itunes trackId=1441633011 previewOnly=true
[PASS] itunes 详情重取: HTTP=200 type=text/javascript; charset=utf-8 bytes=1943 remote=127.0.0.1
itunes preview host=audio-ssl.itunes.apple.com
[PASS] itunes 音频 Range: HTTP=206 type=audio/x-m4p bytes=16 remote=127.0.0.1
[PASS] itunes ffmpeg 解码 2s 成功（仅本机解码，不等于 App/真机播放）

== 汇总 ==
PASS=16 FAIL=0 SKIP=0 PENDING=0
报告文件：/e/mypro/.wb_d_ws/FuoEvolve/build/k6-5-acceptance/20261217-114046-desktop.txt
EXIT=0
```

说明：`build/k6-5-acceptance/` 为构建产物目录，不入库；脚本每次运行生成带时间戳的新报告。

## 6. 各来源接口细节与坑

### 6.1 Audius（长青替代）

- 搜索：`GET https://api.audius.co/v1/tracks/search?query=...&app_name=feeluown&limit=5`
- 详情：`GET https://api.audius.co/v1/tracks/{id}?app_name=feeluown`
- 流：`GET https://api.audius.co/v1/tracks/{id}/stream?app_name=feeluown` → 302/307 到带时效签名的 CDN；
- 只保留 `is_streamable && is_available`；
- 许可字段多为 null，统一保守 `UNKNOWN`，不开放下载。

### 6.2 ccMixter（星澜替代）

- 搜索：`GET https://ccmixter.org/api/query?f=json&search=piano&limit=5&sort=rank`
- 详情：`GET https://ccmixter.org/api/query?f=json&ids=25389`
- 音频：取 `files[]` 中 `file_nicname == "mp3"` 且 HTTPS 的 `download_url`；
- **必须带 `Referer: https://ccmixter.org/`**，否则源站 403；生产 Provider 的 `resolve()` 已返回该 header；
- 中文关键词实测返回空，当前以英文检索为主。

### 6.3 open.audio（元力菌替代）

- 搜索：`GET https://open.audio/api/v2/tracks/?q=piano&page_size=10`
  - **`search=` 参数无效**（会返回全站 212,130 条），必须用 `q=`；
- 详情：`GET https://open.audio/api/v2/tracks/{id}/`
- 流：使用曲目级 `listen_url`（`/api/v2/listen/{uuid}/` → 302 到对象存储）；
  - upload 级 `?upload=...` 地址实测 500，不使用；
- 过滤 `content_category == "music"` 且 `is_playable == true`。

### 6.4 Apple iTunes（念心部分替代）

- 搜索：`GET https://itunes.apple.com/search?term=...&media=music&entity=song&limit=5`
  - 不传 `country` 参数，默认地区可搜中文；实测 `country=cn` 返回 0；
- 详情：`GET https://itunes.apple.com/lookup?id=...&entity=song`
- 音频：`previewUrl` 为 30 秒官方试听（`audio/x-m4p`）；
- 仅试听，Provider 身份与许可均明确标注 `PREVIEW-ONLY` / `preview-only` / `coverage:preview-30s`，不默认启用。

## 7. 探测过但当前不可达 / 不可用的候选

K6.5 探测阶段（本机环境）结果如下，均未实现为 Provider：

| 候选 | 结果 |
|---|---|
| `archive.org` | 直连超时 |
| `api.openverse.org` / `api.openverse.engineering` | 直连超时 |
| `commons.wikimedia.org` / `upload.wikimedia.org` | 直连超时 |
| `api.deezer.com` | 直连超时 |
| `soundcloud.com` | 直连超时 |
| `bandcamp.com` | 直连超时 |
| `www.loc.gov` | 403（Cloudflare） |
| `api.musopen.org` | 404 |
| `freesound.org` | 401 |
| Free Music Archive | `files.freemusicarchive.org` 根路径 403；但曲目页内嵌 `data-track-info` JSON 含 `fileUrl` / `playbackUrl`，音频 Range 实测 206；`/api/get/...` 404。**可行但本阶段未实现** |

> 以上“不可达”只代表本次探测环境与时间点的结果，不代表永久不可用；FMA 的页内 JSON 方案需要额外解析与稳定性验证，留待后续阶段。

## 8. 本报告**不能**证明的事

1. 不能证明 App 播放器能持续解码播放：只做了 HTTP 与 ffmpeg 解码；
2. 不能证明 Android 模拟器或真机可播放；
3. 不能证明中国大陆家庭 Wi-Fi 或移动数据可直连这些来源（当前 `remote=127.0.0.1` 已表明本机存在代理/TUN 接管）；
4. 不能证明 DNS 污染、HTTPS 证书、运营商拦截、Range 长连接、长时间播放、网络切换恢复等场景正常；
5. 不能证明跨源回退在真实网络故障下有效：`CrossProviderPlaybackFailover` 目前只有 Mock 测试；
6. 不能证明念心替代能播放完整曲目：只有 30 秒试听。

设备验收准备见 `docs/k6-5-device-acceptance-prep.zh-CN.md`。

## 9. 提交记录

- 代码与主体文档提交：`294835b08f022d1c1ca4dea66238c55f77456a42`
- SHA 回填提交：本提交（推送后远端 `work/android-community-discovery` HEAD 与本提交一致）
