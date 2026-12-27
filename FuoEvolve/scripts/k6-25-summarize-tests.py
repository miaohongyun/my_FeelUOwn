#!/usr/bin/env python3
"""K6.25 全量测试 XML 汇总：只统计 mtime 晚于基线的本次运行产物，避免旧 XML 混入。

用法：
  python3 scripts/k6-25-summarize-tests.py --baseline $(date +%s) --out docs/evidence/k6-25/test-summary.json
"""
import argparse
import glob
import json
import os
import xml.etree.ElementTree as ET


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--baseline", type=float, required=True, help="本次运行开始前的 Unix 秒时间戳")
    parser.add_argument("--root", default=".")
    parser.add_argument("--out", default="docs/evidence/k6-25/test-summary.json")
    args = parser.parse_args()

    pattern = os.path.join(args.root, "**", "build", "test-results", "**", "TEST-*.xml")
    files = [p for p in glob.glob(pattern, recursive=True) if os.path.getmtime(p) > args.baseline]
    files.sort()

    totals = {"suites": 0, "tests": 0, "failures": 0, "errors": 0, "skipped": 0}
    problems = []
    by_source_set = {}
    for path in files:
        try:
            root = ET.parse(path).getroot()
        except Exception as e:
            problems.append({"file": path, "parse_error": str(e)})
            continue
        suite_tests = int(root.get("tests", "0"))
        suite_failures = int(root.get("failures", "0"))
        suite_errors = int(root.get("errors", "0"))
        suite_skipped = int(root.get("skipped", "0"))
        totals["suites"] += 1
        totals["tests"] += suite_tests
        totals["failures"] += suite_failures
        totals["errors"] += suite_errors
        totals["skipped"] += suite_skipped
        # 归类 source set（desktopTest / testAndroidHostTest / testDebugUnitTest / ...）
        parts = path.replace("\\", "/").split("/build/test-results/")[-1].split("/")
        source_set = parts[0] if parts else "unknown"
        agg = by_source_set.setdefault(source_set, {"suites": 0, "tests": 0, "failures": 0, "errors": 0, "skipped": 0})
        agg["suites"] += 1
        agg["tests"] += suite_tests
        agg["failures"] += suite_failures
        agg["errors"] += suite_errors
        agg["skipped"] += suite_skipped
        if suite_failures or suite_errors:
            for tc in root.findall("testcase"):
                for tag in ("failure", "error"):
                    el = tc.find(tag)
                    if el is not None:
                        problems.append({
                            "file": path,
                            "suite": root.get("name"),
                            "testcase": tc.get("name"),
                            "kind": tag,
                            "message": (el.get("message") or "")[:400],
                        })

    doc = {
        "stage": "K6.25-4",
        "baseline_epoch": args.baseline,
        "xml_files_count": len(files),
        "totals": totals,
        "by_source_set": by_source_set,
        "problems": problems,
    }
    os.makedirs(os.path.dirname(args.out), exist_ok=True)
    with open(args.out, "w", encoding="utf-8") as f:
        json.dump(doc, f, ensure_ascii=False, indent=2)
    print(json.dumps({"xml_files_count": len(files), "totals": totals,
                      "problems_count": len(problems), "by_source_set": by_source_set},
                     ensure_ascii=False, indent=2))
    if problems:
        for p in problems[:20]:
            print("PROBLEM:", json.dumps(p, ensure_ascii=False))


if __name__ == "__main__":
    main()
