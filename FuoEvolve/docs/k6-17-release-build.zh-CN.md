# K6.17 Android Release 构建与 R8 检查

## 1. 构建配置

`androidApp/build.gradle.kts` 当前发布关键配置：

- `applicationId = "org.feeluown.mobile"`，`namespace = "org.feeluown.mobile"`
- `minSdk = 24`、`targetSdk = 35`、`compileSdk = 37`
- `versionCode` / `versionName` 来自可复现的版本策略（见 `k6-17-signing-version.zh-CN.md`）
- `ndk { abiFilters += listOf("arm64-v8a", "x86_64") }`
- Release：`isMinifyEnabled = true`、`isShrinkResources = true`、`proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))`
- 无自定义 `.pro` 规则文件，依赖库 consumer rules 由 R8 自动合并
- 签名：`signingConfigs.create("fuo")` 仅在 `FUO_SIGNING_*` 四要素齐全时填充；Release 缺签名时**不设置** `signingConfig`，产出 unsigned APK，不回退 Debug 签名

## 2. 构建结果

| 项目 | Debug | Release |
| --- | --- | --- |
| 命令 | `:androidApp:assembleDebug` | `:androidApp:assembleRelease` |
| 结果 | BUILD SUCCESSFUL | BUILD SUCCESSFUL |
| 耗时 | 1m 10s | 4m 44s |
| 任务 | 391 actionable tasks: 36 executed, 355 up-to-date | 628 actionable tasks: 43 executed, 585 up-to-date |
| APK | `androidApp-debug.apk` | `androidApp-release-unsigned.apk` |
| 大小 | 37,667,743 bytes（35.9 MiB） | 10,424,230 bytes（9.94 MiB） |
| SHA-256 | `f4d727ebf8f1aae8e43aaf21e054e3a8dc9c0af350c9f17b7b27e0d7dea18353` | `337b3f655bf116d9eed2d28d3d2305c3eeb4f5a61708be8291872735edb33284` |
| versionCode / versionName | 98 / `364543f` | 98 / `364543f` |
| 签名状态 | Debug 签名 | 未签名（`apksigner verify`：`DOES NOT VERIFY / ERROR: Missing META-INF/MANIFEST.MF`） |

Release 包体从 Debug 的 35.9 MiB 降至 9.94 MiB，主要来自 R8 代码压缩/混淆与资源压缩。

### Release APK 内容检查

- package：`org.feeluown.mobile`，minSdk 24，targetSdk 35，compileSdk 37
- 条目：387 files（`unzip -l` 统计）
- ABI：`lib/arm64-v8a/` 与 `lib/x86_64/`，含 `libffmpegJNI.so`、`libquickjs.so`、`libdatastore_shared_counter.so`、`libandroidx.graphics.path.so`
- 资源：`res/xml/full_backup_content.xml`、`res/xml/data_extraction_rules.xml`、`res/xml/network_security_config.xml` 均打入 APK
- 合并后 Manifest：`versionCode="98"`、`versionName="364543f"`、`fullBackupContent` 与 `dataExtractionRules` 生效，无 `debuggable="true"`

## 3. R8 / 资源压缩检查

产物目录 `androidApp/build/outputs/mapping/release/`：

| 文件 | 大小 | 用途 |
| --- | ---: | --- |
| `mapping.txt` | 109,280,300 bytes | 混淆映射，供崩溃堆栈还原 |
| `seeds.txt` | 220,414 bytes | R8 保留类/成员 |
| `usage.txt` | 8,794,338 bytes | 被裁剪代码说明 |
| `configuration.txt` | 79,337 bytes | 生效的合并规则 |
| `resources.txt` | 80,465 bytes | 资源保留/裁剪记录 |

关键依赖保留验证（`seeds.txt` 命中）：

| 依赖/类 | seeds 命中 |
| --- | ---: |
| `androidx.media3.session.MediaSessionService` | 2 |
| `androidx.media3.exoplayer.ExoPlayer` | 2 |
| `kotlinx.serialization` | 225 |
| `androidx.sqlite` | 2 |
| `io.github.proify.lyricon` | 32 |
| `org.feeluown.mobile.FuoPlaybackService` | 2 |
| `org.feeluown.mobile.FuoEvolveApplication` | 2 |

`mapping.txt` 中 `MediaSessionService`、`ExoPlayer`、`FuoPlaybackService`、`FuoEvolveApplication` 均保留原类名；Release 构建日志中无 `ERROR: R8` 或 `Missing class` 告警。

## 4. 本机执行说明

本机物理内存 16 GB，R8 构建对内存敏感：

- 首次 daemon `-Xmx640m`：`minifyReleaseWithR8` 出现 `java.lang.OutOfMemoryError: Java heap space`；
- 第二次 `-Xmx1200m` + SerialGC：29m18s 后再次 `ERROR: R8: java.lang.OutOfMemoryError`；
- 最终使用 `-Xmx1800m -XX:MaxMetaspaceSize=512m` + 默认 G1、`--no-daemon --max-workers=1`，最终构建 4m44s 成功（此前一次成功为 5m24s）。

这是本机内存条件限制，不涉及代码或规则改动；最终构建日志为 `docs/evidence/k6-17/android-release-build.log`。Debug 构建日志为 `docs/evidence/k6-17/android-debug-build.log`，Android 单元测试日志为 `docs/evidence/k6-17/android-unit-tests.log`。

## 5. 结论

- **Release APK 构建：BUILD_PASS（unsigned）**，R8 与资源压缩生效，关键依赖保留；
- **正式签名：BLOCKED**（环境未提供 `FUO_SIGNING_*`，仓库无 keystore，按设计不回退 Debug 签名）；
- 未在真机安装 Release 包验证运行，留待 K6.18。
