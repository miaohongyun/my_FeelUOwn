# K6.21 任务 E：现有投屏代码审计与真实电视验收条件（E1 / E2）

- 基线 HEAD：`05a57546e47a360dd1d4d638e20fd6d45f922106`（K6.20）
- 分支：`work/android-community-discovery`
- 审计对象：`:feature:cast`、Android 平台适配器、`shared` 绑定层与投屏 UI
- 结论摘要：**音频 DLNA 投屏代码已实现且单测覆盖完整，但不能视为已经实现电视同步歌词；真实电视 / 音响 / ADB 设备资源缺失，全部真机项 RESOURCE_BLOCKED / NOT_RUN，不宣布电视兼容性 GO。**

---

## E1 现有投屏代码审计

### 1.1 分层与依赖方向

`:feature:cast` 只依赖 `:core:model` 与 `kotlinx.coroutines.core`，`feature/cast/build.gradle.kts:61-126` 的 `checkCastFeatureBoundaries` 禁止反向依赖 `:shared`、`:androidApp` 与具体 Provider 类型。分层为：

```
:feature:cast  ←  :shared (CastFeatureFactory 绑定播放器)
      ↑
androidApp (AndroidCastDiscovery / AndroidCastTransport / AndroidCastStreamServer)
```

`DefaultCastController` 只面向端口编程，不直接接触网络实现。此依赖方向健康，本次原型实现未改变。

### 1.2 设备发现

| 环节 | 代码位置 | 实现事实 |
| --- | --- | --- |
| SSDP 搜索 | `SsdpProtocol.kt:10-31`、`AndroidCastDiscovery.kt:33-65` | 向 `239.255.255.250:1900` 发送三个 ST（`ssdp:all`、`MediaRenderer:1`、`AVTransport:1`）；3 秒搜索窗口、500 ms 读超时；持有 Wi-Fi 组播锁 |
| LOCATION 解析 | `SsdpProtocol.kt:39-52` | 从响应头提取 `LOCATION` |
| 设备描述解析 | `DeviceDescriptionParser.kt:11-48`、`MiniXml.kt` | 只接受 `MediaRenderer:1` 且含 `AVTransport` 服务 `controlURL` 的设备；提取 UDN、friendlyName、manufacturer、modelName、`connectionManagerUrl` |
| 地址修正 | `DeviceDescriptionParser.kt:76-98`、`114-130` | 拒绝过期 `URLBase`，把 `controlURL` 主机改写为 SSDP `LOCATION` 可达地址（修正 `ip6-localhost` 等） |
| 编码兼容 | `AndroidCastDiscovery.kt:78-90` | 按 XML 声明编码解码，支持 GB18030/GBK |

**代码事实瑕疵**：`SsdpProtocol.kt:43` 写的是 `if (!first.startsWith("HTTP/1.") && !first.startsWith("NOTIFY ")) return null`，即实际**接受** `NOTIFY` 公告，与第 36-37 行注释「keeps `NOTIFY` announcements out」矛盾。这不是安全问题（SSDP NOTIFY 本可作为发现补充），但文档与实现不一致，应修正注释或过滤策略。

**测试覆盖**：`SsdpProtocolTest` 5 项、`DeviceDescriptionParserTest` 11 项（含相对 URL、stale URLBase、ip6-localhost、嵌入式设备、无 AVTransport 拒绝、坏 XML）。

### 1.3 音频投放与本地代理流

| 环节 | 代码位置 | 实现事实 |
| --- | --- | --- |
| 曲目解析 | `CastFeatureFactory.kt:30-42` | `PlaybackProviderSourcePort.resolveTrack` 得到含真实 URL 与鉴权 `headers` 的曲目，猜测 MIME 后封装为 `CastStreamSource` |
| 代理发布 | `AndroidCastStreamServer.kt:41-47`、`92-125` | 绑定 `0.0.0.0`，路径仅 `/stream/<token>/<sid>/audio.<ext>`；token 不匹配 403，sid 已失效 404；`token`/`sid` 为 16 位随机十六进制 |
| 上游拉取 | `AndroidCastStreamServer.kt:140-185` | 以 `HttpURLConnection` 带 provider headers 拉上游，透传 `Range` / `If-Range` / `206` / `Content-Range` / `Accept-Ranges`，输出 `contentFeatures.dlna.org` |
| SOAP 传输 | `AndroidCastTransport.kt:17-44`、`91-119` | `SetAVTransportURI` / `Play` / `Pause` / `Stop` / `GetTransportInfo`；非 2xx 提取 `errorCode` / `errorDescription` 抛异常；局域网明文 HTTP 用裸 Socket，不放宽 App 全局明文策略 |
| DIDL 元数据 | `DlnaProtocol.kt:114-140` | `<upnp:class>object.item.audioItem.musicTrack</upnp:class>` + 标题/歌手/专辑/时长/MIME/DLNA profile |
| 推送会话 | `CastController.kt:196-238` | `pushMutex` 串行化；先 publish 再 `setUri`，成功后才 release 旧流；记录 `pushedKey`/`pushedTrackId` |

