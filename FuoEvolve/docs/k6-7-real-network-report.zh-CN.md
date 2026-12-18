# K6.7 真实网络验收报告

日期：2026-12-18
分支：`work/android-community-discovery`
验证环境：Windows 本机，JDK `D:\Soft\Java\jdk-17.0.5`，`curl`、`ffmpeg` 可用；本机存在代理/TUN（`127.0.0.1:7897`）。

> **边界声明**：本报告全部为桌面端真实公开接口取证。`ffmpeg` 10 秒解码只是本机解码，**不是** App 播放器、Android 模拟器、真机或中国大陆 Wi-Fi/移动数据验收。本阶段明确禁止 adb、安装 APK、模拟器/真机播放与设备抓包，未执行上述任何操作。

## 1. 证据分层

| 层级 | 是否具备 | 说明 |
|---|---|---|
| `MOCK_TESTS` | 是 | 1,860 个自动化用例全部通过（详见测试与构建报告） |
| `REAL_SEARCH` | 是（4 源 + 1 诊断） | 脚本与生产解析器 opt-in 测试均实际请求公开接口 |
| `REAL_URL_RESOLVE` | 是（4 源） | 播放前重取得到新音频地址/条目元数据 |
| `REAL_AUDIO_RESPONSE` | 是（4 源） | `Range: bytes=0-15` 返回 HTTP 206、16 字节 |
| `REAL_DECODE` | 是（4 源） | `ffmpeg -t 10` 本机解码成功 |
| `ANDROID_PLAYER` | **否** | 本阶段禁止设备播放测试，未执行 |
| `MAINLAND_NETWORK` | **否** | 未做中国大陆网络验收；本机直连不等于大陆直连 |

## 2. 验证方式与命令

### 2.1 验收脚本

`scripts/k6-7-acceptance.sh` 支持两种模式：

- `bash scripts/k6-7-acceptance.sh desktop-direct`：强制 `curl --noproxy '*'`，`ffmpeg` 清除代理环境变量并设 `NO_PROXY=*`，用于确认本机直连是否可用；
- `bash scripts/k6-7-acceptance.sh desktop-proxy`：使用本机代理 `http://127.0.0.1:7897`（可用 `FUOE_PROXY` 覆盖），报告中的 `remote` 为 `127.0.0.1`，不冒充直连。

检查项：
- Internet Archive：生产等价查询（`mediatype:audio AND licenseurl:*` + 中文音乐语境 10 词 + `古筝` 扩展词 + `NOT identifier:jamendo-*`）→ `/metadata/{id}` 顶层 `dir`/`d1` → Range 206 → ffmpeg；
- Wikimedia Commons：`Category:Chinese traditional music` `imageinfo` → `audio/*` 地址 → Range 206 → ffmpeg；
- Openverse：匿名检索 `中文音乐`（`license=cc0,pdm,by,by-sa`），空结果明确记为 FAIL（未通过验收）；
- Incompetech：`pieces.json` → 中国民族器乐命中 → `mp3-royaltyfree/{filename}` → Range 206（允许 `application/octet-stream`）→ ffmpeg；
- Open Music Archive：POST 表单 `keyword=blues&searchterm=SongTitle` → 逐条许可/音频 → Range 206 → ffmpeg。

报告保存于 `build/k6-7-acceptance/`（构建产物，未入库）。

### 2.2 生产 Kotlin 解析器 opt-in 真实测试

命令：

```bash
JAVA_HOME="D:/Soft/Java/jdk-17.0.5" FUOE_REAL_VERIFY=1 \
  ./gradlew :provider:community:desktopTest --tests '*K67CommunityProvidersRealApiTest*' --no-daemon
```

测试类：`provider/community/src/desktopTest/kotlin/org/feeluown/mobile/provider/community/K67CommunityProvidersRealApiTest.kt`
- Incompetech、Open Music Archive 使用 `Proxy.NO_PROXY` 直连；
- Internet Archive、Wikimedia Commons 经本机代理（`FUOE_REAL_PROXY`，默认 `127.0.0.1:7897`）；
- 输出标签明确区分 `[DIRECT]` / `[PROXY]`；
- 5 个用例全部通过，0 失败。

## 3. 本机直连结果（`desktop-direct`）

报告：`build/k6-7-acceptance/20261218-110817-desktop-direct.txt`
结果：**PASS=4 FAIL=3 SKIP=0**

