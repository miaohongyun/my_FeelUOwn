# K6.20-B LX Music 生态音源脚本审计

- 日期：2026-12-23
- 审计对象：`https://github.com/pdone/lx-music-source`（克隆于本机临时目录，不入库）
  - 提交：`6e1489f1657299c2276da6304f10a9a09370c84d`（2026-12-21 20:45:53 +0800）
  - 范围：仓库内全部 18 个音源脚本（`*/latest.js`）
- 方法：静态扫描（脚本头/许可证/硬编码凭据/卡密/混淆/Base64/crypto-js/全部 URL 主机）+ 逐个候选低频真实网络探测（每个候选 1–3 次，单请求，不做高频重试、不切换代理/IP）。
- 原始记录：`docs/evidence/k6-20/lx-static-audit.json`、`candidate-probe.json`、`candidate-probe-extra.json`（均已脱敏；**不包含任何脚本内嵌凭据、卡密、真实播放 URL query 或 vkey**）。
- 约束：脚本内嵌的第三方秘密字面值一律不复制进 App、报告与证据；凡需凭据/卡密/会员的脚本或后端不进入生产启用名单；不因脚本能在 LX Music 运行就认定可合法稳定集成。

## 1. 18 个脚本静态审计总表

| # | 脚本 | 版本 | 字节 | SHA-256 前缀 | 风险标记 | 主机数 | 许可证 | K6.20 处置 |
|---|---|---|---|---|---|---|---|---|
| 1 | 长青SVIP音源 | 1.3.0 | 27,654 | `f8763a36c820` | vip | 2 | 无 | 隔离（SVIP/会员） |
| 2 | 豆包定制[聚合音源] | 11.11 | 63,077 | `460ca72fd484` | hardcoded_key, kajimi, vip, trial | 15 | 无 | 隔离（内嵌凭据 + 聚合重复） |
| 3 | 非常刀 | v5 | 18,288 | `413c140f68f3` | hardcoded_key | 12 | 无 | 隔离（内嵌凭据；逐后端均重复/需凭据） |
| 4 | fish_music | 1.10.0 | 613,841 | `a227c9a0cb74` | obfuscated | 3 | 无 | 隔离（613KB 混淆） |
| 5 | 野花🌷 | 1 | 10,062 | `a3b460cc2028` | obfuscated | 0 | 无 | 隔离（混淆，未解析出后端） |
| 6 | 野草🌾 | 1 | 9,181 | `6c08b3c7284a` | obfuscated | 0 | 无 | 隔离（混淆，未解析出后端） |
| 7 | 𝖧౿ᥣᥣ𝗈 Ԝ𝗈𝗋ᥣᑯ | 260925 | 21,965 | `510d033e97f9` | 无 | 10 | 无 | 隔离（后端均不可达/需签名） |
| 8 | 幻音音源 | v3 | 7,625 | `4056449cbf58` | 无 | 2 | 无 | 隔离（仅 xcvts/sayqz，与已审重复/不可用） |
| 9 | Huibq_lxmusic源 | v1.2.0 | 2,816 | `4d8e98bcbe80` | hardcoded_key | 1 | 无 | 隔离（硬编码 key + onrender 超时） |
| 10 | HYWmusic_公益版 | v1.3.2 | 24,727 | `92d0e092bb0a` | hardcoded_key, kajimi, obfuscated | 5 | MIT | 隔离（内嵌 secret/卡密） |
| 11 | 杰翔聚合音源 | 2.4.8 | 85,115 | `6aa9009ad153` | hardcoded_key, vip, trial | 51 | MIT | 隔离（内嵌凭据 + 大量重复后端；拆出候选逐个探测） |
| 12 | 聚合API接口 (CF) | 3 | 1,000 | `609bdfbe0555` | 无 | 1 | 无 | 隔离（契约不匹配，见 §3.3） |
| 13 | 轻量音源（四平台多源并行） | 2.1.0 | 26,892 | `7fb994262bc5` | kajimi, trial | 16 | MIT | 部分接入（xunhuisi / bileizhen 经独立探测确认后接入；其余隔离） |
| 14 | 溯音音源 | v1 | 18,238 | `2f3a4181468f` | hardcoded_key | 2 | 无 | 隔离（内嵌凭据 + oiapi 试听） |
| 15 | 星海音乐源 | v3.2.23 | 26,150 | `9d6b0e095a96` | hardcoded_key, kajimi | 5 | 仅供学习交流，请支持正版 | 部分接入（`yy.kxwa.top` 无凭据公开接口，经探测确认后接入；chksz 需 apikey 隔离） |
| 16 | 星澜聚合音源 (StellarWave) | v4.0.2 | 76,028 | `a045c661d0e8` | hardcoded_key, kajimi, vip, trial | 16 | MIT（脚本头另有冲突） | K6.19 已审；本轮复核沿用既有隔离结论 |
| 17 | lx-玉宁熙-Pro | v1.2.5 | 144,647 | `be5f3d96a2ca` | 无 | 0（未解析出） | 无 | 隔离（未解析出 HTTPS 后端；脚本声明 2 秒内最多 4 次请求） |
| 18 | 全豆要[聚合音源] | 9.7 | 31,141 | `c2e495e0e1a5` | hardcoded_key, vip | 13 | 无 | K6.19 已审；本轮复核沿用既有隔离结论 |

