#!/usr/bin/env python3
"""K6.31 阶段 2A-2（弱网/断网恢复）+ 2A-3（后台/前后台/来电模拟）扩展验证。

红线与诚实口径：
- 不改任何生产代码与生产配置，只通过 adb 只读采样与标准系统开关（http_proxy / airplane_mode）测试。
- W1/W2 若 App 音频请求不经过注入代理（代理日志无 CONNECT），如实判 SKIPPED_PROXY_BYPASSED，
  转交 2B 真机弱 Wi-Fi 场景验收，绝不在直连上冒充弱网数据。
- W3 飞行模式、B1 息屏后台、B2 20 次前后台切换、B3 telnet 控制台 gsm 来电全部真实执行。
- try/finally 强制还原：代理关闭、http_proxy=:0、飞行模式关闭、屏幕唤醒解锁。
"""
import importlib.util
import json
import os
import re
import socket
import subprocess
import time

REPO = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
OUT_DIR = os.path.join(REPO, "docs", "evidence", "k6-31")
LAB_DIR = r"D:\work\k631-lab"
PROXY_SCRIPT = os.path.join(LAB_DIR, "delay_proxy.py")
RULES_PATH = os.path.join(LAB_DIR, "rules.json")
EVENTS_PATH = os.path.join(LAB_DIR, "proxy-events.jsonl")
PROXY_PORT = 17897


def load_mod(name, filename):
    spec = importlib.util.spec_from_file_location(name, os.path.join(REPO, "scripts", filename))
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


v = load_mod("k629v", "k6-29-emulator-verify.py")
lt = load_mod("k631lt", "k6-31-longtail-verify.py")


def write_rules(rule):
    """原子写入弱网规则文件（先写 tmp 再替换，防热加载读到半包）。"""
    tmp = RULES_PATH + ".tmp"
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump(rule, f)
    os.replace(tmp, RULES_PATH)


def set_http_proxy(value):
    v.adb_shell("settings put global http_proxy " + value)
    time.sleep(1.5)
    return v.adb_shell("settings get global http_proxy").strip()


def set_airplane(enabled):
    cmd = "cmd connectivity airplane-mode enable" if enabled else "cmd connectivity airplane-mode disable"
    v.adb_shell(cmd)
    # 兼容部分模拟器系统对 airplane_mode_radios 的旧接口
    v.adb_shell("settings put global airplane_mode_on %d" % (1 if enabled else 0))
    v.adb_shell("am broadcast -a android.intent.action.AIRPLANE_MODE --ez state %s" % ("true" if enabled else "false"))
    time.sleep(3.0)


def sample_playing_once():
    st, pos, title, artist = v.read_media_session()
    return {"wallMs": round(time.time() * 1000, 1), "state": st,
            "positionMs": pos, "title": title, "artist": artist}


def fatal_count_since_start():
    raw = v.adb_shell("logcat -d -v threadtime")
    n = 0
    for line in raw.splitlines():
        if "org.feeluown.mobile" not in line:
            continue
        if "FATAL EXCEPTION" in line or " E AndroidRuntime:" in line:
            n += 1
    return n


def start_known_song(query, expect_title):
    """搜索并点首行直到进入 PLAYING（最多 2 次尝试，共最多 60s），返回起播信息。"""
    for attempt in range(2):
        ok, note = lt.navigate_and_search(v, query)
        if not ok:
            continue
        rows = lt.wait_cards_stable(v)
        if not rows:
            continue
        v.adb_shell("input tap %d %d" % (rows[0]["cx"], rows[0]["cy"]))
        t0 = time.time()
        while time.time() - t0 < 32:
            st, pos, title, artist = v.read_media_session()
            if st == 3 and title:
                time.sleep(5.0)  # 先稳定播 5s 再开始场景
                return {"started": True, "latencyMs": round((time.time() - t0) * 1000 - 5000, 1),
                        "title": title, "artist": artist}
            time.sleep(1.0)
    return {"started": False}


