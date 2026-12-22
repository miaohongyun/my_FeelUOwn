#!/usr/bin/env python3
"""K6.16：复制关键测试 XML 到证据目录，并生成 SHA-256 清单。"""
import hashlib
import json
import shutil
import subprocess
from datetime import datetime
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
OUT = ROOT / "docs" / "evidence" / "k6-16"
OUT.mkdir(parents=True, exist_ok=True)

COPIES = [
    (ROOT / "androidApp/build/test-results/testDebugUnitTest/TEST-org.feeluown.mobile.DownloadFileSupportTest.xml", "download-file-safety.xml"),
    (ROOT / "androidApp/build/test-results/testDebugUnitTest/TEST-org.feeluown.mobile.LocalMusicMigrationTest.xml", "database-migration.xml"),
    (ROOT / "androidApp/build/test-results/testDebugUnitTest/TEST-org.feeluown.mobile.LocalMusicIndexSyncPolicyTest.xml", "mediastore-index-policy.xml"),
    (ROOT / "androidApp/build/test-results/testDebugUnitTest/TEST-org.feeluown.mobile.OfflineAssetReconciliationTest.xml", "offline-asset-reconciliation.xml"),
    (ROOT / "shared/build/test-results/desktopTest/TEST-org.feeluown.mobile.FavoriteCatalogTest.xml", "favorites-catalog.xml"),
    (ROOT / "shared/build/test-results/desktopTest/TEST-org.feeluown.mobile.SearchHistoryPolicyTest.xml", "search-history-policy.xml"),
    (ROOT / "shared/build/test-results/desktopTest/TEST-org.feeluown.mobile.UnifiedCatalogSearchAdapterTest.xml", "unified-catalog-search.xml"),
    (ROOT / "feature/playback/build/test-results/desktopTest/TEST-org.feeluown.mobile.CrossProviderPlaybackFailoverTest.xml", "playback-failover.xml"),
    (ROOT / "core/model/build/test-results/desktopTest/TEST-org.feeluown.mobile.CatalogSearchMergerOptimizationTest.xml", "merger-optimization.xml"),
]
for source, name in COPIES:
    if source.is_file():
        shutil.copy2(source, OUT / name)
    else:
        print("MISSING", source)

files = sorted({p for p in ROOT.glob("docs/k6-16-*.zh-CN.md")} | {p for p in OUT.iterdir() if p.is_file() and p.name != "manifest.json"})
entries = []
for path in files:
    data = path.read_bytes()
    entries.append({
        "path": path.relative_to(ROOT).as_posix(),
        "sizeBytes": len(data),
        "sha256": hashlib.sha256(data).hexdigest(),
    })

head = subprocess.run(["git", "rev-parse", "HEAD"], cwd=ROOT, capture_output=True, text=True).stdout.strip()
manifest = {
    "stage": "K6.16",
    "generatedAt": datetime.now().astimezone().isoformat(timespec="seconds"),
    "gitHead": head,
    "note": "SHA-256 覆盖 K6.16 报告与证据文件；日志和 XML 为本机真实执行结果。",
    "files": entries,
}
(OUT / "manifest.json").write_text(json.dumps(manifest, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
print("manifest files:", len(entries), "head:", head)
