# K6.9 · 全量自动化测试与多平台编译报告

## 1. 环境与执行方式

- 仓库：`E:/mypro/.wb_d_ws/FuoEvolve`，分支 `work/android-community-discovery`
- JDK：`D:\Soft\Java\jdk-17.0.5`（当前 shell 的 `JAVA_HOME` 指向不存在的 JDK 8，脚本内强制指定）
- Android SDK：`D:\Android\SDK`
- 验收脚本：`scripts/k6-9-acceptance.sh`
- 关键修正：当前执行环境环境变量过多会让 `gradlew` 内部 `xargs` 报 `environment is too large for exec`，导致 `FUOE_REAL_VERIFY` 传不到测试 JVM，opt-in 测试被静默跳过。脚本统一使用 `env -i` 精简环境并显式传入 `JAVA_HOME`、`ANDROID_HOME`、`FUOE_REAL_VERIFY`、`FUOE_REAL_PROXY`，并在真实测试 XML 出现 `SKIP` 时返回失败。

执行命令：

```bash
bash scripts/k6-9-acceptance.sh
```

结果：`SCRIPT_EXIT=0`，5 个步骤全部 `exit=0`。

## 2. 全量测试（allTests）

| 步骤 | 退出码 | 结果 | 日志 |
|---|---|---|---|
| all-tests | 0 | `BUILD SUCCESSFUL in 2m 19s` | `build/k6-9-acceptance/all-tests.log` |
| android-debug | 0 | `BUILD SUCCESSFUL in 44s` | `build/k6-9-acceptance/android-debug.log` |
| ios-compile | 0 | `BUILD SUCCESSFUL in 25s` | `build/k6-9-acceptance/ios-compile.log` |
| real-api | 0 | `BUILD SUCCESSFUL in 55s` | `build/k6-9-acceptance/real-api.log` |
| real-metrics | 0 | `BUILD SUCCESSFUL in 51s` | `build/k6-9-acceptance/real-metrics.log` |

测试 XML 聚合（`**/build/test-results/**/TEST-*.xml`）：

- XML 文件数：550+
- testcase 总数：**3,179**
- failures：**0**
- errors：**0**
- skipped：**0**
- 按目标：`desktopTest` 1,571、`testAndroidHostTest` 1,573、`testDebugUnitTest` 34、`test` 1。

按模块（testcase 数）：

| 模块 | 用例 | 模块 | 用例 |
|---|---|---|---|
| shared | 1052 | provider/sourceupdate | 525 |
| feature/playback | 320 | provider/musicfree | 288 |
| provider/lxruntime | 260 | provider/community | 113 |
| feature/cast | 98 | provider/ytmusic | 68 |
| provider/qqmusic | 50 | provider/netease | 44 |
| provider/runtime | 42 | androidApp | 34 |
| feature/recognition | 34 | provider/jamendo | 30 |
| core/model | 28 | provider/bilibili | 26 |
| feature/home | 18 | feature/search | 18 |
| feature/onboarding | 16 | provider/modeb | 16 |
| provider/changqing | 13 | feature/providerdetail | 12 |
| persistence/settings | 12 | playback/runtime | 12 |
| feature/download | 10 | feature/providercatalog | 10 |
| playback/api | 8 | feature/providerauth | 6 |
| feature/settings | 6 | provider/api | 4 |
| feature/localmusic | 2 | feature/localplaylist | 2 |
| desktopApp | 1 | persistence/listening | 1 |

## 3. 多平台编译与构建

| 任务 | 结果 |
|---|---|
| `:androidApp:assembleDebug` | 通过，APK `androidApp/build/outputs/apk/debug/androidApp-debug.apk`，**36M**（2026-12-19 10:38 重建） |
| `:shared:compileKotlinIosSimulatorArm64` | 通过 |
| `:shared:compileTestKotlinIosSimulatorArm64` | 通过 |
| `provider/community` iOS klib 与测试源码编译 | 通过（allTests 中 `compileKotlinIosSimulatorArm64` / `compileTestKotlinIosSimulatorArm64` 执行） |

