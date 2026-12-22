# K6.18 最终验收报告

## 1. 阶段性质与基线

K6.18《Android 真机、中国大陆网络与真实播放验收》要求使用真实 Android 手机、真实网络与真实音频输出，回答一个唯一问题：**普通中国用户安装 FuoEvolve 后，能否在自己的手机和网络环境中找到想听的中文歌曲，并持续稳定地听到完整歌曲？**

- 工作分支：`work/android-community-discovery`
- 基线 HEAD：`8959b67b135a8f79d6b8959bdafebe1e6c5f0f15`
- master 基线：`fc05530c09966dedacb413168a1dc6fda0d3afe1`（`git ls-remote` 复核未变动；未合并、未推送 master）
- 本阶段未修改任何产品代码、测试代码或构建脚本；新增内容为 K6.18 报告、验收证据与清单
- 本阶段不新增 Provider、不新增音源、不放宽下载许可、不绕过会员/付费/登录/DRM/卡密、不伪造授权/网络/设备证据

**执行环境事实：本机没有连接任何真实 Android 手机（`adb devices -l` 为空），没有中国大陆家庭 Wi-Fi/移动数据环境，没有 ≥30 首合法本地测试音频、50 条中文查询集、≥20 条合法可播放曲目、可合法下载曲目，也没有与测试签名一致的 K6.17 基线包。真机与真实听音相关任务因此 BLOCKED/NOT_RUN，整体产品不能宣布 GO。**

## 2. 任务完成情况（A–J）

| 任务 | 内容 | 状态 | 依据 |
| --- | --- | --- | --- |
| A | 真机测试环境准备（≥2 台真机、测试网络、测试签名） | **BLOCKED**（仅测试签名准备完成） | 真机 0 台；测试网络无；仓库外测试 keystore 与签名 Release APK 完成；模拟器补充冒烟 |
| B | Release 签名包安装、首次启动、权限说明、覆盖升级 | **BLOCKED**（仅构建与模拟器冒烟完成） | `apksigner verify` = Verifies；模拟器安装/冷启动 5.097s/首屏正常/无崩溃；真机与 K6.17 覆盖升级未执行 |
| C | 本地音乐真实验收与权限专项 | **BLOCKED** | 无真机；测试音频 0/30；权限专项 0 执行；K6.17 9 项 SQLite 逻辑测试通过 |
| D | ≥50 条中文查询与 ≥20 条真实播放（中国大陆直连） | **BLOCKED** | 无真机与大陆网络；查询 0/50、曲目 0/20、真实听音 0；主机探测仅记录 |
| E | 30 分钟持续播放、后台/锁屏/通知栏/耳机/音频焦点/网络切换 | **BLOCKED** | 无真机与真实音频输出；全部 NOT_RUN |
| F | 下载完整落盘与离线播放 | **BLOCKED** | 无真机与可下载合法曲目；下载许可 UNKNOWN 默认拒绝自动化 PASS |
| G | 网络安全与局域网曲库 | **PARTIAL** | 静态审计 PASS（TLS/域名/SSRF/日志脱敏）；真机与受控服务器用例 BLOCKED/NOT_RUN；全局明文 HTTP 仍为已知问题 |
| H | 用户体验与异常恢复 | **BLOCKED** | 真机交互未执行；静态错误映射/脱敏审计通过 |
| I | 自动化回归与缺陷修复 | **PASS（自动化层面）** | `allTests`、`:androidApp:testDebugUnitTest`、`ciArchitectureCheck`、`ciAndroidTest`、`assembleDebug` BUILD SUCCESSFUL；608 套件 3,651 用例 0 失败/错误/跳过；Lint 0 error / 42 warning；签名 Release 构建通过；无新代码缺陷 |
| J | 报告与证据 | **PASS** | 10 份 `docs/k6-18-*.zh-CN.md` + `docs/evidence/k6-18/`（含 `manifest.json`、`not-run-cases.csv`、`automated-regression-summary.txt`） |

## 3. 最终状态表（严格分开判断）

