# K6.6 中国大陆网络验收结果与阻塞说明

## 1. 结论

**未完成中国大陆家庭 Wi-Fi / 移动数据验收。** 本阶段只有"本机直连"证据，不能替代大陆网络结论。

本机存在代理/TUN 环境变量：

- `HTTP_PROXY=http://127.0.0.1:53525`
- `HTTPS_PROXY=http://127.0.0.1:53525`

`scripts/k6-6-acceptance.sh` 全程使用 `curl --noproxy '*'`，ffmpeg 通过 `env -u http_proxy -u https_proxy -u HTTP_PROXY -u HTTPS_PROXY -u all_proxy -u ALL_PROXY` 清除代理后执行；报告记录的是真实出口 IP（非 `127.0.0.1`）。

## 2. 本机直连结果（2026-12-17 12:43:52）

报告：`build/k6-6-acceptance/20261217-124352-desktop.txt`，汇总 `PASS=28 FAIL=0 SKIP=0 PENDING=0`。

| 来源 | 搜索/详情 remote_ip | 音频 remote_ip | 音频响应 | ffmpeg |
|---|---|---|---|---|
| Audius（长青） | 104.18.25.162 | 172.64.190.1 | 206 `audio/mpeg` 16B | 2s 成功 |
| Free Music Archive（长青第二来源） | 172.67.73.168 | 104.26.10.182 | 206 `audio/mpeg` 16B | 2s 成功 |
| ccMixter（星澜） | 109.236.89.136 | 109.236.89.136 | 206 `audio/mpeg` 16B | 2s 成功 |
| open.audio（元力菌） | 135.181.165.35 | 154.49.215.115 | 206 `audio/ogg` 16B | 2s 成功 |
| Scott Buckley（念心完整曲目） | 101.0.115.60 | 101.0.115.60 | 206 `audio/mpeg` 16B | 2s 成功 |
| OpenGameArt（全豆要） | 199.180.155.30 | 199.180.155.30 | 206 `audio/mpeg` 16B | 2s 成功 |
| Apple iTunes 30 秒试听 | 111.6.213.63 | 36.147.69.224 | 206 `audio/x-m4p` 16B | 2s 成功（仅试听） |

生产 Kotlin 解析器 opt-in 测试（`FUOE_REAL_VERIFY=1`，`Proxy.NO_PROXY`）对 FMA / Scott Buckley / OpenGameArt 也完成搜索→重取→Range 206→解码，未使用代理成功冒充直连。

## 3. 明确不可写成"大陆直连"的内容

- 上述真实 IP 只证明**当前主机**直连可达，主机所处网络/运营商未知。
- K6.4/K6.5 中走本机代理成功的结果（例如 `remote=127.0.0.1` 的报告）不能写成直连，更不能写成大陆网络成功。
- ffmpeg 解码 2 秒是本机解码能力验证，不是 App 播放器，不是大陆网络下 60 秒持续播放。
- 中文关键词在 ccMixter / open.audio / FMA 返回空是内容覆盖问题，不可推断为大陆网络阻断。

## 4. 直连探测中不可达/受限的候选来源

`--noproxy '*'` 下超时或拒绝：`archive.org`、`api.openverse.org`、`commons.wikimedia.org`、`api.deezer.com`、`soundcloud.com`、`bandcamp.com`、`audiomack.com` 等社区站点；`www.loc.gov` 403 Cloudflare；`api.musopen.org` 404；`freesound.org` 401；`chosic.com` / `pixabay.com` 403；`purple-planet.com` 202；`free-stock-music.com` 404。走本机代理可通的结果未计入直连证据。

## 5. 待补验清单

1. 中国大陆家庭 Wi-Fi：新装默认 11 源，逐源搜索、播放 ≥60 秒、暂停/继续/切歌、锁屏后台、断网恢复。
2. 中国大陆移动数据（4G/5G）：同上；记录运营商、DNS、HTTPS 证书、Range 支持、失败提示。
3. Wi-Fi ↔ 移动数据切换：确认播放恢复或真实错误提示，不静默假成功。
4. 与本机直连报告逐项对比 remote_ip 与延迟；如大陆不可达，必须如实记录并提供错误界面证据。
5. 未执行的项写"未执行"，不得用本机直连或代理结果替代。