iOS 仅完成 klib 与测试源码编译，**未做 framework link**；Android 未安装 APK、未启动模拟器/真机。

## 4. 本阶段新增/更新测试

| 文件 | 用例 | 覆盖 |
|---|---|---|
| `K69InternetArchiveSecurityAndRightsTest.kt`（新） | 7 | 许可种类解析、商业录音隔离、自发布可播放、URL/主机/路径/重定向安全 |
| `K69NewProvidersTest.kt`（新） | 4 | 溯音/V6 搜索解析、标签、下载门禁、CC BY 不入库 |
| `K69ChineseRealMetricsTest.kt`（新，opt-in） | 1 | 13 条真实查询逐条记录搜索/元数据/相关/可播放/许可 |
| `K69NewProvidersRealApiTest.kt`（新，opt-in） | 2 | 两个新 Provider 真实搜索→解析→Range 206→ffmpeg 10s |
| `K69CommunityProviderRegistrationTest.kt`（新） | 5 | 生产注册、默认 v6、19/21、工厂互异、矩阵、证据边界 |
| `K68ChinesePrecisionAtFiveTest.kt`（更新） | 2（9 条查询） | 新增繁体歌名、拼音歌手名；翻唱阈值 0→0.5；空结果失败 |
| `K68ChinesePopAndHistoricalApiTest.kt`（更新） | 既有 | 适配许可/权利链字段与安全 URL |
| `K68ChineseSourcesRealApiTest.kt`（更新，opt-in） | 2 | 版权隔离输出、星海历史录音真实链路 |
| `ProviderDefaultsMigrationTest.kt` 等迁移/注册测试（更新） | 既有 + 扩展 | v6 分段迁移、19/21、用户意图保护 |

## 5. 真实网络 opt-in 结果（本机代理）

代理：`127.0.0.1:7897`，`remote=127.0.0.1`；**不是直连或中国大陆网络**。

| 测试 | 结果 | 关键输出 |
|---|---|---|
| `K68ChineseSourcesRealApiTest` | 2/2 通过 | 星海《光明行》Range 206 `audio/x-wav` + ffmpeg 10s；忆音《余生》4 首 `RIGHTS_UNVERIFIED` 可播放 0 |
| `K69NewProvidersRealApiTest` | 2/2 通过 | 溯音 `104.mp3` PDM 1.0、Range 206 `audio/mpeg` + ffmpeg 10s；V6 `...ogg` PDM 1.0、Range 206 `application/ogg` + ffmpeg 10s |
| `K69ChineseRealMetricsTest` | 1/1 通过 | 13 条查询：7 条搜索命中，4 条有元数据，**可播放 0** |

证据 XML 已保存到 `build/k6-9-acceptance/`：

- `TEST-org.feeluown.mobile.provider.community.K68ChineseSourcesRealApiTest.xml`
- `TEST-org.feeluown.mobile.provider.community.K69NewProvidersRealApiTest.xml`
- `TEST-org.feeluown.mobile.provider.community.K69ChineseRealMetricsTest.xml`
- `TEST-org.feeluown.mobile.provider.community.K69InternetArchiveSecurityAndRightsTest.xml`
- `TEST-org.feeluown.mobile.provider.community.K69NewProvidersTest.xml`

## 6. 本阶段明确未执行

- 未执行 adb 安装、Android 模拟器、真机播放、设备侧抓包；
- 未执行设备 Wi-Fi / 移动数据切换、设备后台播放；
- 未执行中国大陆家庭网络验收；
- 未做 iOS framework link；
- 未伪造设备截图/日志；
- 未把 ffmpeg 解码写成 Android App 播放。

## 7. 结论

全量自动化测试 3,179 testcase 全部通过，Android Debug APK 构建通过，iOS klib/测试源码编译通过，真实网络 opt-in 测试全部实际执行并通过（无 SKIP）。所有真实网络证据均为桌面 + 本机代理 + ffmpeg，不等于设备播放或中国大陆网络可用。
