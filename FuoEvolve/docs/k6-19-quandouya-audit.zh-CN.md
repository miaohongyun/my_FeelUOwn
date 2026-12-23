# K6.19 任务 C：全豆要 Quandouya 专项审计与接入

## C1 固定上游版本与来源

| 项 | 值 |
| --- | --- |
| 上游 | `https://github.com/pdone/lx-music-source`，分支 `main`，HEAD `6e1489f1657299c2276da6304f10a9a09370c84d` |
| 脚本路径 | `qdy/latest.js`（== `qdy/9.7.js`，blob sha `ef4b4a2f…`） |
| 文件指纹 | 30,371 字节（raw）/ 31,141 字节（含 BOM 差异），SHA-256 `ee8470a3752be598b1215209b6f4ffd7fd53af67d54a8b458cebe110e5610911` |
| 头部声明 | `@name 全豆要[聚合音源]`、`@version 9.7 修复优化版`、770 行；仓库根无 license 字段 |
| 旧版本对照 | `qdy/9.3.js` 31,090 字节（旧版），不可用旧版审查结果替代 9.7 |
| 获取方式 | 代理 `git clone --depth 1` 后 `git cat-file blob HEAD:qdy/latest.js`；未执行脚本 |
| 获取时间 | 2026-12-22（GMT+8） |

原始脚本只保存在仓库外临时审计目录，未进入 FuoEvolve 仓库；不复制脚本代码、不移植其运行时。

## C2 来源链拆解

### C2.1 `SOURCE_HANDLERS` 真实内容（9 个默认 + 2 个可选）

| handler | 名称 | 真实上游 | 平台过滤 | 说明 |
| --- | --- | --- | --- | --- |
| `xinghai` | 星海主 | `https://music-api.gdstudio.xyz/api.php?use_xbridge3=true&loader_name=forest&need_sec_link=1&sec_link_scene=im&theme=light` | 全部 | 实测仅 `source=netease` 可用；tencent/kuwo/kugou 400 `source is not supported` |
| `xinghaiBackup` | 星海备 | `https://music-dl.sayqz.com/api/` | wy/tx/kw（映射表限制） | 实测连接失败 |
| `suyinQQ` | 溯音 QQ | `https://oiapi.net/api/QQ_Music` + 硬编码 `SUYIN_QQ_KEY` | 仅 tx | 凭据禁止复制 |
| `suyin163` | 溯音 163 | `https://oiapi.net/api/Music_163` | 仅 wy | 实测 30.000s/128kbps 试听片段 |
| `suyinSearch` | 溯音搜索 | `https://oiapi.net/api/Kuwo` | 仅 kw | 实测 `code=-2 歌曲搜索失败` |
| `suyinMigu` | 溯音咪咕 | `https://api.xcvts.cn/api/music/migu` | 仅 mg | 实测 `code=502 咪咕接口不可用` |
| `changqingVip` | 长青 SVIP | `http://175.27.166.236/kgqq/qq.php`、`http://175.27.166.236/wy/wy.php`、`https://musicapi.haitangw.net/music/kw.php`、`https://music.haitangw.cc/kgqq/kg.php`、`https://music.haitangw.cc/musicapi/mg.php` | 全部 | 涉 SVIP + 明文裸 IP |
| `nianxinVip` | 念心 SVIP | `https://music.nxinxz.com/kgqq/tx.php`、`http://music.nxinxz.com/wy.php`、`http://music.nxinxz.com/kw.php`、`https://music.nxinxz.com/kgqq/kg.php`、`http://music.nxinxz.com/mg.php` | 全部 | 涉 SVIP + 明文 HTTP，实测 404 |
| `huibq` | Huibq | `HUIBQ_API=""` + `HUIBQ_REQUEST_KEY=""` | 全部 | 空配置，脚本自动跳过 |
| `lingchuan` | 聆川 | `LINGCHUAN_API=""` | 全部 | 空配置，脚本自动跳过 |
| `qsvip` | 汽水 VIP | `https://api.vsaa.cn/api/music.qishui.vip`（失败回退明文 `http://api.vsaa.cn/...`）+ `https://proxy.qishui.vsaa.cn/qishui/proxy` | 独立 source | VIP 权益 + ekey 代理解密，单独入口 |

### C2.2 `buildSourceChain()` 构造规则与过滤

原脚本顺序（代码常量 `UPSTREAM_CHAIN_ORDER` 已在 FuoEvolve 台账中登记）：

```text
xinghai → huibq → suyin163 → suyinQQ → suyinSearch → suyinMigu → lingchuan → changqingVip → nianxinVip → xinghaiBackup
```

`buildSourceChain(platform, isHires, quality)` 实际只用 `platform` 过滤：`suyin163` 仅 wy、`suyinQQ` 仅 tx、`suyinSearch` 仅 kw、`suyinMigu` 仅 mg；`isHires` 与 `quality` 参数**未被使用**（死参数），不参与排序或音质选择。

平台过滤后的链：

| 平台 | 实际链 |
| --- | --- |
| wy | xinghai → suyin163 → changqingVip → nianxinVip → xinghaiBackup |
| tx | xinghai → suyinQQ → changqingVip → nianxinVip → xinghaiBackup |
| kw | xinghai → suyinSearch → changqingVip → nianxinVip → xinghaiBackup |
| kg | xinghai → changqingVip → nianxinVip → xinghaiBackup（无溯音 handler） |
| mg | xinghai → suyinMigu → changqingVip → nianxinVip → xinghaiBackup |

**真正独立上游去重**：`xinghai` 与星澜 `FishAPI`/`gdstudio-wy` 同源；`changqingVip` 与星澜长青海棠同源；`nianxinVip` 与星澜念心同源。有效独立来源远少于 handler 数量。

