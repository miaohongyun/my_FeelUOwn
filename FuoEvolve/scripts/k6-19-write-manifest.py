#!/usr/bin/env python3
"""K6.19：为报告与验收证据生成 SHA-256 清单。"""
import hashlib
import json
import subprocess
from datetime import datetime
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
OUT = ROOT / "docs" / "evidence" / "k6-19"
OUT.mkdir(parents=True, exist_ok=True)

files = sorted(
    {p for p in ROOT.glob("docs/k6-19-*.zh-CN.md")}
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
    "stage": "K6.19",
    "generatedAt": datetime.now().astimezone().isoformat(timespec="seconds"),
    "gitHead": head,
    "note": (
        "SHA-256 覆盖 K6.19 报告与证据文件；112 条中文查询集、逐条覆盖率证据、"
        "真实流解码证据与上游探测汇总为桌面真实网络实测（经代理出网，非中国大陆直连、非 Android 真机出声验收）；"
        "所有证据均已脱敏，不含真实播放 URL query、vkey、Cookie、Token、卡密或 API Key；"
        "不包含任何 keystore、密码或 local.properties。"
    ),
    "files": entries,
}
(OUT / "manifest.json").write_text(
    json.dumps(manifest, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
)
print("manifest files:", len(entries), "head:", head)
