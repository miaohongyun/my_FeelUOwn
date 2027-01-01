#!/usr/bin/env python3
"""K6.31 阶段 2A-1：长尾中文歌 40 首 Top1 原唱与起播扩展矩阵（模拟器自动化）。

设计约束（对齐《K6.31-三阶段执行计划书》）：
- 只读测量，不改生产代码、不改手机/App 设置（仅确保模拟器代理为 :0 直连与屏幕解锁）。
- 复用 k6-29-emulator-verify.py 已验证的 UI 导航、ADBKeyboard 中文输入、media_session 解析
  （含 Android 17 state=PLAYING(3) 与 uptime-updated 实时位置外推）。
- Top1 严格取「在线音乐」列表视觉首行（不向后挑同名原唱），排除 Live/DJ/伴奏/翻唱等版本词。
- 每首完成立即追加写 JSONL，支持 --start-index / --limit 断点续跑，单首失败不中断整批。
"""
import argparse
import importlib.util
import json
import os
import re
import statistics
import time

REPO = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SCRIPT_629 = os.path.join(REPO, "scripts", "k6-29-emulator-verify.py")
DEFAULT_OUT_DIR = os.path.join(REPO, "docs", "evidence", "k6-31")

# (query, expect_title, expect_artists(list), layer)
SONGS = [
    # L1 经典港台（主流锚点）
    ("晴天 周杰伦", "晴天", ["周杰伦"], "L1"),
    ("七里香 周杰伦", "七里香", ["周杰伦"], "L1"),
    ("富士山下 陈奕迅", "富士山下", ["陈奕迅"], "L1"),
    ("十年 陈奕迅", "十年", ["陈奕迅"], "L1"),
    ("后来 刘若英", "后来", ["刘若英"], "L1"),
    ("红豆 王菲", "红豆", ["王菲"], "L1"),
    ("海阔天空 Beyond", "海阔天空", ["Beyond", "beyond"], "L1"),
    ("千千阙歌 陈慧娴", "千千阙歌", ["陈慧娴"], "L1"),
    ("江南 林俊杰", "江南", ["林俊杰"], "L1"),
    ("遇见 孙燕姿", "遇见", ["孙燕姿"], "L1"),
    # L2 内地流行与别名
    ("演员 薛之谦", "演员", ["薛之谦"], "L2"),
    ("成都 赵雷", "成都", ["赵雷"], "L2"),
    ("平凡之路 朴树", "平凡之路", ["朴树"], "L2"),
    ("光年之外 邓紫棋", "光年之外", ["邓紫棋"], "L2"),
    ("乌梅子酱 李荣浩", "乌梅子酱", ["李荣浩"], "L2"),
    ("年少有为 李荣浩", "年少有为", ["李荣浩"], "L2"),
    ("孤勇者 陈奕迅", "孤勇者", ["陈奕迅"], "L2"),
    ("大鱼 周深", "大鱼", ["周深"], "L2"),
    ("起风了 买辣椒也用券", "起风了", ["买辣椒也用券", "冯沁苑"], "L2"),
    ("云烟成雨 房东的猫", "云烟成雨", ["房东的猫"], "L2"),
    # L3 独立·民谣·古风·说唱
    ("南山南 马頔", "南山南", ["马頔"], "L3"),
    ("斑马斑马 宋冬野", "斑马斑马", ["宋冬野"], "L3"),
    ("理想三旬 陈鸿宇", "理想三旬", ["陈鸿宇"], "L3"),
    ("奇妙能力歌 陈粒", "奇妙能力歌", ["陈粒"], "L3"),
    ("赤伶 HITA", "赤伶", ["HITA"], "L3"),
    ("囍 葛东琪", "囍", ["葛东琪"], "L3"),
    ("牵丝戏 银临", "牵丝戏", ["银临"], "L3"),
    ("华阴老腔一声喊 谭维维", "华阴老腔一声喊", ["谭维维"], "L3"),
    ("经济舱 Kafe.Hu", "经济舱", ["Kafe.Hu", "咖啡壶"], "L3"),
    ("爱人错过 告五人", "爱人错过", ["告五人"], "L3"),
    # L4 长尾冷门与同名干扰
    ("夜空中最亮的星 逃跑计划", "夜空中最亮的星", ["逃跑计划"], "L4"),
    ("喜欢你 邓紫棋", "喜欢你", ["邓紫棋"], "L4"),
    ("阴天 莫文蔚", "阴天", ["莫文蔚"], "L4"),
    ("山丘 李宗盛", "山丘", ["李宗盛"], "L4"),
    ("玫瑰 贰佰", "玫瑰", ["贰佰"], "L4"),
    ("牡丹亭外 陈升", "牡丹亭外", ["陈升"], "L4"),
    ("米店 张玮玮", "米店", ["张玮玮"], "L4"),
    ("历历万乡 陈粒", "历历万乡", ["陈粒"], "L4"),
    ("下一站茶山刘 房东的猫", "下一站茶山刘", ["房东的猫"], "L4"),
    ("漠河舞厅 柳爽", "漠河舞厅", ["柳爽"], "L4"),
]