### C2.3 并发、回退、缓存与映射

| 机制 | 脚本实际 | 核实结论 | FuoEvolve 实现 |
| --- | --- | --- | --- |
| 前几路并发 | `getUrlWithFallback` 对 chain 前 3 路 `Promise.any` 并发 | 同星澜，失败后才顺序；无单后端独立超时（仅 `httpGet` 10s / `httpRequest` 20s） | 统一调度器 `maxConcurrent=3` + `withTimeout(spec.timeout)` + 取消落败请求 |
| 顺序回退 | 第 4 路起逐个尝试，收集 errors | 真实回退；`Promise.any` 不取消落败请求 | 逐后端尝试轨迹 + 失败冷却 |
| 缓存键 / TTL | `buildCacheKey(prefix, songInfo, quality)` = `prefix_歌名_歌手_专辑_音质`，`CACHE_TTL_MS=21600000`（6h）、`CACHE_MAX_SIZE=500`（Map 插入序淘汰） | 仅溯音酷我/咪咕使用；歌名/歌手/专辑做 key 会把同名翻唱混在一起 | 以稳定 `platform:songId` + quality 为 in-flight key；长期缓存交回 `ProviderHttpClient` |
| 歌曲 ID 映射 | `getPlatformSongId()`：kg 用 hash；tx 用 mid 或数字 songid；其他用 songmid/id/rid/hash | 映射方向正确但 fallback 链过长，易跨 ID 类型误用 | 搜索时即固定平台 + ID，解析不再跨类型猜测 |
| 统一歌曲信息 | `normalizeSongInfo()` 把 id/vid/name/artists/album/duration/cover 归一化 | 只是脚本内部对象，不是 FuoEvolve `MusicTrack` | 由 `AggregatePlatformSearch` 直接产出 `MusicTrack` 字段 |
| 汽水搜索/歌词/播放 | `qishuiSearch`（act=search）、`qishuiGetLyric`（act=song）、`qishuiGetUrl`（act=song + ekey 代理） | 三种能力都存在，但属于 **VIP 权益**路径，且含明文 HTTP fallback | 全部隔离，不接入搜索/歌词/播放 |
| 音质映射 | `PLATFORM_QUALITIES` 宣称 24bit/flac/320k/192k/128k；`QUALITY_TO_BR` 把 flac→740、24bit→999；`selectQuality` 就近降级 | 宣称不等于实测：gdstudio 对 br=740/999 返回同一 16bit/44.1kHz FLAC（br=883 声明），且其他平台 400 | 只按实测支持声明 `128k/320k/flac`；无损证据由 E4 单独验证 |

## C3 高风险路径隔离

| 风险 | 脚本位置/值 | 处置 |
| --- | --- | --- |
| 会员/付费绕过 | `qsvip`（汽水 VIP）、`changqingVip`（长青 SVIP）、`nianxinVip`（念心 SVIP）、`getUrlWithFallback` 中把 VIP 后端作为常规回退 | 全部 `RejectedMembershipBypass`，不进入任何回退链；不实现 ekey 代理/代理解密 |
| 硬编码第三方凭据 | `SUYIN_QQ_KEY = oiapi-ef6133b7-****`（值已脱敏） | 仅在报告中溯源，**不复制进 App、不写入台账字符串常量、不写日志** |
| 明文 HTTP | `http://175.27.166.236/kgqq/qq.php`、`http://175.27.166.236/wy/wy.php`、`http://music.nxinxz.com/wy.php`、`http://music.nxinxz.com/kw.php`、`http://music.nxinxz.com/mg.php`、`http://api.vsaa.cn/api/music.qishui.vip` | 逐一评估后全部拒绝；不放宽全局 cleartext 策略；音频 CDN 的 http URL 仅做白名单内 https 升级 |
| 试听当完整曲目 | `suyin163`（oiapi Music_163）30.000s/128kbps | `RejectedPreviewOnly`，不进入完整曲目回退链 |
| 接口失效/来源不明 | `xinghaiBackup` 连接失败、`suyinMigu` 502、`suyinSearch` code -2、`huibq`/`lingchuan` 空配置 | 全部隔离；不因脚本注释或宣称就放行 |
| 凭据落日志 | 脚本错误字符串拼接可能包含 URL query | FuoEvolve 只记录 `AggregateUrlPolicy.redact()` 结果与失败分类，播放 URL 的 vkey 不进日志/报告 |

**不把整个项目丢弃**：保留可审计的来源链结构、平台 ID 映射、失败分类与诊断能力；**也不因有高风险代码就放行全部代码**：只有 `qdy-gdstudio-wy` 进入合规接入集。

## C4 FuoEvolve 全豆要适配器接入说明

- 模块：`provider/quandouya`；Provider ID：`quandouya-aggregate`；Factory：`QuandouyaProviderFactory`。
- 合规后端：`qdy-gdstudio-wy`，即星海主 API 的无签名干净部分（仅 wy 平台）；`upstreamKey=gdstudio-api-php`，与星澜同源，E3 去重只计 1 个独立来源。
- 独立实现 `QuandouyaSourceChain.Executor`，不依赖星澜模块；后端级诊断包含 `sourceId`/`backendId`/`upstreamKey`/失败分类，可单独定位全豆要来源链故障。
- 搜索与播放分离评价；`resolve()` 输出声明级质量，不做无损声明；不加入默认启用集合。
- 测试：`provider/quandouya/src/commonTest`（MockEngine：台账隔离/会员路径拒绝/同源去重/解析不泄漏 vkey）；`src/desktopTest` 真实网络 opt-in（见任务 E 报告）。
