# K6.8 · 全量自动化测试与多平台编译报告

## 1. 测试命令与环境

- JDK：`D:\Soft\Java\jdk-17.0.5`（默认 JAVA_HOME 无效，显式指定）。
- 全量命令：

```
./gradlew :shared:desktopTest :persistence:settings:desktopTest \
  :feature:providercatalog:desktopTest :androidApp:testDebugUnitTest \
  :provider:sourceupdate:allTests :provider:lxruntime:allTests \
  :provider:changqing:allTests :provider:community:allTests \
  :feature:playback:allTests :shared:compileAndroidMain \
  :androidApp:compileDebugKotlin \
  :shared:compileKotlinIosArm64 :shared:compileKotlinIosSimulatorArm64 \
  :shared:compileTestKotlinIosArm64 :shared:compileTestKotlinIosSimulatorArm64 \
  --no-daemon --continue --max-workers=2
```

结果：`BUILD SUCCESSFUL in 7m 54s`，无 FAILED 任务。

## 2. 用例统计（按模块，0 失败 / 0 错误 / 0 跳过）

| 模块 | 用例 | 模块 | 用例 |
|---|---|---|---|
| shared | 896 | provider/sourceupdate | 525 |
| provider/musicfree | 288 | provider/lxruntime | 260 |
| provider/community | 191 | feature/playback | 320 |
| provider/jamendo | 27 | feature/cast | 49 |
| core/model | 28 | provider/runtime | 22 |
| androidApp | 34 | feature/search | 18 |
| feature/download | 10 | feature/home | 9 |
| feature/onboarding | 8 | feature/providercatalog | 5 |
| persistence/settings | 6 | feature/settings | 3 |
| playback/api | 8 | desktopApp / localmusic / localplaylist / persistence/listening | 各 1 |

**合计 2,724 用例**（K6.7 为 2,694，本阶段 +30；新增主要来自 `K68ChinesePopAndHistoricalApiTest`、`K68ChinesePrecisionAtFiveTest`、`K68CommunityProviderRegistrationTest` 与迁移测试）。

## 3. 多平台编译

| 任务 | 结果 |
|---|---|
| `shared:compileAndroidMain` | 通过 |
| `androidApp:compileDebugKotlin` | 通过 |
| `androidApp:assembleDebug` | 通过，APK `androidApp/build/outputs/apk/debug/androidApp-debug.apk`（36M，16:12 重建） |
| `shared:compileKotlinIosArm64` / `IosSimulatorArm64` | 通过 |
| `shared:compileTestKotlinIosArm64` / `IosSimulatorArm64` | 通过 |
| `provider:community` iOS klib（含新增 API/Provider） | 通过 |

iOS 仅完成 klib 与测试源码编译，**未做 framework link**；Android 未安装 APK、未启动模拟器/真机（见第 6 节边界）。

## 4. 新增/更新测试清单

| 文件 | 覆盖 |
|---|---|
| `K68ChinesePopAndHistoricalApiTest.kt`（新，6 用例） | 带许可条目过滤、CC 码解析、无许可不播放、78rpm 解析与 `._` 过滤、429→Upstream、非法键不发请求 |
| `K68ChinesePrecisionAtFiveTest.kt`（新，2 用例） | 固定中文测试集 7 查询 Precision@5、繁简/艺名/拼音别名展开 |
| `K68CommunityProviderRegistrationTest.kt`（新，6 用例） | 生产注册、默认集 v5、工厂互异、13 目标矩阵、设备/大陆证据未写入、代理证据标注 |
| `K68ChineseSourcesRealApiTest.kt`（新，opt-in 2 用例） | 中文流行/历史录音真实搜索→重取→Range 206→ffmpeg 10s |
| `ProviderDefaultsMigrationTest.kt`（+2） | v4→v5 分段迁移、用户关闭 V5 源不回补 |
| `DefaultProviderConfigurationTest.kt`（+1） | V5 集合/默认启用/搜索顺序 |
| `K65/K66ProviderDefaultsRepositoryTest`、`ProviderSelectionIntentTest`、`SearchProviderSelectionTest` | 默认集 15→17、顺序 17→19、版本 4→5 断言同步 |

## 5. 真实网络 opt-in（P6）

```
FUOE_REAL_VERIFY=1 FUOE_REAL_PROXY=127.0.0.1:7897 \
  ./gradlew :provider:community:desktopTest --tests '*K68ChineseSourcesRealApiTest*'
```
2 用例通过：`yiyin-chinesepop`（《余生》CC BY 4.0，MP3，Range 206 `audio/mpeg`，ffmpeg 10s）、`xinghai-historical`（《光明行》CC BY-NC-ND，Range 206 `audio/x-wav`，ffmpeg 10s）。均为代理证据。脚本 `scripts/k6-8-acceptance.sh desktop-proxy` 报 `PASS=2 FAIL=0`；`desktop-direct` 报 `PASS=0 FAIL=2`（archive.org:443 连接超时，如实记录）。详见真实网络验收报告。

## 6. 本阶段明确未执行（K6.8 强制边界）

- 未执行：adb 安装、Android 模拟器、真机播放、设备侧抓包、Wi-Fi/移动数据切换、设备后台播放测试。
- 未伪造设备截图/日志。
- 未执行大陆网络验收；本机代理/直连证据不等于中国大陆家庭网络可用。
- 设备与大陆网络验收统一推迟到 13 目标全部完成、生产配置完成、自动化验收全部通过后的最终专项。

## 7. 结论

K6.8 全量自动化测试 2,724 用例 0 失败，Android 主代码编译与 Debug APK 构建通过，iOS klib/测试源码编译通过（未 link）。自动化与桌面真实网络验收通过；真机/模拟器/设备侧/大陆网络严格延期，未伪造任何设备或大陆网络结果。
