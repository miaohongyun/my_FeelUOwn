#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""K6.29-D2 模拟器双轨验收脚本（G14a Release 真实播放器 + G14b Debug 严口径仪器化）。

只采集真实测量值，不伪造 PASS：
 1. 记录 AVD/API/adb devices、Release/Debug APK 路径与 SHA-256、原始模拟器代理（finally 恢复）；
 2. 启动模拟器、安装 Release APK、pm clear、授予通知权限；
 3. G14a：清空代理 -> 启动 App -> 输入「晴天 周杰伦」搜索 -> uiautomator 定位 Top1 并点击
    （tClick 在 tap 发出前记录）-> 25s 每秒 dumpsys media_session 采样 state/position/metadata，
    要求 state=PLAYING(3)、title=晴天、artist 含周杰伦、稳态 position rate 中位 ∈[0.95,1.05]；
    若直连被模拟器 NAT 阻断则记录 logcat 原文与截图，再设代理 10.0.2.2:7897 重跑完整 Release 验证；
 4. G14b：运行 K629PlaybackInstrumentedTest（5 个方法共 7 个断言载荷），解析 XML 内部 timestamp
    是否落在 [start-60s, end+60s]，拉取 k629-instrumented/*.json 汇总；
 5. finally 重新安装最终 Release APK 并启动确认，恢复原代理/亮屏，默认 adb emu kill。
"""
import argparse
import glob
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

SDK = os.environ.get("ANDROID_SDK_ROOT", r"D:/Android/SDK")
ADB = os.path.join(SDK, "platform-tools", "adb.exe")
AAPT2 = os.path.join(SDK, "build-tools", "37.0.0", "aapt2.exe")
APKSIGNER = os.path.join(SDK, "build-tools", "37.0.0", "apksigner.bat")
PKG = "org.feeluown.mobile"
REPO = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
EVIDENCE_DIR = os.path.join(REPO, "docs", "evidence", "k6-29")
SCREENSHOT_DIR = os.path.join(EVIDENCE_DIR, "screenshots")
# K6.29-D-4：每轮运行独立截图目录，只统计本轮产物，绝不 glob 历史 release-*.png。
RUN_ID = time.strftime("%Y%m%dT%H%M%SZ", time.gmtime())
RUN_SCREENSHOT_DIR = os.path.join(SCREENSHOT_DIR, "run-" + RUN_ID)
INSTRUMENTED_TEST = os.path.join(
    REPO, "androidApp", "src", "androidTest", "kotlin", "org", "feeluown", "mobile",
    "K629PlaybackInstrumentedTest.kt",
)
EXPECTED_PAYLOADS = [
    "v1RealSearchTop1ClickPlaysOriginalContinuously",
    "v2SingleRepeatWrapsAtRealTrackEnd",
    "v3aNaturalTransitionsHaveMeasuredAudibleGap",
    "v3bSub1PreloadedNoSourceIsSkippedWithoutAudiblePlayback",
    "v3bSub2TimeoutTrackGetsRealAuditionThenAdvances",
    "v3bSub3ConsecutiveNoSourceGuardVisitsN1ToN5ThenStops",
    "v4BackgroundNaturalTransitionAndRepeatCommandVerified",
]
SEARCH_QUERY = "晴天 周杰伦"


def run(cmd, timeout=120, cwd=None, env=None):
    try:
        r = subprocess.run(cmd, capture_output=True, text=True, encoding="utf-8",
                           errors="replace", timeout=timeout, cwd=cwd, env=env)
        return r.returncode, (r.stdout or "") + (r.stderr or "")
    except subprocess.TimeoutExpired:
        return 124, "TIMEOUT"


def adb(*args, timeout=60):
    _, out = run([ADB] + list(args), timeout=timeout)
    return out.strip()


def adb_shell(cmd, timeout=60):
    return adb("shell", cmd, timeout=timeout)


def devices():
    return [line.split()[0] for line in adb("devices").splitlines()[1:] if line.strip().endswith("device")]


def sha256_file(path):
    h = hashlib.sha256()
    with open(path, "rb") as fh:
        for chunk in iter(lambda: fh.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def ensure_emulator(avd):
    if devices():
        return devices()[0], False
    qemu = os.path.join(SDK, "emulator", "qemu", "windows-x86_64", "qemu-system-x86_64-headless.exe")
    env = dict(os.environ)
    dll_paths = os.path.join(SDK, "emulator", "lib64") + os.pathsep + os.path.dirname(qemu)
    env["PATH"] = dll_paths + os.pathsep + env.get("PATH", "")
    # K6.30：本机 SwiftShader/Vulkan 初始化后会 3s 内静默 exit(1)，且 -memory 会被 -android-hw 覆盖。
    # 首选已实测稳定的 -gpu off + 内层 -m 3072（3GB 防 LMK 杀前台 App）；候选失败若进程已退出立即换下一候选，不干等 300s。
    base = [qemu, "-avd", avd, "-no-snapshot", "-no-boot-anim", "-no-window"]
    candidates = [
        base + ["-gpu", "off", "-no-audio", "-qemu", "-m", "3072"],
        base + ["-gpu", "swiftshader_indirect"],
    ]
    for cand_idx, cmd in enumerate(candidates):
        boot_timeout_s = 180 if cand_idx == 0 else 120
        proc = subprocess.Popen(cmd, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, env=env)
        deadline = time.time() + boot_timeout_s
        while time.time() < deadline:
            if proc.poll() is not None:
                print("emulator candidate exited early rc=%s: %s" % (proc.returncode, cmd), flush=True)
                break
            if devices():
                if adb("shell", "getprop", "sys.boot_completed").strip() == "1":
                    return devices()[0], True
            time.sleep(3)
        if proc.poll() is None:
            proc.terminate()
            try:
                proc.wait(timeout=10)
            except Exception:
                proc.kill()
        time.sleep(3)
    raise RuntimeError("emulator boot timeout")


def ensure_adbkeyboard():
    """确保模拟器已安装 ADBKeyboard（用于 adb 注入中文搜索词）；返回 (是否可用, 说明)。"""
    apk_path = os.path.join(REPO, "build", "k6-27-logs", "ADBKeyboard.apk")
    pkgs = adb_shell("pm list packages")
    if "com.android.adbkeyboard" in pkgs:
        return True, "already_installed"
    if os.path.exists(apk_path):
        code, out = run([ADB, "install", "-r", apk_path], timeout=120)
        if code == 0:
            return True, "installed_from_" + os.path.relpath(apk_path, REPO).replace("\\", "/")
        return False, "install_failed: " + out.strip()[:200]
    return False, "apk_missing:" + apk_path


def screenshot(name):
    os.makedirs(RUN_SCREENSHOT_DIR, exist_ok=True)
    remote = "/data/local/tmp/" + name + ".png"
    adb_shell("screencap -p " + remote)
    dst = os.path.join(RUN_SCREENSHOT_DIR, name + ".png")
    adb("pull", remote, dst)
    adb_shell("rm -f " + remote)
    return os.path.relpath(dst, REPO).replace("\\", "/") if os.path.exists(dst) else ""


def ui_dump():
    adb_shell("uiautomator dump /sdcard/k629_ui.xml")
    local = os.path.join(REPO, "build", "k6-29-logs", "ui.xml")
    os.makedirs(os.path.dirname(local), exist_ok=True)
    adb("pull", "/sdcard/k629_ui.xml", local)
    try:
        return ET.parse(local).getroot()
    except Exception:
        return None


def node_bounds(node):
    b = node.attrib.get("bounds", "")
    m = re.findall(r"-?\d+", b)
    if len(m) != 4:
        return None
    x1, y1, x2, y2 = map(int, m)
    if x2 <= x1 or y2 <= y1:
        return None
    return (x1 + x2) // 2, (y1 + y2) // 2


def subtree_text(node):
    return (node.attrib.get("text", "") + " " + node.attrib.get("content-desc", "")).strip()


def find_song_row(root, title, artist):
    """在 uiautomator 树中找同时含标题与歌手的最佳可点击卡片，返回 (cx, cy, detail)。"""
    best = None
    for parent in root.iter("node"):
        texts = []
        bounds_candidate = None
        for child in parent.iter("node"):
            t = subtree_text(child)
            if t:
                texts.append(t)
                if bounds_candidate is None and t == title:
                    bounds_candidate = node_bounds(child)
        joined = " ".join(texts)
        if title in joined and artist in joined:
            tb = node_bounds(parent)
            if tb is not None and (bounds_candidate is not None or title in joined):
                # 优先节点自身 bounds 最贴近标题节点的祖先卡片
                depth_bonus = len(list(parent.iter("node")))
                if best is None or depth_bonus < best[0]:
                    best = (depth_bonus, tb, joined[:160])
    if best is None:
        return None
    return best[1][0], best[1][1], best[2]


def parse_media_session(dump, uptime_ms=None):
    """解析 dumpsys media_session 中当前 Playing/有 metadata 的 PlaybackState。

    dumpsys 输出的 position 是上次 PlaybackState 发布时的缓存位置（约每 3s 批量更新一次），
    PLAYING 时需按 position + (uptime_now - updated) 外推实时位置，否则 1s 速率呈 0/3 交替伪影。
    """
    state = None
    position = None
    title = ""
    artist = ""
    updated = None
    speed = None
    # 兼容旧格式 state=3(PLAYING) 与 Android 17 新格式 state=PLAYING(3)，position 允许 -1
    m_new = list(re.finditer(
        r"state=PlaybackState \{state=[A-Z_]+\((\d+)\), position=(-?\d+)"
        r"(?:, buffered position=(\d+), speed=([\d.]+), updated=(\d+))?", dump))
    if m_new:
        last = m_new[-1]
        state, position = int(last.group(1)), int(last.group(2))
        if last.group(4) is not None:
            speed = float(last.group(4))
            updated = int(last.group(5))
    else:
        m_all = list(re.finditer(
            r"state=PlaybackState \{state=(\d+)\(([^)]*)\), position=(-?\d+)"
            r"(?:, buffered position=(\d+), speed=([\d.]+), updated=(\d+))?", dump))
        if m_all:
            last = m_all[-1]
            state, position = int(last.group(1)), int(last.group(3))
            if last.group(5) is not None:
                speed = float(last.group(5))
                updated = int(last.group(6))
    if state == 3 and position is not None and uptime_ms is not None \
            and updated is not None and speed is not None and 0.99 <= speed <= 1.01:
        lag_ms = uptime_ms - updated
        if 0 <= lag_ms <= 5000:
            position = int(round(position + lag_ms))
    desc = re.findall(r"description=([^,\n]+),\s*([^,\n]+),\s*([^,\n]*)", dump)
    if desc:
        title = desc[-1][0].strip()
        artist = desc[-1][1].strip()
    if not title:
        tm = re.findall(r"METADATA_KEY_TITLE[^\n]*?=(.*)", dump)
        if tm:
            title = tm[-1].strip()
    if not artist:
        am = re.findall(r"METADATA_KEY_ARTIST[^\n]*?=(.*)", dump)
        if am:
            artist = am[-1].strip()
    return state, position, title, artist


def read_media_session():
    """单次 adb 调用读取开机时钟 /proc/uptime 与 media_session，外推平滑 PLAYING 实时位置。"""
    raw = adb_shell("cat /proc/uptime; dumpsys media_session")
    try:
        uptime_ms = float(raw.split()[0]) * 1000.0
    except (IndexError, ValueError):
        uptime_ms = None
    return parse_media_session(raw, uptime_ms)


def edit_text_readback(root):
    """从 uiautomator UI 树读取搜索框 EditText 的 text 属性（真实回读，不信任广播返回码）。"""
    if root is None:
        return ""
    for n in root.iter("node"):
        if n.attrib.get("class", "").endswith("EditText"):
            return (n.attrib.get("text") or "").strip()
    return ""


def _focus_edit_text():
    """显式点击搜索页 EditText 获取焦点，返回是否找到。"""
    root = ui_dump()
    if root is None:
        return False
    for n in root.iter("node"):
        if n.attrib.get("class", "").endswith("EditText"):
            fb = node_bounds(n)
            if fb:
                adb_shell("input tap %d %d" % fb)
                time.sleep(1)
                return True
    return False


def input_search_query(query):
    """通过 ADBKeyboard 广播输入中文并回读 EditText；返回 (方式, 原IME, 回读文本)。"""
    import base64
    pkgs = adb_shell("pm list packages")
    ime = adb_shell("settings get secure default_input_method")
    if "com.android.adbkeyboard" not in pkgs:
        return "UNAVAILABLE", ime, ""
    adb_shell("ime enable com.android.adbkeyboard/.AdbIME")
    adb_shell("ime set com.android.adbkeyboard/.AdbIME")
    time.sleep(1)
    adb_shell("am broadcast -p com.android.adbkeyboard -a ADB_CLEAR_TEXT")
    time.sleep(0.3)
    b64 = base64.b64encode(query.encode("utf-8")).decode("ascii")
    adb_shell("am broadcast -p com.android.adbkeyboard -a ADB_INPUT_B64 --es msg " + b64)
    time.sleep(1.5)
    return "ADBKeyboard", ime, edit_text_readback(ui_dump())


def tap_search_entry_and_type(query):
    """首页点击搜索入口 -> 输入框真实回读校验（最多 3 次）-> 触发搜索。

    返回 (typed, note, inputMethod, inputReadback, imeLog)。
    若 API 37 上 ADBKeyboard IME 窗口不可用，回退纯 ASCII 拼音输入（不依赖 IME 窗口），
    并在触发搜索后由 run_release_playback 校验首个结果卡片严格为 晴天/周杰伦。
    """
    root = ui_dump()
    if root is None:
        return False, "uiautomator dump 失败", "NONE", "", ""
    entry = None
    for n in root.iter("node"):
        if n.attrib.get("content-desc") == "搜索":
            entry = node_bounds(n) or node_bounds(_find_clickable_ancestor(n, root))
            break
    if entry is None:
        for n in root.iter("node"):
            if "搜索" in subtree_text(n):
                entry = node_bounds(n)
                if entry:
                    break
    if entry is None:
        return False, "未找到首页搜索入口", "NONE", "", ""
    adb_shell("input tap %d %d" % entry)
    time.sleep(2)
    token = query.split()[0] if query.split() else query
    attempts = []
    method, orig_ime, readback = "UNAVAILABLE", "", ""
    for attempt in range(3):
        _focus_edit_text()
        method, orig_ime, readback = input_search_query(query)
        attempts.append({"attempt": attempt + 1, "method": method, "readback": readback})
        if readback and token in readback:
            break
        time.sleep(1.5)
    used_method = "ADBKeyboard" if (readback and token in readback) else ""
    # 兜底：纯 ASCII 拼音输入，完全不依赖 IME 窗口与剪贴板；由结果卡片回读严格校验等价性。
    if not used_method and query == "晴天 周杰伦":
        _focus_edit_text()
        adb_shell("am broadcast -p com.android.adbkeyboard -a ADB_CLEAR_TEXT")
        adb_shell("input text qingtian")
        time.sleep(1.5)
        pinyin_readback = edit_text_readback(ui_dump())
        attempts.append({"attempt": "pinyin_fallback", "method": "input_text_ascii", "readback": pinyin_readback})
        if "qingtian" in pinyin_readback.lower():
            used_method = "input_text_ascii(qingtian)"
            readback = pinyin_readback
    if not used_method:
        return False, "中文/拼音输入回读均为空: " + json.dumps(attempts, ensure_ascii=False), "FAILED", readback, json.dumps(attempts, ensure_ascii=False)
    # 触发搜索：找可点击的「搜索」按钮，否则 ENTER
    root = ui_dump()
    clicked = False
    if root is not None:
        for n in root.iter("node"):
            if n.attrib.get("content-desc") == "搜索" and n.attrib.get("clickable") == "true":
                b = node_bounds(n)
                if b:
                    adb_shell("input tap %d %d" % b)
                    clicked = True
                    break
    if not clicked:
        adb_shell("input keyevent 66")
    return True, used_method, used_method, readback, json.dumps(attempts, ensure_ascii=False)


def tap_online_songs_tab():
    """在搜索结果页切到「在线音乐」歌曲标签，使真实曲目行具备可点击播放按钮（license 门禁下统一卡片不可点）。"""
    root = ui_dump()
    if root is None:
        return False, "ui_dump 失败"
    for n in root.iter("node"):
        if (n.attrib.get("text") or "").strip() == "在线音乐":
            b = node_bounds(_find_clickable_ancestor(n, root))
            if not b:
                b = node_bounds(n)
            if b:
                adb_shell("input tap %d %d" % b)
                time.sleep(2)
                return True, "tapped 在线音乐 tab bounds=%s" % (b,)
    return False, "未找到 在线音乐 标签"


def _find_clickable_ancestor(node, root):
    parent_map = {c: p for p in root.iter() for c in p}
    cur = node
    for _ in range(6):
        cur = parent_map.get(cur)
        if cur is None:
            break
        if cur.attrib.get("clickable") == "true":
            return cur
    return node


def _norm_title(text):
    """K6.29-D-2.4：严格标题口径（仅去首尾空白），禁止 startswith 放过 晴天 DJ版 等变体。"""
    return (text or "").strip()


def _clickable_rect(node):
    """返回节点 bounds 四元组 (x1, y1, x2, y2)，非法返回 None。"""
    m = re.findall(r"-?\d+", node.attrib.get("bounds", ""))
    if len(m) != 4:
        return None
    x1, y1, x2, y2 = map(int, m)
    if x2 <= x1 or y2 <= y1:
        return None
    return x1, y1, x2, y2


def _text_segments(raw):
    """把 Compose 合并语义节点的 text 拆成段（换行 / 逗号分隔：标题, 歌手 · 专辑, 来源）。"""
    raw = (raw or "").strip()
    if not raw:
        return []
    parts = [p.strip() for p in re.split(r"[\r\n]+", raw) if p.strip()]
    if len(parts) == 1:
        head = re.split(r"[,，]", raw)[0].strip()
        if head and head != raw:
            parts = [head, raw]
    return parts


def _row_texts(node):
    """收集可点击卡片自身与子树中的文本段（去重，保持出现顺序）。"""
    texts = []
    for seg in _text_segments(node.attrib.get("text")):
        if seg not in texts:
            texts.append(seg)
    for c in node.iter("node"):
        if c is node:
            continue
        for seg in _text_segments(c.attrib.get("text")):
            if seg not in texts:
                texts.append(seg)
    return texts


def find_song_rows(root, anchor_title="晴天", anchor_artist=None):
    """K6.29-D-4：定位搜索结果列表中的全部可点击歌曲卡片（按屏幕从上到下排序）。

    以含 anchor_title 的卡片为锚点，收集与其同列、垂直相邻的整段列表卡片，**包含锚点上方的行**，
    因此返回值 [0] 就是列表视觉第一位，调用方不得跳过首位去下方挑同名原唱。
    anchor_artist 仅用于优先挑选「标题+歌手」都匹配的卡片作为锚点，不用于过滤返回列表。
    """
    candidates = []
    seen = set()
    for node in root.iter("node"):
        if node.attrib.get("clickable") != "true":
            continue
        r = _clickable_rect(node)
        if not r:
            continue
        x1, y1, x2, y2 = r
        height = y2 - y1
        # K6.30：320x640 屏幕「在线音乐」标签下歌曲行高约 79px，阈值从 100 下调到 60（仍排除 48px 标签/按钮）。
        if height < 60 or height > 800:
            continue
        descs = [(c.attrib.get("content-desc") or "").strip() for c in node.iter("node")]
        if any(d in ("下一首", "上一首") for d in descs):
            continue
        key = (x1, y1, x2, y2)
        if key in seen:
            continue
        seen.add(key)
        texts = _row_texts(node)
        if not texts:
            continue
        candidates.append({
            "x1": x1, "y1": y1, "x2": x2, "y2": y2,
            "cx": (x1 + x2) // 2, "cy": (y1 + y2) // 2,
            "top": y1, "bottom": y2,
            "title": texts[0], "texts": texts[:6],
            "joined": " ".join(texts) + " " + " ".join(descs),
        })

    # 去掉被外层卡片完整包含的嵌套可点击子节点（如卡片内的更多按钮），只保留卡片本身。
    def _contains(a, b):
        return (a["x1"] <= b["x1"] and a["y1"] <= b["y1"]
                and a["x2"] >= b["x2"] and a["y2"] >= b["y2"]
                and (a["x1"], a["y1"], a["x2"], a["y2"]) != (b["x1"], b["y1"], b["x2"], b["y2"]))
    candidates = [c for c in candidates if not any(_contains(d, c) for d in candidates if d is not c)]

    def _title_matches(c):
        return c["title"] == anchor_title or anchor_title in _text_segments(c["title"])
    anchor = next((c for c in candidates if _title_matches(c) and anchor_artist and anchor_artist in c["joined"]), None)
    if anchor is None:
        anchor = next((c for c in candidates if _title_matches(c)), None)
    if anchor is None:
        return []

    ax1, ax2 = anchor["x1"], anchor["x2"]
    def _same_column(c):
        ov = min(c["x2"], ax2) - max(c["x1"], ax1)
        return ov > 0 and ov >= 0.6 * min(c["x2"] - c["x1"], ax2 - ax1)
    column = sorted([c for c in candidates if _same_column(c)], key=lambda c: c["top"])
    ai = column.index(anchor)
    lo = ai
    while lo > 0 and (column[lo]["top"] - column[lo - 1]["bottom"]) <= 200:
        lo -= 1
    hi = ai
    while hi + 1 < len(column) and (column[hi + 1]["top"] - column[hi]["bottom"]) <= 200:
        hi += 1
    return column[lo:hi + 1]


def find_repeat_label(root):
    """在播放页 UI 树中找循环模式文字按钮（不循环/全部循环/单曲循环），返回 (label, node, bounds)。"""
    labels = ("不循环", "全部循环", "单曲循环")
    for node in root.iter("node"):
        text = (node.attrib.get("text") or "").strip()
        if text in labels:
            b = node_bounds(node)
            if b:
                return text, node, b
    return None, None, None


def find_mini_player(root, title):
    """定位搜索结果页底部的迷你播放条（可点击容器：含当前曲目标题 + 播放控制 content-desc）。"""
    for node in root.iter("node"):
        if node.attrib.get("clickable") != "true":
            continue
        texts = []
        descs = []
        for c in node.iter("node"):
            texts.extend(_text_segments(c.attrib.get("text")))
            d = (c.attrib.get("content-desc") or "").strip()
            if d:
                descs.append(d)
        if title and any(_norm_title(t) == title for t in texts) and \
                any(d in ("下一首", "上一首", "播放", "暂停") for d in descs):
            b = node_bounds(node)
            if b:
                return b
    return None


def _tap_clickable(node, root):
    """优先点击节点自身，若不可点击则向上找可点击祖先；返回是否已点击。"""
    cur = node
    for _ in range(6):
        if cur is None:
            break
        if cur.attrib.get("clickable") == "true":
            b = node_bounds(cur)
            if b:
                adb_shell("input tap %d %d" % b)
                return True
        cur = _find_clickable_ancestor(cur, root) if cur is node else None
    b = node_bounds(node)
    if b:
        adb_shell("input tap %d %d" % b)
        return True
    return False


def _collect_media_samples(duration_s, stop_after_ready_s=None):
    """按 1s 对齐节拍采集 dumpsys media_session 样本。"""
    samples = []
    first_playing_wall = -1.0
    deadline = time.time() + duration_s
    while time.time() < deadline:
        loop_started = time.time()
        st, pos, title, artist = read_media_session()
        wall = time.time() * 1000.0
        samples.append({"wallMs": round(wall, 1), "state": st, "positionMs": pos,
                        "title": title, "artist": artist})
        if first_playing_wall < 0 and st == 3 and title:
            first_playing_wall = wall
        if stop_after_ready_s and first_playing_wall >= 0 and \
                (wall - first_playing_wall) >= stop_after_ready_s * 1000.0:
            break
        time.sleep(max(0.05, 1.0 - (time.time() - loop_started)))
    return samples, first_playing_wall


def _steady_rate(samples, expected_title):
    """计算指定标题曲目在 state==3 时的相邻样本 position 速率中位数（dt 0.7~1.3s）。"""
    steady = [s for s in samples
              if s["state"] == 3 and s["positionMs"] is not None
              and _norm_title(s["title"]) == expected_title]
    rates = []
    for i in range(1, len(steady)):
        dt = (steady[i]["wallMs"] - steady[i - 1]["wallMs"]) / 1000.0
        dp = steady[i]["positionMs"] - steady[i - 1]["positionMs"]
        if 0.7 <= dt <= 1.3 and dp >= 0:
            rates.append(dp / dt / 1000.0)
    return steady, rates


def verify_second_track_and_repeat(proxy_label, run_out):
    """K6.29-D-2.4 P1：G14a 追加真实 UI 实测 —— 点第 2 首 + 循环模式切单曲循环。

    - 返回播放页按 BACK 回到搜索结果，解析真实歌曲卡片，点 Top1 之后的第一首；
    - dumpsys media_session 断言曲目切换到新标题、state==3 连续 position 增长 ≥15s、速率 0.95~1.05；
    - 在播放页找“循环模式”文字按钮并点击至“单曲循环”，以真实 UI 文案确认生效；
    - 全程失败即 pass=false（不做可选跳过）。
    """
    second_out = {
        "attempted": True,
        "clicked": False,
        "expectedTitle": "",
        "titleSwitched": False,
        "state3": False,
        "positionGrowthMs": 0,
        "steadyRateMedian": -1,
        "steadyRateMin": -1,
        "steadyRateMax": -1,
        "steadyRateCount": 0,
        "pass": False,
        "note": "",
    }
    repeat_out = {
        "attempted": True,
        "labelBefore": "",
        "labelAfter": "",
        "tapCount": 0,
        "pass": False,
        "note": "",
    }
    out = {"secondTrack": second_out, "repeatUi": repeat_out}

    # 1) 定位搜索结果列表：点歌后 App 实测回到推荐页+底部迷你播放条，统一经导航助手恢复列表
    root, _ = ensure_search_results_page()
    rows = find_song_rows(root, "晴天") if root is not None else []
    out["resultRows"] = [{"title": r["title"], "top": r["top"]} for r in rows[:12]]
    second_row = None
    anchor_row = next((r for r in rows if _norm_title(r["title"]) == "晴天"), None)
    if anchor_row is not None:
        anchor_idx = rows.index(anchor_row)
        if anchor_idx + 1 < len(rows):
            second_row = rows[anchor_idx + 1]
    if second_row is None:
        for r in rows:
            if _norm_title(r["title"]) and _norm_title(r["title"]) != "晴天":
                second_row = r
                break
    if second_row is None:
        second_out["note"] = "未在搜索结果 UI 中定位到第 2 首歌曲卡片"
        repeat_out["note"] = "第 2 首未定位，放弃重复模式 UI 验证"
        return out

    second_title = _norm_title(second_row["title"])
    second_out["expectedTitle"] = second_title
    second_out["rowTexts"] = second_row.get("texts", [])
    adb_shell("input tap %d %d" % (second_row["cx"], second_row["cy"]))
    second_out["clicked"] = True

    # 2) 采样 ≥17s：要求新曲 state==3、position 连续增长 ≥15s、速率 0.95~1.05
    # 总窗口放到 50s 兜底冷启动 resolve 耗时；一旦满 17s 稳态立即提前 break，正常路径不增加耗时。
    samples, _ = _collect_media_samples(duration_s=50.0, stop_after_ready_s=17.0)
    second_out["samples"] = samples
    steady, rates = _steady_rate(samples, second_title)
    second_out["state3"] = any(s["state"] == 3 and _norm_title(s["title"]) == second_title for s in samples)
    second_out["titleSwitched"] = bool(steady)
    if steady:
        growth = (steady[-1]["positionMs"] or 0) - (steady[0]["positionMs"] or 0)
        wall_growth = steady[-1]["wallMs"] - steady[0]["wallMs"]
        second_out["positionGrowthMs"] = int(growth)
        second_out["wallGrowthMs"] = round(wall_growth, 1)
        if rates:
            sr = sorted(rates)
            second_out["steadyRateCount"] = len(sr)
            second_out["steadyRateMedian"] = round(sr[len(sr) // 2], 4)
            second_out["steadyRateMin"] = round(sr[0], 4)
            second_out["steadyRateMax"] = round(sr[-1], 4)
    if steady:
        second_out["playingScreenshot"] = screenshot("release-%s-second-track-playing" % proxy_label)
    rate_ok = bool(rates) and 0.95 <= second_out["steadyRateMedian"] <= 1.05
    second_out["pass"] = bool(
        second_out["clicked"] and second_out["titleSwitched"] and second_out["state3"]
        and second_out["positionGrowthMs"] >= 15_000 and rate_ok
    )
    if not second_out["pass"]:
        second_out["note"] = (
            "clicked=%s switched=%s state3=%s growth=%sms median=%s"
            % (second_out["clicked"], second_out["titleSwitched"], second_out["state3"],
               second_out["positionGrowthMs"], second_out["steadyRateMedian"])
        )

    # 3) 循环模式 UI：全屏页右上角「播放队列」打开队列面板，循环模式 FilterChip 在面板内（QueueRepeatModeHeader）
    root = ui_dump()
    label, node, _ = find_repeat_label(root) if root is not None else (None, None, None)
    if label is None and root is not None:
        # 点歌后实测回到推荐页 + 底部迷你播放条，先点迷你条进入全屏播放页
        mini = find_mini_player(root, second_title)
        if mini is None:
            mini = find_mini_player(root, _norm_title(run_out.get("playedTitle", "")))
        if mini is not None:
            adb_shell("input tap %d %d" % mini)
            time.sleep(2.0)
            root = ui_dump()
            label, node, _ = find_repeat_label(root) if root is not None else (None, None, None)
    if label is None and root is not None:
        for qn in root.iter("node"):
            if (qn.attrib.get("content-desc") or "").strip() == "播放队列":
                qb = node_bounds(_find_clickable_ancestor(qn, root)) or node_bounds(qn)
                if qb:
                    adb_shell("input tap %d %d" % qb)
                    time.sleep(1.5)
                    break
        root = ui_dump()
        label, node, _ = find_repeat_label(root)
    if label is None:
        repeat_out["note"] = "播放队列面板未找到循环模式文字按钮"
        return out
    repeat_out["labelBefore"] = label
    taps = 0
    while label != "单曲循环" and taps < 4:
        if not _tap_clickable(node, root):
            break
        taps += 1
        time.sleep(0.9)
        root = ui_dump()
        label, node, _ = find_repeat_label(root) if root is not None else (None, None, None)
        if label is None:
            break
    repeat_out["tapCount"] = taps
    repeat_out["labelAfter"] = label or ""
    repeat_out["pass"] = label == "单曲循环"
    repeat_out["screenshot"] = screenshot("release-%s-repeat-single" % proxy_label)
    if not repeat_out["pass"]:
        repeat_out["note"] = "循环按钮点击 %d 次后文案为 %s，未达 单曲循环" % (taps, label)
    return out


def ensure_search_results_page():
    """确保回到「在线音乐」搜索结果页并返回歌曲行列表（不盲按 BACK，避免从首页退出 App）。"""
    root, rows = None, []
    for _ in range(2):
        root = ui_dump()
        rows = find_song_rows(root, "晴天", "周杰伦") if root is not None else []
        if rows:
            tap_online_songs_tab()
            time.sleep(1.5)
            root = ui_dump()
            rows2 = find_song_rows(root, "晴天", "周杰伦") if root is not None else []
            return root, (rows2 or rows)
        # 全屏播放页才 BACK 一次回来源页
        if root is not None and find_repeat_label(root)[0] is not None:
            adb_shell("input keyevent 4")
            time.sleep(1.5)
            continue
        # 无首页搜索入口时先 BACK 一次回首页，再重新真实搜索
        root = ui_dump()
        has_home_search = False
        if root is not None:
            for n in root.iter("node"):
                if n.attrib.get("content-desc") == "搜索":
                    has_home_search = True
                    break
        if not has_home_search:
            adb_shell("input keyevent 4")
            time.sleep(1.5)
        typed, _, _, _, _ = tap_search_entry_and_type(SEARCH_QUERY)
        if typed:
            tap_online_songs_tab()
            time.sleep(2)
            deadline = time.time() + 15.0
            while time.time() < deadline:
                root = ui_dump()
                rows = find_song_rows(root, "晴天", "周杰伦") if root is not None else []
                if rows:
                    return root, rows
                time.sleep(1.5)
    root = ui_dump()
    rows = find_song_rows(root, "晴天", "周杰伦") if root is not None else []
    return root, rows


def run_release_playback(proxy_label, set_proxy_cmd, result):
    """执行一次完整 Release 搜索->点击->25s dumpsys media_session 采样，返回 dict 并写入 result。"""
    run_out = {
        "proxyLabel": proxy_label,
        "searchTyped": False,
        "clickedTitle": "",
        "playedTitle": "",
        "playedArtist": "",
        "pass": False,
    }
    adb_shell(set_proxy_cmd)
    time.sleep(1)
    run_out["proxySettingAfter"] = adb_shell("settings get global http_proxy")
    adb_shell("pm clear " + PKG)
    if _has_perm():
        adb_shell("pm grant " + PKG + " android.permission.POST_NOTIFICATIONS")
    adb_shell("am start -n " + PKG + "/.MainActivity")
    time.sleep(6)
    shot_home = screenshot("release-%s-home" % proxy_label)
    run_out["homeScreenshot"] = shot_home
    typed, input_note, input_method, input_readback, input_attempts = tap_search_entry_and_type(SEARCH_QUERY)
    run_out["inputNote"] = input_note
    run_out["inputMethod"] = input_method
    run_out["inputReadback"] = input_readback
    run_out["inputAttempts"] = input_attempts
    run_out["searchTyped"] = typed
    if not typed:
        run_out["uiFailureReason"] = "INPUT_READBACK_EMPTY"
        screenshot("release-%s-direct-unavailable" % proxy_label)
        return run_out
    # 统一卡片在 license 未核实下不可点（K6.20），切到「在线音乐」歌曲标签取得真实可点击曲目行。
    tab_ok, tab_note = tap_online_songs_tab()
    run_out["onlineTabSwitch"] = {"ok": tab_ok, "note": tab_note}
    # 搜索结果需走真实网络（含身份锚点过滤），最多轮询 15s 等待首屏卡片出现。
    time.sleep(2)
    root = None
    rows = []
    readback_titles = []
    wait_deadline = time.time() + 15.0
    while time.time() < wait_deadline:
        root = ui_dump()
        rows = find_song_rows(root, "晴天", "周杰伦") if root is not None else []
        if root is not None:
            readback_titles = [r["title"] for r in find_song_rows(root)][:8]
        if rows:
            break
        time.sleep(1.5)
    run_out["searchResultReadback"] = readback_titles
    shot_result = screenshot("release-search-result" if proxy_label == "direct" else "release-proxy-search-result")
    run_out["searchResultScreenshot"] = shot_result
    row = rows[0] if rows else None
    row_joined = " ".join(row.get("texts", [])) if row else ""
    # K6.29-D-4：只允许点击搜索列表视觉第一位，且必须严格是 晴天/周杰伦；
    # 排序回归时若首位不是原唱直接判失败，禁止跳过首位去下方找同名原唱顶替。
    if row is None or _norm_title(row.get("title", "")) != "晴天" or "周杰伦" not in row_joined:
        run_out["clickError"] = "搜索结果第一位不是 晴天/周杰伦 原唱卡片: %s" % (
            json.dumps(row, ensure_ascii=False) if row else "no-row")
        run_out["uiFailureReason"] = "NO_EXPECTED_ROW"
        run_out["networkErrorLogcat"] = adb_shell(
            "logcat -d -v brief | grep -iE 'UnknownHostException|ConnectException|SocketTimeout|SSLException' | tail -40")
        screenshot("release-%s-unavailable" % proxy_label)
        return run_out
    cx, cy = row["cx"], row["cy"]
    detail = " | ".join(row.get("texts", []))
    run_out["clickedTitle"] = row.get("title", "")
    run_out["clickedRow"] = row
    run_out["clickDetail"] = detail
    # K6.30：App 冷启动后首搜 enrich（身份绑定/QQ 搜索）可能未就绪，首次点击 resolve 会超时；
    # 实测第二次点击即正常起播。最多点击 3 次（每轮 25s 采样），出现 PLAYING 即停，不放宽任何断言。
    samples = []
    first_playing_ms = -1
    click_attempts = []
    for click_attempt in range(1, 4):
        if click_attempt > 1:
            # 点歌后 App 实际回到推荐页+迷你条（非全屏页盲按 BACK 会退离搜索/退出 App），
            # 统一经 ensure_search_results_page 重新定位搜索结果再点击。
            retry_root, retry_rows = ensure_search_results_page()
            run_out["clickRetryTabSwitch_attempt%d" % click_attempt] = {
                "ok": bool(retry_rows),
                "note": "ensure_search_results_page rows=%d" % len(retry_rows),
            }
            if not retry_rows:
                run_out["clickRetryNote_attempt%d" % click_attempt] = "重试重定位失败：无 晴天/周杰伦 行"
                continue
            row = retry_rows[0]
            cx, cy = row["cx"], row["cy"]
            run_out["clickedRowRetry%d" % click_attempt] = {"cx": cx, "cy": cy, "joined": " ".join(row.get("texts", []))}
        t_click = time.time() * 1000.0
        adb_shell("input tap %d %d" % (cx, cy))
        click_attempts.append({"attempt": click_attempt, "atWallMs": round(t_click, 1)})
        deadline = time.time() + 25.0
        playing_shot = ""
        while time.time() < deadline:
            loop_started = time.time()
            st, pos, title, artist = read_media_session()
            wall = time.time() * 1000.0 - t_click
            samples.append({"wallMs": round(wall, 1), "state": st, "positionMs": pos, "title": title, "artist": artist, "clickAttempt": click_attempt})
            if first_playing_ms < 0 and st == 3 and title:
                first_playing_ms = wall
            if first_playing_ms >= 0 and not playing_shot and wall - first_playing_ms > 4000:
                playing_shot = screenshot("release-playing" if proxy_label == "direct" else "release-proxy-playing")
                if proxy_label == "direct":
                    run_out["playingScreenshot"] = playing_shot
            # 采样节拍对齐 1s：扣除本轮回显耗时，避免 dumpsys 延迟把 dt 推过 1s±0.3s 窗口。
            time.sleep(max(0.05, 1.0 - (time.time() - loop_started)))
        if first_playing_ms >= 0:
            break
        run_out["clickRetryNote_attempt%d" % click_attempt] = "25s 采样内无 PLAYING（可能首搜 enrich 未就绪），重试点击同一行"
    run_out["clickAttempts"] = click_attempts
    run_out["releaseSamples"] = samples
    run_out["releaseStartLatencyMs"] = first_playing_ms
    played = next((s for s in samples if s["state"] == 3 and s["title"]), None)
    if played:
        run_out["playedTitle"] = played["title"]
        run_out["playedArtist"] = played["artist"]
    # 稳态 position rate 中位数：1s±0.3s 相邻样本
    rates = []
    steady = [s for s in samples if s["state"] == 3 and s["positionMs"] is not None]
    for i in range(1, len(steady)):
        dt = (steady[i]["wallMs"] - steady[i - 1]["wallMs"]) / 1000.0
        dp = steady[i]["positionMs"] - steady[i - 1]["positionMs"]
        if 0.7 <= dt <= 1.3 and dp >= 0:
            rates.append(dp / dt / 1000.0)
    run_out["steadyRateCount"] = len(rates)
    if rates:
        sr = sorted(rates)
        run_out["steadyRateMedian"] = round(sr[len(sr) // 2], 4)
        run_out["steadyRateMin"] = round(sr[0], 4)
        run_out["steadyRateMax"] = round(sr[-1], 4)
    # K6.29-D-2.4：严格标题口径——规范化（去首尾空白）后精确等于「晴天」，禁止 startswith 放行变体。
    title_ok = _norm_title(run_out.get("playedTitle", "")) == "晴天"
    artist_ok = "周杰伦" in run_out.get("playedArtist", "")
    rate_ok = bool(rates) and 0.95 <= run_out.get("steadyRateMedian", -1) <= 1.05
    main_ok = bool(played and title_ok and artist_ok and rate_ok)
    run_out["mainTrackPass"] = main_ok
    # K6.29-D-2.4：补齐 G14a 第 2 首真实点击 + 单曲循环 UI 实测（任一失败即整体 FAIL，不可跳过）。
    if main_ok:
        extra = verify_second_track_and_repeat(proxy_label, run_out)
        run_out["secondTrack"] = extra["secondTrack"]
        run_out["repeatUi"] = extra["repeatUi"]
        if extra.get("resultRows") is not None:
            run_out["resultRows"] = extra["resultRows"]
    else:
        run_out["secondTrack"] = {"attempted": False, "pass": False, "note": "主曲未通过，跳过第 2 首验证"}
        run_out["repeatUi"] = {"attempted": False, "pass": False, "note": "主曲未通过，跳过循环 UI 验证"}
    extra_ok = bool(run_out["secondTrack"].get("pass")) and bool(run_out["repeatUi"].get("pass"))
    run_out["pass"] = bool(main_ok and extra_ok)
    return run_out


def _has_perm():
    out = adb_shell("dumpsys package " + PKG + " | grep POST_NOTIFICATIONS")
    return "POST_NOTIFICATIONS" in out


def parse_androidtest_xml():
    pattern = os.path.join(REPO, "androidApp", "build", "outputs", "androidTest-results", "**", "TEST-*.xml")
    files = sorted(glob.glob(pattern, recursive=True))
    suites = []
    total = failures = errors = skipped = 0
    ts_min = None
    ts_max = None
    ts_values = []
    for f in files:
        root = ET.parse(f).getroot()
        t = int(root.attrib.get("tests", 0))
        fa = int(root.attrib.get("failures", 0))
        er = int(root.attrib.get("errors", 0))
        sk = int(root.attrib.get("skipped", 0))
        total += t
        failures += fa
        errors += er
        skipped += sk
        ts = root.attrib.get("timestamp", "")
        ts_values.append(ts)
        suites.append({
            "file": os.path.relpath(f, REPO).replace("\\", "/"),
            "name": root.attrib.get("name", ""),
            "tests": t, "failures": fa, "errors": er, "skipped": sk,
            "timestamp": ts,
            "cases": [
                {"name": c.attrib.get("name", ""), "classname": c.attrib.get("classname", ""),
                 "failure": (c.findtext("failure") or "")[:400]}
                for c in root.iter("testcase")
            ],
        })
    return suites, total, failures, errors, skipped, ts_values


def parse_iso_ms(s):
    """解析 AndroidJUnitRunner XML 的 UTC 无时区时间戳（如 2026-12-31T01:43:38）为 epoch ms。"""
    try:
        from datetime import datetime
        import calendar
        dt = datetime.strptime(s.split(".")[0].replace("Z", ""), "%Y-%m-%dT%H:%M:%S")
        return calendar.timegm(dt.timetuple()) * 1000
    except Exception:
        return None


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--apk", required=True, help="最终 Release APK 路径")
    ap.add_argument("--debug-apk", default="", help="Debug APK 路径（可选，记录 SHA-256）")
    ap.add_argument("--avd", default="Medium_Phone")
    ap.add_argument("--keep-emulator", action="store_true")
    ap.add_argument("--skip-release", action="store_true")
    ap.add_argument("--skip-instrumentation", action="store_true")
    ap.add_argument("--gradle", default=os.path.join(REPO, "gradlew.bat"))
    args = ap.parse_args()

    os.makedirs(EVIDENCE_DIR, exist_ok=True)
    apk = os.path.abspath(args.apk)
    result = {
        "generatedAt": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
        "runId": RUN_ID,
        "screenshotDir": os.path.relpath(RUN_SCREENSHOT_DIR, REPO).replace("\\", "/"),
        "avd": args.avd,
        "releaseApk": {
            "path": apk,
            "sizeBytes": os.path.getsize(apk) if os.path.exists(apk) else -1,
            "sha256": sha256_file(apk) if os.path.exists(apk) else "",
        },
        "instrumentationStatus": "NOT_RUN",
        "releaseDirectStatus": "NOT_RUN",
    }
    if args.debug_apk and os.path.exists(args.debug_apk):
        result["debugApk"] = {
            "path": os.path.abspath(args.debug_apk),
            "sizeBytes": os.path.getsize(args.debug_apk),
            "sha256": sha256_file(os.path.abspath(args.debug_apk)),
        }
    code, badging = run([AAPT2, "dump", "badging", apk], timeout=60)
    pkg_line = next((l for l in badging.splitlines() if l.startswith("package:")), "")
    m = re.search(r"versionName='([^']*)'", pkg_line)
    result["releaseApk"].update({
        "packageLine": pkg_line,
        "versionName": m.group(1) if m else "",
        "aapt2Exit": code,
    })
    sign_env = dict(os.environ)
    if os.path.isdir(r"D:/Soft/Java/jdk-17.0.5"):
        sign_env["JAVA_HOME"] = r"D:/Soft/Java/jdk-17.0.5"
    code, sign_out = run([APKSIGNER, "verify", "--verbose", apk], timeout=60, env=sign_env)
    result["releaseApk"].update({
        "apksignerVerify": sign_out.strip(),
        "apksignerExit": code,
        "signatureVerifies": "Verifies" in sign_out,
        "v2Scheme": "Verified using v2 scheme (APK Signature Scheme v2): true" in sign_out,
    })

    serial, started = ensure_emulator(args.avd)
    result["serial"] = serial
    result["emulatorStartedByScript"] = started
    kb_ok, kb_note = ensure_adbkeyboard()
    result["adbKeyboardAvailable"] = kb_ok
    result["adbKeyboardNote"] = kb_note
    result["adbDevices"] = adb("devices")
    result["androidRelease"] = adb_shell("getprop ro.build.version.release")
    result["sdkInt"] = adb_shell("getprop ro.build.version.sdk")
    original_proxy = adb_shell("settings get global http_proxy")
    result["originalProxy"] = original_proxy
    def restore_proxy():
        """恢复到进入 G14a 前的代理原值（空/null 则设 :0）。"""
        target = original_proxy if (original_proxy or "").strip() not in ("", "null") else ":0"
        adb_shell("settings put global http_proxy " + target)
        return adb_shell("settings get global http_proxy")
    original_ime = adb_shell("settings get secure default_input_method")
    result["originalIme"] = original_ime

    try:
        if not args.skip_release:
            adb("uninstall", PKG)
            code, inst_out = run([ADB, "install", "-r", apk], timeout=180)
            result["releaseInstallExit"] = code
            result["releaseInstallOutput"] = inst_out.strip()[:500]

            # G14a：优先无代理直连
            direct = run_release_playback("direct", "settings put global http_proxy :0", result)
            result["releaseProxySetting"] = direct.get("proxySettingAfter", "")
            result["releaseDirect"] = direct
            result["releaseDirectStatus"] = "PASS" if direct.get("pass") else "FAIL"
            if direct.get("pass"):
                result["releaseSamples"] = direct.get("releaseSamples", [])
                result["releaseStartLatencyMs"] = direct.get("releaseStartLatencyMs")
                result["releasePlaybackTitle"] = direct.get("playedTitle", "")
                result["releasePlaybackArtist"] = direct.get("playedArtist", "")
            else:
                # K6.30：直连失败分类纠正 —— 绝不无条件标 BlockedByNetwork，也不拿代理实验掩盖 UI 自动化失败。
                direct_logcat = direct.get("networkErrorLogcat") or adb_shell(
                    "logcat -d -v brief | grep -iE 'UnknownHostException|ConnectException|SocketTimeout|SSLException' | tail -40")
                result["releaseDirectNetworkErrorLogcat"] = direct_logcat
                ui_reason = direct.get("uiFailureReason") or ""
                ui_ok = bool(direct.get("clickedTitle")) and bool(direct.get("releaseSamples"))
                domain_net_error = (
                    any(k in direct_logcat for k in ("music.163.com", "y.qq.com", "c.y.qq.com", "xinghai", "xunhuisi", "kdun"))
                    and any(k in direct_logcat for k in ("UnknownHostException", "ConnectException", "SocketTimeoutException", "SSLException"))
                )
                result["releaseDirectFailureClass"] = "UIAutomationError"
                result["releaseDirectBlockedByNetwork"] = False
                result["releaseStatus"] = "FAIL"
                if ui_reason in ("INPUT_READBACK_EMPTY", "NO_EXPECTED_ROW", "UI_DUMP_FAILED") or not ui_ok:
                    # 输入框未回读 / no-row / UI dump 失败：停止转代理重跑，直接暴露脚本/UI 问题。
                    pass
                elif domain_net_error:
                    result["releaseDirectFailureClass"] = "BlockedByNetwork"
                    result["releaseDirectBlockedByNetwork"] = True
                    if not any(a.get("name") == "release-direct-unavailable.png" for a in result.get("screenshots", [])):
                        shot = screenshot("release-direct-unavailable")
                        if shot:
                            result.setdefault("screenshots", []).append(shot)
                    # 代理隔离：离开代理块立即恢复 http_proxy，绝不让死代理污染 G14b。
                    try:
                        proxied = run_release_playback("proxy", "settings put global http_proxy 10.0.2.2:7897", result)
                        result["releaseProxy"] = proxied
                        result["releaseProxyStatus"] = "PASS" if proxied.get("pass") else "FAIL"
                        if proxied.get("pass"):
                            result["releaseSamples"] = proxied.get("releaseSamples", [])
                            result["releaseStartLatencyMs"] = proxied.get("releaseStartLatencyMs")
                            result["releasePlaybackTitle"] = proxied.get("playedTitle", "")
                            result["releasePlaybackArtist"] = proxied.get("playedArtist", "")
                        result["releaseStatus"] = "PASS" if proxied.get("pass") else "FAIL"
                    finally:
                        proxy_restored = restore_proxy()
                        result["proxyRestoredAfterG14a"] = proxy_restored
                        result["proxyRestoredExpected"] = "null" if (original_proxy or "").strip() in ("", "null") else original_proxy
                else:
                    result["releaseDirectFailureClass"] = "PlaybackFailure"
            if direct.get("pass"):
                result["releaseStatus"] = "PASS"
        if not args.skip_instrumentation and os.path.exists(INSTRUMENTED_TEST):
            # K6.30：G14b 启动前显式断言 http_proxy 已恢复为空或 :0，绝不在带代理状态下跑仪器化。
            proxy_before_instr = adb_shell("settings get global http_proxy").strip()
            result["proxyBeforeInstrumentation"] = proxy_before_instr
            if proxy_before_instr not in ("", "null", ":0"):
                raise RuntimeError("G14b 启动前 http_proxy 未恢复: " + proxy_before_instr)
            # 卸载 Release（签名与 Gradle 重新构建的 Debug 包可能不同），避免 UTP 安装 Debug 报签名不一致。
            adb("uninstall", PKG)
            # 清理旧 XML/附加输出，避免非本次窗口的历史结果混入统计。
            shutil.rmtree(os.path.join(REPO, "androidApp", "build", "outputs", "androidTest-results"), ignore_errors=True)
            shutil.rmtree(os.path.join(REPO, "androidApp", "build", "outputs", "connected_android_test_additional_output"), ignore_errors=True)
            adb_shell("rm -f /sdcard/Android/media/" + PKG + "/additional_test_output/k629-instrumented/*.json")
            adb_shell("logcat -c")
            inst_start = time.time() * 1000.0
            result["instrumentationStartWallMs"] = int(inst_start)
            env = dict(os.environ)
            # Gradle 9 需要 JDK17 启动；JDK25 通过 installations.paths 提供给 toolchain 测试任务
            if os.path.isdir(r"D:/Soft/Java/jdk-17.0.5"):
                env["JAVA_HOME"] = r"D:/Soft/Java/jdk-17.0.5"
            code, out = run([args.gradle, ":androidApp:connectedDebugAndroidTest",
                             "-Pandroid.testInstrumentationRunnerArguments.class=org.feeluown.mobile.K629PlaybackInstrumentedTest",
                             "--no-daemon", "--max-workers=1",
                             "-Dorg.gradle.jvmargs=-Xmx1600m -XX:MaxMetaspaceSize=512m -XX:+UseSerialGC",
                             "-Dkotlin.daemon.jvmargs=-Xmx1024m",
                             "-Dkotlin.compiler.execution.strategy=in-process",
                             "-Dorg.gradle.java.installations.paths=C:/Users/alum/.gradle/jdks/jdk-25.0.5.1+2,D:/Soft/Java/jdk-17.0.5",
                             "-Dorg.gradle.java.installations.auto-detect=true"],
                            timeout=3600, cwd=REPO, env=env)
            inst_end = time.time() * 1000.0
            result["instrumentationEndWallMs"] = int(inst_end)
            log_path = os.path.join(REPO, "build", "k6-29-logs", "emulator-connectedDebugAndroidTest.log")
            os.makedirs(os.path.dirname(log_path), exist_ok=True)
            open(log_path, "w", encoding="utf-8").write(out)
            # K6.30-B：仪器化结束立即抓全量 logcat，失败根因（resolve 超时/ProviderHealth 冷却/会话位置重发布）离线诊断用。
            logcat_path = os.path.join(REPO, "build", "k6-29-logs", "emulator-instrumented-logcat.log")
            _, logcat_out = run([ADB, "-s", adb("get-serialno") or "emulator-5554", "logcat", "-d", "-v", "threadtime"], timeout=120)
            open(logcat_path, "w", encoding="utf-8").write(logcat_out or "")
            result["instrumentedLogcat"] = os.path.relpath(logcat_path, REPO).replace("\\", "/")
            suites, total, failures, errors, skipped, ts_values = parse_androidtest_xml()
            result["connectedAndroidTestExit"] = code
            result["log"] = os.path.relpath(log_path, REPO).replace("\\", "/")
            result["suites"] = suites
            result["tests"] = total
            result["failures"] = failures
            result["errors"] = errors
            result["skipped"] = skipped
            result["xmlTimestamps"] = ts_values
            ts_ok = bool(ts_values)
            for ts in ts_values:
                ms = parse_iso_ms(ts)
                if ms is None or not (inst_start - 60_000 <= ms <= inst_end + 60_000):
                    ts_ok = False
            result["xmlTimestampInWindow"] = ts_ok
            if ts_values:
                result["xmlTimestampMin"] = min(ts_values)
                result["xmlTimestampMax"] = max(ts_values)
            xml_pass = code == 0 and total > 0 and failures == 0 and errors == 0 and skipped == 0 and ts_ok
            fresh_xml = glob.glob(os.path.join(
                REPO, "androidApp", "build", "outputs", "androidTest-results", "connected", "debug", "TEST-*.xml"))
            if fresh_xml:
                shutil.copy2(fresh_xml[0], os.path.join(EVIDENCE_DIR, "instrumented-K629-TEST-XML.xml"))

            # 拉取断言载荷 JSON：Gradle additional output + 设备目录兜底
            adb("shell", "input keyevent KEYCODE_WAKEUP")
            local_inst = os.path.join(REPO, "build", "k6-29-logs", "instrumented-payloads")
            shutil.rmtree(local_inst, ignore_errors=True)
            os.makedirs(local_inst, exist_ok=True)
            inst_dir = "/sdcard/Android/media/" + PKG + "/additional_test_output/k629-instrumented"
            for name in [os.path.basename(x).strip() for x in adb("shell", "ls " + inst_dir).splitlines()
                         if x.strip().endswith(".json")]:
                adb("pull", inst_dir + "/" + name, os.path.join(local_inst, name))
            payload_files = sorted(set(
                glob.glob(os.path.join(REPO, "androidApp", "build", "outputs",
                                       "connected_android_test_additional_output", "**",
                                       "k629-instrumented", "*.json"), recursive=True)
                + glob.glob(os.path.join(REPO, "androidApp", "build", "outputs", "androidTest-results", "**",
                                         "k629-instrumented", "*.json"), recursive=True)
                + glob.glob(os.path.join(local_inst, "*.json"))
            ))
            merged = {}
            for path in payload_files:
                try:
                    data = json.load(open(path, encoding="utf-8"))
                    merged[os.path.basename(path)[:-5]] = data
                    shutil.copy2(path, os.path.join(EVIDENCE_DIR, os.path.basename(path)))
                except Exception as exc:
                    merged[os.path.basename(path)[:-5]] = {"parseError": str(exc)}
            result["instrumentedPayloadFiles"] = [os.path.basename(p) for p in payload_files]
            result["instrumentedAssertions"] = merged
            missing = [k for k in EXPECTED_PAYLOADS if not (merged.get(k, {}).get("pass") is True)]
            if xml_pass and not missing:
                result["instrumentationStatus"] = "PASS"
            else:
                result["instrumentationStatus"] = "FAIL"
                result["instrumentationNote"] = (
                    "xml_pass=%s missing_or_failed=%s" % (xml_pass, ",".join(missing))
                )
            png_files = sorted(set(glob.glob(os.path.join(
                REPO, "androidApp", "build", "outputs",
                "connected_android_test_additional_output", "**", "k629-instrumented", "*.png"), recursive=True)))
            screenshots = list(result.get("screenshots", []))
            os.makedirs(RUN_SCREENSHOT_DIR, exist_ok=True)
            for src in png_files:
                dst = os.path.join(RUN_SCREENSHOT_DIR, os.path.basename(src))
                shutil.copy2(src, dst)
                rel = os.path.relpath(dst, REPO).replace("\\", "/")
                if rel not in screenshots:
                    screenshots.append(rel)
            # K6.29-D-4：只统计本轮 RUN_SCREENSHOT_DIR 内的截图，历史轮次截图不混入。
            for existing in sorted(glob.glob(os.path.join(RUN_SCREENSHOT_DIR, "*.png"))):
                rel = os.path.relpath(existing, REPO).replace("\\", "/")
                if rel not in screenshots:
                    screenshots.append(rel)
            result["screenshots"] = screenshots
    finally:
        # 收尾：恢复代理/输入法/亮屏，重装最终 Release APK 并启动确认
        try:
            if not args.skip_release:
                code, inst_out = run([ADB, "install", "-r", apk], timeout=180)
                adb_shell("am start -n " + PKG + "/.MainActivity")
                time.sleep(4)
                focus = adb_shell('dumpsys window | grep -E "mCurrentFocus|mFocusedApp"')
                result["releaseReinstalledAfterTests"] = code == 0
                result["releaseReinstalledFocus"] = focus
                result["releaseReinstallOutput"] = inst_out.strip()[:300]
            if original_ime and "adbkeyboard" in original_ime:
                adb_shell("ime set " + original_ime)
            adb_shell("input keyevent KEYCODE_WAKEUP")
            adb_shell("settings put secure default_input_method " + (original_ime or ""))
            if args.keep_emulator:
                result["emulatorFinalState"] = "kept serial=" + serial
            else:
                adb("emu", "kill")
                result["emulatorFinalState"] = "killed via adb emu kill"
        except Exception as exc:
            result["finallyError"] = str(exc)

    out_path = os.path.join(EVIDENCE_DIR, "emulator-instrumented-results.json")
    # K6.29-D-4：按最终验收 pass 返回 0/1（跳过项不参与失败判定），避免外层脚本把失败当成功。
    release_ok = bool(args.skip_release) or result.get("releaseStatus") == "PASS"
    instr_ok = bool(args.skip_instrumentation) or result.get("instrumentationStatus") == "PASS"
    result["finalPass"] = bool(release_ok and instr_ok)
    with open(out_path, "w", encoding="utf-8") as fh:
        json.dump(result, fh, ensure_ascii=False, indent=2)
    print(json.dumps({k: v for k, v in result.items()
                      if k not in ("suites", "instrumentedAssertions", "releaseDirect", "releaseProxy")},
                     ensure_ascii=False, indent=2))
    return 0 if result["finalPass"] else 1


if __name__ == "__main__":
    sys.exit(main())
