# K6.13 测试与构建报告

> 日期：2026-12-21
> 分支：`work/android-community-discovery`
> 基线 HEAD：`a33fef49fa4c07e035cb9a501c0faa04de5f1265`（K6.13 改动未提交，见最终提交记录）
> 证据日志：`docs/evidence/k6-13/test-logs/`

## 1. 测试环境

| 项目 | 值 |
|---|---|
| 操作系统 | Windows 11 (10.0 amd64) |
| JDK | Oracle JDK 17.0.5（`D:/Soft/Java/jdk-17.0.5`；系统默认 `JAVA_HOME` 指向 JDK 8 无效，已显式覆盖） |
| 构建工具 | Gradle 9.5.0（Wrapper） |
| Android SDK | `D:/Android/SDK` |
| 运行方式 | `--no-daemon --max-workers=1`，`-Dkotlin.compiler.execution.strategy=in-process`，堆内存限制 1024–1280MB |
| 网络 | 本阶段测试全部为本地单元测试/编译，无真实网络请求；未做中国大陆直连测试 |

**环境说明**：执行时主机可用内存约 2GB，默认 4GB 堆的 Gradle 守护进程首次运行出现 JVM 原生内存分配失败（`hs_err_pid*.log`，已清理）。随后改用受限堆 + 无守护进程 + 单 worker 完成全部测试与构建；这是执行环境内存限制，不是代码问题。

## 2. 全量测试

命令：

```bash
./gradlew allTests --console=plain --no-daemon --max-workers=1 \
  -Dorg.gradle.jvmargs="-Xmx1024m -XX:MaxMetaspaceSize=384m -XX:ReservedCodeCacheSize=128m -Dfile.encoding=UTF-8" \
  -Dkotlin.compiler.execution.strategy=in-process
```

结果：

- `BUILD SUCCESSFUL in 12m 49s`，退出码 `EXIT=0`；
- 日志：`docs/evidence/k6-13/test-logs/all-tests.log`；
- 测试结果 XML：585 个文件（`**/build/test-results/**/TEST-*.xml`）；
- **测试用例执行总数：3,453**（`desktopTest` 与 `testAndroidHostTest` 两个目标各执行一遍），**失败 0 / 错误 0 / 跳过 0**；
- 按测试方法去重（去除目标后缀）后 **1,835 个唯一测试方法**；
- 其中 K6.13 新增 **11 个测试类、78 个唯一测试方法**（两个目标合计执行 156 次），全部通过。

### K6.13 新增测试明细

| 测试类 | 唯一测试方法数 | 覆盖内容 |
|---|---|---|
| `AudioFileQualityParserTest` | 12 | WAV/FLAC/MP3/ADTS/M4A AAC/ALAC/OGG/Opus 头部解析；截断/未知字节拒绝；扩展名不等于无损；母带来源与转码链；码率分类与排序 |
| `RecordingIdentityMatcherTest` | 5 | 50 个录音版本样本（`fiftyRecordingVersionSamples`）；同名不同艺术家不合并；同录音不同编码合并；Live/Studio/Cover/Remaster 不合并；归一化保留原始展示值 |
| `CatalogSearchMergerTest` | 11 | 100 个跨来源合并样本（`hundredCrossSourceMergeSamples`）；原唱/翻唱分离；Live/Studio 版本选项；不同编码合并按证据排序；试听不可播放；未授权不可播放；外链不冒充 App 内播放；默认隐藏 Provider；禁用来源过滤；空状态；匹配度优先于高码率 |
| `LocalLibraryModelsTest` | 6 | 精确重复不自动删除；同录音不同格式；不同录音不分组；本地在线匹配默认不切换；备份不含音频字节；损坏备份拒绝 |
| `OfficialPlatformLinksTest` | 5 | 官方搜索链接中文编码与官方域名；非官方域名/带凭据 URL 拒绝；官方曲目链接与错误平台；B 站 BV 校验且不提取音频；平台打开方式与网页回退 |
| `CatalogModelsTest` | 7 | `CanonicalTrack` 序列化；未知权利不升级；播放不等于下载；下载需全部条件显式满足；测试夹具不进入生产；ACTIVE 需授权文件与母带路径；撤销可下架 |
| `QualityEvidenceSamplesTest` | 1 | 20 个音质档位样本与排序（20 个内嵌样本） |
| `AuthorizedCatalogImporterTest` | 7 | 有效导入；缺授权文件/播放许可拒绝；无法识别音频拒绝；测试夹具不进入生产曲库；暂停/撤销/下架立即失效；生产 JSON 导出与往返；有损不冒充无损 |
| `LocalLibraryEnhancementTest` | 6 | 未知音质保持；WAV 检查与 SHA-256；重复分析不自动删除；在线匹配不自动切换；备份往返且已有覆盖优先；声明复制音频的备份拒绝 |
| `UnifiedPlaybackRouterTest` | 8 | 30 个路由优先级样本（`thirtyRoutePrioritySamples`）；过滤授权/能力/登录/地域/地址/健康；本地最高优先级；地址过期重试后回退；30 个失败回退样本（`thirtyFailoverSamplesAreBoundedAndNeverSwitchRecording`）；全部失败友好文案；无候选失败；用户指定候选 |
| `UnifiedCatalogSearchAdapterTest` | 10 | 跨来源同录音合并与音质优先；翻唱不合并；试听状态；未注册能力保守不可播放；关闭来源过滤；本地与在线合并且不自动切换；来源失败隔离；空查询；Provider 细节开关；仅外链卡片 |

