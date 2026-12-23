# K6.21 任务 E：电视歌词方案评估与临时会话安全原型（E3）

- 基线 HEAD：`05a57546e47a360dd1d4d638e20fd6d45f922106`（K6.20）
- 原型状态：**安全架构原型 PASS（JVM 单测通过）；真实电视兼容性 NOT_RUN / 不宣布 GO**
- 约束遵循：不新建 Gradle 模块、不改现有 `DefaultCastController` 的 DLNA 逻辑、不改依赖方向、不放宽 TLS/SSRF/明文 HTTP、不开放不必要局域网服务、不暴露音源真实地址与凭据、不伪造逐字歌词。

---

## 1. 四种电视歌词方案评估

| 方案 | 可行性 | 中国大陆普通家庭用户落地性 | 主要风险 | 结论 |
| --- | --- | --- | --- | --- |
| **A. DLNA 音频 + 独立歌词接收端** | 低 | DLNA/UPnP AVTransport 无歌词轨道或同步控制消息；需电视厂商私有协议或另装电视端 App，生态碎片化 | 无标准、无法保证跨品牌 | 不采用 |
| **B. 手机局域网歌词网页接收端（推荐优先研究）** | 高 | 电视浏览器普遍具备；无需电视装 App；二维码一扫即开；手机仍是播放与歌词时钟 | 需电视有浏览器且同 Wi-Fi、AP 隔离会阻断、不同电视浏览器对局域网明文 HTTP 支持有差异 | **优先采用（架构原型已实现）** |
| **C. Miracast 屏幕镜像** | 中 | 需电视支持 Wi-Fi Display；手机全屏镜像耗电高、不能息屏、通知会入镜 | 兼容性参差、体验重、非歌词专用 | 不采用为主方案 |
| **D. Google Cast / AirPlay 等正式投放方案** | 低 | Google Cast 依赖 Google 服务框架（中国大陆不可用）；AirPlay 限 Apple 生态；自定义接收端需厂商认证与审核 | 平台封闭、认证不可行 | 不采用 |

**结论**：优先「手机局域网歌词网页接收端」。它把电视端要求降到最低（一个能打开局域网网页的浏览器），同时把安全边界完全收拢在手机侧一个按需开启、一次性授权、带 TTL 的临时歌词会话内。

---

## 2. 架构与数据流

```
手机 FuoEvolve（播放器 + DefaultCastController 音频 DLNA 投屏）
   │
   ├─ 1. 投屏开始/歌词启用时：创建临时歌词会话（sessionId + 一次性授权 token，TTL 10 分钟）
   ├─ 2. 生成二维码：http://<手机局域网地址>:<端口>/lyrics/<sessionId>/authorize/<一次性 token>
   ├─ 3. 播放时钟推进：按当前歌词时间轴构造 TvLyricsSnapshot（仅歌词文本、时间、歌曲身份）
   │     并写入会话最新快照；手机切歌即以新 trackId 覆盖，sequence 递增
   │
   ▼ 二维码
电视浏览器打开授权路径 → 一次性授权换取 receiverToken → 跳转 /lyrics/<sessionId>
   │
   └─ 4. 电视页面按固定间隔仅请求 /lyrics/<sessionId>/snapshot，携带 receiverToken；
         按 sequence 丢弃乱序旧快照，展示当前句、下一句、翻译、罗马音与真实逐字高亮
```

