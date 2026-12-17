# K6.6 Android 播放器验收结果（设备阻塞说明）

## 1. 执行结论

**未执行真机/模拟器播放验收。** 本次环境 `adb devices` 没有任何 `device` 状态条目；验收脚本 `scripts/k6-6-acceptance.sh android` 如实记录失败：

- 报告：`build/k6-6-acceptance/20261217-125054-android.txt`
- 输出：`[FAIL] 未发现已授权的 Android 设备或模拟器（adb devices 无 device 状态条目）`
- 汇总：`PASS=0 FAIL=1 SKIP=0 PENDING=0`，脚本退出码 1
- 阻塞说明已写入报告：本次未执行 Android 播放器验收；不得把桌面 ffmpeg 解码或 Mock 测试写成设备播放成功。

未安装 Debug APK，未取得模拟器/真机截图、播放器进度、日志或抓包证据。**本阶段不声称任何 Android 播放器播放成功。**

## 2. 已具备的自动化与代码证据

| 项目 | 状态 | 证据 |
|---|---|---|
| 新 Provider 单元测试 | 通过 | FMA / Scott Buckley / OpenGameArt 共 20 个 Mock 用例；ccMixter 逐曲 CC 许可矩阵 4 个用例 |
| 生产搜索→播放链路 | Mock 通过 | `K66CommunitySearchToPlaybackFlowTest` 覆盖 3 个新来源、单例失败隔离、未知下载许可门禁、试听/完整身份区分 |
| 生产注册与默认启用 | 通过 | `K66CommunityProviderRegistrationTest`、`K66ProviderDefaultsRepositoryTest` |
| 真实搜索/重取/Range/解码 | 本机通过 | `K66CommunityProvidersRealApiTest`（opt-in）+ `k6-6-acceptance.sh desktop` |
| Android 播放器 header 传递 | 代码链路确认，真机未抓包 | `FuoPlaybackService.createMediaSource()` 使用 `DefaultHttpDataSource.Factory().setDefaultRequestProperties(headers)`；`FuoPlaybackService.kt:568` 传入 `payload.headers`；`AndroidCastStreamServer` / `AndroidDownloadRepository` 也转发 |
| Android 主代码编译 | 通过 | `:shared:compileAndroidMain`、`:androidApp:compileDebugKotlin` |
| Debug APK 安装与播放 | **未执行** | 无设备 |

## 3. 设备侧人工验收清单（脚本原文，未代填结果）

1. Debug APK 全新安装后不导入脚本、不填服务器，检查设置页默认启用 11 个来源（含 `changqing-fma` / `nianxin-scottbuckley` / `qdy-opengameart`）。
2. 分别搜索 piano（长青替代·FMA / 念心替代·Scott Buckley / 全豆要替代·OpenGameArt）与 open wide / 周杰伦，确认结果带真实来源名。
3. 分别播放 Audius、FMA、ccMixter、open.audio、Scott Buckley、OpenGameArt 曲目各持续 60 秒以上，确认进度推进、无中途停止。
4. 执行暂停 / 继续 / 切歌 / 停止，确认状态与界面一致、无假成功。
5. 锁屏与切到后台，确认后台持续播放与通知控制正常。
6. 断开网络再恢复，确认错误提示真实、恢复后可继续播放或明确重试。
7. Wi-Fi 与移动数据之间切换，确认播放恢复或给出真实错误，不静默假成功。
8. 构造首源失败场景，确认自动回退到其它来源且来源名准确。
9. 检查未知下载许可曲目（FMA / Scott Buckley / OpenGameArt 搜索结果）显示待核实/不可下载，不能误判可下载。
10. 分别记录模拟器 / 真机与大陆家庭 Wi-Fi / 大陆移动数据结果；未执行的项必须写未执行。

## 4. 补验条件

- 连接已授权 Android 设备或启动 ARM/x86 模拟器后执行：`PATH=/d/Android/SDK/platform-tools:$PATH bash scripts/k6-6-acceptance.sh android [serial]`（模拟器用 `emulator`）。
- 脚本会记录机型、Android 版本、SDK、ABI、飞行模式、connectivity/wifi 摘要与设备侧 DNS 探测，启动 App 后打印上述 10 项清单；**清单结果必须由人确认后填写**，脚本不会自动写成通过。
- 需要 Debug APK 安装路径与可复现的网络环境标识（模拟器/真机、Wi-Fi/移动数据）。