| 项目 | 状态 | 说明 |
| --- | --- | --- |
| Android 工程与自动化测试 | **GO** | 3,651 testcase 0 失败/错误/跳过；Lint 0 error / 42 warning；Debug 构建通过；测试签名 Release 构建通过；`ciArchitectureCheck`/`ciAndroidTest` 通过。仅代表工程与自动化层面 |
| Release 安装升级 | **BLOCKED** | 签名 Release 包仅完成模拟器补充冒烟；真机安装、首次启动权限说明、K6.17→K6.18 覆盖升级均未执行（无真机、无同签名基线包） |
| 本地音乐 | **BLOCKED** | 无真机、测试音频 0/30；真机扫描/格式/中文元数据/权限专项/真实听音全部 NOT_RUN |
| 真实在线播放 | **BLOCKED** | 无真机、无中国大陆网络、无合法曲目清单（0/20）；未验证真实出声，不能宣布 GO |
| 后台持续播放 | **BLOCKED** | 30 分钟前台/后台/锁屏/通知栏/耳机/音频焦点/系统回收/网络切换全部 NOT_RUN |
| 下载与离线 | **BLOCKED** | 无真机与可合法下载曲目；落盘/SHA-256/MIME/解码/离线播放/重启播放全部 NOT_RUN；下载许可门禁未放宽（自动化 PASS） |
| 中国大陆网络 | **BLOCKED** | 无中国大陆家庭 Wi-Fi/移动数据环境；本机主机探测与代理环境不作为验收；真机直连/切换/弱网全部 NOT_RUN |
| 中文现代流行曲库 | **NO-GO** | 现代中文流行真实可播放仍为 0；墨澜 `NOT_IMPLEMENTED`；主流商业曲库缺合法开放授权来源（按整体曲库口径为 PARTIAL，但按本阶段「想听的中文歌曲」标准为 NO-GO） |
| **整体产品** | **NO-GO** | 真机/大陆网络/真实听音验收全部未完成，且现代中文流行曲库真实可播放为 0；**不能宣布产品 GO，也不能宣布可正式分发** |

## 4. 核心问题回答

> **用户拿到手机，安装 FuoEvolve，连接中国大陆家庭 Wi-Fi 或手机网络，搜索一首自己熟悉的中文歌曲，是否真的能听到声音？锁屏后是否继续播放？网络变化后是否还能正常使用？下载的歌曲是否真的可以离线播放？**

**回答：未验证，不能回答「是」。**

原因有两层，彼此独立：

1. **验收未执行（BLOCKED）**：本机无真机、无中国大陆手机网络、无真实音频输出、无测试素材；安装/首次启动/搜索/真实听音/锁屏后台 30 分钟/网络切换/下载离线播放均未在真机执行。模拟器仅完成安装与首屏冒烟，不能替代听音与真机网络。
2. **曲库事实（NO-GO）**：即使真机与网络验收通过，现代中文流行曲库真实可播放仍为 0，墨澜 `NOT_IMPLEMENTED`；普通用户想听的主流中文歌曲缺少合法开放授权来源。仅凭这一点，当前产品也不能满足「更容易找到想听的中文歌曲」的最终标准。

因此：**K6.18 不能宣布产品 GO；真实结果优先于工程报告，真实听音优先于播放器状态，真实中国大陆网络优先于代理环境。** 本轮工程自动化通过只能说明「代码与构建没有回归」，不能说明「用户能听到歌」。

## 5. 任务 H：用户体验与异常恢复（BLOCKED）

| 用例 | 状态 | 说明 |
| --- | --- | --- |
| H1-01 搜索无结果/超时/网络不可用 | **BLOCKED** | 无真机与大陆网络 |
| H1-02 播放失败/音源不可用提示，不自动切换已关闭来源 | **BLOCKED** | 无真机；逻辑层由 K6.15/K6.16 测试覆盖 |
| H1-03 权限拒绝/下载失败/存储不足提示 | **BLOCKED** | 无真机 |
| H1-04 本地文件被删除/格式不支持提示 | **BLOCKED** | 无真机 |
| H1-05 后台受限/凭据过期/关闭全部音源提示 | **BLOCKED** | 无真机 |
| H1-06 不显示技术堆栈和敏感 URL、不无限加载、不伪装成功、不清空用户数据 | **BLOCKED**（静态 PASS） | 用户可见错误映射与 `SensitiveUrlLog` 静态审计通过；真机交互未验证 |

## 6. 验证分层

| 层级 | 结论 | 说明 |
| --- | --- | --- |
| 自动化测试 | **PASS** | 608 套件 3,651 用例（allTests 590/3,534 + Android 18/117），0 失败/错误/跳过；自 K6.17 无源码改动，262 个测试任务 Gradle 判定 UP-TO-DATE，`:androidApp:testDebugUnitTest` 本轮重新执行通过 |
| Android Lint | **PASS** | `:androidApp:lintDebug` BUILD SUCCESSFUL，0 error / 42 warning |
| Android 构建 | **PASS** | Debug APK 37,600,421 bytes（SHA-256 `cf373f93…`）；测试签名 Release APK 10,440,610 bytes（SHA-256 `43b89904…`，`apksigner verify` = Verifies，debuggable=false） |
| 静态检查 | **PASS** | `ciArchitectureCheck ciAndroidTest` BUILD SUCCESSFUL |
| 模拟器补充冒烟 | **PASS（补充，不计入验收）** | API 37 x86_64：安装成功、冷启动 5.097s、首屏「选择音乐来源」正常、无崩溃 |
| 真机安装/升级/本地/播放/后台/下载 | **NOT_RUN / BLOCKED** | 无真机、无测试素材、无真实音频输出 |
| 中国大陆网络 | **NOT_RUN / BLOCKED** | 无中国大陆手机网络环境 |
| 真实听音 | **NOT_RUN / BLOCKED** | 未执行，任何状态/解码/HTTP 结果均未替代 |

