#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""K6.29-D4：全曲 ffmpeg 解码与跨后端录音同一性校验（全量配对、不剔除低相关/低 ratio 样本）。

输入：build/k6-29-media-tmp/decode-inline.jsonl（Runner 解析 URL 后 5 秒内即时全曲解码 + 60s PCM 抓取，
     仅存于 build/，不含 URL，绝不入库）
输出：docs/evidence/k6-29/decode-and-identity.json（只含统计、相关系数与每样本/每配对明细，不含 URL）

与 K6.28 的差异（K6.29 口径更严）：
- 不再把「不同录音版本/时长差 >5s」的配对从同一性统计中剔除：所有配对一律计算包络互相关并落盘
  pairs 数组，low_corr（<0.90）按 pairs 全量统计，杜绝用排除规则凑 low_corr_pair_count == 0；
- 明确输出全曲解码 ratio 的 min/avg/max 与 ratio<0.70 计数；
- 样本来源分列 main_winner / topup_for_backend，并校验每个有效后端样本数 ≥5。
"""
import argparse
import json
import math
import os
import struct
import tempfile
from collections import OrderedDict, defaultdict

OUT = "docs/evidence/k6-29/decode-and-identity.json"
INLINE_JSONL = os.path.join("build", "k6-29-media-tmp", "decode-inline.jsonl")
DURATION_RANGE = (0.70, 1.25)
IDENTITY_MIN_PAIRS = 24
IDENTITY_CORR_MIN = 0.90
MIN_SAMPLES_PER_BACKEND = 5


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


def cross_corr_peak(a: list, b: list, max_lag: int = 240) -> tuple:
    """归一化互相关峰值（帧能量包络，默认 ±12s 对齐；max_lag 单位为 50ms 帧）。"""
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
    """按 backendId 汇总 main_winner 与 topup_for_backend 解码统计。"""
    out = {}
    by_backend = defaultdict(list)
    for d in details:
        by_backend[d["backendId"]].append(d)
    for backend, items in sorted(by_backend.items()):
        main = [d for d in items if d.get("sampleSource") == "main_winner"]
        supp = [d for d in items if d.get("sampleSource") == "topup_for_backend"]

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
            "main_winner": summarize(main),
            "topup_for_backend": summarize(supp),
            "total_samples": len(items),
            "meets_min_5_samples": len(items) >= MIN_SAMPLES_PER_BACKEND,
        }
    return out


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--max-lag-frames", type=int, default=240,
                    help="互相关对齐搜索窗（50ms/帧，默认 240 即 ±12s；传 40 兼容旧 ±2s 口径）")
    args = ap.parse_args()
    if not os.path.exists(INLINE_JSONL):
        print("NO_INLINE_DECODE", INLINE_JSONL)
        return 1
    rows = [json.loads(line) for line in open(INLINE_JSONL, encoding="utf-8") if line.strip()]
    seen, dedup = set(), []
    for r in rows:
        key = (r["title"], r["backendId"], r["sampleSource"])
        if key not in seen:
            seen.add(key)
            dedup.append(r)
    rows = dedup
    details = [{k: v for k, v in r.items() if k not in ("pcm_file", "pcm_bytes")} for r in rows]

    # 同一 (title, backendId) 只选一条参与同一性配对：main_winner 优先，其次 topup。
    by_title = defaultdict(dict)
    for r in rows:
        prev = by_title[r["title"]].get(r["backendId"])
        if prev is None or (
            prev.get("sampleSource") != "main_winner" and r.get("sampleSource") == "main_winner"
        ):
            by_title[r["title"]][r["backendId"]] = r

    candidate_pairs = []
    for title, backends in by_title.items():
        keys = sorted(backends.keys())
        for i in range(len(keys)):
            for j in range(i + 1, len(keys)):
                candidate_pairs.append((title, keys[i], keys[j]))

    pcm_cache = {}

    def get_pcm(row):
        p = row.get("pcm_file")
        if p not in pcm_cache:
            pcm_cache[p] = open(p, "rb").read() if (p and os.path.exists(p)) else b""
        return pcm_cache[p]

    pairs = []
    for title, a_key, b_key in candidate_pairs:
        a, b = by_title[title][a_key], by_title[title][b_key]
        pa, pb = get_pcm(a), get_pcm(b)
        da_ms, db_ms = a.get("decoded_duration_ms"), b.get("decoded_duration_ms")
        dur_diff = abs(da_ms - db_ms) if (da_ms is not None and db_ms is not None) else None
        base = {
            "title": title,
            "backendA": a_key,
            "backendB": b_key,
            "upstreamKeyA": a.get("upstreamKey", ""),
            "upstreamKeyB": b.get("upstreamKey", ""),
            "a_decoded_duration_ms": da_ms,
            "b_decoded_duration_ms": db_ms,
            "a_duration_ratio": a.get("duration_ratio"),
            "b_duration_ratio": b.get("duration_ratio"),
            "decoded_duration_diff_ms": dur_diff,
            "sample_seconds": 60,
        }
        if len(pa) < 16000 or len(pb) < 16000:
            pairs.append({
                **base,
                "envelope_corr_peak": None,
                "lag_frames_50ms": None,
                "low_corr": False,
                "audio_unavailable": True,
                "error": "PCM_TOO_SHORT",
            })
            continue
        env_a, env_b = envelope(pa), envelope(pb)
        r_val, lag = cross_corr_peak(env_a, env_b, max_lag=args.max_lag_frames)
        legacy_r, legacy_lag = cross_corr_peak(env_a, env_b, max_lag=40)
        pairs.append({
            **base,
            "envelope_corr_peak": round(r_val, 3),
            "lag_frames_50ms": lag,
            "low_corr": r_val < IDENTITY_CORR_MIN,
            "legacy_max_lag40_corr": round(legacy_r, 3),
            "legacy_max_lag40_lag_frames": legacy_lag,
        })

    corrs = sorted(p["envelope_corr_peak"] for p in pairs if p.get("envelope_corr_peak") is not None)
    low_corr = [p for p in pairs if p.get("low_corr")]
    audio_unavailable = [p for p in pairs if p.get("audio_unavailable")]
    ratios = [d["duration_ratio"] for d in details if d.get("duration_ratio") is not None]

    result = OrderedDict()
    half_window_s = args.max_lag_frames * 0.05
    result["method"] = (
        "K6.29 runner 解析 URL 后 5 秒内同步调用 ffmpeg：全曲解码（解析最后 time= 得解码时长；"
        "stderr 提取采样率/声道/编码）+ 60s 单声道 8kHz s16le PCM 帧能量包络归一化互相关"
        f"(±{half_window_s:g}s 对齐，max_lag_frames={args.max_lag_frames})；"
        "所有配对一律落盘 pairs 并全量计算 low_corr(<0.90)，不设任何剔除规则"
    )
    result["max_lag_frames"] = args.max_lag_frames
    result["max_lag_half_window_s"] = half_window_s
    legacy_pairs = [
        {
            "title": p["title"],
            "backendA": p["backendA"],
            "backendB": p["backendB"],
            "decoded_duration_diff_ms": p["decoded_duration_diff_ms"],
            "legacy_lag_frames_50ms": p.get("legacy_max_lag40_lag_frames"),
            "legacy_corr": p.get("legacy_max_lag40_corr"),
            "new_lag_frames_50ms": p.get("lag_frames_50ms"),
            "new_corr": p.get("envelope_corr_peak"),
        }
        for p in pairs
        if p.get("envelope_corr_peak") is not None and p.get("legacy_max_lag40_corr") is not None
    ]
    result["legacyMaxLag40Reference"] = {
        "max_lag_frames": 40,
        "half_window_s": 2.0,
        "legacy_low_corr_pair_count": sum(1 for p in legacy_pairs if (p["legacy_corr"] or 0) < IDENTITY_CORR_MIN),
        "note": "旧 ±2s 对齐窗截断了 3.78s 起点偏移（lag 顶死在 +40 帧边缘）；本字段仅作口径对照，判定以 method 中真实 max_lag 为准。",
        "suiyue_shentou": next(
            (p for p in legacy_pairs if p["title"] == "岁月神偷"),
            None,
        ),
        "pairs": legacy_pairs,
    }
    result["urls_input_files"] = ["decode-inline.jsonl (runner 即时解码抓取，不含 URL)"]
    result["duration_range"] = list(DURATION_RANGE)
    result["sample_count_total"] = len(details)
    result["decode_by_backend"] = aggregate_backend_summary(details)
    result["decode_samples"] = details
    result["duration_ratio_min"] = min(ratios) if ratios else None
    result["duration_ratio_avg"] = round(sum(ratios) / len(ratios), 3) if ratios else None
    result["duration_ratio_max"] = max(ratios) if ratios else None
    result["duration_ratio_in_range_count"] = sum(1 for r in ratios if DURATION_RANGE[0] <= r <= DURATION_RANGE[1])
    result["duration_ratio_below_0_70_count"] = sum(1 for r in ratios if r < 0.70)
    result["duration_ratio_above_1_25_count"] = sum(1 for r in ratios if r > 1.25)
    result["ratio_all_in_range"] = len(ratios) == len(details) and all(
        DURATION_RANGE[0] <= r <= DURATION_RANGE[1] for r in ratios
    )
    result["identity_pair_count_total"] = len(pairs)
    result["identity_pairs_with_correlation"] = len(corrs)
    result["identity_corr_min"] = corrs[0] if corrs else None
    result["identity_corr_median"] = corrs[len(corrs) // 2] if corrs else None
    result["identity_corr_max"] = corrs[-1] if corrs else None
    result["identity_pairs"] = pairs
    result["low_corr_pair_count"] = len(low_corr)
    result["low_corr_pairs"] = low_corr
    result["audio_unavailable_pair_count"] = len(audio_unavailable)
    result["audio_unavailable_pairs"] = audio_unavailable
    result["identity_pair_count_target"] = IDENTITY_MIN_PAIRS
    result["gate_checks"] = {
        "ratio_in_range_100pct": bool(
            len(ratios) == len(details) and len(details) > 0
            and all(DURATION_RANGE[0] <= r <= DURATION_RANGE[1] for r in ratios)
        ),
        "valid_pairs_ge_24": len(corrs) >= IDENTITY_MIN_PAIRS,
        "min_corr_ge_0_90": bool(corrs and corrs[0] >= IDENTITY_CORR_MIN),
        "low_corr_pair_count_is_0": len(low_corr) == 0,
    }
    os.makedirs(os.path.dirname(OUT), exist_ok=True)
    fd, tmp = tempfile.mkstemp(dir=os.path.dirname(OUT), prefix=".decode-", suffix=".json")
    with os.fdopen(fd, "w", encoding="utf-8") as fh:
        json.dump(result, fh, ensure_ascii=False, indent=2)
    os.replace(tmp, OUT)
    print(
        "RESULT ->", OUT, "samples=", len(details), "pairs=", len(pairs),
        "with_corr=", len(corrs), "min=", result["identity_corr_min"],
        "median=", result["identity_corr_median"], "low=", len(low_corr),
        "ratio_min=", result["duration_ratio_min"], "ratio_max=", result["duration_ratio_max"],
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
