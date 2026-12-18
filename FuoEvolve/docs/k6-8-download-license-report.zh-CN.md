# K6.8 · 下载许可专项报告

## 1. 统一原则（P4）

1. 播放许可与下载许可分开：`playLicense` 只决定能否在线流媒体播放，`downloadLicense` 单独决定是否允许下载。
2. 单曲许可优先于曲库整体描述；逐条 CC/PD 字段先于站点概括说明。
3. 许可缺失或无法解析不得自动认定已授权：`parseStandardCcLicense` 只识别标准 CC/PD，失败返回 null。
4. 署名要求保存并展示：每个 Provider 把来源/作者/许可写入 `license.attribution`。
5. CC BY / BY-SA / BY-NC / BY-ND / CC0 语义不混淆：`commercialUseAllowed`（NC）、`derivativesAllowed`（ND）按 CC 码独立判定。
6. 下载 UNKNOWN 默认拒绝。
7. 播放成功不自动开放下载。
8. 用户本地文件不受在线 Provider 下载许可判断影响（`feature/localmusic` 独立于在线门禁）。

## 2. 门禁实现（单点判定）

`core/model/.../TrackLicense.kt` 的 `evaluateDownloadPermission(track)` 要求以下条件**全部**成立才放行：

```
license.downloadLicense == true
&& license.personalCopyAllowed == true
&& license.platformDownloadAllowed == true
&& downloadPermissionStatus in {ALLOWED_PERSONAL, CONDITIONAL_NONCOMMERCIAL}
&& conditionalOk（CONDITIONAL 时必须 !commercialUseAllowed 且有署名）
```

无 `license` 或 `UNKNOWN` → 直接拒绝，理由为"下载权限尚未核实"。生产代码中不存在任何在线 Provider 写 `downloadLicense=true`（仅测试夹具中有，用于验证门禁可放行合法场景）。

## 3. K6.8 新增来源的许可与下载

| Provider | playLicense 依据 | licenseSource | downloadLicense | status | 结论 |
|---|---|---|---|---|---|
| `yiyin-chinesepop` | 逐条 CC BY / BY-NC-ND / PD | `internet-archive:metadata:licenseurl` | false | UNKNOWN | 可播放、不可下载 |
| `xinghai-historical` | 逐条 CC BY-NC-ND / CC0 / PD mark | `internet-archive:78rpm:licenseurl` | false | UNKNOWN | 可播放、不可下载 |

- 王菲/彭羚商业录音条目带 CC 标签但版权归属存疑：Provider 保留原始许可字段，不宣称版权方官方授权；下载一律拒绝。
- 《余生》CC BY 4.0 允许商业使用与演绎，但**站点条目级许可不等于平台下载条款**，仍保持 UNKNOWN 拒绝，不因播放成功而开放下载。

## 4. K6.7 四个来源复核

`changqing-internetarchive`、`tongyi-wikimedia`、`yuningxi-incompetech`、`fish-music-openmusicarchive` 均为 `downloadLicense=false`、`UNKNOWN`、`platformDownloadAllowed=false`；复核未发现下载路径绕过（见 `k6-8-k67-stability-review.zh-CN.md`）。

## 5. 唯一试听来源

`nianxin-preview`（Apple iTunes Search 30 秒官方试听）不默认启用、不冒充完整曲目；其下载同样拒绝（`downloadPermissionStatus=DENIED`）。用户要求"哪些曲目只能试听"——仅此一处。

## 6. 测试覆盖

- `K67LicenseReviewTest`（K6.7）：Audius/FMA/Scott Buckley/OpenGameArt 许可来源复核。
- `K68ChinesePopAndHistoricalApiTest`：无许可条目不得进入可播放结果；CC 码解析正确（BY-NC-ND）。
- `Core TrackLicenseTest` + `DesktopDownloadRepositoryTest`：门禁条件组合（含 ALLOWED_PERSONAL 夹具才放行），验证 UNKNOWN/DENIED/NC/ND 场景均拒绝。
- K6.8 注册测试断言：`providerTags` 含 `cc:` 与来源身份、`licenseSource` 正确、`downloadLicense=false`。

## 7. 结论

本阶段未放宽任何下载许可：13 目标中所有在线开放来源均为"可播放、不可下载"；新增中文流行与历史录音来源也遵守 UNKNOWN 默认拒绝；本地文件不受影响；署名完整保存。