> 说明：`latest.js` 与发布版文件可能仅头注释不同（例如星澜 4.0.2.js 在 K6.19 的 SHA-256 为 `d186346c…`，仓库 `latest.js` 为 `a045c661…`）；本表按仓库实际文件计算。所有 SHA 与主机清单均在证据 JSON 中，主机名仅用于审计，不构成访问授权。

## 2. 关键结论：真正新增的独立上游

经过对全部脚本后端域名的去重与逐个低频探测，**只有 3 个 API 运营方（3 个 `upstreamKey`）同时满足「无内嵌凭据、HTTPS、返回真实完整曲目音频、与 K6.19 的 gdstudio/vkeys 不同」**：

| 新上游 | API 主机 | 平台 | 证据 | 公开条款 | 分类 |
|---|---|---|---|---|---|
| `xunhuisi-store` | `api.xunhuisi.store` | QQ 音乐 AAC(m4a)（上游标签 320kbps，K6.20-G ffprobe 实测约 192kbps AAC-LC） | 3 首不同歌曲均返回 `isure6.stream.qqmusic.qq.com/*.m4a`，Range 206 `audio/mp4`，`Content-Range` 6.5–7.3MB | 未找到公开条款 | B 类（仅注册，不默认启用） |
| `bileizhen-top` | `api.bileizhen.top` | 网易云 128k/320k/flac | 302 跳转 `m701/m801.music.126.net`（http，可升级 HTTPS）；standard Range 206 `audio/mpeg` ID3；lossless 完整 33,379,113 字节 `fLaC`，ffprobe 44.1kHz/16bit/2ch，ffmpeg 全流解码 rc=0 | 未找到公开条款 | B 类（仅注册，不默认启用） |
| `xinghai-kxwa` | `yy.kxwa.top` | 网易云 128k/320k/flac；酷狗 320k | wy 320k Range 206 `audio/mpeg` 12,087,507 字节；wy flac 声明 `br=883864`；kg 320k 升级 HTTPS 后 Range 206 `audio/mpeg`；响应 `service=unified`，notice 声明第三方调用受总体 QPS 限制、需标注来源 | 脚本声明「仅供学习交流，请支持正版」；接口 notice 要求标注来源 | B 类（仅注册，不默认启用） |

其余候选逐项结论见 §3；既有 `gdstudio-api-php`、`vkeys-api` 仍为 K6.19 的两个独立上游，详见 `k6-20-existing-upstream-stability.zh-CN.md`。

## 3. 候选后端逐个探测结果

### 3.1 已接入（经 K6.20 适配器 `publicweb-aggregate` 接入，默认不启用）