| 来源 | 结果 | 证据 |
|---|---|---|
| Internet Archive | **FAIL** | `HTTP=0 remote=`，`curl: (28) Failed to connect to archive.org:443 after 21065 ms: Could not connect to server` |
| Wikimedia Commons | **FAIL** | `HTTP=0 remote=`，`curl: (35) Recv failure: Connection was reset` |
| Openverse | **FAIL** | `HTTP=0 remote=`，`curl: (28) Failed to connect to api.openverse.org:443 after 21099 ms: Could not connect to server` |
| Incompetech | **PASS** | `pieces=1443 chinese_hits=7 pick=Shenyang instruments=Erhu, Pipa, Yangqin, Percussion remote=51.81.48.52`；音频 `Range 206 application/octet-stream remote=51.81.48.52 ffmpeg=10s` |
| Open Music Archive | **PASS** | `entries=20 pick=Pinetop's Blues license=Public Domain remote=178.18.126.184`；音频 `Range 206 audio/mpeg remote=178.18.126.184 ffmpeg=10s` |

结论：本机直连只能证明 Incompetech 与 Open Music Archive 可达；Internet Archive、Wikimedia Commons、Openverse 在本机直连失败。

## 4. 本机代理结果（`desktop-proxy`）

### 4.1 第一次（20261218-110947）

报告：`build/k6-7-acceptance/20261218-110947-desktop-proxy.txt`
结果：**PASS=9 FAIL=1 SKIP=0**

| 来源 | 结果 | 证据 |
|---|---|---|
| Internet Archive | PASS | 搜索 `identifier=SugarPlum title=sugar plum license=http://creativecommons.org/licenses/by-nc-nd/4.0/ remote=127.0.0.1`；重取 `file=sugar plum.mp3 host=ia601800.us.archive.org remote=127.0.0.1`；音频 `Range 206 audio/mpeg remote=127.0.0.1 ffmpeg=10s` |
| Wikimedia Commons | PASS | 搜索 `title=File:Shanghainese popular song, possibly Part Three of Five, 127-127a (scy 2921-2922).mp3 license=Public domain remote=127.0.0.1`；音频 `Range 206 audio/mpeg remote=127.0.0.1 ffmpeg=10s` |
| Openverse | **FAIL** | `解析失败`（HTTP 200 空结果，脚本当时尚未打印 `result_count`） |
| Incompetech | PASS | `pieces=1443 chinese_hits=7 pick=Shenyang ... remote=127.0.0.1`；`Range 206 application/octet-stream remote=127.0.0.1 ffmpeg=10s` |
| Open Music Archive | PASS | `entries=20 pick=Pinetop's Blues license=Public Domain remote=127.0.0.1`；`Range 206 audio/mpeg remote=127.0.0.1 ffmpeg=10s` |

### 4.2 第二次复跑（20261218-112636）

报告：`build/k6-7-acceptance/20261218-112636-desktop-proxy.txt`
结果：**PASS=8 FAIL=2 SKIP=0**

| 来源 | 结果 | 证据 |
|---|---|---|
| Internet Archive | PASS | 搜索 `identifier=it-is-a-very-good-idea-to-leave-a-sinking-ship title=it is a very good idea to leave a sinking ship license=https://creativecommons.org/licenses/by-nc-nd/4.0/ remote=127.0.0.1`；重取 `file=It is a very good idea to leave a sinking ship.mp3 host=ia600709.us.archive.org remote=127.0.0.1`；音频 `Range 206 audio/mpeg remote=127.0.0.1 ffmpeg=10s` |
| Wikimedia Commons | **部分 FAIL** | 搜索 PASS（同一 `File:Shanghainese popular song...mp3`，`Public domain`）；音频 `Range HTTP=429 remote=127.0.0.1 type=text/html; charset=utf-8 bytes=3643`（上游临时限流） |
| Openverse | **FAIL** | `HTTP=200 result_count=0（匿名检索空结果，未通过验收） remote=127.0.0.1` |
| Incompetech | PASS | `pieces=1443 chinese_hits=7 pick=Shenyang ... remote=127.0.0.1`；`Range 206 application/octet-stream remote=127.0.0.1 ffmpeg=10s` |
| Open Music Archive | PASS | `entries=20 pick=Pinetop's Blues license=Public Domain remote=127.0.0.1`；`Range 206 audio/mpeg remote=127.0.0.1 ffmpeg=10s` |

结论：
- Internet Archive 与 Wikimedia Commons 仅在代理模式下取得真实搜索结果与音频响应（`remote=127.0.0.1`）；
- Wikimedia Commons 音频节点存在上游临时 429 限流，第二次复跑未通过，不写成稳定可用；
- Openverse 匿名检索返回空结果，且此前遇到 429 限流，未通过验收，只注册不默认启用。

## 5. 生产 Kotlin 解析器 opt-in 输出摘要

测试命令见 2.2；5 个用例全部通过（0 失败）。按测试打印字段整理如下（不逐字复刻控制台）：

