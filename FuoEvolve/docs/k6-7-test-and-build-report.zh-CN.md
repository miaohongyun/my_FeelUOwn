# K6.7 全量测试与多平台编译报告

日期：2026-12-18
分支：`work/android-community-discovery`
基线：K6.6 提交 `605401b75cc335f3b42bbbdbc29281c3f9db1da7`

> **边界声明**：本阶段只做代码、自动化测试、桌面真实网络验证与 Android/iOS 编译；明确禁止真机/模拟器播放测试，未执行 adb、未安装 APK、未做设备抓包。

## 1. 全量测试矩阵

执行命令：

```bash
export JAVA_HOME='D:\Soft\Java\jdk-17.0.5'
./gradlew \
  :shared:desktopTest \
  :persistence:settings:desktopTest \
  :feature:providercatalog:desktopTest \
  :androidApp:testDebugUnitTest \
  :provider:sourceupdate:allTests \
  :provider:lxruntime:allTests \
  :provider:changqing:allTests \
  :provider:community:allTests \
  :feature:playback:allTests \
  :shared:compileAndroidMain :androidApp:compileDebugKotlin \
  :shared:compileKotlinIosArm64 :shared:compileKotlinIosSimulatorArm64 \
  :shared:compileTestKotlinIosArm64 :shared:compileTestKotlinIosSimulatorArm64 \
  --no-daemon --continue --max-workers=2
```

结果：`BUILD SUCCESSFUL in 2m 57s`。测试合计 **1,860 用例，0 失败，0 错误，0 跳过**。

## 2. 分任务用例统计

| 任务 | 用例数 | 失败 | 错误 | 跳过 |
|---|---:|---:|---:|---:|
| `shared:desktopTest` | 522 | 0 | 0 | 0 |
| `persistence:settings:desktopTest` | 6 | 0 | 0 | 0 |
| `feature:providercatalog:desktopTest` | 5 | 0 | 0 | 0 |
| `androidApp:testDebugUnitTest` | 34 | 0 | 0 | 0 |
| `provider:sourceupdate:desktopTest` + `testAndroidHostTest` | 266 + 259 = 525 | 0 | 0 | 0 |
| `provider:lxruntime:desktopTest` + `testAndroidHostTest` | 136 + 124 = 260 | 0 | 0 | 0 |
| `provider:changqing:desktopTest` + `testAndroidHostTest` | 7 + 6 = 13 | 0 | 0 | 0 |
| `provider:community:desktopTest` + `testAndroidHostTest` | 93 + 82 = 175 | 0 | 0 | 0 |
| `feature:playback:desktopTest` + `testAndroidHostTest` | 160 + 160 = 320 | 0 | 0 | 0 |
| **合计** | **1,860** | **0** | **0** | **0** |

与 K6.6（1,759）相比新增 **101** 个用例：`shared` +22（500 → 522）、`provider:sourceupdate` +16（509 → 525）、`provider:community` +63（112 → 175），其它任务数量不变。

> 说明：`provider:community:desktopTest` 的 93 个用例包含 `K67CommunityProvidersRealApiTest` 的 5 个 opt-in 真实网络用例；未设置 `FUOE_REAL_VERIFY=1` 时它们打印 SKIP 并直接返回（仍计入执行数），不访问网络。开启后的单独验证见第 5 节。

## 3. 编译与构建结果

| 目标 | 任务 | 结果 |
|---|---|---|
| Android 主代码 | `:shared:compileAndroidMain`、`:androidApp:compileDebugKotlin` | 通过 |
| Android Debug APK | `:androidApp:assembleDebug` | 通过，产物 `androidApp/build/outputs/apk/debug/androidApp-debug.apk`（36 MB，2026-12-18 11:26） |
| iOS klib（main） | `:shared:compileKotlinIosArm64`、`:shared:compileKotlinIosSimulatorArm64` | 通过（仅 klib 编译，**未做 framework link**） |
| iOS klib（test） | `:shared:compileTestKotlinIosArm64`、`:shared:compileTestKotlinIosSimulatorArm64` | 通过 |

未执行：Android 模拟器启动、adb 安装 APK、真机/模拟器播放、设备抓包、Wi-Fi/移动数据切换。

## 4. 本轮新增与更新的测试

### 4.1 新增测试文件