EXCLUDE_VERSION_WORDS = (
    "live", "dj", "伴奏", "翻唱", "cover", "remix", "现场", "剪辑",
    "片段", "试听", "instrumental", "纯音乐", "ktv",
)
TAB_LABELS = {"在线音乐", "综合", "歌手", "专辑", "歌单", "视频", "电台", "歌词", "用户"}


def load_629():
    """动态加载 K6.29/K6.30 验证脚本模块以复用其函数。"""
    spec = importlib.util.spec_from_file_location("k629v", SCRIPT_629)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


def norm(s):
    """规范化曲名：全角括号转半角、去多余空白。"""
    s = (s or "").replace("（", "(").replace("）", ")")
    return re.sub(r"\s+", " ", s).strip()


def is_expected_original_title(row_title, expect_title):
    """严格 Top1 标题口径：完全相等，或去括号主名相等且括号内不含排除版本词。"""
    t = norm(row_title)
    e = norm(expect_title)
    if t == e:
        return True
    m = re.match(r"^([^()]+)(?:\(([^()]*)\))?$", t)
    if not m:
        return False
    main, paren = m.group(1).strip(), (m.group(2) or "").strip()
    if main != e:
        return False
    p_low = paren.lower()
    return not any(w in p_low for w in EXCLUDE_VERSION_WORDS)


def match_artists(text, expect_artists):
    """歌手字段包含任一期望歌手关键词（大小写不敏感）。"""
    low = (text or "").lower()
    return any(a.lower() in low for a in expect_artists)


def list_song_cards(m, root):
    """列出「在线音乐」列表全部歌曲卡片，按屏幕从上到下排序；[0] 即视觉 Top1。"""
    if root is None:
        return []
    cands = []
    seen = set()
    for node in root.iter("node"):
        if node.attrib.get("clickable") != "true":
            continue
        r = m._clickable_rect(node)
        if not r:
            continue
        x1, y1, x2, y2 = r
        h = y2 - y1
        # 实测歌曲行高 79px；搜索框 h=56 被 >=60 排除，标签栏 h<50 也被排除
        if h < 60 or h > 800 or y1 < 120:
            continue
        descs = [(c.attrib.get("content-desc") or "").strip() for c in node.iter("node")]
        if any(d in ("下一首", "上一首") for d in descs):
            continue
        if "更多操作" not in descs and "在线音乐" not in m._row_texts(node):
            continue
        key = (x1, y1, x2, y2)
        if key in seen:
            continue
        seen.add(key)
        texts = m._row_texts(node)
        if not texts or texts[0] in TAB_LABELS:
            continue
        cands.append({
            "x1": x1, "y1": y1, "x2": x2, "y2": y2,
            "cx": (x1 + x2) // 2, "cy": (y1 + y2) // 2,
            "title": texts[0], "texts": texts[:6],
            "joined": " ".join(texts),
        })
    cands.sort(key=lambda c: c["y1"])
    return cands