**测试覆盖**：`DlnaProtocolTest` 14 项、`CastControllerTest` 19 项（首投、切歌、暂停语义、STOPPED 误报、位置卡住、队列播完、单曲重推、双信号并发、暂停态切歌）。

### 1.4 暂停恢复与队列连播

- 暂停恢复：`CastController.kt:150-166` 读取 `GetTransportInfo`，`PAUSED` 则 `Play` 否则 `Pause`，并以 `remotePaused` 记住用户意图；`CastFeatureFactory.kt:100-124` 以 `activeDevice != null` 为维度静音手机，停止后还原音量。
- 队列连播：`CastController.kt:247-321` 由 `castPollTicker(2000)` 驱动 `inspectRenderer`；门控条件包括 `rendererStarted`（见过 `PLAYING` 才信 `STOPPED`）、`indicatesEndOfTrack(toleranceMs=2000)`（位置到末尾且连续两次不变）与 `advancing` 互斥；`moveToTheNextTrack` 通过 `currentTrack().id != pushedTrackId` 防止手机已切歌时再 `playNext()`；队列耗尽走 `finishQueue()`。

### 1.5 核心结论：现有音频 DLNA 投屏 ≠ 电视同步歌词

**明确结论：现有音频 DLNA 投屏不能视为已经实现电视同步歌词。**代码事实依据：

1. `DlnaProtocol.buildDidlItem` 固定生成 `object.item.audioItem.musicTrack`，只向电视投递一个音频 URI；DLNA/UPnP AVTransport 标准没有歌词轨道或歌词同步控制消息。
2. `:feature:cast` 未读取任何歌词数据，也不感知 `core/model` 的 `composeRichLyrics` 时间轴、翻译、罗马音或逐字歌词；没有当前句/下一句/逐字高亮投影。
3. `CastUi.kt:224-264` 依据 `DlnaProtocol.sinkSupportsVideo` 显示「支持视频，可投放歌词画面」，但仓库中**没有任何把视频或歌词画面推送到电视的实现**；UI 文案超前于代码，属于误导性提示。
4. 现有能力探测 `sinkProtocolInfo` 的结果仅用于 UI 展示，未参与任何歌词或视频投递决策。
5. 不存在二维码、临时歌词会话、电视端接收端或同步误差控制机制。

因此电视同步歌词当前状态为 **NOT_IMPLEMENTED**；音频 DLNA 投屏为 **IMPLEMENTED_UNVERIFIED_ON_REAL_TV**（49 项 JVM 单测通过，真机未验）。

---

## E2 真实电视验收条件与失败分类

### 2.1 真实设备资源核验

执行命令（Git Bash，`MSYS_NO_PATHCONV=1`）：

```
D:/Android/SDK/platform-tools/adb.exe devices -l
```

实际输出：`List of devices attached`（下方为空），退出码 0。

**结论：本机未连接任何 ADB 设备，也没有可确认的真实电视 / 音响 / 投屏接收端资源。** 所有依赖真实电视的验收项一律标记 `RESOURCE_BLOCKED / NOT_RUN`；**不宣布电视兼容性 GO**，不通过模拟器、假端口或静态推断替代真机结论。

### 2.2 失败分类审计

要求的六类失败与现有代码对应关系：

| 失败类别 | 现有代码是否显式区分 | 代码事实 |
| --- | --- | --- |
| `PLAYBACK_COMPLETED` | 否 | `CastController.kt:267-289` 将 `STOPPED`/位置卡住一律当作「播完」，无独立事件类型 |
| `RENDERER_STOPPED` | 否 | `CastPorts.kt:38-39` `isStopped` 把 `STOPPED` 与 `NO_MEDIA` 合并，未区分停止原因 |
| `FORMAT_UNSUPPORTED` | 否 | `SinkProtocolInfo` 仅展示（`CastUi.kt`、`CastController.kt:105-116`），未做投屏前准入校验，也无格式不支持分类 |
| `URI_FAILED` | 否 | 代理流 404/403 或上游失败时，电视常见上报 `NO_MEDIA`/`STOPPED`，代码无对应识别 |
| `DECODE_FAILED` | 否 | 无解码失败信号通道；`AndroidCastTransport.kt:111-117` 仅识别 SOAP 同步返回的非 2xx |
| `NETWORK_INTERRUPTED` | 否 | `CastController.kt:268` `runCatching { ... }.getOrNull() ?: return` 静默吞掉 SOAP 异常；`CastStatus` 仅 `Idle/Discovering/Casting/Error` 四态 |

**「电视不支持某种音频格式或读取失败时，是否被错误识别成正常播放结束而错误推进播放队列」——代码事实结论：是，存在该缺陷，且项目文档已承认。**