**关键设计点**：
- 音频仍由既有 DLNA 投屏链路负责，歌词由独立临时会话负责；两条链路共用手机播放时钟，互不改变既有依赖方向。
- 「手机切歌后电视自动更新」由 `publishSnapshot` 覆盖式刷新 + `sequence` 单调递增保证，电视端取到新 `trackId` 即整体重绘。
- 同步误差控制：快照携带 `positionMs` 与 `emittedAtMs`（单调时钟），电视端以 `positionMs + (now - emittedAtMs)` 估算当前进度，避免把网络往返算进歌词时间；建议轮询间隔 250~500 ms，并按播放状态做漂移校正。
- 授权与过期：二维码中的授权 token 只能消费一次；TTL 到期后会话与快照一并清理；停止投屏时主动 `invalidate()`；单会话绑定，新会话使旧会话失效。
- 不暴露音源真实地址与凭据：快照模型与 `toJson()` 只含展示字段，不含 URL、headers、Cookie、vkey；歌词服务不做任何上游拉取。
- 不把歌词服务变成通用局域网代理：路径白名单仅 `/lyrics/<sessionId>`、`/snapshot`、`/app.js`、`/style.css` 与一次性授权路径；`sessionId` 与 token 段限定小写十六进制，天然拒绝路径穿越；拒绝任何查询参数、任意 URL、代理路径与凭据特征。

---

## 3. 原型实现（`:feature:cast` 内新增，未新建模块）

| 文件 | 职责 |
| --- | --- |
| `feature/cast/src/commonMain/kotlin/org/feeluown/mobile/TvLyricsSnapshot.kt` | `TvLyricsWord` / `TvLyricsLine` / `TvLyricsTrackIdentity` / `TvLyricsSnapshot` 与 `toJson()`；无逐字数据时 `currentWords` 为空、`hasWordTiming=false`，绝不插值伪造 |
| `feature/cast/src/commonMain/kotlin/org/feeluown/mobile/TvLyricsSession.kt` | `TvLyricsSessionManager`：会话 ID 与一次性授权 token 生成、TTL 过期、失效清理、单会话绑定、授权与请求校验、快照发布/读取 |
| `feature/cast/src/commonTest/kotlin/org/feeluown/mobile/TvLyricsSessionTest.kt` | 会话过期、一次性授权、跨会话/错误 token 拒绝、路径白名单、代理与凭据拒绝、切歌更新、主动失效 |
| `feature/cast/src/commonTest/kotlin/org/feeluown/mobile/TvLyricsSnapshotTest.kt` | 字段完整性、逐字歌词缺省不伪造、真实逐字数据保留、JSON 转义与凭据不外泄 |

代码风格对齐现有 `feature/cast`：2 空格缩进、函数级中文 KDoc、`commonMain` 仅用 Kotlin stdlib（`kotlin.time.TimeSource`、`kotlin.random.Random`），零新增依赖。

**生产落地前必须补齐的宿主侧工作**（本原型不含，保持边界）：
1. 注入平台安全随机源（Android `SecureRandom` / iOS `SecRandomCopyBytes`）替代 `Random.Default`。
2. 在现有投屏代理流 HTTP 服务上按路径白名单挂载歌词路由（或按需开启一个仅限歌词路径的短时监听），复用 `TvLyricsSessionManager.validateRequest` 决定是否响应；不新增常驻局域网服务。
3. 二维码生成、电视端 HTML/CSS/JS 页面与轮询/漂移校正逻辑。
4. 投屏停止与会话过期时调用 `invalidate()` / `purgeExpired()`，并释放监听。

---

## 4. 安全边界核对

| 纪律 | 原型落实 |
| --- | --- |
| 不新建 Gradle 模块 / 不重新引入万能 Repository/Controller | 仅在 `:feature:cast` 内新增 2 个生产文件 + 2 个测试文件 |
| 不把业务逻辑塞入 shared / 不破坏依赖方向 | 原型零新增依赖，仅用 stdlib；未修改任何现有文件或 `build.gradle.kts` |
| 不放宽 TLS/SSRF/明文 HTTP | 歌词服务只下发本地静态内容，不发起任何外部请求 |
| 不开放不必要局域网服务 | 仅按需单会话、路径白名单；本原型不启动监听，由宿主复用现有端口 |
| 不把歌词服务变成通用局域网代理 | `ProxyAttempt` 拒绝 `://`、`/proxy`、`/fetch`、`/stream`、`url=`、`..` 等；`SensitivePayload` 拒绝任何 query 与凭据词 |
| 不暴露音源真实地址与凭据 | 快照模型无 URL/headers 字段；`toJson()` 测试断言不含 `http`、`cookie`、`vkey`、`headers` |
| 不伪造逐字歌词 | 无逐字数据时 `currentWords=[]`、`hasWordTiming=false`，JSON 明确输出空数组与 false |
| 临时会话授权与过期 | 一次性 token 消费即失效、TTL 过期、主动 `invalidate()`、单会话绑定、过期清理 |
| 证据脱敏 | 报告与证据不含客户端 IP、真实播放 URL query/vkey、Cookie、Token |

