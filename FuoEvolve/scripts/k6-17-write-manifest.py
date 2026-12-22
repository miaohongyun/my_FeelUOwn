#!/usr/bin/env python3
"""K6.17：复制关键测试 XML 到证据目录，并生成 SHA-256 清单。"""
import hashlib
import json
import shutil
import subprocess
from datetime import datetime
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
OUT = ROOT / "docs" / "evidence" / "k6-17"
OUT.mkdir(parents=True, exist_ok=True)

COPIES = [
    (
        ROOT / "androidApp/build/test-results/testDebugUnitTest/TEST-org.feeluown.mobile.MediaStorePermissionAndIndexSyncTest.xml",
        "permission-exception-tests.xml",
    ),
    (
        ROOT / "androidApp/build/test-results/testDebugUnitTest/TEST-org.feeluown.mobile.lossless.SensitiveUrlLogTest.xml",
        "sensitive-url-log.xml",
    ),
    (
        ROOT / "androidApp/build/test-results/testDebugUnitTest/TEST-org.feeluown.mobile.ReleaseConfigurationAuditTest.xml",
        "release-config-audit.xml",
    ),
    (
        ROOT / "androidApp/build/test-results/testDebugUnitTest/TEST-org.feeluown.mobile.DataUpgradeSafetyTest.xml",
        "upgrade-safety.xml",
    ),
    (
        ROOT / "androidApp/build/test-results/testDebugUnitTest/TEST-org.feeluown.mobile.PermissionRecoveryContractTest.xml",
        "permission-recovery.xml",
    ),
]
for source, name in COPIES:
    if source.is_file():
        shutil.copy2(source, OUT / name)
    else:
        print("MISSING", source)

files = sorted(
    {p for p in ROOT.glob("docs/k6-17-*.zh-CN.md")}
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
    "stage": "K6.17",
    "generatedAt": datetime.now().astimezone().isoformat(timespec="seconds"),
    "gitHead": head,
    "note": "SHA-256 覆盖 K6.17 报告与证据文件；日志和 XML 为本机真实执行结果；不包含任何 keystore 或密码。",
    "files": entries,
}
(OUT / "manifest.json").write_text(
    json.dumps(manifest, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
)
print("manifest files:", len(entries), "head:", head)
