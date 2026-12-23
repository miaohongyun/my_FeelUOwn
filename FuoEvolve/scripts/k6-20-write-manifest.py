#!/usr/bin/env python3
"""K6.20：为报告与验收证据生成 SHA-256 清单。"""
import hashlib
import json
import subprocess
from datetime import datetime
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
OUT = ROOT / "docs" / "evidence" / "k6-20"
OUT.mkdir(parents=True, exist_ok=True)

files = sorted(
    {p for p in ROOT.glob("docs/k6-20-*.zh-CN.md")}
    | {p for p in OUT.iterdir() if p.is_file() and p.name != "manifest.json"}
)
entries = []
for path in files:
    data = path.read_bytes()
    entries.append(
        {
            "path": path.relative_to(ROOT).as_posix(),
            "sizeBytes": len(data),
            "sha256": hashlib.sha256(data).hexdigest(),
        }
    )

head = subprocess.run(
    ["git", "rev-parse", "HEAD"], cwd=ROOT, capture_output=True, text=True
).stdout.strip()
manifest = {
    "stage": "K6.20",
    "generatedAt": datetime.now().astimezone().isoformat(timespec="seconds"),
    "gitHead": head,
    "note": (
        "SHA-256 覆盖 K6.20 报告与证据文件；200 条中文测试集（E1-001..E1-112 为 K6.19 原始固定样本，E2-001..E2-088 为新增）、"
        "逐条覆盖率证据、失败样本、质量证据、候选来源审计与上游探测汇总为桌面真实网络实测"
        "（经本地代理出网，非中国大陆直连、非 Android 真机出声验收）；"
        "所有证据均已脱敏，播放 URL 仅保留 scheme 与主机名，不含真实 URL 路径/query、vkey、Cookie、Token、卡密、API Key 或脚本内嵌秘密；"
        "不包含任何 keystore、密码或 local.properties。"
    ),
    "files": entries,
}
(OUT / "manifest.json").write_text(
    json.dumps(manifest, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
)
print("manifest files:", len(entries), "head:", head)