---

## 5. 验收指标与判定

| 指标 | 目标 | 当前状态 |
| --- | --- | --- |
| 安全架构原型单测 | 全通过、覆盖过期/授权拒绝/切歌/逐字缺省/安全边界 | 见第 6 节实际执行结果 |
| P95 同步误差 | ≤ 500 ms | `NOT_RUN`（需真实电视） |
| 连续 30 分钟无持续漂移 | 无单调累积偏差 | `NOT_RUN`（需真实电视） |
| 切歌正确刷新 | 手机切歌后电视自动更新 | 原型单测 PASS；真机 `NOT_RUN` |
| 不伪造逐字歌词 | 无数据时明确为空 | 原型单测 PASS |
| 不支持浏览器/接收端设备 | 如实标记不支持 | 真机 `NOT_RUN` |

**总判定**：原型仅算「安全架构原型 PASS」；由于本机 ADB 无设备、无真实电视资源，**不宣布电视兼容性 GO**。

---

## 6. 测试实际执行结果

执行命令（未使用缓存增量，`:feature:cast:desktopTest` 实际执行）：

```bash
cd E:/mypro/.wb_d_ws/FuoEvolve && env -i PATH="$PATH" JAVA_HOME="D:/Soft/Java/jdk-17.0.5" ANDROID_HOME="D:/Android/SDK" ANDROID_SDK_ROOT="D:/Android/SDK" HOME="/c/Users/alum" USERPROFILE="C:\\Users\\alum" TEMP="C:\\Users\\alum\\AppData\\Local\\Temp" TMP="C:\\Users\\alum\\AppData\\Local\\Temp" LOCALAPPDATA="C:\\Users\\alum\\AppData\\Local" APPDATA="C:\\Users\\alum\\AppData\\Roaming" ./gradlew :feature:cast:desktopTest --rerun --no-daemon --max-workers=1 --console=plain -Dkotlin.compiler.execution.strategy=in-process -I scripts/k6-16-test-jvm.init.gradle.kts
```

结果：`BUILD SUCCESSFUL`（退出码 0），共 **66 项通过、0 失败、0 跳过、0 错误**；首轮 4 项失败已定位并修复后重跑通过。

| 测试类 | 用例数 | 失败 | 说明 |
| --- | --- | --- | --- |
| `CastControllerTest` | 19 | 0 | 既有 DLNA 逻辑回归 |
| `DeviceDescriptionParserTest` | 11 | 0 | 既有设备描述解析 |
| `DlnaProtocolTest` | 14 | 0 | 既有协议工具 |
| `SsdpProtocolTest` | 5 | 0 | 既有 SSDP |
| `TvLyricsSessionTest`（新增） | 13 | 0 | 会话过期、一次性授权、跨会话/错误 token 拒绝、路径白名单、代理与凭据拒绝、切歌更新、主动失效 |
| `TvLyricsSnapshotTest`（新增） | 4 | 0 | 字段完整性、逐字缺省不伪造、真实逐字保留、JSON 转义与凭据不外泄 |
| **合计** | **66** | **0** | 新增 17 项，既有 49 项全部回归通过 |

另执行 `:feature:cast:checkCastFeatureBoundaries`：`BUILD SUCCESSFUL`，新增文件未触发禁止符号或依赖方向违规。

结构化证据见 `docs/evidence/k6-21/tv-lyrics-prototype-tests.json`。