具体路径：
1. 若失败发生在 `SetAVTransportURI` / `Play` 同步 SOAP 调用阶段，`CastController.kt:223-227` 捕获异常并 `fail("投屏失败：...")`，此路径**不会**推进队列。
2. 若 SOAP 调用被电视接受，但电视随后因格式不支持（如 FLAC 容器）或代理流读取失败而停止，电视通常先回 `TRANSITIONING`/短暂 `PLAYING`，然后回 `STOPPED` 或 `NO_MEDIA`。一旦 `rendererStarted = true`（`CastController.kt:273`），`inspectRenderer` 在 `CastController.kt:287-288` 执行 `if (!snapshot.isStopped) return; moveToTheNextTrack(device)`，把失败**误判为正常播完并调用 `playNext()` 错误推进队列**。
3. `docs/cast-dlna.zh-CN.md:118` 已明确记载：「电视端播放失败（例如不支持该容器的 FLAC）时，手机上只能看到状态停在 `STOPPED`，会被当作播完并推进到下一首。」

**改进建议（本轮按任务约束未改动 `DefaultCastController` 的 DLNA 逻辑，避免破坏既有 49 项测试）：**
- 在 `CastTransportSnapshot` 增加可选 `transportError` / `soapFaultCode` 字段与 `CastFailureKind` 枚举，区分上述六类，保持既有构造签名默认值不变。
- 在 `inspectRenderer` 中，对 `STOPPED`/`NO_MEDIA` 结合「是否已观察到位置前进」「距上次 `PLAYING` 的时长」「失败前是否出现 SOAP fault」做判定：只有观察到有效位置推进或接近 `durationMs` 才判 `PLAYBACK_COMPLETED`；否则判 `FORMAT_UNSUPPORTED` / `URI_FAILED` / `DECODE_FAILED` / `RENDERER_STOPPED`，停止自动推进并给出可读错误，而非静默跳歌。
- 连续 SOAP 失败累计到阈值后判 `NETWORK_INTERRUPTED`，暂停自动推进并提示网络检查，而非无限静默跳过。
- 投屏前用已探测到的 `SinkProtocolInfo` 校验 `mimeType`；探测结果缺失时保持现有「先尝试」策略，避免回归。
- 新增对应单元测试覆盖六类失败，再进入真机验证。

### 2.3 D2 真机验收清单（12 项，全部 NOT_RUN）

| # | 验收项 | 判定标准 | 状态 |
| --- | --- | --- | --- |
| 1 | 局域网 SSDP 发现真实电视/音响 | 家庭 Wi-Fi 下能搜到并正确显示设备名与地址 | `RESOURCE_BLOCKED / NOT_RUN` |
| 2 | `controlURL` 主机修正在真实设备生效 | 点击设备后首次 SOAP 调用成功，无 `ip6-localhost` 类失败 | `RESOURCE_BLOCKED / NOT_RUN` |
| 3 | 音频首投出声 | `SetAVTransportURI` + `Play` 后电视发出对应曲目的声音 | `RESOURCE_BLOCKED / NOT_RUN` |
| 4 | 代理流 Range / 拖动进度 | 电视拖动进度条后能从正确位置续播 | `RESOURCE_BLOCKED / NOT_RUN` |
| 5 | 暂停 / 恢复语义 | 手机面板暂停后电视静音，恢复后从断点继续 | `RESOURCE_BLOCKED / NOT_RUN` |
| 6 | 队列连播与防跳两首 | 一首结束后自动接下一首，手机已切歌时不重复推进 | `RESOURCE_BLOCKED / NOT_RUN` |
| 7 | 手机静音与音量还原 | 投屏期间手机无外放，停止后恢复原音量 | `RESOURCE_BLOCKED / NOT_RUN` |
| 8 | 六类失败分类正确性 | 格式不支持 / URI 失败 / 解码失败 / 网络中断均不误判为正常播完、不错误推进队列 | `RESOURCE_BLOCKED / NOT_RUN` |
| 9 | 电视浏览器打开歌词二维码页面 | 同一家庭 Wi-Fi 下电视浏览器可访问临时歌词页面并展示当前句与下一句 | `RESOURCE_BLOCKED / NOT_RUN` |
| 10 | 歌词同步误差与 30 分钟漂移 | P95 同步误差 ≤ 500 ms，连续 30 分钟无持续漂移 | `RESOURCE_BLOCKED / NOT_RUN` |
| 11 | 切歌自动刷新与逐字歌词真实性 | 手机切歌后电视自动更新；有真实逐字数据时高亮，无数据时明确不伪造 | `RESOURCE_BLOCKED / NOT_RUN` |
| 12 | 不支持浏览器 / 接收端设备的降级 | 电视无浏览器或无法访问时如实提示不支持，不宣称为兼容设备 | `RESOURCE_BLOCKED / NOT_RUN` |

**解除条件**：至少一台可通过 ADB 或局域网确认的真实电视/音响 + 真实家庭 Wi-Fi 环境 + 人工听音与画面核验。在此之前，电视兼容性判定保持 `NOT_RUN`。