| 文件 | 模块 | 用例数 | 覆盖点 |
|---|---|---:|---|
| `provider/community/.../K67ChineseProviderTest.kt` | `provider:community` | 5 | IA 许可映射与播放前重取、失败分类与非法键、Commons Public domain 与 UA、Openverse 聚合身份与详情重取、工厂互异 |
| `provider/community/.../K67ChineseCatalogApiTest.kt` | `provider:community` | 6 | 中文查询扩展、IA 只收有许可原始音频、IA 顶层 `dir/d1`、IA 搜索约束（许可 + 中文语境 + 排除 `jamendo-*`）、Commons 过滤图片、Openverse 许可解析与聚合身份 |
| `provider/community/.../K67IncompetechAndOpenMusicArchiveTest.kt` | `provider:community` | 7 | Incompetech 目录解析与中文器乐别名、CC BY 映射与重取、失败分类与非法文件名；OMA 逐条许可/时长/未知丢弃、POST 表单与重取、失败分类与非法键、工厂互异 |
| `provider/community/.../K67PlaybackStabilityTest.kt` | `provider:community` | 11 | 5 个 K67 Provider 的 403/404/429/500 分类、DNS/网络异常、超时、IA 有限重试、Incompetech 有界重试、OMA 429 有限重试、Commons 不重试风暴、显式 UA、非法键零请求、取消传播、payload https/来源身份/扩展名 |
| `provider/community/.../K67CommunityProvidersRealApiTest.kt` | `provider:community` desktopTest | 5 | 真实公开接口 opt-in：Incompetech/OMA 直连、IA/Commons 代理、Openverse 空结果/429 诊断；真实搜索 → 重取 → Range 206 → ffmpeg 10 秒 |
| `shared/.../K67CommunityProviderRegistrationTest.kt` | `shared` | 7 | 生产组合注册 5 个 K67 Provider、仅 4 个默认启用并排在既有来源之后、工厂展示名互异、矩阵与默认配置/组合一致、13 目标与历史准入保持、无设备/大陆证据声明、Openverse 仅注册且记录 `result_count=0`/`429` |
| `shared/.../K67CommunitySearchToPlaybackFlowTest.kt` | `shared` | 6 | 4 个默认来源经生产 Repository 的搜索 → 重取 → payload（新地址/时长/UA/来源身份/不可下载）、Openverse 429 如实上报、单源 500 不吞其它结果 |
| `shared/.../K67LicenseReviewTest.kt` | `shared` | 4 | Audius `UNKNOWN` + `is_streamable`、FMA 搜索 `license-not-fetched` 与曲目页 CC BY-NC-SA、Scott Buckley 正文 CC BY 与缺失许可保守、OpenGameArt 搜索 UNKNOWN 与作品页 CC0 |
| `provider/sourceupdate/.../K67TargetProgressMatrixTest.kt` | `provider:sourceupdate` | 8 | 13 目标完整、历史状态与准入账本一致、默认启用 8 目标证据分层、仅注册记录为空与代理证据如实标注、未实现目标无空壳、默认 ID 与 V2/V3/V4 一致、无共享来源、中文覆盖描述如实 |

### 4.2 更新的既有测试

- 默认配置 v4 语义：`DefaultProviderConfigurationTest`（15 默认 / 17 顺序 / 4 个 V4 新源 / Openverse 不在默认与顺序）、`K65ProviderDefaultsRepositoryTest`、`K66ProviderDefaultsRepositoryTest`（新增 `v3UserUpgradeAddsOnlyV4Defaults`、`v3UserDisabledV4SourceIsNeverReEnabledWhileOthersAreAdded`）、`ProviderDefaultsMigrationTest`、`K66CommunityProviderRegistrationTest`（迁移版本 4）。
- 搜索/选择意图：`ProviderSelectionIntentTest`、`SearchProviderSelectionTest`（15 默认与顺序包含 4 个新源）。
- 中文夹具：`K67ChineseProviderTest` 的 IA 夹具标题/主题改为与中文扩展词匹配，配合 IA 相关性过滤。

## 5. 真实网络 opt-in 与验收脚本结果

### 5.1 生产解析器 opt-in 测试

```bash
JAVA_HOME="D:/Soft/Java/jdk-17.0.5" FUOE_REAL_VERIFY=1 \
  ./gradlew :provider:community:desktopTest --tests '*K67CommunityProvidersRealApiTest*' --no-daemon
```

结果：`BUILD SUCCESSFUL`，5 个用例全部通过（0 失败）：
- Incompetech（直连）：1,443 首目录，7 首中国民族器乐，`Shenyang`；Range 206 `application/octet-stream`；ffmpeg 10 秒；
- Open Music Archive（直连）：20 条，`Pine Top Smith - Pinetop's Blues`，`Public Domain`；Range 206 `audio/mpeg`；ffmpeg 10 秒；
- Internet Archive（代理）：`SugarPlum`，`by-nc-nd-4.0`；`sugar plum.mp3`，host `ia601800.us.archive.org`；Range 206 `audio/mpeg`；ffmpeg 10 秒；
- Wikimedia Commons（代理）：`pageid=94087451`，`Public domain`；Range 206 `audio/mpeg`；ffmpeg 10 秒；
- Openverse（代理诊断）：HTTP 200，`result_count=0`，解析 0 条，不伪造曲目。

### 5.2 验收脚本

| 模式 | 报告 | 结果 | 说明 |
|---|---|---|---|
| `desktop-direct` | `build/k6-7-acceptance/20261218-110817-desktop-direct.txt` | PASS=4 FAIL=3 | 仅 Incompetech、OMA 直连通过；IA/Commons/Openverse 直连失败（curl 28/35） |
| `desktop-proxy` | `build/k6-7-acceptance/20261218-110947-desktop-proxy.txt` | PASS=9 FAIL=1 | 4 源全部通过；Openverse 空结果 FAIL |
| `desktop-proxy`（复跑） | `build/k6-7-acceptance/20261218-112636-desktop-proxy.txt` | PASS=8 FAIL=2 | IA、Incompetech、OMA 通过；Commons 音频上游 429；Openverse `result_count=0` |

详细证据与限制见 `docs/k6-7-real-network-report.zh-CN.md`。

## 6. 构建产物与未入库说明

- 测试报告 XML 与验收脚本输出位于各模块 `build/` 与 `build/k6-7-acceptance/`，属于构建产物，未入库；
- APK 仅作为编译构建产物验证，未安装到任何设备或模拟器；
- iOS 仅完成 klib 编译，未做 framework link，未在 iOS 设备/模拟器运行。

## 7. 结论

- 全量 Desktop / Android Host 测试 1,860 用例 0 失败 0 错误 0 跳过；
- Android 主代码编译与 Debug APK 构建通过；
- iOS 4 个 klib 目标编译通过；
- 真实网络 opt-in 5 项通过；验收脚本 direct 4/7、proxy 9/10 与 8/10；
- 设备侧播放、模拟器、真机、大陆网络仍明确未验收，留待 13 目标全部完成后的最终验收专项。
- 代码/测试/脚本/文档提交 SHA 与分支、master 对照、工作区状态见 `docs/k6-7-commit-status.zh-CN.md`。
