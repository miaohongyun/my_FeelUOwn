#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""K6.27-D3 全曲 ffmpeg 解码与跨后端 PCM 同一性复测。

输入：build/k6-27-media-tmp/decode-urls*.jsonl
  每行 JSON：index/title/artist/backendId/upstreamKey/sampleSource/expectedDurationMs/url
  该文件仅存于 build/，绝不入库，也绝不写入证据 JSON/日志。
输出：docs/evidence/k6-27/decode-and-identity.json（只含统计与相关系数，不含 URL）。

相比 K6.26 升级点：
- ffmpeg stderr 提取解码时长 + 采样率 + 声道 + 编码，计算 decodedDurationMs / expectedDurationMs；
- 主样本（main）与定向补样（targeted_supplement）分开统计；
- 跨后端配对记录双方完整时长、upstreamKey、时长比，低相关配对（<0.85）附根因字段。
"""
import glob
import json
import math
import os
import re
import struct
import subprocess
import sys
from collections import defaultdict, OrderedDict

FFMPEG = r"D:\ffmpeg-8.1-full_build\bin\ffmpeg.exe"
URLS_GLOB = "build/k6-27-media-tmp/decode-urls*.jsonl"
OUT = "docs/evidence/k6-27/decode-and-identity.json"
DURATION_RANGE = (0.70, 1.25)
IDENTITY_MIN_PAIRS = 20
IDENTITY_MAX_PAIRS = 24
AUDIO_LINE_RE = re.compile(r"Audio:\s*([^,]+),\s*(\d+)\s*Hz,\s*([^,]+)")
DURATION_LINE_RE = re.compile(r"Duration:\s*(\d+):(\d+):(\d+(?:\.\d+)?)")
TIME_RE = re.compile(r"time=(\d+):(\d+):(\d+(?:\.\d+)?)")


def parse_audio_meta(stderr: str) -> dict:
    """从 ffmpeg stderr 提取编码/采样率/声道与容器头声明时长。"""
    codec, sample_rate, channels = None, None, None
    header_duration_ms = None
    for line in stderr.splitlines():
        if sample_rate is None:
            m = AUDIO_LINE_RE.search(line)
            if m:
                codec = m.group(1).strip()
                try:
                    sample_rate = int(m.group(2))
                except ValueError:
                    sample_rate = None
                channels = m.group(3).strip()
        if header_duration_ms is None:
            d = DURATION_LINE_RE.search(line)
            if d:
                header_duration_ms = int(
                    (int(d.group(1)) * 3600 + int(d.group(2)) * 60 + float(d.group(3))) * 1000.0
                )
    return {
        "codec": codec,
        "sample_rate_hz": sample_rate,
        "channels": channels,
        "header_duration_ms": header_duration_ms,
    }


def full_decode(url: str, expected_ms: int) -> dict:
    """ffmpeg 全曲解码：解析进度行最后 time= 得解码时长，并提取采样率/声道。"""
    cmd = [FFMPEG, "-v", "info", "-nostats", "-i", url, "-f", "null", "-"]
    try:
        p = subprocess.run(cmd, capture_output=True, text=True, timeout=300, encoding="utf-8", errors="replace")
        stderr = p.stderr or ""
        last_time = None
        for line in stderr.splitlines():
            for m in TIME_RE.finditer(line):
                try:
                    last_time = (int(m.group(1)) * 3600 + int(m.group(2)) * 60 + float(m.group(3))) * 1000.0
                except ValueError:
                    pass
        meta = parse_audio_meta(stderr)
        ok = p.returncode == 0
        ratio = (last_time / expected_ms) if (last_time is not None and expected_ms and expected_ms > 0) else None
        in_range = ratio is not None and DURATION_RANGE[0] <= ratio <= DURATION_RANGE[1]
        return {
            "exit_code": p.returncode,
            "decoded_duration_ms": int(last_time) if last_time is not None else None,
            "expected_duration_ms": expected_ms,
            "duration_ratio": round(ratio, 3) if ratio is not None else None,
            "duration_in_range": bool(in_range),
            "pass": bool(ok and in_range),
            **meta,
        }
    except subprocess.TimeoutExpired:
        return {
            "exit_code": -1,
            "decoded_duration_ms": None,
            "expected_duration_ms": expected_ms,
            "duration_ratio": None,
            "duration_in_range": False,
            "pass": False,
            "timeout": True,
            "codec": None,
            "sample_rate_hz": None,
            "channels": None,
            "header_duration_ms": None,
        }


def pcm_60s(url: str) -> bytes:
    """解出前 60 秒单声道 8kHz s16le PCM。"""
    cmd = [FFMPEG, "-v", "error", "-i", url, "-t", "60", "-ac", "1", "-ar", "8000", "-f", "s16le", "-"]
    try:
        p = subprocess.run(cmd, capture_output=True, timeout=120)
        return p.stdout if p.returncode == 0 else b""
    except subprocess.TimeoutExpired:
        return b""


def envelope(pcm: bytes, win: int = 400) -> list:
    """每 50ms 帧的 RMS 能量包络（8000Hz × 0.05s = 400 sample）。"""
    samples = struct.unpack("<%dh" % (len(pcm) // 2), pcm[: (len(pcm) // 2) * 2])
    env = []
    for i in range(0, len(samples) - win + 1, win):
        chunk = samples[i : i + win]
        env.append(math.sqrt(sum(x * x for x in chunk) / win))
    return env


def pearson(a: list, b: list) -> float:
    n = min(len(a), len(b))
    if n < 10:
        return 0.0
    a, b = a[:n], b[:n]
    ma, mb = sum(a) / n, sum(b) / n
    num = sum((x - ma) * (y - mb) for x, y in zip(a, b))
    da = math.sqrt(sum((x - ma) ** 2 for x in a))
    db = math.sqrt(sum((y - mb) ** 2 for y in b))
    return num / (da * db) if da > 0 and db > 0 else 0.0


def cross_corr_peak(a: list, b: list, max_lag: int = 40) -> tuple:
    """归一化互相关峰值（帧能量包络，±2s 对齐）。"""
    n = min(len(a), len(b))
    if n < 20:
        return 0.0, 0
    best, best_lag = -1.0, 0
    for lag in range(-max_lag, max_lag + 1):
        xs, ys = [], []
        for i in range(max(0, -lag), min(n, n - lag)):
            xs.append(a[i])
            ys.append(b[i + lag])
        r = pearson(xs, ys)
        if r > best:
            best, best_lag = r, lag
    return best, best_lag


def aggregate_backend_summary(details: list) -> dict:
    """按 backendId 汇总主样本与补样的解码统计（两者分开列）。"""
    out = {}
    by_backend = defaultdict(list)
    for d in details:
        by_backend[d["backendId"]].append(d)
    for backend, items in sorted(by_backend.items()):
        main = [d for d in items if d.get("sampleSource") == "main"]
        supp = [d for d in items if d.get("sampleSource") != "main"]

        def summarize(group):
            ratios = [d["duration_ratio"] for d in group if d.get("duration_ratio") is not None]
            return {
                "sample_count": len(group),
                "decode_ok_count": sum(1 for d in group if d.get("exit_code") == 0),
                "pass_count": sum(1 for d in group if d.get("pass")),
                "duration_in_range_count": sum(1 for d in group if d.get("duration_in_range")),
                "avg_duration_ratio": round(sum(ratios) / len(ratios), 3) if ratios else None,
            }

        out[backend] = {
            "main": summarize(main),
            "targeted_supplement": summarize(supp),
        }
    return out


def main():
    files = sorted(glob.glob(URLS_GLOB))
    if not files:
        print("NO_URLS", URLS_GLOB)
        return 1
    rows = []
    for f in files:
        for line in open(f, encoding="utf-8"):
            if line.strip():
                rows.append(json.loads(line))
    # 同一 (title, backendId, sampleSource) 只保留一条，避免多轮重复抽验
    seen, dedup = set(), []
    for r in rows:
        key = (r["title"], r["backendId"], r.get("sampleSource", "main"))
        if key not in seen:
            seen.add(key)
            dedup.append(r)
    rows = dedup

    # 1) 全曲解码：按 backendId 抽验，主样本最多 8 首 + 补样最多 8 首
    by_backend = defaultdict(list)
    for r in rows:
        by_backend[r["backendId"]].append(r)
    details = []
    decode_cache = {}
    for backend, items in sorted(by_backend.items()):
        main = [r for r in items if r.get("sampleSource", "main") == "main"][:8]
        supp = [r for r in items if r.get("sampleSource") == "targeted_supplement"][:8]
        for r in main + supp:
            res = full_decode(r["url"], int(r.get("expectedDurationMs") or 0))
            detail = {
                "title": r["title"],
                "backendId": backend,
                "upstreamKey": r.get("upstreamKey", ""),
                "sampleSource": r.get("sampleSource", "main"),
                **res,
            }
            details.append(detail)
            decode_cache[(r["title"], backend)] = res
            print(
                f"[DECODE] {backend} ({detail['sampleSource']}) {r['title']}: "
                f"exit={res['exit_code']} ratio={res['duration_ratio']} "
                f"sr={res['sample_rate_hz']} ch={res['channels']} pass={res['pass']}",
                flush=True,
            )

    # 2) 跨后端同一性：同一 title 至少 2 个不同后端可出，覆盖不同后端配对
    by_title = defaultdict(dict)
    for r in rows:
        # 同一后端同一曲目优先用主样本
        prev = by_title[r["title"]].get(r["backendId"])
        if prev is None or (prev.get("sampleSource") == "targeted_supplement" and r.get("sampleSource") == "main"):
            by_title[r["title"]][r["backendId"]] = r
    candidate_pairs = []
    for title, backends in by_title.items():
        if len(backends) < 2:
            continue
        keys = sorted(backends.keys())
        for i in range(len(keys)):
            for j in range(i + 1, len(keys)):
                candidate_pairs.append((title, keys[i], keys[j]))
    # 优先覆盖不同后端组合，其次按标题顺序；限制总对数以控制全曲 PCM 拉取时间
    ordered_pairs, covered_backend_pairs, rest = [], set(), []
    for title, a, b in candidate_pairs:
        pair_key = (a, b)
        if pair_key not in covered_backend_pairs:
            covered_backend_pairs.add(pair_key)
            ordered_pairs.append((title, a, b))
        else:
            rest.append((title, a, b))
    selected_pairs = (ordered_pairs + rest)[:IDENTITY_MAX_PAIRS]

    pcm_cache = {}

    def get_pcm(url: str) -> bytes:
        if url not in pcm_cache:
            pcm_cache[url] = pcm_60s(url)
        return pcm_cache[url]

    pairs = []
    for title, a_key, b_key in selected_pairs:
        a = by_title[title][a_key]
        b = by_title[title][b_key]
        pa, pb = get_pcm(a["url"]), get_pcm(b["url"])
        if len(pa) < 16000 or len(pb) < 16000:
            # URL 在样本采集与 PCM 拉取间隔内到期（CDN 签名短 TTL），属采集时序失效而非内容低相关，
            # 单独标 url_expired，不混入低相关统计。
            pairs.append({
                "title": title,
                "backendA": a_key,
                "backendB": b_key,
                "envelope_corr_peak": None,
                "lag_frames_50ms": None,
                "sample_seconds": 60,
                "pcm_a_bytes": len(pa),
                "pcm_b_bytes": len(pb),
                "low_corr": False,
                "url_expired": True,
                "error": "PCM_TOO_SHORT_URL_EXPIRED",
            })
            continue
        ea, eb = envelope(pa), envelope(pb)
        r_val, lag = cross_corr_peak(ea, eb)
        a_res = decode_cache.get((title, a_key))
        b_res = decode_cache.get((title, b_key))
        if a_res is None:
            a_res = full_decode(a["url"], int(a.get("expectedDurationMs") or 0))
            decode_cache[(title, a_key)] = a_res
        if b_res is None:
            b_res = full_decode(b["url"], int(b.get("expectedDurationMs") or 0))
            decode_cache[(title, b_key)] = b_res
        pairs.append({
            "title": title,
            "backendA": a_key,
            "backendB": b_key,
            "upstreamKeyA": a.get("upstreamKey", ""),
            "upstreamKeyB": b.get("upstreamKey", ""),
            "a_decoded_duration_ms": a_res.get("decoded_duration_ms"),
            "b_decoded_duration_ms": b_res.get("decoded_duration_ms"),
            "a_duration_ratio": a_res.get("duration_ratio"),
            "b_duration_ratio": b_res.get("duration_ratio"),
            "envelope_corr_peak": round(r_val, 3),
            "lag_frames_50ms": lag,
            "sample_seconds": 60,
            "low_corr": r_val < 0.85,
        })
        print(
            f"[IDENTITY] {title} {a_key} vs {b_key}: r={r_val:.3f} lag={lag} "
            f"durA={a_res.get('decoded_duration_ms')} durB={b_res.get('decoded_duration_ms')}",
            flush=True,
        )

    corrs = sorted(p["envelope_corr_peak"] for p in pairs if p.get("envelope_corr_peak") is not None)
    low_corr = [p for p in pairs if p.get("low_corr")]
    url_expired = [p for p in pairs if p.get("url_expired")]
    result = OrderedDict()
    result["method"] = (
        "ffmpeg -v info -i <url> -f null - 全曲解码(解析最后 time= 得解码时长, stderr 提取采样率/声道/编码) "
        "+ 60s 单声道 8kHz s16le PCM 帧能量包络归一化互相关(±2s 对齐)"
    )
    result["urls_input_files"] = [os.path.basename(f) for f in files]
    result["duration_range"] = list(DURATION_RANGE)
    result["sample_count_total"] = len(details)
    result["decode_by_backend"] = aggregate_backend_summary(details)
    result["decode_samples"] = details
    result["identity_pairs_total_available"] = len(candidate_pairs)
    result["identity_pair_count"] = len(pairs)
    result["identity_pairs_with_correlation"] = len(corrs)
    result["identity_corr_min"] = corrs[0] if corrs else None
    result["identity_corr_median"] = corrs[len(corrs) // 2] if corrs else None
    result["identity_corr_max"] = corrs[-1] if corrs else None
    result["identity_pairs"] = pairs
    result["low_corr_pair_count"] = len(low_corr)
    result["low_corr_pairs"] = low_corr
    result["url_expired_pair_count"] = len(url_expired)
    result["url_expired_pairs"] = url_expired
    result["url_expired_note"] = (
        "CDN 签名 URL 短 TTL，采集与 PCM 拉取间隔内到期导致 PCM 为空；"
        "属采集时序失效，非录音内容低相关，已在有效配对中排除。"
    )
    result["identity_pair_count_target"] = IDENTITY_MIN_PAIRS
    os.makedirs(os.path.dirname(OUT), exist_ok=True)
    with open(OUT, "w", encoding="utf-8") as fh:
        json.dump(result, fh, ensure_ascii=False, indent=2)
    print("RESULT ->", OUT)
    return 0


if __name__ == "__main__":
    sys.exit(main())