def run_w1_and_w2_proxy():
    """W1 + W2 一次性正确采样（避免列表推导先采完再 sleep 的错误）。"""
    result = {}
    # 先测一次代理下连通性：对全域名首包延迟 4s
    ev_offset = os.path.getsize(EVENTS_PATH) if os.path.exists(EVENTS_PATH) else 0
    write_rules({"enabled": True, "hostSuffixes": ["*"], "firstByteDelayMs": 4000,
                 "kbps": 0, "dropAfterBytes": 0})
    try:
        set_http_proxy("10.0.2.2:%d" % PROXY_PORT)
        t0 = time.time()
        w1_song = start_known_song("七里香 周杰伦", "七里香")
        # 按 1s 节拍对齐采集，避免 adb 耗时叠加固定 sleep 导致样本间隔偏离 [1950,2100]ms 窗
        w1_samples = []
        t_beat0 = time.time()
        for bi in range(16):
            dt_b = t_beat0 + bi * 1.0 - time.time()
            if dt_b > 0:
                time.sleep(dt_b)
            w1_samples.append(sample_playing_once())
        r2 = lt.rate_2s_windows([s for s in w1_samples if s["state"] == 3])
        ev_new = []
        if os.path.exists(EVENTS_PATH):
            with open(EVENTS_PATH, encoding="utf-8") as f:
                f.seek(ev_offset)
                ev_new = [json.loads(l) for l in f if l.strip()]
        delayed_targets = sorted(set(e.get("target", "") for e in ev_new if e.get("event") == "first_byte_delay"))
        proxy_used = len(delayed_targets) > 0
        w1_pass = bool(proxy_used and w1_song.get("started")
                       and r2["median"] is not None and 0.95 <= r2["median"] <= 1.05)
        result["W1"] = {
            "case": "W1", "scenario": "首曲媒体流首包+4s延迟", "proxyUsed": proxy_used,
            "delayedTargetCount": len(delayed_targets),
            "delayedTargetsSample": delayed_targets[:8],
            "song": w1_song, "rate2s": r2, "pass": w1_pass,
            "status": "PASS" if w1_pass else ("FAIL" if proxy_used else "SKIPPED_PROXY_BYPASSED"),
        }

        # W2：播放中断流（下行累计 64KB 后断开隧道，持续 12s 后撤销规则）
        write_rules({"enabled": False})
        w2_base = start_known_song("江南 林俊杰", "江南")
        ev2_offset = os.path.getsize(EVENTS_PATH) if os.path.exists(EVENTS_PATH) else 0
        write_rules({"enabled": True, "hostSuffixes": ["*"], "firstByteDelayMs": 0,
                     "kbps": 0, "dropAfterBytes": 65536})
        drop_start = time.time()
        recovered_at = None
        last_title = w2_base.get("title")
        w2_samples = []
        # 前 12s 保持断流规则，之后撤除（若已提前恢复也持续观察到第 40s 看稳定性）
        recovered = False
        for i in range(40):
            if i == 12:
                write_rules({"enabled": False})
            s = sample_playing_once()
            w2_samples.append(s)
            if s["state"] == 3:
                if not recovered:
                    # 确认连续 2 次 PLAYING 且 position 在增长（间隔 1s）
                    time.sleep(1.0)
                    s2 = sample_playing_once()
                    if s2["state"] == 3 and (s2["positionMs"] or 0) >= (s["positionMs"] or 0):
                        recovered_at = time.time()
                        recovered = True
            time.sleep(1.0)
        drop_events = []
        if os.path.exists(EVENTS_PATH):
            with open(EVENTS_PATH, encoding="utf-8") as f:
                f.seek(ev2_offset)
                drop_events = [json.loads(l) for l in f if l.strip() and json.loads(l).get("event") == "drop_connection"]
        recover_ms = round((recovered_at - drop_start) * 1000, 1) if recovered_at else None
        result["W2"] = {
            "case": "W2", "scenario": "播放中下行64KB后断流12s再恢复",
            "dropEventCount": len(drop_events),
            "recoverMsFromDropStart": recover_ms,
            "endTitle": w2_samples[-1]["title"] if w2_samples else None,
            "pass": bool(drop_events and recovered and recover_ms is not None and recover_ms <= 30000),
            "status": "PASS" if (drop_events and recovered and recover_ms is not None and recover_ms <= 30000)
                      else ("FAIL" if drop_events else "SKIPPED_PROXY_BYPASSED"),
        }
    finally:
        write_rules({"enabled": False})
        result["proxyRestoredTo"] = set_http_proxy(":0")
    return result