## 7. 本轮可确认与不可确认

**可确认**：

- 测试签名 Release 包可构建、`apksigner verify` 通过、`debuggable=false`、R8 关键类保留；
- 该包在 API 37 x86_64 模拟器可安装、冷启动 5.097s、首屏正常渲染且无崩溃；
- 自动化回归 3,651 用例全部通过，Lint 0 error / 42 warning，静态检查与 Debug 构建通过；
- 网络安全配置未关闭 TLS 校验、未信任用户 CA、未新增放宽域名；SSRF 策略与日志脱敏保持；全局明文 HTTP 仍为已知问题；
- 下载许可 `UNKNOWN` 默认拒绝未放宽；
- master 未变动，仓库未提交任何 keystore、密码或 `local.properties`。

**不可确认（不得写成通过）**：

- 任何真机安装、首次启动权限说明、K6.17→K6.18 覆盖升级与数据保留；
- 本地音乐扫描、格式识别、中文元数据、权限撤销/恢复与本地真实听音；
- 50 条中文查询的搜索结果与相关性；
- 20 条合法曲目真实出声 ≥60 秒、暂停恢复、切歌；
- 前台/后台/锁屏 30 分钟持续播放、通知栏媒体控件、蓝牙/有线耳机、音频焦点、系统回收、强制停止、Wi-Fi↔移动数据切换、短时断网恢复；
- 下载完整落盘、SHA-256/MIME/解码、离线播放、重启后播放、删除任务保留文件、存储不足恢复；
- 真机 HTTPS/局域网 HTTP/无效证书/过期证书/重定向/私有 IP/DNS 异常/超时/断网重连；
- 真机上的用户体验与异常提示；
- 中国大陆家庭 Wi-Fi/移动数据下的真实可用性。

## 8. 解除阻塞所需条件

1. 连接至少两台真实 Android 手机（Android 13+ 与 Android 10–12 或不同厂商），记录厂商/机型/Android/API/ABI/存储/省电策略；
2. 提供中国大陆家庭 Wi-Fi 与手机移动数据网络（关闭 VPN/代理），以及切换/弱网/多运营商条件；
3. 提供 ≥30 首合法本地测试音频（覆盖 MP3/AAC/M4A/FLAC/WAV、中文元数据、同名不同文件）；
4. 提供 ≥50 条中文查询测试集与 ≥20 条合法可播放曲目清单；
5. 提供明确允许下载的合法测试曲目与校验值；
6. 提供与测试签名一致的 K6.17 基线包（或允许用同一测试 keystore 重签）；
7. 提供正式发布签名 keystore（正式分发前必需，非本轮测试签名）。

## 9. 交付物清单

- 报告（10 份）：`docs/k6-18-device-matrix.zh-CN.md`、`k6-18-release-install-upgrade.zh-CN.md`、`k6-18-local-library.zh-CN.md`、`k6-18-china-network.zh-CN.md`、`k6-18-real-playback.zh-CN.md`、`k6-18-background-audio.zh-CN.md`、`k6-18-download-offline.zh-CN.md`、`k6-18-network-security.zh-CN.md`、`k6-18-issues.zh-CN.md`、`k6-18-final-acceptance.zh-CN.md`。
- 证据：`docs/evidence/k6-18/`
  - 设备与网络：`device-probe.txt`、`network-environment.txt`、`blockers.md`
  - 构建与签名：`release-signed-build.log`、`signed-apk-info.txt`
  - 模拟器冒烟：`emulator-smoke.txt`、`emulator-boot.log`、`emulator-launch.png`、`emulator-launch-ui.xml`
  - 自动化回归：`automated-regression.log`、`automated-regression-summary.txt`、`android-lint.log`、`android-lint-report.txt`
  - 用例清单：`not-run-cases.csv`（全部用例状态、原因）
  - 清单：`manifest.json`（SHA-256）
- 脚本：`scripts/k6-18-write-manifest.py`（生成 SHA-256 清单；测试 JVM init 脚本沿用 `scripts/k6-16-test-jvm.init.gradle.kts`）。
- 仓库外本地测试签名（未提交）：`~/.fuo-signing/`（keystore、属性文件、签名 APK 副本）；**未提交任何 keystore、密码或 `local.properties`**。

## 10. 后续

- **K6.18 真机执行**：在具备真机、中国大陆网络与测试素材的环境按 `not-run-cases.csv` 补跑全部 BLOCKED/NOT_RUN 用例，并逐项回填 PASS/FAIL 与听音证据；
- **K6.19《中文音乐曲库最后专项》**：解决现代中文流行曲库真实可播放为 0 与墨澜 `NOT_IMPLEMENTED` 的问题（需合法授权来源或自有 API Key，不得用音效库、重复曲库或历史 BLOCKED 脚本充数）；
- 正式发布前仍需：正式发布签名 keystore、真机 Release 回归、中国大陆网络验收、曲库达标。
