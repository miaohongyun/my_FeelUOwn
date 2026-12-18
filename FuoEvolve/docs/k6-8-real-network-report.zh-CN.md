# K6.8 · 真实网络验收报告

## 1. 方法与分层

- 脚本：`scripts/k6-8-acceptance.sh desktop-proxy|desktop-direct`，报告目录 `build/k6-8-acceptance/`。
- Kotlin opt-in：`FUOE_REAL_VERIFY=1 FUOE_REAL_PROXY=127.0.0.1:7897 ./gradlew :provider:community:desktopTest --tests '*K68ChineseSourcesRealApiTest*'`（2 用例通过）。
- 证据分层：只记录直连/代理、`remote IP`、HTTP 状态、Content-Type、Range 响应字节数、ffmpeg 解码时长、失败原因。**本机 ffmpeg 解码不等于 Android App/真机/模拟器播放；本机代理不等于中国大陆网络。**

## 2. 代理验收（`desktop-proxy`，PASS=2 FAIL=0）

报告：`build/k6-8-acceptance/20261218-155307-desktop-proxy.txt`。

| 目标 | 搜索 | 详情重取 | 音频 Range | Content-Type | 字节 | 解码 | 许可 |
|---|---|---|---|---|---|---|---|
| `yiyin-chinesepop` | `YuZhongping-YuSheng-2026`（带 CC 许可 1 条） | 余生-正式版.mp3 | **206** | `audio/mpeg` | 16 | ffmpeg 10s ✓ | CC BY 4.0 |
| `xinghai-historical` | 78rpm 中文条目（带许可 9 条） | 张锐《光明行（一）》（`.flac`/`.wav`） | **206** | `audio/flac`（Kotlin 测试另得 `audio/x-wav`） | 16 | ffmpeg 10s ✓ | CC BY-NC-ND 4.0 |

- 代理：`http://127.0.0.1:7897`，所有 `remote=127.0.0.1`。
- Kotlin opt-in 原始输出（XML system-out）补充：
  - `[REAL][yiyin-chinesepop][PROXY] search hits=1 first=YuZhongping-YuSheng-2026`
  - `[REAL][yiyin-chinesepop][PROXY] resolve file=余生-正式版.mp3 lic=BY`
  - `[REAL][yiyin-chinesepop][PROXY] audio HTTP=206 type=audio/mpeg bytes=16`
  - `[REAL][xinghai-historical][PROXY] search hits=9 first=SoliloquyOfAConvalescent`
  - `[REAL][xinghai-historical][PROXY] resolve file=53196-2 张锐-光明行（一）.wav lic=BY-NC-ND`
  - `[REAL][xinghai-historical][PROXY] audio HTTP=206 type=audio/x-wav bytes=16`
- 说明：《余生》是创作者本人署名、CC BY 4.0 的中文流行；78rpm 条目为历史录音。两者许可字段逐条保留，下载均 UNKNOWN 拒绝。

## 3. 直连验收（`desktop-direct`，PASS=0 FAIL=2）

报告：`build/k6-8-acceptance/20261218-155346-desktop-direct.txt`。

| 目标 | 结果 | 失败原因 |
|---|---|---|
| `yiyin-chinesepop` | FAIL | `curl: (28) Failed to connect to archive.org:443 after 21168 ms: Could not connect` |
| `xinghai-historical` | FAIL | `curl: (28) Failed to connect to archive.org:443 after 21084 ms: Could not connect` |

`--noproxy '*'` 强制直连，HTTP=0，无 remote/Content-Type/Range/解码证据。**本机直连 archive.org 不可用**，所有真实证据均为代理。

## 4. 失败原因分类与边界

- 直连失败归类为网络不可达（连接超时），不是上游 429 或接口异常。
- 上游限流/接口异常在代码中分别归类：`CommunityFailure.Upstream` → `ProviderFailureKind.UpstreamContractChanged`；DNS/超时 → `Network`；无结果不伪造曲目。
- 代理环境的 `remote=127.0.0.1` 明确表示本机代理出口，**不是**中国大陆直连证据。
- 所有来源均通过官方公开接口访问，未绕过会员、付费、登录、DRM 或访问控制。

## 5. 未验收事项（用户强制延期）

- 未执行：Android 模拟器/真机播放、adb 安装、设备侧抓包、Wi-Fi/移动数据切换、后台播放。
- 未执行：中国大陆家庭网络验收。
- ffmpeg 10 秒是本机命令行解码，不能写成 App 播放器持续播放验收。
- 这些统一推迟到 13 目标全部完成、默认配置完成、自动化验收全部通过后的最终专项。
