# -*- coding: utf-8 -*-
"""K6.31 W1 G14a 取证探针：复现「晴天(加速挑战版)」点击链路并全程抓 logcat，定位错配播放路径。

只读诊断，不改任何断言/阈值/代码；不写结果到 docs 基线，产物仅存 build/。
"""
import importlib.util, time, subprocess, os, re

ADB = "D:/Android/SDK/platform-tools/adb.exe"
LOG = "build/g14a-probe-logcat.log"

spec = importlib.util.spec_from_file_location("k629", "scripts/k6-29-emulator-verify.py")
m = importlib.util.module_from_spec(spec); spec.loader.exec_module(m)

def sh(*args):
    return subprocess.run([ADB, "shell"] + list(args), capture_output=True, text=True, timeout=30).stdout

def dump():
    sh("uiautomator", "dump", "/sdcard/g14a-ui.xml")
    return sh("cat", "/sdcard/g14a-ui.xml")

def find_rows(xml):
    rows = []
    for n in re.findall(r'<node[^>]*>', xml):
        t = re.search(r' text="([^"]*)"', n)
        b = re.search(r' bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', n)
        if t and b and t.group(1).strip():
            rows.append({"text": t.group(1), "cx": (int(b.group(1))+int(b.group(3)))//2, "cy": (int(b.group(2))+int(b.group(4)))//2})
    return rows

def tap(x, y):
    subprocess.run([ADB, "shell", "input", "tap", str(x), str(y)], timeout=15)

def sample_state(n, interval=1.0):
    outs = []
    for _ in range(n):
        t = sh("dumpsys", "media_session")
        blk = ""
        for seg in t.split("MediaSessionRecord"):
            if "org.feeluown.mobile" in seg:
                blk = seg
        mt = re.search(r"description=([^\n]*)", blk)
        outs.append((mt.group(1) if mt else "")[:120])
        time.sleep(interval)
    return outs

print("== device/installed ==", flush=True)
print(sh("dumpsys", "package", "org.feeluown.mobile").split("versionName")[1][:40] if "versionName" in sh("dumpsys", "package", "org.feeluown.mobile") else "NO_VERSION", flush=True)

# 干净启动
subprocess.run([ADB, "shell", "am", "force-stop", "org.feeluown.mobile"], timeout=15)
subprocess.run([ADB, "shell", "logcat", "-c"], timeout=15)
log_proc = subprocess.Popen([ADB, "logcat", "-v", "time"], stdout=open(LOG, "w", encoding="utf-8", errors="replace"), stderr=subprocess.DEVNULL)
time.sleep(1)

try:
    kb_ok, kb_note = m.ensure_adbkeyboard()
    print("adbkeyboard", kb_ok, flush=True)
    subprocess.run([ADB, "shell", "am", "start", "-n", "org.feeluown.mobile/.MainActivity"], timeout=15)
    time.sleep(6)

    r = m.tap_search_entry_and_type("晴天 周杰伦")
    print("typed", r[0], r[1], flush=True)
    if r[0]:
        try:
            m.tap_online_songs_tab()
        except Exception as e:
            print("tab warn", e, flush=True)
        time.sleep(5)

    xml = dump()
    target = next((x for x in find_rows(xml) if x["text"] == "晴天(加速挑战版)"), None)
    print("target row", target, flush=True)
    if target:
        tap(target["cx"], target["cy"])
        print("CLICKED, sampling 12s...", flush=True)
        states = sample_state(12)
        for i, s in enumerate(states):
            print("sample", i, s, flush=True)
        time.sleep(2)
finally:
    log_proc.terminate()
    time.sleep(1)

print("== logcat highlights ==", flush=True)
pat = re.compile(r"play source|resolve failed|resolve timeout|preload|identity|gate|playTracks|start requested|PlaybackStart|FuoPlaybackService|smart|replacement")
with open(LOG, encoding="utf-8", errors="replace") as fh:
    for line in fh:
        if pat.search(line):
            print(line.rstrip()[:260], flush=True)
print("PROBE_DONE", flush=True)