def has_home_search_icon(m, root):
    """首页顶部的搜索小图标（content-desc=搜索 且宽度 <= 100px，区别于搜索页容器）。"""
    if root is None:
        return False
    for n in root.iter("node"):
        if n.attrib.get("content-desc") == "搜索":
            b = m._clickable_rect(n) or m.node_bounds(n)
            if b and (b[2] - b[0]) <= 100 and (b[3] - b[1]) <= 100:
                return True
    return False


def foreground_pkg(m):
    """当前前台窗口所属包名（用于防止 BACK 退到桌面后干等）。"""
    out = m.adb_shell("dumpsys window | grep mCurrentFocus")
    m_pkg = re.search(r"\s([a-zA-Z0-9_.]+)/[a-zA-Z0-9_.$]+", out or "")
    return m_pkg.group(1) if m_pkg else ""


def ensure_foreground_app(m):
    """确保 App 在前台（若 BACK 退到桌面则用 monkey 拉回首页）。"""
    if foreground_pkg(m) != "org.feeluown.mobile":
        m.adb_shell("monkey -p org.feeluown.mobile -c android.intent.category.LAUNCHER 1")
        time.sleep(5.0)


def _tap_entry_and_type_once(m, query):
    """回首页并经 K6.30 已验证的 tap_search_entry_and_type 路径输入搜索；返回 (typed, note, readback)。"""
    last_note = ""
    for attempt in range(4):
        ensure_foreground_app(m)
        root = m.ui_dump()
        # 全屏播放页先 BACK 回来源页
        if root is not None and m.find_repeat_label(root)[0] is not None:
            m.adb_shell("input keyevent 4")
            time.sleep(1.5)
            ensure_foreground_app(m)
            root = m.ui_dump()

        if has_home_search_icon(m, root):
            typed, note, _method, readback, _ime = m.tap_search_entry_and_type(query)
            if typed:
                return True, note, readback
            last_note = "首页入口输入失败: " + note

        # 未到首页：优先点底部「推荐」/「首页」导航，找不到再 BACK 一次
        clicked_nav = False
        if root is not None:
            for n in root.iter("node"):
                t = (n.attrib.get("text") or "").strip()
                d = (n.attrib.get("content-desc") or "").strip()
                if t in ("推荐", "首页") or d in ("推荐", "首页"):
                    b = m.node_bounds(n)
                    if b and b[1] >= 540:
                        m.adb_shell("input tap %d %d" % b)
                        time.sleep(2.0)
                        clicked_nav = True
                        break
        if not clicked_nav:
            m.adb_shell("input keyevent 4")
            time.sleep(1.8)

    return False, last_note or "4 次尝试后仍未找到首页搜索入口", ""


def _typed_text_matches(readback, query):
    """K6.31 A3：输入框回读与期望查询词是否一致（忽略全部空白，必须完整相等而非仅包含首词）。"""
    return bool(readback) and re.sub(r"\s+", "", readback) == re.sub(r"\s+", "", query)


def navigate_and_search(m, query, max_retype=2):
    """统一回首页走 K6.30 已验证的输入路径；回读与 query 不一致时清空重输（最多 2 次）。

    返回 (ok, note, inputRetypeCount)。仅输入可靠性层，不改任何判定口径。
    """
    retype = 0
    last_note = ""
    for attempt in range(max_retype + 1):
        ok, note, readback = _tap_entry_and_type_once(m, query)
        if not ok:
            return False, note, retype
        if _typed_text_matches(readback, query):
            m.tap_online_songs_tab()
            time.sleep(2.0)
            return True, note, retype
        last_note = "输入回读不一致: 期望=%r 实际=%r" % (query, readback)
        if attempt < max_retype:
            retype += 1
            m.adb_shell("input keyevent 4")
            time.sleep(1.5)
    return False, last_note, retype


