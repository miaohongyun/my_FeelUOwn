#!/usr/bin/env python3
"""K6.18：为报告与验收证据生成 SHA-256 清单。"""
import hashlib
import json
import subprocess
from datetime import datetime
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
OUT = ROOT / "docs" / "evidence" / "k6-18"
OUT.mkdir(parents=True, exist_ok=True)

files = sorted(
    {p for p in ROOT.glob("docs/k6-18-*.zh-CN.md")}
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
    "stage": "K6.18",
    "generatedAt": datetime.now().astimezone().isoformat(timespec="seconds"),
    "gitHead": head,
    "note": (
        "SHA-256 覆盖 K6.18 报告与证据文件；日志、模拟器冒烟与自动化回归为本机真实执行结果；"
        "真机、真实听音与中国大陆手机网络用例为 BLOCKED/NOT_RUN，见 not-run-cases.csv；"
        "不包含任何 keystore、密码或 local.properties。"
    ),
    "files": entries,
}
(OUT / "manifest.json").write_text(
    json.dumps(manifest, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
)
print("manifest files:", len(entries), "head:", head)
