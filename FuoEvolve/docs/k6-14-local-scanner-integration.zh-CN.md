# K6.14 本地曲库真实扫描接入报告

> 日期：2026-12-21
> 分支：`work/android-community-discovery`

## 1. 结论

K6.13 的音质解析与 SHA-256 原型已经进入 Android、iOS、Desktop 现有扫描链路。三端都会把可验证的 `quality`、`sha256`、`fileSizeBytes` 写入曲库索引或等价持久化层；读取失败时保持 UNKNOWN，不补造 SHA。

## 2. 公共层

- `core/model/src/commonMain/kotlin/org/feeluown/mobile/StreamingSha256.kt`：支持 `update(input, offset, length)` 与 `finishHex()`，避免整首歌一次性进入内存；
- `LocalAudioFileInspector.inspectFromStream()`：用头部字节识别容器/编码，使用外部传入的真实 SHA 与文件大小；
- `LocalTrackMetadataCodec`：编解码 `quality`、`fileSizeBytes`，旧数据缺字段时返回 `null`；
- `LocalLibraryEnhancement.trackWithInspection()` / `metadataWithInspection()`：把检查证据写回 `MusicTrack` 与 `LocalTrackMetadata`。

`MusicTrack` 新增可选 `quality`、`sha256`、`fileSizeBytes`；旧数据保持兼容。

## 3. Android

文件：

- `androidApp/src/main/kotlin/org/feeluown/mobile/AndroidLocalAudioInspector.kt`
- `androidApp/src/main/kotlin/org/feeluown/mobile/AndroidIndexedLocalMusicRepository.kt`
- `androidApp/src/main/kotlin/org/feeluown/mobile/AndroidLocalMusicRepository.kt`

行为：

- 通过 `ContentResolver.openInputStream(uri)` 支持 `content://` 与 `file://`；
- 分批读取头部与全文件 SHA，检查 `isActive` 取消信号；
- 增量索引库用文件大小、修改时间与 SHA 签名判断是否需要重建；旧索引缺 SHA 会触发一次重建；
- DB 增加 `quality_json`、`sha256`、`file_size_bytes`；
- `INDEX_DATABASE_VERSION=3`，`INDEX_LAYOUT_VERSION=all-media-top-level-v5-audio-inspection`；
- 旧 `LocalMusicRepository` 同步增加 DB 字段与 metadata override 写回。

## 4. iOS

文件：

- `shared/src/iosMain/kotlin/org/feeluown/mobile/IosLocalMusicRepository.kt`
- `shared/src/iosMain/kotlin/org/feeluown/mobile/IosMediaLibraryOutput.kt`
- `iosApp/FuoEvolve/IOSNativeAudioEngine.swift`

行为：

- `IosMediaLibraryOutput` 新增默认返回 `null` 的 `readAudioHeader`、`audioSha256`、`audioFileSize`；
- 原生侧用 `CryptoKit` 计算 SHA，但只接受 `url.isFileURL`；
- `ipod-library://` 不能直接读取字节，因此保持 `UNKNOWN`，不伪造音质；
- metadata 格式从 3 段扩展为 6 段，旧数据可解析；
- 扫描在 `Dispatchers.Default` 执行，避免主线程读取大文件。

## 5. Desktop

文件：

- `desktopRuntime/src/main/kotlin/org/feeluown/mobile/desktop/DesktopLocalAudioInspector.kt`
- `desktopRuntime/src/main/kotlin/org/feeluown/mobile/desktop/DesktopLocalMusicRepository.kt`

行为：

- 读取 256KB 头部识别格式；
- 64KB buffer 计算 SHA-256；
- 单文件失败或取消返回 `null`，不中断整批扫描；
- index 与 metadata override JSON 写入 `quality`、`sha256`、`fileSizeBytes`；
- `overrides` 改为可变 Map，扫描阶段可回填；
- `updateMetadata()` 保留已有音质、SHA 与文件大小。

## 6. 性能与备份

8MB 分块 SHA-256 实测 162ms。增量扫描优先利用文件大小、修改时间和已有索引，不对所有文件无条件重算。备份语义未变：不复制原始音频，不自动删除或移动重复文件。

## 7. 验证

- `core/model/src/commonTest/kotlin/org/feeluown/mobile/LocalAudioInspectionHardeningTest.kt`
- `desktopRuntime/src/test/kotlin/org/feeluown/mobile/desktop/DesktopLocalMusicRepositoryTest.kt`
- `docs/evidence/k6-14/local-scanner-samples.json`
- 全量测试、Android Debug、iOS klib、Desktop 编译均通过。

## 8. 边界

- 未做真机 MediaStore 大文件与权限失败验收；
- iOS Swift 原生文件未在 Windows 编译；
- 音质分类只依据可验证头部与证据链，不能把 `.flac` 扩展名冒充母带无损。