def wait_cards_stable(m, timeout_s=18.0):
    """等待「在线音乐」首行连续两次一致，返回歌曲卡片列表。"""
    prev_top, stable, rows = None, 0, []
    deadline = time.time() + timeout_s
    while time.time() < deadline:
        rows = list_song_cards(m, m.ui_dump())
        # K6.31 F-3：稳定签名只看标题+第二行（歌手/专辑），忽略动态第三行（pending「正在连接音源…」或来源标签），
        # 避免卡片加载态切换导致 Stable 判定被反复重置。
        top_sig = (rows[0]["title"], rows[0]["texts"][1] if len(rows[0]["texts"]) > 1 else "") if rows else None
        if top_sig is not None and top_sig == prev_top:
            stable += 1
            if stable >= 2:
                return rows
        else:
            stable = 0
        prev_top = top_sig
        time.sleep(1.5)
    return rows


def rate_2s_windows(samples):
    """与 G14b 一致的非重叠 2s 窗速率统计（dw∈[1950,2100]ms）。"""
    pts = [(s["wallMs"], s["positionMs"]) for s in samples
           if s.get("state") == 3 and s.get("positionMs") is not None]
    rates, i = [], 0
    while i < len(pts):
        j = i + 1
        while j < len(pts) and pts[j][0] - pts[i][0] < 1950:
            j += 1
        if j < len(pts):
            dw = pts[j][0] - pts[i][0]
            dp = pts[j][1] - pts[i][1]
            if 1950 <= dw <= 2100 and dp >= 0:
                rates.append(round(dp / dw, 4))
        i = max(j, i + 1)
    return {
        "count": len(rates),
        "median": round(statistics.median(rates), 4) if rates else None,
        "min": min(rates) if rates else None,
    }


