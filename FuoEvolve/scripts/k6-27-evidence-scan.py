#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""K6.27-D3 证据脱敏扫描：docs/evidence/k6-27/*.json 不得含未脱敏签名参数或 Cookie。

命中规则（任一即算命中）：
1. URL query 中出现 sign= / token= / key= / cookie= / auth= 且值长度 >= 8；
2. 文本中出现 `Cookie:` / `Authorization:` 头部字面量；
3. 出现本地绝对路径中的密钥文件引用（如 fuo-signing / .jks）。
输出：扫描文件数、命中数（必须为 0）与命中明细（只显示规则名+文件，不回显敏感值）。
"""
import glob
import json
import os
import re
import sys

EVIDENCE_GLOB = "docs/evidence/k6-27/*.json"
SENSITIVE_QUERY_RE = re.compile(r"[?&](?:sign|token|key|cookie|auth)=([^&\s\"']{8,})", re.IGNORECASE)
HEADER_RE = re.compile(r"(?i)\b(?:cookie|authorization)\s*:\s*\S+")
SECRET_FILE_RE = re.compile(r"(?i)fuo-signing|\.jks\b|signing\.properties")


def scan_text(text: str):
    hits = []
    for m in SENSITIVE_QUERY_RE.finditer(text):
        hits.append(("SENSITIVE_QUERY_PARAM", len(m.group(1))))
    for _ in HEADER_RE.finditer(text):
        hits.append(("SENSITIVE_HEADER_LITERAL", 0))
    for _ in SECRET_FILE_RE.finditer(text):
        hits.append(("SECRET_FILE_REFERENCE", 0))
    return hits


def main():
    files = sorted(glob.glob(EVIDENCE_GLOB))
    total_hits = 0
    details = []
    for path in files:
        try:
            text = open(path, encoding="utf-8").read()
            json.loads(text)  # 顺带确认 JSON 可解析
        except Exception as exc:
            details.append({"file": path, "rule": "INVALID_JSON", "error": str(exc)[:120]})
            total_hits += 1
            continue
        hits = scan_text(text)
        if hits:
            total_hits += len(hits)
            for rule, length in hits:
                details.append({"file": path, "rule": rule, "matched_value_length": length})
    print(json.dumps({
        "scanned_files": len(files),
        "files": [os.path.basename(f) for f in files],
        "hit_count": total_hits,
        "hits": details,
    }, ensure_ascii=False, indent=2))
    return 0 if total_hits == 0 else 1


if __name__ == "__main__":
    sys.exit(main())