| 用例 | 网络路径 | 结果摘要 |
|---|---|---|
| `realIncompetechSearchResolveAudioAndDecodeDirect` | 直连 | `pieces=1443 chinese_hits=7 pick=Shenyang instruments=Erhu, Pipa, Yangqin, Percussion`；重取目录匹配同一 `filename`；Range HTTP 206、`application/octet-stream`、16 字节；ffmpeg 解码 10 秒成功 |
| `realOpenMusicArchiveSearchResolveAudioAndDecodeDirect` | 直连 | `entries=20 pick=Pine Top Smith - Pinetop's Blues license=Public Domain`；按曲名重取匹配同一 `audioPath`；Range HTTP 206、`audio/mpeg`、16 字节；ffmpeg 解码 10 秒成功 |
| `realInternetArchiveSearchResolveAudioAndDecodeViaProxy` | 本机代理 | 生产查询命中 `SugarPlum`（`license=by-nc-nd-4.0`）；重取 `sugar plum.mp3`，host `ia601800.us.archive.org`；Range HTTP 206、`audio/mpeg`、16 字节；ffmpeg 解码 10 秒成功 |
| `realWikimediaSearchResolveAudioAndDecodeViaProxy` | 本机代理 | `pageid=94087451`、`Public domain`；按 `pageid` 重取匹配同一文件；Range HTTP 206、`audio/mpeg`、16 字节；ffmpeg 解码 10 秒成功 |
| `realOpenverseAnonymousSearchReportsEmptyOrThrottledWithoutFakeTracks` | 本机代理 | 搜索 HTTP 200，解析曲目 0 条；空结果不伪造曲目，不判通过 |

Openverse 探针原始响应（`build/k6-7-acceptance/_openverse_probe.json`）：

```json
{"result_count":0,"page_count":0,"page_size":10,"page":1,"results":[]}
```

## 6. 真实缺陷与修复记录

1. **Wikimedia Commons HTTP 403（默认 User-Agent）**
   - 现象：使用 Java 默认 User-Agent 请求 `commons.wikimedia.org` 搜索接口与 `upload.wikimedia.org` 音频 Range 均返回 HTTP 403。
   - 修复：生产代码 `WikimediaCommonsCatalogApi` 新增 `USER_AGENT = "FeelUOwn-K6.7-Commons-Catalog/1.0"`，搜索、按 `pageid` 重取均显式携带；音频 `PlaybackPayload.headers` 携带 `User-Agent`；Internet Archive 同步使用 `FeelUOwn-K6.7-Chinese-Catalog/1.0`。
   - 回归：`K67PlaybackStabilityTest.searchAndResolveRequestsCarryExplicitUserAgent`；真实 opt-in 测试的 Range 请求也带对应 UA。
2. **Openverse 空结果/429**
   - 现象：匿名检索 `中文音乐` 经代理返回 HTTP 200 `result_count=0`，此前亦遇到 HTTP 429。
   - 处理：不伪造曲目、不默认启用；`fish-music-openverse` 仅注册，验收脚本明确报 `HTTP=200 result_count=0（匿名检索空结果，未通过验收）`。
3. **Internet Archive 元数据字段位置**
   - 现象：真实 `/metadata/{id}` 响应把 `dir`、`d1`/`d2` 放在顶层，不在 `metadata` 对象内。
   - 修复：`parseMetadata` 只从顶层读取，缺失返回空、不猜地址；脚本同步按顶层解析；Mock 夹具已同步。
4. **Wikimedia Commons 音频临时 429**
   - 现象：第二次代理复跑音频 Range 返回 `HTTP=429 type=text/html`。
   - 处理：如实记录为上游临时限流，不伪造通过；保留第一次成功与 opt-in 测试成功证据，同时标注稳定性不足。

## 7. 未验收事项（明确证据不足）

1. **Android 播放器 / 模拟器 / 真机**：本阶段明确禁止，未执行 adb、未安装 APK、未做设备播放、未做设备抓包、未做 Wi-Fi/移动数据切换。
2. **中国大陆网络**：未做大陆 Wi-Fi/移动数据直连验收；本机直连成功仅代表当前网络环境。
3. **Internet Archive / Wikimedia Commons 直连**：本机直连失败，只有代理证据（`remote=127.0.0.1`），不得写成直连或大陆可用。
4. **持续播放与切网恢复**：未做长时间播放、切网恢复与缓存行为验收。
5. **Incompetech Content-Type**：音频响应为 `application/octet-stream` 而非 `audio/mpeg`；脚本与测试按“允许 octet-stream 的音频文件”处理并解码成功，但需在最终设备验收时确认 App 播放器对该 Content-Type 的处理。
6. **Openverse**：未通过验收，只注册不默认启用。