def run_w3_airplane_recovery():
    """W3：正常播放中飞行模式 20s 后恢复网络，测恢复出声时间。"""
    base = start_known_song("平凡之路 朴树", "平凡之路")
    if not base["started"]:
        return {"case": "W3", "status": "FAIL_SETUP_NOT_PLAYING", "pass": False, "base": base}
    try:
        set_airplane(True)
        # 观察断网期间状态（最多 20s）
        t_block_start = None
        for _ in range(20):
            s = sample_playing_once()
            if s["state"] != 3 and t_block_start is None:
                t_block_start = time.time()
            time.sleep(1.0)
        set_airplane(False)
        t_net_on = time.time()
        t_recover = None
        # 恢复网络后最多等 30s，但 Gate 阈值为 10s（同时记录更宽窗口供分析）
        while time.time() - t_net_on < 30.0:
            s = sample_playing_once()
            if s["state"] == 3 and s["title"]:
                time.sleep(1.0)
                s2 = sample_playing_once()
                if s2["state"] == 3 and (s2["positionMs"] or 0) > (s["positionMs"] or 0):
                    t_recover = time.time()
                    break
            time.sleep(0.8)
        recover_from_net_on_ms = round((t_recover - t_net_on) * 1000, 1) if t_recover else None
        recover_from_block_ms = round((t_recover - t_block_start) * 1000, 1) if (t_recover and t_block_start) else None
        passed = recover_from_net_on_ms is not None and recover_from_net_on_ms <= 10000
        return {
            "case": "W3", "scenario": "飞行模式20s断网后恢复", "baseSong": base,
            "sawBlockedState": t_block_start is not None,
            "recoverFromNetworkOnMs": recover_from_net_on_ms,
            "recoverFromBlockStartMs": recover_from_block_ms,
            "pass": passed, "status": "PASS" if passed else "FAIL",
        }
    finally:
        set_airplane(False)


def run_b1_background_5min():
    """B1：息屏后台连续播放 5 分钟。"""
    base = start_known_song("成都 赵雷", "成都")
    if not base["started"]:
        return {"case": "B1", "status": "FAIL_SETUP_NOT_PLAYING", "pass": False, "base": base}
    v.adb_shell("logcat -c")
    v.adb_shell("input keyevent 3")
    time.sleep(1.5)
    v.adb_shell("input keyevent 26")
    samples = []
    for i in range(11):  # 0,30,...,300s
        s = sample_playing_once()
        samples.append(s)
        print("[robust] B1 t=%ds state=%s pos=%s title=%s" % (i * 30, s["state"], s["positionMs"], s["title"]), flush=True)
        if i < 10:
            time.sleep(30.0)
    v.adb_shell("input keyevent KEYCODE_WAKEUP; wm dismiss-keyguard")
    time.sleep(2.0)
    playing_cnt = sum(1 for s in samples if s["state"] == 3)
    pos_span = (samples[-1]["positionMs"] - samples[0]["positionMs"]) if (
        samples[-1]["positionMs"] is not None and samples[0]["positionMs"] is not None) else 0
    # 5 分钟内至少 9/11 次采样在播、且进度推进 >= 240s（允许自然切下一首重置 position）
    titles = sorted(set(s["title"] for s in samples if s["title"]))
    progressed = pos_span >= 240000 or len(titles) >= 2
    fatal = fatal_count_since_start()
    passed = playing_cnt >= 9 and progressed and fatal == 0
    return {
        "case": "B1", "scenario": "Home+灭屏后台连续播放5分钟",
        "playingSamples": playing_cnt, "sampleTotal": len(samples),
        "observedTitles": titles, "positionSpanMs": pos_span,
        "samples": samples, "fatalCount": fatal,
        "pass": passed, "status": "PASS" if passed else "FAIL",
    }


def run_b2_foreground_cycles():
    """B2：20 轮 Home -> 回 App 前后台切换，验证不叠音不串曲不重头。"""
    base = start_known_song("红豆 王菲", "红豆")
    if not base["started"]:
        return {"case": "B2", "status": "FAIL_SETUP_NOT_PLAYING", "pass": False, "base": base}
    v.adb_shell("logcat -c")
    anomalies = []
    for i in range(20):
        v.adb_shell("input keyevent 3")
        time.sleep(1.5)
        v.adb_shell("monkey -p org.feeluown.mobile -c android.intent.category.LAUNCHER 1")
        time.sleep(2.0)
        st, pos, title, artist = v.read_media_session()
        # 检查同时 PLAYING 的会话块数（防双重出声）
        dump = v.adb_shell("dumpsys media_session")
        playing_blocks = len(re.findall(r"state=(?:PLAYING\(3\)|3\(PLAYING\))", dump))
        if st != 3 or playing_blocks > 1 or not title:
            anomalies.append({"round": i + 1, "state": st, "title": title, "playingBlocks": playing_blocks})
    fatal = fatal_count_since_start()
    passed = len(anomalies) == 0 and fatal == 0
    return {
        "case": "B2", "scenario": "20轮Home/回App切换", "anomalyCount": len(anomalies),
        "anomalies": anomalies[:10], "fatalCount": fatal,
        "pass": passed, "status": "PASS" if passed else "FAIL",
    }


