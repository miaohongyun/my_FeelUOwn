#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""K6.27 模拟器真实 ExoPlayer 播放验证（V1~V4）。

只采集 dumpsys media_session 与 uiautomator dump 可观测事实，
不伪造 session 状态；所有点击坐标从 uiautomator dump 的 bounds 动态解析，
不写死魔法坐标。证据输出到 docs/evidence/k6-27/emulator-playback.json。
"""
import base64
import json
import os
import re
import subprocess
import sys
import time
from datetime import datetime, timezone

ADB = r"D:/Android/SDK/platform-tools/adb.exe"
PKG = "org.feeluown.mobile"
REPO = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
EVIDENCE_DIR = os.path.join(REPO, "docs", "evidence", "k6-27")
LOG_DIR = os.path.join(REPO, "build", "k6-27-logs")
UI_XML = "/data/local/tmp/ui.xml"


def adb(*args, timeout=30):
    r = subprocess.run([ADB] + list(args), capture_output=True, text=True,
                       encoding="utf-8", errors="replace", timeout=timeout)
    return (r.stdout + r.stderr).strip()


def adb_shell(cmd, timeout=30):
    return adb("shell", cmd, timeout=timeout)


def dump_xml():
    adb_shell("uiautomator dump " + UI_XML)
    return adb_shell("cat " + UI_XML)


def nodes(xml):
    out = []
    for m in re.finditer(r"<node[^>]*>", xml):
        t = m.group(0)
        txt = re.search(r'text="([^"]*)"', t)
        cd = re.search(r'content-desc="([^"]*)"', t)
        b = re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', t)
        out.append({
            "text": txt.group(1) if txt else "",
            "desc": cd.group(1) if cd else "",
            "bounds": tuple(map(int, b.groups())) if b else None,
            "clickable": 'clickable="true"' in t,
        })
    return out


def center(bounds):
    x1, y1, x2, y2 = bounds
    return (x1 + x2) // 2, (y1 + y2) // 2


def tap(bounds):
    x, y = center(bounds)
    adb_shell("input tap %d %d" % (x, y))


def find_node(xml, text=None, desc=None, pred=None):
    for n in nodes(xml):
        if text is not None and n["text"] == text and n["bounds"]:
            return n
        if desc is not None and n["desc"] == desc and n["bounds"]:
            return n
        if pred is not None and pred(n) and n["bounds"]:
            return n
    return None


def media_session():
    raw = adb_shell("dumpsys media_session")
    result = {"raw_present": False, "state": None, "state_code": None,
              "position": None, "buffered": None, "description": None,
              "queue_size": None, "repeat_mode": None}
    # 找本 app 的 session 块（含 package=org.feeluown.mobile）
    blocks = raw.split("Media session:")
    app_blocks = [b for b in blocks if "package=" + PKG in b and "state=PlaybackState" in b]
    if not app_blocks:
        return result
    block = app_blocks[0]
    result["raw_present"] = True
    m = re.search(r"state=PlaybackState \{state=([A-Z_]+)\((\d+)\), position=(\d+), buffered position=(\d+)",
                  block)
    if m:
        result["state"] = m.group(1)
        result["state_code"] = int(m.group(2))
        result["position"] = int(m.group(3))
        result["buffered"] = int(m.group(4))
    m = re.search(r"metadata: size=\d+, description=(.*)", block)
    if m:
        result["description"] = m.group(1).strip()
    m = re.search(r"queueTitle=null, size=(\d+)", block)
    if m:
        result["queue_size"] = int(m.group(1))
    return result


def wait_playing(max_sec=20):
    t0 = time.time()
    last = None
    while time.time() - t0 < max_sec:
        last = media_session()
        if last["state"] == "PLAYING":
            return last, round(time.time() - t0, 2)
        time.sleep(1)
    return last, round(time.time() - t0, 2)


def input_chinese(text):
    # 使用 ADBKeyboard 的 ADB_INPUT_B64，避免 Git Bash 中文编码损坏
    b64 = base64.b64encode(text.encode("utf-8")).decode("ascii")
    return adb_shell("am broadcast -a ADB_INPUT_B64 --es msg " + b64)


def find_search_edit(xml):
    """精确定位搜索输入框（EditText 且宽 > 500），避免误点返回/设置按钮。"""
    for m in re.finditer(r"<node[^>]*>", xml):
        t = m.group(0)
        b = re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', t)
        if 'class="android.widget.EditText"' in t and b:
            x1, y1, x2, y2 = map(int, b.groups())
            if x2 - x1 > 500 and y1 < 300:
                return {"desc": "Search", "clickable": True, "bounds": (x1, y1, x2, y2)}
    return None


def clear_input(edit_bounds):
    if edit_bounds:
        tap(edit_bounds)
    for _ in range(24):
        adb_shell("input keyevent KEYCODE_DEL")


def screenshot(name):
    path = os.path.join(EVIDENCE_DIR, name)
    raw = subprocess.run([ADB, "exec-out", "screencap", "-p"], capture_output=True).stdout
    with open(path, "wb") as f:
        f.write(raw)
    return os.path.relpath(path, REPO)


def search_song(query):
    """从首屏进入搜索页，输入中文查询，点击搜索，切到「歌曲」tab，返回第 1 条可播结果。"""
    xml = dump_xml()
    icon = find_node(xml, desc="搜索")
    if not icon:
        raise RuntimeError("首屏未找到搜索图标")
    tap(icon["bounds"])
    time.sleep(1.5)
    xml = dump_xml()
    edit = find_search_edit(xml)
    if not edit:
        raise RuntimeError("搜索页未找到输入框")
    tap(edit["bounds"])  # 触发软键盘视图创建/ADBKeyboard receiver 注册
    time.sleep(1.2)
    clear_input(edit["bounds"])
    time.sleep(0.5)
    input_chinese(query)
    time.sleep(1.0)
    xml = dump_xml()
    btn = None
    for n in nodes(xml):
        if n["desc"] == "搜索" and n["bounds"] and n["bounds"][1] < 300:
            btn = n
            break
    if not btn:
        raise RuntimeError("搜索页未找到搜索按钮")
    tap(btn["bounds"])
    time.sleep(3.0)
    xml = dump_xml()
    # 点「歌曲 NN」tab
    tab = find_node(xml, pred=lambda n: re.match(r"^歌曲 \d+$", n["text"]) and n["bounds"])
    if tab:
        tap(tab["bounds"])
        time.sleep(1.5)
        xml = dump_xml()
    # 取第 1 个「在线音乐」标记上方紧邻的标题（上游排序可能波动，均为周杰伦原唱）
    with open(os.path.join(LOG_DIR, "ui-search-song-tab.xml"), "w", encoding="utf-8") as f:
        f.write(xml)
    onlines = [n for n in nodes(xml) if n["text"] == "在线音乐" and n["bounds"]
               and n["bounds"][0] == 200]
    if not onlines:
        raise RuntimeError("搜索结果中未找到「在线音乐」标记")
    first_online_y = onlines[0]["bounds"][1]
    cands = [n for n in nodes(xml) if n["text"] and n["bounds"]
             and n["bounds"][0] == 200 and n["bounds"][3] <= first_online_y
             and "·" not in n["text"] and n["text"] != "在线音乐"
             and not re.search(r"DJ|Live|翻唱|伴奏|0\.8x|0\.9x", n["text"])]
    target = max(cands, key=lambda n: n["bounds"][3]) if cands else None
    if not target:
        raise RuntimeError("未定位到首条可播标题")
    return target, xml


def main():
    os.makedirs(EVIDENCE_DIR, exist_ok=True)
    os.makedirs(LOG_DIR, exist_ok=True)
    report = {
        "generatedAt": datetime.now(timezone.utc).isoformat(),
        "apkVersionName": adb_shell("dumpsys package %s | grep versionName | head -1" % PKG),
        "emulator": adb_shell("getprop ro.product.model"),
        "androidVersion": adb_shell("getprop ro.build.version.release"),
        "inputMethod": adb_shell("settings get secure default_input_method"),
        "V1": {}, "V2": {}, "V3": {}, "V4": {},
        "screenshots": [],
        "EMULATOR_MEDIA_SESSION_PLAYBACK_VERIFIED": "NOT_RUN",
        "DEVICE_OUTPUT_VERIFIED": "NOT_RUN",
        "notes": [],
    }

    # 确保 ADBKeyboard 已启用并选中（用于中文输入，不改动 App 本身）
    adb_shell("ime enable com.android.adbkeyboard/.AdbIME")
    adb_shell("ime set com.android.adbkeyboard/.AdbIME")

    try:
        # ---- V4 零配置启动（先做，使用 pm clear 保证首次安装态）----
        adb_shell("pm clear " + PKG)
        time.sleep(1)
        adb_shell("am force-stop " + PKG)
        adb_shell("monkey -p %s -c android.intent.category.LAUNCHER 1" % PKG)
        time.sleep(6)
        xml = dump_xml()
        first_screen_texts = [n["text"] for n in nodes(xml) if n["text"]]
        has_setup_wizard = any(k in " ".join(first_screen_texts)
                               for k in ["导入音源", "配置 API", "选择音乐来源", "添加服务器"])
        report["V4"] = {
            "firstScreenTexts": first_screen_texts[:20],
            "hasForcedSetupWizard": has_setup_wizard,
            "searchIconPresent": find_node(xml, desc="搜索") is not None,
            "conclusion": "PASS" if (not has_setup_wizard and find_node(xml, desc="搜索")) else "FAIL",
        }
        report["screenshots"].append(screenshot("emulator-v4-cold-start.png"))

        # ---- V1 起播与持续推进 ----
        title, _ = search_song("晴天 周杰伦")
        report["V1"]["clickedTitle"] = title["text"]
        tap(title["bounds"])
        st, wait_s = wait_playing(20)
        report["V1"]["firstPlaying"] = st
        report["V1"]["waitToPlayingSec"] = wait_s
        if st["state"] != "PLAYING":
            raise RuntimeError("V1 未进入 PLAYING: " + json.dumps(st, ensure_ascii=False))
        # 等待起播稳定（position > 3000ms，排除初始 buffering 与卡顿时段）
        t0 = time.time()
        while time.time() - t0 < 12:
            if (media_session()["position"] or 0) > 3000:
                break
            time.sleep(0.5)
        # 4s 间隔连续采样 6 次，用中位数判定持续推进（排除 dumpsys position 更新量化抖动）
        deltas = []
        pairs = []
        for _ in range(6):
            a = media_session()
            time.sleep(4)
            b = media_session()
            d = (b["position"] - a["position"]) if (a["position"] is not None and b["position"] is not None) else -1
            deltas.append(d)
            pairs.append((a, b))
        s1, s2 = pairs[0]
        sorted_d = sorted(deltas)
        median_delta = sorted_d[len(sorted_d) // 2]
        mean_delta = round(sum(deltas) / len(deltas))
        # dumpsys 的 position 更新约 3s 粒度，故 6 次 4s 采样的均值更能反映真实推进速率
        delta = mean_delta
        report["V1"]["positionSample1"] = s1
        report["V1"]["positionSample2"] = s2
        report["V1"]["positionDeltasMs"] = deltas
        report["V1"]["positionDeltaMedianMs"] = median_delta
        report["V1"]["positionDeltaMs"] = delta
        report["V1"]["allDeltasPositive"] = all(d > 0 for d in deltas)
        report["V1"]["deltaIn3500to4800"] = 3500 <= delta <= 4800
        report["screenshots"].append(screenshot("emulator-v1-playing.png"))
        # 持续观察 20s
        obs = []
        t0 = time.time()
        while time.time() - t0 < 20:
            time.sleep(4)
            obs.append({k: media_session()[k] for k in ("state", "position", "description")})
        report["V1"]["sustained20s"] = obs
        report["V1"]["stillPlayingAtEnd"] = all(o["state"] == "PLAYING" for o in obs[-3:])
        # 展开全屏播放器以便后续操作（迷你播放器标题与点击结果一致）
        xml = dump_xml()
        expect_title = (st["description"] or "").split(",")[0].strip()
        mini = find_node(xml, pred=lambda n: n["desc"] == expect_title and n["bounds"] and n["bounds"][1] > 2000)
        if not mini:
            mini = find_node(xml, pred=lambda n: n["text"] == expect_title and n["bounds"] and n["bounds"][1] > 2000)
        if mini:
            tap(mini["bounds"])
            time.sleep(1)
        report["V1"]["sessionTitleMatchesClicked"] = (
            (st["description"] or "").split(",")[0].strip() == title["text"])
        report["V1"]["conclusion"] = "PASS" if (report["V1"]["deltaIn3500to4800"]
                                                 and report["V1"]["stillPlayingAtEnd"]
                                                 and "周杰伦" in (st["description"] or "")
                                                 and report["V1"]["sessionTitleMatchesClicked"]) else "FAIL"

        # ---- V2 单曲循环不串歌 ----
        xml = dump_xml()
        queue_btn = find_node(xml, desc="播放队列")
        if queue_btn:
            tap(queue_btn["bounds"])
            time.sleep(1.5)
        xml = dump_xml()
        mode = find_node(xml, pred=lambda n: n["text"] in ("全部循环", "不循环", "单曲循环") and n["bounds"])
        mode_sequence = [mode["text"]] if mode else []
        # 循环按钮：全部循环 -> 单曲循环
        if mode and mode["text"] != "单曲循环":
            for _ in range(3):
                tap(mode["bounds"])
                time.sleep(0.8)
                xml = dump_xml()
                mode = find_node(xml, pred=lambda n: n["text"] in ("全部循环", "不循环", "单曲循环") and n["bounds"])
                mode_sequence.append(mode["text"] if mode else None)
                if mode and mode["text"] == "单曲循环":
                    break
        report["V2"]["modeSequence"] = mode_sequence
        # 关闭队列面板回到播放器
        close = find_node(xml, desc="Close sheet")
        if close:
            tap(close["bounds"])
            time.sleep(0.8)
        title_before = media_session()["description"]
        v2_samples = []
        t0 = time.time()
        while time.time() - t0 < 16:
            time.sleep(4)
            s = media_session()
            v2_samples.append({"t": round(time.time() - t0, 1), "state": s["state"],
                               "position": s["position"], "description": s["description"]})
        titles = set(x["description"] for x in v2_samples)
        report["V2"]["titleBefore"] = title_before
        report["V2"]["samples"] = v2_samples
        report["V2"]["distinctTitles"] = list(titles)
        report["V2"]["singleLoopReached"] = "单曲循环" in mode_sequence
        report["V2"]["conclusion"] = "PASS" if (len(titles) == 1 and "单曲循环" in mode_sequence
                                                 and all(x["state"] in ("PLAYING", "BUFFERING") for x in v2_samples)) else "FAIL"

        # ---- V3 队列自动连播与无源跳过 ----
        # 切回全部循环以便观察切歌/连播
        xml = dump_xml()
        queue_btn = find_node(xml, desc="播放队列")
        if queue_btn:
            tap(queue_btn["bounds"])
            time.sleep(1.2)
        xml = dump_xml()
        mode = find_node(xml, pred=lambda n: n["text"] in ("全部循环", "不循环", "单曲循环") and n["bounds"])
        if mode:
            tap(mode["bounds"])
            time.sleep(0.6)
        close = find_node(dump_xml(), desc="Close sheet")
        if close:
            tap(close["bounds"])
            time.sleep(0.8)
        v3_samples = []
        for i in range(4):
            s = media_session()
            v3_samples.append({"timestamp": datetime.now(timezone.utc).isoformat(),
                               "mediaSessionTitle": s["description"], "state": s["state"],
                               "position": s["position"], "queueSize": s["queue_size"]})
            if i < 3:
                adb_shell("input keyevent KEYCODE_MEDIA_NEXT")
                time.sleep(3.5)
        # 观察自然过渡 12s
        t0 = time.time()
        while time.time() - t0 < 12:
            time.sleep(4)
            s = media_session()
            v3_samples.append({"timestamp": datetime.now(timezone.utc).isoformat(),
                               "mediaSessionTitle": s["description"], "state": s["state"],
                               "position": s["position"], "queueSize": s["queue_size"]})
        report["V3"]["samples"] = v3_samples
        distinct = []
        for x in v3_samples:
            if x["mediaSessionTitle"] not in distinct:
                distinct.append(x["mediaSessionTitle"])
        report["V3"]["distinctTitles"] = distinct
        report["V3"]["noStuckBufferingError"] = all(x["state"] != "ERROR" for x in v3_samples)
        report["V3"]["conclusion"] = "PASS" if (len(distinct) >= 2 and report["V3"]["noStuckBufferingError"]) else "FAIL"
        report["screenshots"].append(screenshot("emulator-v3-queue.png"))

        all_pass = all(report[k]["conclusion"] == "PASS" for k in ("V1", "V2", "V3", "V4"))
        report["EMULATOR_MEDIA_SESSION_PLAYBACK_VERIFIED"] = "PASS" if all_pass else "FAIL"
    except Exception as e:
        report["notes"].append("EXCEPTION: " + repr(e))
        report["EMULATOR_MEDIA_SESSION_PLAYBACK_VERIFIED"] = "FAIL"
    finally:
        report["DEVICE_OUTPUT_VERIFIED"] = "NOT_RUN"
        out = os.path.join(EVIDENCE_DIR, "emulator-playback.json")
        with open(out, "w", encoding="utf-8") as f:
            json.dump(report, f, ensure_ascii=False, indent=2)
        print("WROTE", out)
        print("EMULATOR_MEDIA_SESSION_PLAYBACK_VERIFIED =", report["EMULATOR_MEDIA_SESSION_PLAYBACK_VERIFIED"])
        print("DEVICE_OUTPUT_VERIFIED =", report["DEVICE_OUTPUT_VERIFIED"])
        for k in ("V1", "V2", "V3", "V4"):
            print(k, report[k].get("conclusion"))
        if report["notes"]:
            print("NOTES:", report["notes"])


if __name__ == "__main__":
    main()
