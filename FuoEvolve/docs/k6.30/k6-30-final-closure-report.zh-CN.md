# K6.30 最终收口报告（B 唯一主力执行）

- 状态：`BLOCKED_G14B`（补丁已完成并编译通过，模拟器启动环境硬阻塞，G14a/G14b 未获本轮新证据）
- 基线 HEAD：`4ae14b5`（工作分支 `work/android-community-discovery`，远端 `master=fc05530c09966dedacb413168a1dc6fda0d3afe1` 未动）
- 执行时间：2027-01-01 17:44–18:00 GMT+8

## 1. 五处精确补丁（仅 1 个文件，+91/-12）

文件：`androidApp/src/androidTest/kotlin/org/feeluown/mobile/K629PlaybackInstrumentedTest.kt`

1. **新增 `realTrackOf(spec)`**：按 `"${spec.title} ${spec.artist}"` 调 `appProviderPort().search()` 取真实可播 `MusicTrack`（真实 songmid/id 与 providerId），保留 `picked.copy(title = spec.title)`。Skip 策略下 `allowProviderSearch=false`（`PlaybackSmartReplacementPolicy.kt:185`），failover 只解析原曲（`CrossProviderPlaybackFailover.kt:104`），假 ID `k629-*` 必然 `media not found`。
2. **替换 6 处假 ID 原曲**：v2 的 `qilixiang`、v3bSub1 的 `a/c`、v3bSub2 的 `a/d`、v3bSub3 的 `x` 全部改 `realTrackOf(...)`；受控注入曲目 `CONTROLLED_NO_SOURCE_PREFIX` 与 `CONTROLLED_TIMEOUT_TRACK_ID` 一字未动。
3. **`V3bSession` 对称策略还原**：新增 `settingsPort` 字段并在 `init` 赋值；`close()` 先 `c.stop()` + `c.clearMediaItems()` 停住会话残留队列，再恢复 provider 委托与策略，最后在 `runCatching` 外 `waitUntil(5_000L)` 等 `StateFlow` 推送还原生效，超时抛错不吞。
4. **`@Before connectController()` 跨用例隔离**：`c.stop()` 后加 `c.clearMediaItems()`；追加三段兜底清理 —— ① 持久化策略兜底还原 `DEFAULT_UNAVAILABLE_PLAYBACK_POLICY` 并等 StateFlow；② 反射调用 `UnavailableAdvanceGuard.onUserInitiatedStart()` 清零连跳守卫；③ 遍历 `PlaybackProviderHealthPort.providerHealth.snapshots()` 调 `reset()` 清 15s/300s 冷却。
5. **`rateStats1s` 改非重叠约 1s 窗口**：从起点顺序切分 `dw∈[950,1100]` 互不重叠区间，`i = j` 推进；原断言阈值 `count>=8 / median∈[0.95,1.05] / min>=0.90` 一字未改；v1 落盘补纯观测字段 `steadyNetRateEndToEnd`。

根因链：假 ID 遇 Skip 不跨源搜索 → `media not found` 秒失败；`close()` 未停队列且未等 StateFlow 还原 → 残留 Skip 污染后续 v2；`ProviderHealthTracker` 与 `UnavailableAdvanceGuard` 跨用例保留冷却/失败计数 → 级联放大器；`rateStats1s` 重叠短窗（实测 dw≈848ms）撞 position 刷新量子 → 速率伪影。

## 2. 编译与执行轮次

- **第 0 步独立编译检查**：`:androidApp:compileDebugAndroidTestKotlin` → `BUILD SUCCESSFUL in 3m 30s`（零编译错误，与脚本 JDK/Gradle 参数一致）。
- **r4 证据备份**：`build/k6-30-backup-r4/`（`emulator-instrumented-results.json`、`instrumented-K629-TEST-XML.xml`），不入 git。
- **第 1 步快速迭代轮（第 1 次）**：`python -B scripts/k6-29-emulator-verify.py --apk ... --skip-release --keep-emulator` → 5m 07s 后 `RuntimeError: emulator boot timeout`（脚本 `ensure_emulator` 300s 等待 `sys.boot_completed` 超时）。

### 模拟器启动诊断（真实回显）

`adb devices` 为空；`qemu-system-x86_64-headless.exe` / 官方 `emulator.exe` 均在启动约 5s 后以 **exit code 1** 静默退出，日志止于 netsimd 参数转储，无崩溃报告（`emu-crash-36.6.11.db/reports` 为空）。已逐一排除：

| 尝试 | 结果 |
|---|---|
| 脚本原参数（headless + WHPX + 4GB） | exit 1 @5s，300s boot timeout |
| 去代理环境变量 + `-verbose` | exit 1 @5s，`http_proxy: None` |
| `-memory 2048` | exit 1 @5s |
| 官方 `emulator.exe` 启动器 | exit 1 @5s |
| `-accel off`（关闭 WHPX） | exit 1 @5s |
| `TEMP`/`TMP` 改到 D 盘 + 非沙箱执行 | exit 1 @5s |
| 清理 `multiinstance.lock` | exit 1 @5s |

日志中伴随 `ERROR | Failed to create Vulkan instance. Error VK_ERROR_INCOMPATIBLE_DRIVER.`（随后自动降级 SwiftShader，非致命）；可用物理内存仅 3.2GB / 16.7GB（Memory Compression 2.7GB）。按指令 §6「模拟器无法启动不要反复重试烧额度」，停止改码与重跑，转入阻塞终态交接。

## 3. 生产与 APK 未动自证

```
git -C /e/mypro/.wb_d_ws diff --name-only 234d120 -- '*.kt' '*.kts'
→ FuoEvolve/androidApp/src/androidTest/kotlin/org/feeluown/mobile/K629PlaybackInstrumentedTest.kt

sha256sum FuoEvolve/androidApp/build/outputs/apk/release/androidApp-release.apk
→ f8cda919cb541d7fcb8175a888064e82705fcc5fc262e32c93ff2d8cd113ceaf
```

均符合要求：仅测试文件变动，Release APK 未重打/未覆盖。

## 4. 已核实基线（本轮未重跑）

直连冷启动 r3/r4 A 验算 `--require-mode-a-pass` exit=0；JVM 统一窗口门禁 445 XML / 2561 tests / 0 fail / 0 skipped，`independentPass=true`；G11 代理组 PASS、G12 双组 Range 15/15、G13 仅岁月神偷异录音被时长门禁拒绝并换源（其余 24 对 corr≥0.982）；脱敏扫描 pass=true / hit=0 / 2780 文件。

## 5. 交接下一步（环境恢复后）

在 `adb devices` 可见 `emulator-5554 device` 且 `sys.boot_completed=1` 后，直接按指令 §4 第 1 步执行快速迭代轮（最多 3 轮），通过后按第 2 步跑正式轮（G14a+G14b 同窗口），再按第 5 节补证据 commit 与状态 `ALL_DONE`。当前 5 处补丁已落盘且编译通过，无需再改代码。