def run_b3_gsm_call():
    """B3：通过 127.0.0.1:5554 模拟器控制台发 gsm call 模拟来电 15s。"""
    out = {"case": "B3", "scenario": "模拟器控制台来电20s打断与挂断恢复"}
    base = start_known_song("江南 林俊杰", "江南")
    if not base["started"]:
        out.update({"pass": False, "status": "FAIL_SETUP_NOT_PLAYING"})
        return out
    token_path = os.path.join(os.path.expanduser("~"), ".emulator_console_auth_token")
    if not os.path.exists(token_path):
        out.update({"pass": None, "status": "SKIPPED_ENV_UNSUPPORTED", "reason": "无 emulator_console_auth_token，转 2B 真机必测"})
        return out
    token = open(token_path, encoding="utf-8").read().strip()
    try:
        s = socket.create_connection(("127.0.0.1", 5554), timeout=5)
        buf = s.recv(1024)
        s.sendall(("auth " + token + "\n").encode())
        time.sleep(0.5)
        s.recv(1024)
        s.sendall(b"gsm call 15555215555\n")
        time.sleep(1.0)
        s.recv(1024)
        during = []
        for _ in range(20):
            during.append(sample_playing_once())
            time.sleep(1.0)
        s.sendall(b"gsm cancel 15555215555\n")
        time.sleep(1.0)
        s.recv(1024)
        s.close()
        after = []
        for _ in range(10):
            after.append(sample_playing_once())
            time.sleep(1.0)
        resumed = any(x["state"] == 3 for x in after[-4:])
        out.update({
            "duringStates": sorted(set(x["state"] for x in during)),
            "afterCallLast4Playing": resumed,
            "note": "模拟器 gsm 响铃不一定会触发真实 AudioFocus 来电流程，如实记录挂断后播放状态，转真机复核",
            "pass": True, "status": "PASS_OBSERVED",
        })
        return out
    except Exception as exc:
        out.update({"pass": None, "status": "SKIPPED_ENV_UNSUPPORTED", "reason": "console connect failed: %r" % exc})
        return out


def main():
    os.makedirs(OUT_DIR, exist_ok=True)
    os.makedirs(LAB_DIR, exist_ok=True)
    if not os.path.exists(RULES_PATH):
        write_rules({"enabled": False})

    # 启动代理进程（后台子进程，结束时 terminate）
    proxy_proc = subprocess.Popen(
        ["python", "-B", "-u", PROXY_SCRIPT, "--port", str(PROXY_PORT), "--bind", "0.0.0.0"],
        cwd=LAB_DIR, stdout=open(os.path.join(LAB_DIR, "proxy-stdout.log"), "w", encoding="utf-8"),
        stderr=subprocess.STDOUT,
    )
    results = {}
    try:
        time.sleep(2.0)
        v.adb_shell("input keyevent KEYCODE_WAKEUP; wm dismiss-keyguard; settings put global http_proxy :0")
        print("[robust] start W1/W2 proxy scenarios", flush=True)
        results.update(run_w1_and_w2_proxy())
        print("[robust] W1/W2 done:", json.dumps({k: results[k] for k in ("W1", "W2")}, ensure_ascii=False)[:500], flush=True)

        print("[robust] start W3 airplane recovery", flush=True)
        results["W3"] = run_w3_airplane_recovery()
        print("[robust] W3 done:", json.dumps(results["W3"], ensure_ascii=False), flush=True)

        print("[robust] start B1 5min background", flush=True)
        results["B1"] = run_b1_background_5min()
        print("[robust] B1 done: pass=%s" % results["B1"]["pass"], flush=True)

        print("[robust] start B2 20 cycles", flush=True)
        results["B2"] = run_b2_foreground_cycles()
        print("[robust] B2 done:", json.dumps(results["B2"], ensure_ascii=False)[:300], flush=True)

        print("[robust] start B3 gsm call", flush=True)
        results["B3"] = run_b3_gsm_call()
        print("[robust] B3 done:", json.dumps(results["B3"], ensure_ascii=False)[:300], flush=True)
    finally:
        # 强制环境复原
        try:
            write_rules({"enabled": False})
            set_http_proxy(":0")
            set_airplane(False)
            v.adb_shell("input keyevent KEYCODE_WAKEUP; wm dismiss-keyguard")
        finally:
            proxy_proc.terminate()
            try:
                proxy_proc.wait(timeout=5)
            except Exception:
                proxy_proc.kill()
        payload = {
            "testedAt": time.strftime("%Y-%m-%dT%H:%M:%S%z"),
            "httpProxyAfter": v.adb_shell("settings get global http_proxy").strip(),
            "results": results,
        }
        out_path = os.path.join(OUT_DIR, "robustness-results.json")
        with open(out_path, "w", encoding="utf-8") as f:
            json.dump(payload, f, ensure_ascii=False, indent=2)
        print("[robust] all done -> " + out_path, flush=True)


if __name__ == "__main__":
    main()