def run_one(m, idx, item, start_timeout_s=30.0):
    """执行单曲测量（含一次独立记录的重试），返回完整结果 dict。"""
    query, expect_title, expect_artists, layer = item
    res = {
        "index": idx, "layer": layer, "query": query,
        "expectTitle": expect_title, "expectArtists": expect_artists,
        "top1RowTitle": None, "top1RowTexts": [], "top1IsOriginal": False,
        "started": False, "startLatencyMs": None,
        "actualTitle": None, "actualArtist": None, "resolveSwapped": False,
        "rate2s": None, "fatalExceptionCount": 0,
        "inputRetypeCount": 0,
        "retryPass": False, "pass": False, "note": "",
    }
    ok, nav_note, retype = navigate_and_search(m, query)
    res["inputRetypeCount"] = retype
    if not ok:
        res["note"] = "导航搜索失败: " + nav_note
        return res
    rows = wait_cards_stable(m)
    if not rows:
        res["note"] = "在线音乐标签下无歌曲卡片"
        return res

    top = rows[0]
    res["top1RowTitle"] = top["title"]
    res["top1RowTexts"] = top["texts"]
    # 歌手信息在 texts[1]（如「陈奕迅 · What's Going On…?」）
    artist_line = top["texts"][1] if len(top["texts"]) > 1 else top["joined"]
    res["top1IsOriginal"] = bool(
        is_expected_original_title(top["title"], expect_title)
        and match_artists(artist_line, expect_artists)
    )

    # 清空 logcat 便于精确统计本次点击后的崩溃与故障转移日志
    m.adb_shell("logcat -c")

    def click_and_wait(cy_row):
        """纯函数：点击并采样，返回 (samples, firstLatencyMs, firstTitle, firstArtist)，不修改外部 res。"""
        m.adb_shell("input tap %d %d" % (cy_row["cx"], cy_row["cy"]))
        t0 = time.time()
        samples = []
        first_play_wall = None
        latency_ms = None
        f_title, f_artist = None, None
        while time.time() - t0 < start_timeout_s + 17.0:
            loop_s = time.time()
            st, pos, title, artist = m.read_media_session()
            wall = time.time() * 1000.0
            samples.append({"wallMs": round(wall, 1), "state": st,
                            "positionMs": pos, "title": title, "artist": artist})
            if st == 3 and title:
                if first_play_wall is None:
                    first_play_wall = wall
                    latency_ms = round(first_play_wall - (t0 * 1000.0), 1)
                    f_title, f_artist = title, artist
                if time.time() * 1000.0 - first_play_wall >= 17000.0:
                    break
            if time.time() - t0 > start_timeout_s and first_play_wall is None:
                break
            dt = 1.0 - (time.time() - loop_s)
            if dt > 0:
                time.sleep(dt)
        return samples, latency_ms, f_title, f_artist

    samples, lat_ms, a_title, a_artist = click_and_wait(top)
    playing = [s for s in samples if s.get("state") == 3]
    if playing:
        res["started"] = True
        res["startLatencyMs"] = lat_ms
        res["actualTitle"] = a_title
        res["actualArtist"] = a_artist
        res["rate2s"] = rate_2s_windows(playing)
        if a_title and not is_expected_original_title(a_title, expect_title):
            res["resolveSwapped"] = True
    else:
        # 首点失败归因：抓本次点击窗口内的解析/换源/错误日志（脱敏去直链）
        raw_log = m.adb_shell("logcat -d -v threadtime")
        err_lines = []
        pat = re.compile(r"PlaybackException|Source error|HttpDataSource|resolve|failover|CrossProvider|"
                         r"advance guard|UnrecognizedInputFormat|Premature end|Unable to|Failed to|timeout|超时",
                         re.I)
        for line in raw_log.splitlines():
            if pat.search(line):
                # 去除 URL 查询参数与长 token，防止落盘明文签名直链
                clean = re.sub(r"https?://\S+", "<URL>", line)
                err_lines.append(clean[-240:])
        res["firstAttemptErrorLogTail"] = err_lines[-30:]

        # 重试结果存独立字段，绝不覆盖首点的 startLatencyMs / started
        retry = {"started": False, "startLatencyMs": None, "rate2s": None}
        ok2, _nav2, retype2 = navigate_and_search(m, query)
        res["inputRetypeCount"] = res.get("inputRetypeCount", 0) + retype2
        if ok2:
            rows2 = wait_cards_stable(m, timeout_s=12.0)
            if rows2:
                s2, lat2, t2, ar2 = click_and_wait(rows2[0])
                p2 = [x for x in s2 if x.get("state") == 3]
                retry = {
                    "started": bool(p2),
                    "startLatencyMs": lat2,
                    "rate2s": rate_2s_windows(p2) if p2 else None,
                    "title": t2, "artist": ar2,
                }
        res["retryDetail"] = retry
        res["retryPass"] = retry["started"]
        res["note"] = "首点30s内未起播，重试" + ("成功" if res["retryPass"] else "亦未起播")

    fatal_out = m.adb_shell("logcat -d -v threadtime")
    fatal_count = 0
    for line in fatal_out.splitlines():
        if "FATAL EXCEPTION" in line and "org.feeluown.mobile" in line:
            fatal_count += 1
        elif " E AndroidRuntime:" in line and "org.feeluown.mobile" in line:
            fatal_count += 1
    res["fatalExceptionCount"] = fatal_count

    # 单曲 pass：Top1 是期望原唱 + 首点 30s 内起播 + 2s 窗速率中位 ∈ [0.95,1.05] + 未偷换 + 0 崩溃
    r_med = res["rate2s"]["median"] if res["rate2s"] else None
    res["pass"] = bool(
        res["top1IsOriginal"] and res["started"]
        and r_med is not None and 0.95 <= r_med <= 1.05
        and not res["resolveSwapped"] and res["fatalExceptionCount"] == 0
    )
    return res


def summarize(results):
    """按层与总体汇总指标（口径与计划书 Gate-2A1 对齐）。"""
    total = len(results)
    top1_ok = sum(1 for r in results if r["top1IsOriginal"])
    start_ok = sum(1 for r in results if r["started"])
    single_pass = sum(1 for r in results if r["pass"])
    l1 = [r for r in results if r["layer"] == "L1"]
    lat = sorted(r["startLatencyMs"] for r in results if r["startLatencyMs"] is not None)
    bad_rates = [r["index"] for r in results
                 if r["started"] and (not r["rate2s"] or r["rate2s"]["median"] is None
                                      or not (0.95 <= r["rate2s"]["median"] <= 1.05))]
    return {
        "total": total,
        "top1OriginalCount": top1_ok,
        "top1OriginalRate": round(top1_ok / total, 4) if total else None,
        "l1Count": len(l1),
        "l1Top1OriginalRate": round(sum(1 for r in l1 if r["top1IsOriginal"]) / len(l1), 4) if l1 else None,
        "firstClickStartedCount": start_ok,
        "firstClickStartRate": round(start_ok / total, 4) if total else None,
        "retryPassCount": sum(1 for r in results if r["retryPass"]),
        "singleFullPassCount": single_pass,
        "startLatencyMsP50": round(statistics.median(lat), 1) if lat else None,
        "startLatencyMsMax": max(lat) if lat else None,
        "startedWithBadRateIndices": bad_rates,
        "resolveSwappedIndices": [r["index"] for r in results if r["resolveSwapped"]],
        "fatalExceptionTotal": sum(r["fatalExceptionCount"] for r in results),
    }


