#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""K6.29-D3 门禁校验（K6.29 收口版）：真实时区时间戳窗口、分段退出码、测试类并集覆盖。

输入：
  - build/k6-29-gate.log（各段日志拼接）
  - build/k6-29-gate-start.txt / build/k6-29-gate-end.txt（UTC ISO-8601 Z）
  - build/k6-29-gate-segments.json（[{name, command, exitCode, startedAt, endedAt}]）
  - docs/evidence/k6-29/gate-test-classes-baseline.json（基准测试类清单）
  - **/build/test-results/**/TEST-*.xml
输出：stdout JSON + docs/evidence/k6-29/gate-xml-check.json；校验失败退出码非 0。
"""
import glob
import json
import os
import re
import sys
import xml.etree.ElementTree as ET
from collections import defaultdict
from datetime import datetime, timezone

REPO = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
GATE_LOG = os.path.join(REPO, "build", "k6-29-gate.log")
SEGMENTS_FILE = os.path.join(REPO, "build", "k6-29-gate-segments.json")
START_FILE = os.path.join(REPO, "build", "k6-29-gate-start.txt")
END_FILE = os.path.join(REPO, "build", "k6-29-gate-end.txt")
OUT_DIR = os.path.join(REPO, "docs", "evidence", "k6-29")
BASELINE_FILE = os.path.join(OUT_DIR, "gate-test-classes-baseline.json")

TEST_TASK_HINT = re.compile(r":(?:[A-Za-z0-9_-]+:)*(?:desktopTest|testAndroidHostTest|testDebugUnitTest|testReleaseUnitTest|test)\b")
CACHE_HINT = re.compile(r"\b(FROM-CACHE|UP-TO-DATE)\b")


def read_text(path):
    with open(path, encoding="utf-8", errors="replace") as fh:
        return fh.read()


def parse_ts(value):
    """真实时区解析：Z / ±HH:MM / ±HHMM 统一转 UTC aware；无时区按 UTC。"""
    if not value:
        return None
    s = value.strip()
    s = re.sub(r"([+-]\d{2})(\d{2})$", r"\1:\2", s)
    try:
        dt = datetime.fromisoformat(s.replace("Z", "+00:00"))
    except ValueError:
        m = re.match(r"^(\d{4}-\d{2}-\d{2})T(\d{2}:\d{2}:\d{2})(?:\.(\d+))?", s)
        if not m:
            return None
        dt = datetime.fromisoformat(m.group(1) + "T" + m.group(2))
    if dt.tzinfo is None:
        dt = dt.replace(tzinfo=timezone.utc)
    return dt.astimezone(timezone.utc)


def load_segments():
    """只读 build/k6-29-gate-segments.json（不造假段元数据；缺失即空）。"""
    if not os.path.exists(SEGMENTS_FILE):
        return []
    try:
        data = json.load(open(SEGMENTS_FILE, encoding="utf-8"))
    except Exception:
        return []
    if isinstance(data, list):
        return data
    if isinstance(data, dict) and isinstance(data.get("segments"), list):
        return data["segments"]
    return []


def validate_segments(segments, start_dt, end_dt):
    """K6.29 补充指令 §1.2：每段 exitCode==0、command 非空、起止时间可解析且落在 [gateStart, gateEnd]。"""
    details = []
    for seg in segments:
        started = parse_ts(str(seg.get("startedAt") or ""))
        ended = parse_ts(str(seg.get("endedAt") or ""))
        exit_code = seg.get("exitCode")
        has_command = bool(str(seg.get("command") or "").strip())
        exit_zero = exit_code == 0
        times_parseable = started is not None and ended is not None
        within_window = bool(
            times_parseable and start_dt is not None and end_dt is not None
            and start_dt <= started <= ended <= end_dt
        )
        details.append({
            "name": str(seg.get("name") or ""),
            "exitCode": exit_code,
            "exitZero": exit_zero,
            "hasCommand": has_command,
            "startedAtParseable": started is not None,
            "endedAtParseable": ended is not None,
            "withinGateWindow": within_window,
            "ok": bool(exit_zero and has_command and times_parseable and within_window),
        })
    complete = bool(details) and all(
        d["exitZero"] and d["hasCommand"] and d["startedAtParseable"] and d["endedAtParseable"]
        for d in details
    )
    return details, complete


def main():
    start_raw = read_text(START_FILE).strip() if os.path.exists(START_FILE) else ""
    end_raw = read_text(END_FILE).strip() if os.path.exists(END_FILE) else ""
    start_dt = parse_ts(start_raw)
    end_dt = parse_ts(end_raw)

    log_text = read_text(GATE_LOG) if os.path.exists(GATE_LOG) else ""

    # 1. 日志缓存/最新检查：只统计测试相关 task 行
    cache_lines = []
    task_lines = []
    for idx, line in enumerate(log_text.splitlines(), 1):
        if line.strip().startswith("> Task "):
            if TEST_TASK_HINT.search(line):
                task_lines.append((idx, line.strip()))
                if CACHE_HINT.search(line):
                    cache_lines.append({"line": idx, "text": line.strip()})

    # 2. 分段退出码清单（必须来自真实 segments JSON；缺失时仅由日志 SEG_EXIT 兜底且视为元数据不完整）
    segments = load_segments()
    segments_from_fallback = False
    if not segments:
        seg_exits_from_log = [int(x) for x in re.findall(r"^SEG\d+_EXIT=(\d+)\s*$", log_text, re.M)]
        if seg_exits_from_log:
            segments = [
                {"name": "seg%d" % (i + 1), "command": "", "exitCode": code, "startedAt": "", "endedAt": ""}
                for i, code in enumerate(seg_exits_from_log)
            ]
            segments_from_fallback = True
    segments_exit_zero = bool(segments) and all(int(s.get("exitCode", -1)) == 0 for s in segments)
    segment_details, segments_complete = validate_segments(segments, start_dt, end_dt)
    segments_within_window = bool(segment_details) and all(d["withinGateWindow"] for d in segment_details)

    # 3. XML 扫描（真实时区窗口）
    all_xml = sorted(glob.glob(os.path.join(REPO, "*", "**", "build", "test-results", "**", "TEST-*.xml"), recursive=True))
    excluded_androidtest = [p for p in all_xml if "/androidTest/" in p.replace("\\", "/")]
    xml_files = [p for p in all_xml if p not in excluded_androidtest]

    groups = defaultdict(lambda: {"files": 0, "tests": 0, "failures": 0, "errors": 0, "skipped": 0})
    timestamps = []
    bad_timestamps = []
    classes = set()
    total = failures = errors = skipped = 0
    for path in xml_files:
        root = ET.parse(path).getroot()
        rel = os.path.relpath(path, REPO).replace("\\", "/")
        parts = rel.split("/")
        try:
            idx = parts.index("test-results")
            module = ":" + ":".join(parts[:idx - 1]) if idx > 1 else "root"
            task = parts[idx + 1] if idx + 1 < len(parts) else "unknown"
            key = module + ":" + task
        except ValueError:
            key = "unknown"
        t = int(root.attrib.get("tests", 0))
        fa = int(root.attrib.get("failures", 0))
        er = int(root.attrib.get("errors", 0))
        sk = int(root.attrib.get("skipped", 0))
        g = groups[key]
        g["files"] += 1
        g["tests"] += t
        g["failures"] += fa
        g["errors"] += er
        g["skipped"] += sk
        total += t
        failures += fa
        errors += er
        skipped += sk
        ts_raw = root.attrib.get("timestamp", "")
        timestamps.append(ts_raw)
        ts_dt = parse_ts(ts_raw)
        in_window = bool(ts_dt and start_dt and end_dt and start_dt <= ts_dt <= end_dt)
        if not in_window:
            bad_timestamps.append({
                "file": rel,
                "timestamp": ts_raw,
                "parsedUtc": ts_dt.isoformat() if ts_dt else None,
            })
        for c in root.iter("testcase"):
            if c.attrib.get("classname"):
                classes.add(c.attrib["classname"])

    # 4. 基准测试类覆盖
    baseline_classes = []
    if os.path.exists(BASELINE_FILE):
        try:
            bdata = json.load(open(BASELINE_FILE, encoding="utf-8"))
            baseline_classes = list(bdata.get("testClasses", [])) if isinstance(bdata, dict) else list(bdata)
        except Exception:
            baseline_classes = []
    baseline_set = set(baseline_classes)
    missing_test_classes = sorted(baseline_set - classes)
    extra_test_classes = sorted(classes - baseline_set)

    build_successful_count = len(re.findall(r"^BUILD SUCCESSFUL", log_text, re.M))
    build_failed_count = len(re.findall(r"^BUILD FAILED", log_text, re.M))

    result = {
        "gateStart": start_raw,
        "gateEnd": end_raw,
        "gateWindowValid": bool(start_dt and end_dt and start_dt <= end_dt),
        "segments": segments,
        "segmentsFromLogFallback": segments_from_fallback,
        "segmentsExitAllZero": segments_exit_zero,
        "segmentsMetadataComplete": segments_complete,
        "segmentsWithinGateWindow": segments_within_window,
        "segmentValidation": segment_details,
        "baselineFile": "docs/evidence/k6-29/gate-test-classes-baseline.json",
        "xmlFiles": [os.path.relpath(p, REPO).replace("\\", "/") for p in xml_files],
        "xmlFilesTotal": len(xml_files),
        "excludedAndroidTestXmlCount": len(excluded_androidtest),
        "excludedAndroidTestXml": [os.path.relpath(p, REPO).replace("\\", "/") for p in excluded_androidtest],
        "totals": {"tests": total, "failures": failures, "errors": errors, "skipped": skipped},
        "uniqueTestClasses": len(classes),
        "baselineTestClassCount": len(baseline_set),
        "missingTestClasses": missing_test_classes,
        "extraTestClasses": extra_test_classes,
        "groups": {k: groups[k] for k in sorted(groups)},
        "xmlTimestampInGateWindowCount": len(xml_files) - len(bad_timestamps),
        "xmlTimestampTotal": len(xml_files),
        "xmlTimestampMin": min(timestamps) if timestamps else "",
        "xmlTimestampMax": max(timestamps) if timestamps else "",
        "timestampsOutOfWindow": bad_timestamps,
        "testTaskLinesTotal": len(task_lines),
        "cacheOrUpToDateLineCount": len(cache_lines),
        "cacheOrUpToDateLines": cache_lines,
        "gateLogBuildSuccessful": build_successful_count > 0 and build_failed_count == 0,
        "gateLogBuildSuccessfulCount": build_successful_count,
        "gateLogBuildFailedCount": build_failed_count,
        "pass": False,
    }
    ok = (
        len(xml_files) > 0
        and failures == 0
        and errors == 0
        and skipped == 0
        and result["gateWindowValid"]
        and not bad_timestamps
        and len(cache_lines) == 0
        and result["gateLogBuildSuccessful"]
        and segments_exit_zero
        and segments_complete
        and segments_within_window
        and len(baseline_set) > 0
        and len(missing_test_classes) == 0
    )
    result["pass"] = ok
    os.makedirs(OUT_DIR, exist_ok=True)
    out_path = os.path.join(OUT_DIR, "gate-xml-check.json")
    with open(out_path, "w", encoding="utf-8") as fh:
        json.dump(result, fh, ensure_ascii=False, indent=2)
    print(json.dumps(result, ensure_ascii=False, indent=2))
    return 0 if ok else 2


if __name__ == "__main__":
    sys.exit(main())
