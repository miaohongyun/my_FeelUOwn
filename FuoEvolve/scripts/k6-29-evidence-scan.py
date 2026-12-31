#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""K6.29-D5/G15 证据脱敏扫描（K6.29 收口版）：递归扫描 docs/evidence/k6-29 全部文件。

规则（按审查计划 3.2）：
- 删除旧版 ALLOWED_LINE_HINTS 整行豁免（proxy 等词不再跳过整行）；
- 先匹配敏感模式：Cookie / Authorization / token、sign、key、vkey 参数值、密码、公网 IPv4；
- 再仅对「白名单精确上下文」做字段级豁免：命中片段必须完整落在白名单正则匹配范围内才放行；
- 公网 IPv4 判定排除 127.x / 10.x / 172.16-31.x / 192.168.x / 169.254.x / 100.64-127.x /
  0.0.0.0 / 广播 / 文档保留段 192.0.2.x、198.51.100.x、203.0.113.x；
- 二进制文件按原始字节扫描 ASCII 敏感模式；
- 报告写入 docs/evidence/k6-29/evidence-scan.json（覆盖自身后仍需满足
  scanned_files_total == evidence_dir_actual_file_count 且 hit_count == 0）。
"""
import json
import os
import re
import subprocess
import sys
import time

REPO = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
EVIDENCE_DIR = os.path.join(REPO, "docs", "evidence", "k6-29")
OUT_PATH = os.path.join(EVIDENCE_DIR, "evidence-scan.json")
TEXT_EXTS = {".json", ".xml", ".txt", ".log", ".md", ".jsonl", ".csv"}

IPV4_RE = re.compile(r"(?<![\d.])(?:\d{1,3}\.){3}\d{1,3}(?![\d.])")

TEXT_PATTERNS = [
    ("authorization", re.compile(r"Authorization\s*[:=]", re.IGNORECASE)),
    ("set_cookie", re.compile(r"(?:Set-)?Cookie\s*[:=]\s*\S{6,}", re.IGNORECASE)),
    ("musician_token", re.compile(r"MUSIC_U", re.IGNORECASE)),
    ("vkey_param", re.compile(r"[?&]vkey=", re.IGNORECASE)),
    ("signed_query", re.compile(
        r"[?&](?:sign|signature|sig|token|access_token|api_key|apikey|auth|key)=[A-Za-z0-9_%\-\.]{10,}",
        re.IGNORECASE,
    )),
    ("bearer", re.compile(r"Bearer\s+[A-Za-z0-9_\-\.]{12,}")),
    ("password", re.compile(r"(?:password|passwd|pwd)\s*[:=]\s*\S{4,}", re.IGNORECASE)),
    ("raw_full_url_query", re.compile(r"https?://[^\s\"']+\?[^\s\"']{20,}")),
]

# 字段级白名单：仅当命中片段完整落在下列精确上下文内时豁免该条命中（不整行跳过）。
# key = 敏感模式名，value = 允许的完整字段上下文正则。
FIELD_LEVEL_ALLOWLIST = {
    "public_ipv4": [
        re.compile(r'"proxy_endpoint"\s*:\s*"127\.0\.0\.1:7897"'),
    ],
    "raw_full_url_query": [
        # 仅允许脱敏 URL（无 query）之外的说明性字符串不进入证据；此处不留任何放行上下文。
    ],
}

BINARY_PATTERNS = [
    b"Authorization", b"MUSIC_U", b"vkey=", b"Cookie:", b"Bearer ", b"access_token=",
    b"Set-Cookie",
]


def is_text(path):
    return os.path.splitext(path)[1].lower() in TEXT_EXTS


def _ipv4_octets(token):
    parts = token.split(".")
    if len(parts) != 4:
        return None
    try:
        nums = [int(p) for p in parts]
    except ValueError:
        return None
    if any(n < 0 or n > 255 for n in nums):
        return None
    return nums


def is_public_ipv4(token):
    octets = _ipv4_octets(token)
    if octets is None:
        return False
    a, b, c, _d = octets
    if a == 0 or a == 10 or a == 127:
        return False
    if a == 172 and 16 <= b <= 31:
        return False
    if a == 192 and b == 168:
        return False
    if a == 169 and b == 254:
        return False
    if a == 100 and 64 <= b <= 127:
        return False
    if a >= 224:  # 组播/保留/广播
        return False
    if (a, b, c) in ((192, 0, 2), (198, 51, 100), (203, 0, 113)):
        return False
    return True


def _allowed_span(pattern_name, line, start, end):
    for allowed in FIELD_LEVEL_ALLOWLIST.get(pattern_name, []):
        for m in allowed.finditer(line):
            if m.start() <= start and end <= m.end():
                return True
    return False


def scan_text(path):
    hits = []
    rel = os.path.relpath(path, REPO).replace("\\", "/")
    with open(path, encoding="utf-8", errors="replace") as fh:
        for lineno, line in enumerate(fh, 1):
            for name, pat in TEXT_PATTERNS:
                for m in pat.finditer(line):
                    if _allowed_span(name, line, m.start(), m.end()):
                        continue
                    hits.append({
                        "file": rel, "line": lineno, "pattern": name,
                        "excerpt": line.strip()[:160],
                    })
            for m in IPV4_RE.finditer(line):
                token = m.group(0)
                if not is_public_ipv4(token):
                    continue
                if _allowed_span("public_ipv4", line, m.start(), m.end()):
                    continue
                # 公网 IPv4 命中本身也不落盘明文，仅保留掩码
                masked = ".".join(token.split(".")[:2] + ["x", "x"])
                hits.append({
                    "file": rel, "line": lineno, "pattern": "public_ipv4",
                    "excerpt": "public_ipv4(masked=%s)" % masked,
                })
    return hits


def scan_binary(path):
    hits = []
    rel = os.path.relpath(path, REPO).replace("\\", "/")
    data = open(path, "rb").read()
    for pat in BINARY_PATTERNS:
        if pat in data:
            hits.append({"file": rel, "pattern": "binary:" + pat.decode("ascii", "ignore")})
    for m in re.finditer(rb"(?<![\d.])(?:\d{1,3}\.){3}\d{1,3}(?![\d.])", data):
        token = m.group(0).decode("ascii", "ignore")
        if is_public_ipv4(token):
            masked = ".".join(token.split(".")[:2] + ["x", "x"])
            hits.append({"file": rel, "pattern": "binary:public_ipv4",
                         "excerpt": "public_ipv4(masked=%s)" % masked})
            break
    return hits


def main():
    if not os.path.isdir(EVIDENCE_DIR):
        print(json.dumps({"error": "evidence dir missing"}, ensure_ascii=False))
        return 2
    os.makedirs(EVIDENCE_DIR, exist_ok=True)
    # 先确保报告文件本身存在（占位），使现场文件计数包含它、扫描计数与落盘后一致。
    if not os.path.exists(OUT_PATH):
        with open(OUT_PATH, "w", encoding="utf-8") as fh:
            fh.write("{}")
    all_files = []
    for base, _, files in os.walk(EVIDENCE_DIR):
        for name in files:
            all_files.append(os.path.join(base, name))
    all_files.sort()
    actual_count = len(all_files)
    text_files = [p for p in all_files if is_text(p) and p != OUT_PATH]
    # 报告自身也纳入扫描（结果为 0 命中）；计数上仍计入 scanned_files_total。
    scan_self = os.path.exists(OUT_PATH)
    binary_files = [p for p in all_files if not is_text(p)]
    hits = []
    for p in text_files:
        hits.extend(scan_text(p))
    if scan_self:
        hits.extend(scan_text(OUT_PATH))
    for p in binary_files:
        hits.extend(scan_binary(p))

    tracked = []
    try:
        out = subprocess.run(["git", "-C", REPO, "ls-files"], capture_output=True, text=True, timeout=60).stdout
        tracked = [l for l in out.splitlines() if l.strip()]
    except Exception:
        tracked = []
    sensitive_tracked = [
        p for p in tracked
        if p.endswith((".jks", ".keystore")) or os.path.basename(p) in (".env", "signing.env")
    ]
    scanned_total = len(text_files) + (1 if scan_self else 0) + len(binary_files)
    result = {
        "generatedAt": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
        "evidenceDir": "docs/evidence/k6-29",
        "scanned_files_total": scanned_total,
        "evidence_dir_actual_file_count": actual_count,
        "text_files_scanned": len(text_files) + (1 if scan_self else 0),
        "binary_files_scanned": len(binary_files),
        "binaryFiles": [os.path.relpath(p, REPO).replace("\\", "/") for p in binary_files],
        "hit_count": len(hits),
        "hits": hits[:80],
        "trackedFilesTotal": len(tracked),
        "sensitiveTrackedFiles": sensitive_tracked,
        "pass": len(hits) == 0 and scanned_total == actual_count and not sensitive_tracked,
    }
    with open(OUT_PATH, "w", encoding="utf-8") as fh:
        json.dump(result, fh, ensure_ascii=False, indent=2)
    print(json.dumps(result, ensure_ascii=False, indent=2))
    return 0 if result["pass"] else 2


if __name__ == "__main__":
    sys.exit(main())