def main():
    ap = argparse.ArgumentParser(description="K6.31 长尾 40 首 Top1 原唱与起播矩阵")
    ap.add_argument("--start-index", type=int, default=1, help="从第几首开始（1 起）")
    ap.add_argument("--limit", type=int, default=40, help="最多执行多少首")
    ap.add_argument("--out", default=os.path.join(DEFAULT_OUT_DIR, "longtail-40.jsonl"))
    ap.add_argument("--summary", default=os.path.join(DEFAULT_OUT_DIR, "longtail-summary.json"))
    ap.add_argument("--merge-existing", action="store_true",
                    help="汇总时合并已有 out JSONL 中的其他序号记录（用于断点分批跑后出总报告）")
    args = ap.parse_args()

    os.makedirs(os.path.dirname(os.path.abspath(args.out)), exist_ok=True)
    m = load_629()
    devices = m.devices()
    if not devices:
        raise RuntimeError("无在线 adb 设备")
    m.adb_shell("input keyevent KEYCODE_WAKEUP; wm dismiss-keyguard; settings put global http_proxy :0")
    proxy = m.adb_shell("settings get global http_proxy").strip()
    print("[longtail] device=%s proxy=%s start=%d limit=%d" % (devices[0], proxy, args.start_index, args.limit))

    subset = SONGS[args.start_index - 1:args.start_index - 1 + args.limit]
    written = 0
    for offset, item in enumerate(subset):
        idx = args.start_index + offset
        t0 = time.time()
        try:
            res = run_one(m, idx, item)
        except Exception as exc:  # 单首异常绝不终止整批
            res = {
                "index": idx, "layer": item[3], "query": item[0], "expectTitle": item[1],
                "top1IsOriginal": False, "started": False, "pass": False, "retryPass": False,
                "fatalExceptionCount": 0, "inputRetypeCount": 0, "note": "EXCEPTION: %r" % exc,
            }
        res["elapsedSec"] = round(time.time() - t0, 1)
        with open(args.out, "a", encoding="utf-8") as f:
            f.write(json.dumps(res, ensure_ascii=False) + "\n")
        written += 1
        print("[longtail] #%02d %s top1Orig=%s start=%s(%sms) rateMed=%s pass=%s note=%s (%.1fs)" % (
            idx, item[0], res.get("top1IsOriginal"), res.get("started"),
            res.get("startLatencyMs"),
            (res.get("rate2s") or {}).get("median"), res.get("pass"),
            (res.get("note") or "")[:40], res["elapsedSec"]), flush=True)

    # 汇总
    records = {}
    if args.merge_existing and os.path.exists(args.out):
        with open(args.out, encoding="utf-8") as f:
            for line in f:
                line = line.strip()
                if line:
                    try:
                        r = json.loads(line)
                        records[r["index"]] = r
                    except Exception:
                        pass
    else:
        for line in open(args.out, encoding="utf-8"):
            if line.strip():
                r = json.loads(line)
                records[r["index"]] = r
    ordered = [records[k] for k in sorted(records)]
    summary = summarize(ordered)
    summary["updatedAt"] = time.strftime("%Y-%m-%dT%H:%M:%S%z")
    with open(args.summary, "w", encoding="utf-8") as f:
        json.dump(summary, f, ensure_ascii=False, indent=2)
    print("[longtail] summary:", json.dumps(summary, ensure_ascii=False), flush=True)


if __name__ == "__main__":
    main()
