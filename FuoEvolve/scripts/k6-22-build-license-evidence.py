#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""K6.22-H：生成合法中文音乐目录台账、独立上游去重与固定中文测试集分级证据。

数据来源仅限仓库内已入库的历史证据 JSON/Markdown，不发起新的网络探测、不修改历史文件：
- docs/evidence/k6-21/copyright-admission-ledger.json（35 个候选 + 1 条 K6.20 基线对照行 D3-08）
- docs/evidence/k6-20/upstream-inventory.json（聚合/卡密/内嵌凭据上游清单）
- docs/evidence/k6-20/coverage-cases.json（200 首固定中文测试集逐曲搜索结果与流证据）
- docs/evidence/k6-20/quality-evidence.json（809 条流线路抽样证据）
- docs/k6-20-quality-evidence.zh-CN.md 第 3 节固定样本全流解码与无损验证事实
"""
import csv
import json
import os
from collections import Counter, defaultdict

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), ".."))
EVIDENCE = os.path.join(ROOT, "docs", "evidence")
OUT_DIR = os.path.join(EVIDENCE, "k6-22")
os.makedirs(OUT_DIR, exist_ok=True)


def load_json(rel):
    with open(os.path.join(EVIDENCE, rel), encoding="utf-8") as f:
        return json.load(f)


def dump_json(name, payload):
    path = os.path.join(OUT_DIR, name)
    with open(path, "w", encoding="utf-8", newline="\n") as f:
        json.dump(payload, f, ensure_ascii=False, indent=2)
        f.write("\n")
    return path


def host_of(url_or_domain):
    s = (url_or_domain or "").strip()
    if not s:
        return "unknown"
    if "://" in s:
        s = s.split("://", 1)[1]
    return s.split("/", 1)[0].split("?", 1)[0].lower()


# 1. 构建 17 字段版权目录条目（字段与 feature/providercatalog LicensedCatalogEntry 对齐）
FIELDS_17 = [
    "name", "apiDomain", "operatorName", "isAggregatorRelay", "actualAudioProvider",
    "upstreamKey", "termsSummary", "allowedUsages", "onlinePlayPermission",
    "downloadPermission", "cachePermission", "attributionRequired",
    "commercialUsePermission", "credentialRequirement", "regionRestriction",
    "evidenceUrls", "lastVerifiedAt",
]

entries = []
seen_source_ids = set()

k621 = load_json("k6-21/copyright-admission-ledger.json")
for c in k621["candidates"]:
    cid = c["编号"]
    if cid == "D3-08":
        # K6.20 五个上游单独成条目并去重，基线对照合并行不重复计入
        continue
    old_cls = c["分类"]
    basis = c["结论依据"]
    third_party = c.get("第三方产品使用", "")
    url = c["来源URL"]
    name = c["候选名"]
    haystack = f"{name}\n{basis}\n{third_party}"
    c_risk = False
    if old_cls == "E":
        c_risk = True
        cls = "C"
        cls_reason = "原 E 类：条款明确禁止第三方接入/授权不明/内容不匹配或存在安全风险，按 K6.22 10.3 判 C 拒绝接入"
    elif any(k in haystack for k in ["卡密", "内嵌 secret", "内嵌 apikey", "硬编码 API_KEY"]):
        c_risk = True
        cls = "C"
        cls_reason = "存在卡密或内嵌凭据风险，拒绝接入"
    elif old_cls == "C":
        # 正规商务授权路径（如酷狗曲库开放组件 SDK、咪咕开放平台、TME Connect）未签约前不能作为生产源，
        # 但属于合法合作渠道，不属于绕过/破解，归 B（默认关闭，待取得正式书面授权后重新评级）。
        cls = "B"
        cls_reason = "存在正规商务授权/合作签约路径，但尚未取得覆盖第三方 App 完整在线播放的书面授权，默认关闭"
    elif old_cls == "B":
        cls = "B"
        cls_reason = "许可条件部分明确，但中国大陆直连或现代中文流行覆盖或第三方 App 播放范围存在实质缺口，默认关闭仅研究"
    else:  # D
        cls = "B"
        cls_reason = "仅限官方平台生态或官方跳转/发现，不向本 App 直接开放第三方完整音频流；不绕过，默认关闭"

    api_domain = host_of(url)
    upstream_key = "lic-" + cid.lower()
    online_perm = "ALLOWED" if old_cls == "A" else "UNKNOWN"
    entries.append({
        "catalogEntryId": cid,
        "admissionClass": cls,
        "admissionReason": cls_reason,
        "originalK621Class": old_cls,
        "defaultEnabled": False,
        "officialJumpOnly": old_cls == "D",
        "modernChinesePopCoverageVerified": False,
        "hasBypassOrUnclearCredentialRisk": c_risk,
        "licenseClearanceNote": c.get("许可清晰度", ""),
        "fields": {
            "name": name,
            "apiDomain": api_domain,
            "operatorName": name.split("（")[0][:40],
            "isAggregatorRelay": False,
            "actualAudioProvider": None,
            "upstreamKey": upstream_key,
            "termsSummary": basis[:500],
            "allowedUsages": [],
            "onlinePlayPermission": online_perm,
            "downloadPermission": "UNKNOWN",
            "cachePermission": "UNKNOWN",
            "attributionRequired": None,
            "commercialUsePermission": "UNKNOWN",
            "credentialRequirement": "未获第三方 App 授权；详见条款摘要",
            "regionRestriction": c.get("中国大陆", ""),
            "evidenceUrls": [url] if url.startswith("https://") else [],
            "lastVerifiedAt": c.get("核查日期", "2026-12-23"),
        },
    })

# 补充 K6.20 上游清单中的独立上游与隔离上游，按 upstreamKey 与聚合域名去重
k620_inv = load_json("k6-20/upstream-inventory.json")
# 已在 35 候选中明确覆盖的开放馆藏（如 Commons/IA）避免重复条目
skip_inv_keys = set()
for it in k620_inv["entries"]:
    ukey = it["upstreamKey"]
    tier = it["tier"]
    fwd = it["forwardingLayer"]
    disp = it["disposition"]
    # 卡密 / 内嵌 key / 401 凭据隔离 -> C
    if tier.startswith("E") or tier.startswith("C") and any(
        k in fwd for k in ["卡密", "apikey", "API_KEY", "NEED_PASS", "需 key", "secret", "内嵌"]
    ) or "RejectedEmbeddedSecret" in disp or "DisabledNeedsCredential" in disp:
        cls = "C"
        reason = "需卡密/apikey 或内嵌第三方秘密凭据，或契约不可用被隔离：凭据来源不明/违反访问限制，判 C 拒绝接入"
        c_risk = True
    elif ukey in ("gdstudio-api-php", "vkeys-api", "xunhuisi-store", "bileizhen-top", "xinghai-kxwa"):
        # 5 个 K6.20 技术上可取流上游：无公开授权条款 -> B，默认关闭仅隔离研究
        # 对 xinghai-tx/kw/mg 不单独再建，归并到 xinghai-kxwa 的 upstreamKey 以体现聚合去重
        cls = "B"
        reason = "技术上可取流但无公开授权条款（K6.20 tier B），按 K6.22 默认关闭、仅限隔离证据研究，不得作为合法授权来源"
        c_risk = False
    elif ukey in ("chksz", "lzmhhh", "yaohud", "ikunshare"):
        cls = "C"
        reason = "上游返回 401/400 需 apikey/卡密（凭据不明），隔离拒绝接入"
        c_risk = True
    elif tier.startswith("C"):
        cls = "B"
        reason = "需正规开发者凭据（如 Jamendo client_id）或用户自有服务（Navidrome/WebDAV），条款需逐项确认，默认关闭"
        c_risk = False
    elif tier.startswith("D"):
        cls = "B"
        reason = "仅官方发现/跳转边界，不提供第三方 App 完整音频流授权，默认关闭"
        c_risk = False
    elif tier == "重复" or ukey in ("audius",):
        # 与既有 35 候选或默认来源重复，按独立上游去重合并，不重复计数
        continue
    else:
        cls = "C" if "inner" in fwd.lower() else "B"
        reason = f"K6.20 隔离状态：{disp}（{fwd[:80]}），默认关闭"
        c_risk = cls == "C"

    # 归一化聚合域名（xinghai tx/kw/mg 合并到 xinghai-kxwa 独立上游键）
    norm_ukey = ukey
    norm_domain = host_of(it["apiHost"])
    if ukey in ("xinghai-tx", "xinghai-kw", "xinghai-mg"):
        norm_ukey = "xinghai-kxwa"
        norm_domain = "yy.kxwa.top"

    entries.append({
        "catalogEntryId": "K620-" + ukey,
        "admissionClass": cls,
        "admissionReason": reason,
        "originalK621Class": "K6.20-tier-" + tier,
        "defaultEnabled": False,
        "officialJumpOnly": tier.startswith("D"),
        "modernChinesePopCoverageVerified": False,
        "hasBypassOrUnclearCredentialRisk": c_risk,
        "licenseClearanceNote": "无公开第三方 App 完整播放授权条款" if cls != "A" else "",
        "sharedWithExistingNote": it.get("sharedWithExisting", ""),
        "fields": {
            "name": f"{it['operator']}（{ukey}）",
            "apiDomain": norm_domain,
            "operatorName": it["operator"],
            "isAggregatorRelay": True,
            "actualAudioProvider": ", ".join(it.get("audioHosts", [])) or None,
            "upstreamKey": norm_ukey,
            "termsSummary": f"{fwd}；处置：{disp}；{reason}"[:500],
            "allowedUsages": [],
            "onlinePlayPermission": "UNKNOWN",
            "downloadPermission": "UNKNOWN",
            "cachePermission": "UNKNOWN",
            "attributionRequired": None,
            "commercialUsePermission": "UNKNOWN",
            "credentialRequirement": fwd[:200],
            "regionRestriction": "未经中国大陆零配置直连核实或不可达",
            "evidenceUrls": [],
            "lastVerifiedAt": "2026-12-23",
        },
    })

# 用与 LicensedCatalogAdmissionPolicy 一致的规则做准入复核
C_RISK_KEYWORDS = [
    "绕过会员", "会员绕过", "绕过付费", "付费绕过", "绕过登录", "破解", "卡密",
    "来源不明", "盗用凭据", "解锁会员", "解锁vip", "vip破解", "共享账号池",
]
independent_seen = {}
for e in entries:
    f = e["fields"]
    hay = (f["termsSummary"] + "\n" + f["credentialRequirement"]).lower()
    has_risk = e["hasBypassOrUnclearCredentialRisk"] or any(k.lower() in hay for k in C_RISK_KEYWORDS)
    e["policyRejected"] = e["admissionClass"] == "C" or has_risk
    e["policyProductionCandidate"] = (
        not e["policyRejected"]
        and e["admissionClass"] == "A"
        and len(f["evidenceUrls"]) > 0
        and f["onlinePlayPermission"] == "ALLOWED"
    )
    e["policyDefaultEnabledAllowed"] = False
    ukey = f["upstreamKey"].strip().lower()
    if not ukey:
        ukey = "host:" + host_of(f["apiDomain"])
    independent_seen.setdefault(ukey, []).append(e["catalogEntryId"])

summary = {
    "schema": "k6-22-license-catalog-summary/v1",
    "generatedFrom": [
        "docs/evidence/k6-21/copyright-admission-ledger.json",
        "docs/evidence/k6-20/upstream-inventory.json",
    ],
    "mappingNote": "K6.21 的 A–E 五级与 K6.22 的 A/B/C 三级语义不同：旧 C 类正规商务签约路径（未获授权）映射为 B（默认关闭待授权），旧 E 类禁止/不明条款映射为 C（拒绝接入），卡密/apikey/内嵌秘密凭据映射为 C。",
    "totalEntries": len(entries),
    "classA": sum(1 for e in entries if e["admissionClass"] == "A"),
    "classB": sum(1 for e in entries if e["admissionClass"] == "B"),
    "classC": sum(1 for e in entries if e["admissionClass"] == "C"),
    "policyRejectedCount": sum(1 for e in entries if e["policyRejected"]),
    "productionCandidateCount": sum(1 for e in entries if e["policyProductionCandidate"]),
    "defaultEnabledAllowedCount": 0,
    "independentUpstreamCountAfterDedup": len(independent_seen),
    "deduplicatedGroups": {k: v for k, v in independent_seen.items() if len(v) > 1},
    "modernChinesePopAClassIndependentUpstreams": 0,
    "catalogGo": False,
    "overallProductGo": False,
    "all17FieldsPresent": all(all(k in e["fields"] for k in FIELDS_17) for e in entries),
}

dump_json("license-catalog.json", {
    "schema": "k6-22-license-catalog/v1",
    "fields17": FIELDS_17,
    "summary": summary,
    "entries": entries,
})

# 2. 固定中文测试集：原 200 首原样保留 + 补充缺口样本 40 首（纯音乐/摇滚/民谣/版本）
cases = load_json("k6-20/coverage-cases.json")["results"]
csv_rows = {
    r["caseId"]: r
    for r in csv.DictReader(open(os.path.join(EVIDENCE, "k6-20", "chinese-query-set-200.csv"), encoding="utf-8-sig"))
}
# K6.20 quality doc 第 3 节固定样本全流解码事实：完整解码通过曲目 E1-001（mp3/FLAC/AAC）、E1-005（AAC）
# E1-085 仅解码验证为 78s 试听片段，不计完整 DECODE_VERIFIED。
decode_verified_cases = {"E1-001", "E1-005"}
lossless_format_only_cases = {"E1-001"}  # 16bit/44.1kHz FLAC 全流解码通过但无法排除有损转码
single_sample_lossless_case = "E1-001"  # vkeys quality=10 24/48 FLAC 单次成功不可复现

track_evidence = []
stage_counts = Counter()
for r in cases:
    cid = r["caseId"]
    p = r["playback"]
    attempts = p.get("attempts", [])
    lines = p.get("lines", [])
    stream_url_resolved = any(a.get("kind", "").startswith("RESOLVED") for a in attempts)
    search_identity_matched = bool(r["search"].get("anyIdentityMatch"))
    stream_verified = bool(p.get("streamVerifiedAnyLine")) and any(
        l.get("evidenceLevel") == "STREAM_VERIFIED" and l.get("completeTrack") for l in lines
    )
    dec_verified = cid in decode_verified_cases
    ll_format_only = cid in lossless_format_only_cases
    ll_verified_single = cid == single_sample_lossless_case
    player_verified = False  # 历史证据无真实播放器持续播放验证记录
    device_verified = False  # 无真机/模拟器音频输出确认

    stages = {
        "SEARCH_MATCHED": search_identity_matched,
        "STREAM_URL_RESOLVED": stream_url_resolved,
        "STREAM_VERIFIED": stream_verified,
        "DECODE_VERIFIED": dec_verified,
        "PLAYER_PLAYBACK_VERIFIED": player_verified,
        "DEVICE_OUTPUT_VERIFIED": device_verified,
        "LOSSLESS_FORMAT_ONLY": ll_format_only,
        "LOSSLESS_VERIFIED": ll_verified_single,
    }
    for k, v in stages.items():
        if v:
            stage_counts[k] += 1

    upstream_keys = sorted({l.get("upstreamKey") for l in lines if l.get("upstreamKey")})
    track_evidence.append({
        "caseId": cid,
        "subset": "original-200",
        "category": r["category"],
        "query": r["query"],
        "expectedTitle": r["expectedTitle"],
        "expectedArtist": r["expectedArtist"],
        "expectedVersion": r["expectedVersion"],
        "expectedAlbum": r.get("expectedAlbum", ""),
        "versionKinds": [r["expectedVersion"]] if r["expectedVersion"] != "any" else ["any"],
        "candidateUpstreams": upstream_keys,
        "licenseClassOfUpstream": {k: "B" for k in upstream_keys},
        "stages": stages,
        "stageEvidenceNote": {
            "SEARCH_MATCHED": "严格身份匹配（非仅 HTTP 200）" if search_identity_matched else "未达严格身份匹配",
            "DECODE_VERIFIED": "来自 K6.20 第 3 节固定样本全流解码" if dec_verified else "未对该曲做全流解码验证",
            "LOSSLESS_VERIFIED": "仅 vkeys quality=10 单次 24bit/48k FLAC 样本成功，不可稳定复现（同曲 quality=9 风控 110001），不计稳定无损" if ll_verified_single else "无",
            "PLAYER_PLAYBACK_VERIFIED": "无历史播放器持续播放实测记录，不虚报",
            "DEVICE_OUTPUT_VERIFIED": "无真机/实体音响输出确认，不虚报",
        },
    })

# 识别原 200 首覆盖缺口并追加固定补充集（状态 NOT_RUN，绝不伪造探测结果）
supplement_specs = [
    ("摇滚", ["汪峰 怒放的生命", "beyond 海阔天空 摇滚", "五月天 倔强", "黑豹 无地自容", "唐朝 梦回唐朝", "许巍 曾经的你", "郑钧 私奔", "痛仰 再见杰克", "万能青年旅店 杀死那个石家庄人", "新裤子 你要跳舞吗"], "studio"),
    ("民谣", ["赵雷 成都 民谣", "宋冬野 安和桥", "李志 天空之城", "马頔 南山南", "陈粒 奇妙能力歌", "房东的猫 云烟成雨", "鹿先森乐队 春风十里", "好妹妹 你曾是少年", "万晓利 狐狸", "陈鸿宇 理想三旬"], "studio"),
    ("纯音乐", ["班得瑞 安妮的仙境 纯音乐", "久石让 Summer 纯音乐", "林海 琵琶语 纯音乐", "喜多郎 宋家王朝", "神秘园 夜曲 纯音乐", "理查德克莱德曼 梦中的婚礼", "宗次郎 故乡的原风景", "龚琳娜 忐忑 纯音乐 民乐", "中国传统古筝 高山流水 纯音乐", "古琴 广陵散 纯音乐"], "instrumental"),
    ("不同版本补充", ["平凡之路  remix", "晴天  钢琴版", "成都  现场版  Live", "起风了  日语原版", "后来  翻唱版", "海阔天空  现场  1996", "夜空中最亮的星  摇滚版", "光年之外  邓紫棋  现场", "泡沫  翻唱", "孤勇者  童声版"], "remix_or_alt"),
]
supplement_cases = []
supplement_rows = []
idx = 1
for cat, queries, ver in supplement_specs:
    for q in queries:
        cid = f"S4-{idx:03d}"
        idx += 1
        expected_title = q.split()[0]
        expected_artist = " ".join(q.split()[1:3]) if len(q.split()) > 1 else ""
        # 清理查询中的场景词后提取更稳妥的标题/歌手展示字段
        toks = q.replace("  ", " ").split(" ")
        supplement_rows.append({
            "caseId": cid,
            "category": cat,
            "query": q,
            "expectedTitle": toks[0] if cat != "不同版本补充" else toks[0],
            "expectedArtist": toks[1] if len(toks) > 1 and cat != "纯音乐" else "",
            "expectedVersion": ver,
            "versionStrict": "false" if ver == "remix_or_alt" else "true",
            "notes": "K6.22 针对原 200 首摇滚/民谣/纯音乐缺口新增的固定补充样本；本轮未执行实时网络探测",
        })
        supplement_cases.append({
            "caseId": cid,
            "subset": "supplement-40-not-run",
            "category": cat,
            "query": q,
            "expectedVersion": ver,
            "probeStatus": "NOT_RUN",
            "candidateUpstreams": [],
            "licenseClassOfUpstream": {},
            "stages": {
                "SEARCH_MATCHED": False,
                "STREAM_URL_RESOLVED": False,
                "STREAM_VERIFIED": False,
                "DECODE_VERIFIED": False,
                "PLAYER_PLAYBACK_VERIFIED": False,
                "DEVICE_OUTPUT_VERIFIED": False,
                "LOSSLESS_FORMAT_ONLY": False,
                "LOSSLESS_VERIFIED": False,
            },
        })

csv_path = os.path.join(OUT_DIR, "chinese-testset-supplement-40.csv")
with open(csv_path, "w", encoding="utf-8-sig", newline="") as f:
    writer = csv.DictWriter(f, fieldnames=list(supplement_rows[0].keys()))
    writer.writeheader()
    writer.writerows(supplement_rows)

category_counts = Counter(r["category"] for r in cases)
coverage_audit = {
    "流行": category_counts.get("华语流行经典", 0) + category_counts.get("近年中文流行", 0) + category_counts.get("近年华语流行", 0) + category_counts.get("近年中文网络流行", 0),
    "经典": category_counts.get("经典华语", 0) + category_counts.get("华语流行经典", 0),
    "摇滚": sum(1 for r in supplement_rows if r["category"] == "摇滚"),
    "民谣": sum(1 for r in supplement_rows if r["category"] == "民谣"),
    "粤语": category_counts.get("粤语方言民族", 0),
    "翻唱": sum(1 for r in cases if r["expectedVersion"] == "cover"),
    "纯音乐": sum(1 for r in supplement_rows if r["category"] == "纯音乐"),
    "现场": sum(1 for r in cases if r["expectedVersion"] == "live") + sum(1 for r in supplement_rows if "Live" in r["query"] or "现场" in r["query"]),
    "不同版本": sum(1 for r in cases if r["expectedVersion"] != "studio"),
}
original_coverage_gap_note = "原 200 首中 explicit 摇滚/民谣/纯音乐关键词均为 0（实测核查 CSV），本阶段原样保留 200 首保证基线可比，并新增 40 首固定补充集覆盖摇滚/民谣/纯音乐/版本差异；补充集本轮标记 NOT_RUN 未做网络探测，不冒充命中或播放证据。"

playback_summary = {
    "schema": "k6-22-playback-evidence-summary/v1",
    "environmentOfHistorical200": "K6.20 桌面真实网络探测（经本地代理出网，非中国大陆直连、非 Android 真机）；本阶段未重跑网络探测",
    "stageDefinitions": [
        "SEARCH_MATCHED", "STREAM_URL_RESOLVED", "STREAM_VERIFIED", "DECODE_VERIFIED",
        "PLAYER_PLAYBACK_VERIFIED", "DEVICE_OUTPUT_VERIFIED", "LOSSLESS_FORMAT_ONLY", "LOSSLESS_VERIFIED",
    ],
    "noStageExtrapolation": "8 级指标逐级独立统计：有搜索命中不代表流可验证，有 STREAM_VERIFIED 不代表全流解码，更不代表播放器持续播放或设备出声；LOSSLESS_FORMAT_ONLY 不计 LOSSLESS_VERIFIED。",
    "original200": {
        "total": len(cases),
        "rawSearchOkCount": sum(1 for r in cases if r["search"].get("anySearchOk")),
        "k620ReportedPlayableCount": sum(1 for r in cases if r["playback"].get("playable")),
        "stageTrackCounts": {k: stage_counts[k] for k in [
            "SEARCH_MATCHED", "STREAM_URL_RESOLVED", "STREAM_VERIFIED", "DECODE_VERIFIED",
            "PLAYER_PLAYBACK_VERIFIED", "DEVICE_OUTPUT_VERIFIED", "LOSSLESS_FORMAT_ONLY", "LOSSLESS_VERIFIED",
        ]},
        "losslessVerifiedReproducibleStableCount": 0,
        "losslessVerifiedNote": "LOSSLESS_VERIFIED=1 仅为 vkeys quality=10 在 E1-001 平凡之路上的一次性单样本证据，K6.20 已明确不可稳定复现，因此稳定可复现 LOSSLESS_VERIFIED 与默认来源无损均为 0。",
        "allVerifiedLinesFromBClassUnlicensedUpstreams": True,
        "legallyAuthorizedVerifiedCompleteTrackCount": 0,
        "defaultEnabledModernChineseCommercialLegallyPlayableCount": 0,
        "categoryCounts": category_counts,
        "versionCounts": Counter(r["expectedVersion"] for r in cases),
        "coverageByCategoryDimension": coverage_audit,
        "original200CoverageGapNote": original_coverage_gap_note,
    },
    "supplement40": {
        "total": len(supplement_cases),
        "probeStatus": "NOT_RUN",
        "reason": "本轮重点完成准入工作流与代码闭环；补充集样本已固定入 CSV，未伪造网络搜索或播放结果",
    },
}

dump_json("fixed-chinese-testset-evidence.json", {
    "schema": "k6-22-fixed-chinese-testset-evidence/v1",
    "original200TrackEvidence": track_evidence,
    "supplement40TrackEvidence": supplement_cases,
})
dump_json("playback-evidence-summary.json", playback_summary)

print("license summary:", json.dumps(summary, ensure_ascii=False, indent=2))
print("original 200 stages:", json.dumps(playback_summary["original200"]["stageTrackCounts"], ensure_ascii=False))
print("coverage audit:", json.dumps(coverage_audit, ensure_ascii=False))
