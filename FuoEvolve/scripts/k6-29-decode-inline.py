#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""K6.29-D4：在解析出 URL 后 5 秒内立即完成全曲解码与 60s PCM 抓取。

由 K629ColdStartPlaybackJvmRunner 在 K629_DECODE_INLINE=1 时同步调用，
规避 CDN 签名短 TTL 导致的采集时序失效。产物只落 build/，绝不入库：
  - build/k6-29-media-tmp/pcm/<key>.pcm
  - build/k6-29-media-tmp/decode-inline.jsonl（仅统计与 PCM 路径，不含 URL）
"""
import hashlib
import json
import os
import re
import subprocess
import sys
from collections import OrderedDict

FFMPEG = r"D:\ffmpeg-8.1-full_build\bin\ffmpeg.exe"
ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
TMP = os.path.join(ROOT, "build", "k6-29-media-tmp")
PCM_DIR = os.path.join(TMP, "pcm")
INLINE_JSONL = os.path.join(TMP, "decode-inline.jsonl")
TIME_RE = re.compile(r"time=(\d+):(\d+):(\d+(?:\.\d+)?)")
AUDIO_LINE_RE = re.compile(r"Audio:\s*([^,]+),\s*(\d+)\s*Hz,\s*([^,]+)")


def parse_audio_meta(stderr: str) -> dict:
    codec = sample_rate = channels = None
    for line in stderr.splitlines():
        if sample_rate is None:
            m = AUDIO_LINE_RE.search(line)
            if m:
                codec = m.group(1).strip()
                sample_rate = int(m.group(2))
                channels = m.group(3).strip()
    return {"codec": codec, "sample_rate_hz": sample_rate, "channels": channels}


def main():
    if len(sys.argv) < 7:
        print("USAGE decode-inline.py title backendId upstreamKey sampleSource expectedDurationMs url")
        return 2
    title, backend_id, upstream_key, sample_source, expected_ms_s, url = sys.argv[1:7]
    expected_ms = int(expected_ms_s or 0)
    os.makedirs(PCM_DIR, exist_ok=True)
    # 按 URL 内容区分 PCM 文件，避免同曲同后端不同解析结果互相覆盖导致元数据与波形错配。
    key = hashlib.sha1(f"{title}|{backend_id}|{sample_source}|{url}".encode("utf-8")).hexdigest()[:16]
    pcm_path = os.path.join(PCM_DIR, key + ".pcm")

    # 先抓 60s PCM，再全曲解码，确保两条命令都在 URL 有效期内启动。
    pcm = subprocess.run(
        [FFMPEG, "-v", "error", "-i", url, "-t", "60", "-ac", "1", "-ar", "8000", "-f", "s16le", "-"],
        capture_output=True, timeout=120,
    )
    pcm_bytes = pcm.stdout if pcm.returncode == 0 else b""
    with open(pcm_path, "wb") as fh:
        fh.write(pcm_bytes)

    dec = subprocess.run(
        [FFMPEG, "-v", "info", "-nostats", "-i", url, "-f", "null", "-"],
        capture_output=True, text=True, timeout=300, encoding="utf-8", errors="replace",
    )
    last_time = None
    for line in (dec.stderr or "").splitlines():
        for m in TIME_RE.finditer(line):
            try:
                last_time = (int(m.group(1)) * 3600 + int(m.group(2)) * 60 + float(m.group(3))) * 1000.0
            except ValueError:
                pass
    ratio = (last_time / expected_ms) if (last_time is not None and expected_ms > 0) else None
    row = OrderedDict([
        ("title", title),
        ("backendId", backend_id),
        ("upstreamKey", upstream_key),
        ("sampleSource", sample_source),
        ("expectedDurationMs", expected_ms),
        ("exit_code", dec.returncode),
        ("decoded_duration_ms", int(last_time) if last_time is not None else None),
        ("duration_ratio", round(ratio, 3) if ratio is not None else None),
        ("duration_in_range", bool(ratio is not None and 0.70 <= ratio <= 1.25)),
        ("pass", bool(dec.returncode == 0 and ratio is not None and 0.70 <= ratio <= 1.25)),
        ("pcm_bytes", len(pcm_bytes)),
        ("pcm_file", os.path.relpath(pcm_path, ROOT).replace("\\", "/")),
    ])
    row.update(parse_audio_meta(dec.stderr or ""))
    with open(INLINE_JSONL, "a", encoding="utf-8") as fh:
        fh.write(json.dumps(row, ensure_ascii=False) + "\n")
    print(f"[DECODE-INLINE] {backend_id} {title}: exit={dec.returncode} ratio={row['duration_ratio']} pcm={len(pcm_bytes)}", flush=True)
    return 0


if __name__ == "__main__":
    sys.exit(main())
