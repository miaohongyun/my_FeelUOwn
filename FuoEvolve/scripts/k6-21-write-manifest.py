#!/usr/bin/env python3
"""K6.21：为报告与验收证据生成 SHA-256 清单。"""
import hashlib
import json
import subprocess
from datetime import datetime
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
OUT = ROOT / "docs" / "evidence" / "k6-21"
OUT.mkdir(parents=True, exist_ok=True)

files = sorted(
    {p for p in ROOT.glob("docs/k6-21-*.zh-CN.md")}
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
    "stage": "K6.21",
    "generatedAt": datetime.now().astimezone().isoformat(timespec="seconds"),
    "gitHead": head,
    "note": (
        "SHA-256 覆盖 K6.21 报告与证据文件；200 首固定测试集沿用 K6.20（不删失败样本、不改成功标准、不重挑易播歌曲）。"
        "本阶段结论区分工程/曲库/Android 真机/投屏与电视歌词/个人音乐库各自独立判定；"
        "无 Android 实体设备、无中国大陆家庭 Wi-Fi/移动数据、无真实电视时相关项如实标 NOT_RUN/RESOURCE_BLOCKED，"
        "桌面经代理出网不冒充中国大陆直连，技术可播放不冒充合法授权。"
        "所有证据脱敏，不含客户端 IP、真实播放 URL 路径/query/vkey、Cookie、Token、卡密或脚本内嵌秘密；"
        "不包含任何 keystore、密码或 local.properties。"
    ),
    "files": entries,
}
(OUT / "manifest.json").write_text(
    json.dumps(manifest, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
)
print("manifest files:", len(entries), "head:", head)