| 候选 | 接口契约（仅记录路径，不含凭据） | 探测结果 | 结论 |
|---|---|---|---|
| xunhuisi QQ | `GET /API/QQMusic/Song.php?mid={mid}&type=json` | HTTP 200，`code 200`，`quality: M4A高品质(320kbps AAC)`，`music_url` 位于 `isure6.stream.qqmusic.qq.com` `.m4a`；3 曲 Range 206 `audio/mp4`；`/API/Netease/Song.php`、`/API/Kugou/Song.php` 均 404 | 接入 `xunhuisi-qq`（仅 QQ） |
| bileizhen 网易云 | `GET /api/netease?id={id}&level={standard\|exhigh\|lossless}` | standard → 302 `m701.music.126.net/*.mp3`；lossless → 302 `m801.music.126.net/*.flac`；HTTPS 升级后 Range 206 `audio/mpeg`（4,835,079 / 33,379,113 字节，magic `fLaC`）；ffprobe 44.1kHz/16bit + ffmpeg 全流解码 rc=0 | 接入 `bileizhen-wy`；302 跳转由适配器手工校验并升级 HTTPS |
| xinghai 网易云/酷狗 | `GET /lx/api/?types=url&source={netease\|kugou}&id={id}&br={128\|320\|740}` | wy 128k/320k mp3 与 flac（883,864bps 声明）均可解析，Range 206；kg 320k 返回 `fsandroid.tx.kugou.com`，HTTPS 升级后 Range 206；`types=search` 返回「缺少歌曲 ID」→ 仅 URL 解析；`source=tencent` 403「该音源仅对认证用户开放」；`source=kuwo` 返回 `yy.kxwa.top/*.php` 中转页（不接入）；`source=migu` 502 | 接入 `xinghai-wy`、`xinghai-kg`；tx/kw/mg 隔离 |

### 3.2 隔离：需要凭据/卡密/认证用户

| 候选 | 探测结果 | 处置 |
|---|---|---|
| chksz（`api.chksz.top` / `api.chksz.com`） | 旧域名 `api.chksz.top` 全 404（`cp.chksz.top` 首页 200）；`api.chksz.com` 返回 401「缺少 apikey 参数，请先登录并查看个人密钥」 | `DisabledNeedsCredential`（需用户自有 apikey，不内嵌） |
| lzmhhh（`music.lzmhhh.com`） | `POST /api/music/url` → HTTP 401 `{"code":-1,"error":"NEED_PASS"}` | `DisabledNeedsCredential` |
| yaohud（`api.yaohud.cn`） | `/api/music/wyvip` → `code 400`「参数 id 未配置」/ 需 key | `DisabledNeedsCredential` |
| ikunshare（`api.ikunshare.com`） | 需 `X-Request-Key` 卡密，默认关闭 | `DisabledNeedsCredential` |
| 星海 QQ | `source=tencent` → 403「该音源仅对认证用户开放」 | `DisabledNeedsCredential`（不绕过认证） |
| yuafeng（`api-v2.yuafeng.cn`） | 脚本内嵌 apikey（值已脱敏，不复制） | `RejectedEmbeddedSecret` |
| huibq（`lxmusicapi.onrender.com`） | 硬编码 `API_KEY`（值已脱敏）；无 key 探测 10s 超时 | `RejectedEmbeddedSecret` |
| HYWmusic | 内嵌 secret key 与卡密（值已脱敏） | `RejectedEmbeddedSecret` |

### 3.3 隔离：返回 HTML / 空 URL / 中转页 / 契约不匹配 / 不可达

