#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""K6.28-D3 证据脱敏扫描：docs/evidence/k6-28/*.json 不得含未脱敏签名参数、Cookie 或密钥字面量。

命中规则（任一即算命中）：
1. URL query 中出现 sign= / token= / key= / cookie= / auth= 且值长度 >= 8；
2. 文本中出现 `Cookie:` / `Authorization:` / `sec-ch-ua` 头部字面量；
3. 出现未脱敏长 Cookie 值：JSESSIONID / MUSIC_U / ck_info 后跟 >= 8 位值；
4. 出现本地密钥文件引用或密码字面量（.jks / fuo-signing / signing.properties / storePassword / keyPassword / password=...）。
输出：扫描文件数、命中数（必须为 0）与命中明细（只显示规则名+文件，不回显敏感值）。
"""
import glob
import json
import os
import re
import sys

EVIDENCE_GLOBS = [
    "docs/evidence/k6-28/*.json",
    "docs/evidence/k6-28/inputs/*.json",
]
SENSITIVE_QUERY_RE = re.compile(r"[?&](?:sign|token|key|cookie|auth)=([^&\s\"']{8,})", re.IGNORECASE)
HEADER_RE = re.compile(r"(?i)\b(?:cookie|authorization|sec-ch-ua)\s*:\s*\S+")
HEADER_LITERAL_RE = re.compile(r"(?i)\b(?:cookie|authorization)\s*:\s*\S+|sec-ch-ua\s*[:=]")
COOKIE_VALUE_RE = re.compile(r"(?i)\b(?:JSESSIONID|MUSIC_U|ck_info)\s*[=:]\s*[\"']?[A-Za-z0-9%_\-\.]{8,}")
SECRET_FILE_RE = re.compile(
    r"(?i)fuo-signing|\.jks\b|signing\.properties|storePassword|keyPassword|password\s*[:=]\s*[\"'][^\"']{6,}"
)


def scan_text(text: str):
    hits = []
    for m in SENSITIVE_QUERY_RE.finditer(text):
        hits.append(("SENSITIVE_QUERY_PARAM", len(m.group(1))))
    for _ in HEADER_RE.finditer(text):
        hits.append(("SENSITIVE_HEADER_LITERAL", 0))
    for _ in HEADER_LITERAL_RE.finditer(text):
        hits.append(("SENSITIVE_HEADER_LITERAL_2", 0))
    for _ in COOKIE_VALUE_RE.finditer(text):
        hits.append(("UNREDACTED_COOKIE_VALUE", 0))
    for _ in SECRET_FILE_RE.finditer(text):
        hits.append(("SECRET_FILE_OR_PASSWORD_LITERAL", 0))
    return hits


def main():
    files = sorted({p for pattern in EVIDENCE_GLOBS for p in glob.glob(pattern)})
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
        "files": [os.path.relpath(f, "docs/evidence/k6-28") for f in files],
        "hit_count": total_hits,
        "hits": details,
    }, ensure_ascii=False, indent=2))
    return 0 if total_hits == 0 else 1


if __name__ == "__main__":
    sys.exit(main())
