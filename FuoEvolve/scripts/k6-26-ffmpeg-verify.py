#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""K6.26-D 全曲 ffmpeg 解码与跨后端 PCM 同一性抽验。

输入：build/k6-26-media-tmp/decode-urls.jsonl（每行一个 JSON：index/title/artist/backendId/expectedDurationMs/url）。
该文件仅存于 build/，绝不入库，也绝不写入证据 JSON/日志。
输出：docs/evidence/k6-26/decode-and-identity.json（只含统计与相关系数，不含 URL）。
"""
import glob
import json
import math
import os
import struct
import subprocess
import sys
from collections import defaultdict

FFMPEG = r"D:\ffmpeg-8.1-full_build\bin\ffmpeg.exe"
FFPROBE = r"D:\ffmpeg-8.1-full_build\bin\ffprobe.exe"
URLS_GLOB = "build/k6-26-media-tmp/decode-urls*.jsonl"
OUT = "docs/evidence/k6-26/decode-and-identity.json"


def full_decode(url: str, expected_ms: int) -> dict:
    """ffmpeg -v error -i <url> -f null - 全曲解码，解析进度行拿解码时长。"""
    cmd = [FFMPEG, "-v", "info", "-nostats", "-i", url, "-f", "null", "-"]
    try:
        p = subprocess.run(cmd, capture_output=True, text=True, timeout=240, encoding="utf-8", errors="replace")
        stderr = p.stderr
        last_time = None
        for line in stderr.splitlines():
            if "time=" in line:
                seg = line.split("time=")[-1].split()[0]
                parts = seg.split(":")
                if len(parts) == 3:
                    try:
                        h, m, s = int(parts[0]), int(parts[1]), float(parts[2])
                        last_time = (h * 3600 + m * 60 + s) * 1000.0
                    except ValueError:
                        pass
        ok = p.returncode == 0
        ratio = (last_time / expected_ms) if (last_time and expected_ms > 0) else None
        within = ok and ratio is not None and ratio >= 0.90 and abs(last_time - expected_ms) <= max(5000.0, expected_ms * 0.03)
        return {"exit_code": p.returncode, "decoded_duration_ms": int(last_time) if last_time else None,
                "duration_ratio": round(ratio, 3) if ratio else None, "pass": within}
    except subprocess.TimeoutExpired:
        return {"exit_code": -1, "decoded_duration_ms": None, "duration_ratio": None, "pass": False, "timeout": True}


def pcm_60s(url: str) -> bytes:
    """解出前 60 秒单声道 8kHz s16le PCM。"""
    cmd = [FFMPEG, "-v", "error", "-i", url, "-t", "60", "-ac", "1", "-ar", "8000", "-f", "s16le", "-"]
    try:
        p = subprocess.run(cmd, capture_output=True, timeout=90)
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


def main():
    files = sorted(glob.glob(URLS_GLOB))
    if not files:
        print("NO_URLS", URLS_GLOB)
        return
    rows = [json.loads(line) for f in files for line in open(f, encoding="utf-8") if line.strip()]
    # 同一 (title, backendId) 只保留一条，避免多轮重复抽验
    seen, dedup = set(), []
    for r in rows:
        key = (r["title"], r["backendId"])
        if key not in seen:
            seen.add(key)
            dedup.append(r)
    rows = dedup
    by_backend = defaultdict(list)
    for r in rows:
        by_backend[r["backendId"]].append(r)

    # 1) 每个胜出后端抽验（每后端最多 8 首，保证 ≥5 首样本）
    decode_summary = {}
    for backend, items in sorted(by_backend.items()):
        sample = items[:8]
        passed, durations, ratios = 0, [], []
        details = []
        for it in sample:
            res = full_decode(it["url"], int(it.get("expectedDurationMs") or 0))
            details.append({"title": it["title"], "backendId": backend, **res})
            if res["pass"]:
                passed += 1
            if res["decoded_duration_ms"]:
                durations.append(res["decoded_duration_ms"])
            if res["duration_ratio"]:
                ratios.append(res["duration_ratio"])
        decode_summary[backend] = {
            "sample_count": len(sample),
            "pass_count": passed,
            "pass_rate": round(passed / len(sample), 3) if sample else 0.0,
            "avg_decoded_duration_ms": int(sum(durations) / len(durations)) if durations else None,
            "avg_duration_ratio": round(sum(ratios) / len(ratios), 3) if ratios else None,
            "details": details,
        }
        print(f"[DECODE] {backend}: {passed}/{len(sample)} pass")

    # 2) 跨后端同一性：同一 title 至少 2 个不同后端可出，抽 ≥6 组
    by_title = defaultdict(dict)
    for r in rows:
        by_title[r["title"]][r["backendId"]] = r
    pairs = []
    for title, backends in by_title.items():
        if len(backends) < 2:
            continue
        keys = sorted(backends.keys())
        for i in range(len(keys)):
            for j in range(i + 1, len(keys)):
                a, b = backends[keys[i]], backends[keys[j]]
                pa, pb = pcm_60s(a["url"]), pcm_60s(b["url"])
                if len(pa) < 16000 or len(pb) < 16000:
                    continue
                ea, eb = envelope(pa), envelope(pb)
                r_val, lag = cross_corr_peak(ea, eb)
                pairs.append({
                    "title": title,
                    "backendA": keys[i],
                    "backendB": keys[j],
                    "envelope_corr_peak": round(r_val, 3),
                    "lag_frames_50ms": lag,
                    "sample_seconds": 60,
                })
                print(f"[IDENTITY] {title} {keys[i]} vs {keys[j]}: r={r_val:.3f} lag={lag}")
    corrs = sorted(p["envelope_corr_peak"] for p in pairs)
    result = {
        "method": "ffmpeg -v info -i <url> -f null - 全曲解码 + 60s 单声道 8kHz s16le PCM 帧能量包络归一化互相关(±2s 对齐)",
        "decode_by_backend": decode_summary,
        "identity_pairs": pairs,
        "identity_pair_count": len(pairs),
        "identity_corr_min": corrs[0] if corrs else None,
        "identity_corr_median": corrs[len(corrs) // 2] if corrs else None,
        "identity_corr_max": corrs[-1] if corrs else None,
        "cross_backend_mismatch_suspected": [p for p in pairs if p["envelope_corr_peak"] < 0.85],
    }
    os.makedirs(os.path.dirname(OUT), exist_ok=True)
    json.dump(result, open(OUT, "w", encoding="utf-8"), ensure_ascii=False, indent=2)
    print("RESULT ->", OUT)


if __name__ == "__main__":
    main()