内嵌测试样本合计：**100（合并）+ 50（录音识别）+ 30（路由优先级）+ 30（失败回退）+ 20（音质证据）= 230 个样本**，另含权利状态过滤、来源禁用、试听/未授权/外链边界等专项断言。

## 3. 构建验证

| 任务 | 结果 | 日志 | 说明 |
|---|---|---|---|
| `:androidApp:assembleDebug` | `BUILD SUCCESSFUL in 3m 42s`，`EXIT=0` | `test-logs/android-debug-build.log` | 产物 `androidApp/build/outputs/apk/debug/androidApp-debug.apk`（36M） |
| `:shared:compileKotlinIosArm64` / `:shared:compileKotlinIosSimulatorArm64` | `BUILD SUCCESSFUL in 2m 13s`，`EXIT=0` | `test-logs/ios-compile.log` | iOS klib 编译通过，未链接/未签名（Windows 环境） |
| `allTests` 内桌面 JVM 测试目标（`desktopTest`） | 通过 | `test-logs/all-tests.log` | 各 KMP 模块（`core:model`、`shared`、`playback:*`、`feature:*`、`provider:*`）的桌面测试全部通过 |
| `:desktopRuntime:compileKotlin` | 未通过（环境原因） | `test-logs/desktop-runtime-compile.log` | 该模块要求 Java 25 toolchain，本机仅安装 JDK 17；与 K6.13 代码无关 |
| `:desktopApp:compileKotlin` | 未通过（环境原因） | `test-logs/ios-desktop-compile.log` | 同上，要求 Java 25 toolchain；未修改该模块构建配置 |

## 4. 回归保护

全量 `allTests` 覆盖既有模块（`core:model`、`shared`、`playback`、`provider:*`、`feature:*` 等），包含既有 `TrackLicense`、`DownloadPermission`、Provider 默认配置迁移、全关语义、搜索、本地曲库、播放等测试，**0 失败**。

K6.13 对既有文件仅做兼容性改动：

- `TrackLicense.kt`、`SongVersionMatch.kt`：仅添加 `@Serializable`；
- `MediaModels.kt`：`LocalTrackMetadata` 新增可空默认字段；
- `playback/api/build.gradle.kts`：测试依赖新增 `kotlinx.coroutines.test`；
- `SearchFeatureBindings.kt`：新增 `createUnifiedCatalogSearchService` 组合根入口，未改动既有函数。

## 5. 未执行的验收

按任务书第十四节，本阶段**未进行**：真机测试、模拟器测试、ADB、设备抓包、中国大陆家庭宽带专项、移动数据专项。所有测试为本地单元测试、集成测试与编译构建。