| 候选 | 探测结果 | 处置 |
|---|---|---|
| bugpk（`api.bugpk.com`） | `level=exhigh` 返回 `url: https://music.163.com/song/media/outer/url?id=28815250.mp3`；Range 得到 HTTP 200 `text/html;charset=utf8` 107,191 字节（外链跳转页，不是音频）；standard 首次超时 | `DisabledUnverified`（不达 STREAM_VERIFIED） |
| qjqq（`metings.qjqq.cn`） | `POST /Song_V1` 连续 3 次 `success=true` 但 `data.url` 为空（首次响应仅含封面 `p1.music.126.net`） | `DisabledUnverified` |
| lerd（`api.music.lerd.dpdns.org`） | `/init.conf` 返回 `{code:200,data:{init,update}}`，支持 kg/kw/mg/tx/wy 与 qualitys；但 `POST /{source}` 按 LX 内部 `info` 契约提交均返回 `source not match`（400），带 `source` 字段返回 500；v3 脚本含 303 二次请求逻辑 | `DisabledUnverified`（契约未匹配，不接） |
| yutang（`api.yutangxiaowu.cn`） | `Song_V1` 返回 HTTP 500 | `DisabledUnreachable` |
| kangqiovo（`ncm.kangqiovo.com`） | `POST /Song_V1` 10s 超时 | `DisabledUnreachable` |
| 星海咪咕 | `source=migu` → `code 502`「统一上游请求失败：upstream HTTP 404」 | `DisabledUnreachable` |
| 星海酷我 | 返回 `https://yy.kxwa.top/*.php`（无音频扩展名，疑似中转） | `DisabledUnverified`（不信任中转） |
| fish_music | 613KB 混淆脚本，仅 `m-api.ceseet.me` 等 3 主机，未验证 | `DisabledUnverified` |
| 野花 / 野草 | 混淆脚本，静态未解析出可审计 HTTPS 后端 | `DisabledUnverified` |
| 玉宁熙 | 144KB，未解析出后端域名；脚本头声明「禁止批量下载 2 秒内最多 4 次请求」 | `DisabledUnverified` |
| 豆包 / 非常刀 / 杰翔 | 聚合脚本（含 hardcoded_key / vip / trial 标记）；逐后端拆解后均为 gdstudio、oiapi（试听）、chksz（需 key）、haitang（需签名）、xcvts（需 key）、onrender（超时）等已审重复或不可用项 | `RejectedDuplicateUpstream` |

## 4. 许可证与使用条件核查

- 18 个脚本中仅 4 个带许可证文件/声明：`HYWmusic`（MIT）、`杰翔`（MIT）、`轻量音源`（MIT）、`星澜`（MIT，但 K6.19 已记录脚本头与仓库 LICENSE 冲突）；`星海` 仅写「仅供学习交流，请支持正版」；其余 13 个无任何许可证声明。
- **仓库级 MIT 不等于脚本内调用的第三方 API 获得授权**：本轮接入的 3 个新上游本身均无公开服务条款/授权声明，因此全部归为 `ThirdPartyPublicUnverified` / B 类，不默认启用。
- 未发现任何脚本提供可合法用于「绕过会员/付费/DRM」的公开授权路径；涉及 VIP/SVIP/认证用户的后端一律隔离。

## 5. 结论

1. 18 个 LX 脚本中，**没有发现「公开条件明确、稳定可用」的 A 类新上游**；真正新增且可实际获取完整音频的独立上游为 **3 个（xunhuisi-store、bileizhen-top、xinghai-kxwa）**，均为 B 类（条款未核实、有限流/平台/质量限制）。
2. 未复制任何脚本内嵌凭据；未引入卡密/会员/认证绕过；未接入混淆脚本或返回 HTML/空 URL/中转页的后端。
3. 新增适配器 `provider/publicweb` 只注册不默认启用；`upstreamKey` 与 K6.19 的 `gdstudio-api-php`、`vkeys-api` 互不重复；`xinghai-wy` 与 `xinghai-kg` 共享 `xinghai-kxwa`，按同一上游去重。
4. 由于 `yy.kxwa.top` 响应 `service=unified` 且未公开其上游构成，**其独立性弱于 xunhuisi/bileizhen**：在去重清单中单独标注「聚合实现，是否二次代理未公开」；即使按最宽口径计入，有效独立播放上游最多为 5 个（gdstudio、vkeys、xunhuisi、bileizhen、xinghai），但**其中没有任何一个是 A 类（公开条件明确）**，因此默认体验仍不能依赖它们。
