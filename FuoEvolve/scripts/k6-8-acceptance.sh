#!/usr/bin/env bash
# K6.8 桌面网络验收脚本：中文流行（忆音替代）与中文历史录音（星海替代）。
# desktop-proxy: 使用本机代理取证（remote_ip=127.0.0.1），不冒充直连或大陆网络。
# desktop-direct: 强制 --noproxy '*'，确认本机直连可用性。
# 本脚本不执行 adb、不安装 APK、不做真机/模拟器播放、不做设备抓包。

set -u
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
MODE="${1:-desktop-proxy}"
STAMP="$(date +%Y%m%d-%H%M%S)"
REPORT_DIR="$ROOT/build/k6-8-acceptance"
mkdir -p "$REPORT_DIR"
REPORT="$REPORT_DIR/$STAMP-$MODE.txt"

python - "$MODE" "$ROOT" <<'PY' | tee "$REPORT"
import json
import os
import subprocess
import sys
import urllib.parse

mode = sys.argv[1]
root = sys.argv[2]
proxy = os.environ.get("FUOE_PROXY", "http://127.0.0.1:7897")
use_proxy = mode == "desktop-proxy"
counts = {"PASS": 0, "FAIL": 0, "SKIP": 0}

def report(status, label, detail):
    counts[status] += 1
    print(f"[{status}] {label}: {detail}")

def curl_base():
    args = ["curl", "-sS", "--max-time", "45"]
    args += ["-x", proxy] if use_proxy else ["--noproxy", "*"]
    return args

def fetch(url, out, range_bytes=None):
    args = curl_base() + ["-o", out, "-w", "%{http_code}|%{remote_ip}|%{content_type}|%{size_download}"]
    if range_bytes:
        args += ["-r", range_bytes]
    args.append(url)
    r = subprocess.run(args, text=True, capture_output=True)
    parts = (r.stdout.strip().split("|") + ["", "", "", ""])[:4]
    return int(parts[0] or 0), parts[1], parts[2], int(parts[3] or 0), r.stderr.strip()

def read_body(path):
    try:
        with open(path, "r", encoding="utf-8", errors="replace") as f:
            return f.read()
    except OSError:
        return ""

def enc(v):
    return urllib.parse.quote(v)

def decode(url, label):
    cmd = ["ffmpeg", "-hide_banner", "-v", "error", "-t", "10", "-i", url, "-f", "null", "-"]
    env = os.environ.copy()
    if use_proxy:
        for k in ("HTTP_PROXY", "HTTPS_PROXY", "http_proxy", "https_proxy"):
            env[k] = proxy
    else:
        for k in ("HTTP_PROXY", "HTTPS_PROXY", "http_proxy", "https_proxy"):
            env.pop(k, None)
        env["NO_PROXY"] = "*"
    try:
        r = subprocess.run(cmd, env=env, text=True, capture_output=True, timeout=90)
        return r.returncode == 0, r.stderr.strip()[:200]
    except (OSError, subprocess.TimeoutExpired) as e:
        return False, str(e)[:200]

body = os.path.join(root, "build", "k6-8-acceptance", "_body.json")

def check_chinese_pop():
    label = "yiyin-chinesepop"
    q = 'mediatype:audio AND licenseurl:* AND (subject:"Mandopop" OR subject:"Cantopop") AND (creator:("王菲" OR "Faye Wong" OR "余生") OR title:("余生"))'
    url = "https://archive.org/advancedsearch.php?q=" + enc(q) + "&fl%5B%5D=identifier&fl%5B%5D=title&fl%5B%5D=licenseurl&rows=5&page=1&output=json"
    code, remote, ctype, size, err = fetch(url, body)
    if code != 200:
        report("FAIL", label, f"搜索 HTTP={code} remote={remote} err={err[:80]}")
        return
    docs = json.loads(read_body(body)).get("response", {}).get("docs", [])
    licensed = [d for d in docs if d.get("licenseurl")]
    if not licensed:
        report("FAIL", label, f"搜索 result_count=0 或无许可条目（HTTP=200 docs={len(docs)}）")
        return
    ident = licensed[0]["identifier"]
    title = str(licensed[0].get("title", ""))[:50]
    lic = str(licensed[0].get("licenseurl", ""))[:50]
    mcode, mremote, _, _, _ = fetch("https://archive.org/metadata/" + enc(ident), body)
    if mcode != 200:
        report("FAIL", label, f"重取 HTTP={mcode} identifier={ident}")
        return
    meta = json.loads(read_body(body))
    server = meta.get("d1") or meta.get("d2")
    ddir = meta.get("dir", "")
    files = [f for f in meta.get("files", []) if str(f.get("name", "")).lower().endswith((".mp3", ".m4a", ".flac")) and not str(f.get("name", "")).startswith("._")]
    if not (server and ddir and files):
        report("FAIL", label, f"元数据无音频 identifier={ident}")
        return
    fname = files[0]["name"]
    audio = "https://" + server + ddir + "/" + enc(fname).replace("%2F", "/")
    acode, aremote, atype, asize, aerr = fetch(audio, body, range_bytes="0-15")
    if acode != 206:
        report("FAIL", label, f"Range HTTP={acode} remote={aremote} err={aerr[:60]}")
        return
    ok, ferr = decode(audio, label)
    report("PASS" if ok else "FAIL", label,
           f"identifier={ident} title={title} lic={lic} resolve={fname[:30]} "
           f"remote={aremote} Range HTTP={acode} type={atype} bytes={asize} ffmpeg10s={'ok' if ok else ferr}")

def check_historical():
    label = "xinghai-historical"
    q = 'collection:78rpm AND mediatype:audio AND licenseurl:* AND subject:"Chinese"'
    url = "https://archive.org/advancedsearch.php?q=" + enc(q) + "&fl%5B%5D=identifier&fl%5B%5D=title&fl%5B%5D=licenseurl&rows=10&page=1&output=json"
    code, remote, ctype, size, err = fetch(url, body)
    if code != 200:
        report("FAIL", label, f"搜索 HTTP={code} remote={remote} err={err[:80]}")
        return
    docs = json.loads(read_body(body)).get("response", {}).get("docs", [])
    licensed = [d for d in docs if d.get("licenseurl")]
    target = next((d for d in licensed if d.get("identifier") == "53196-2"), licensed[0] if licensed else None)
    if not target:
        report("FAIL", label, f"搜索 result_count=0 或无许可条目（HTTP=200 docs={len(docs)}）")
        return
    ident = target["identifier"]
    lic = str(target.get("licenseurl", ""))[:50]
    mcode, _, _, _, _ = fetch("https://archive.org/metadata/" + enc(ident), body)
    if mcode != 200:
        report("FAIL", label, f"重取 HTTP={mcode} identifier={ident}")
        return
    meta = json.loads(read_body(body))
    server = meta.get("d1") or meta.get("d2")
    ddir = meta.get("dir", "")
    files = [f for f in meta.get("files", []) if str(f.get("name", "")).lower().endswith((".mp3", ".flac")) and not str(f.get("name", "")).startswith("._")]
    if not (server and ddir and files):
        report("FAIL", label, f"元数据无音频 identifier={ident}")
        return
    fname = files[0]["name"]
    audio = "https://" + server + ddir + "/" + enc(fname).replace("%2F", "/")
    acode, aremote, atype, asize, aerr = fetch(audio, body, range_bytes="0-15")
    if acode != 206:
        report("FAIL", label, f"Range HTTP={acode} remote={aremote} err={aerr[:60]}")
        return
    ok, ferr = decode(audio, label)
    report("PASS" if ok else "FAIL", label,
           f"identifier={ident} lic={lic} resolve={fname[:30]} remote={aremote} "
           f"Range HTTP={acode} type={atype} bytes={asize} ffmpeg10s={'ok' if ok else ferr}")

print(f"MODE={mode} PROXY={proxy if use_proxy else 'NONE (--noproxy *)'}")
check_chinese_pop()
check_historical()
print(f"RESULT PASS={counts['PASS']} FAIL={counts['FAIL']} SKIP={counts['SKIP']}")
print("NOTE: ffmpeg 10s 为本机解码，不等于 Android App/真机/模拟器播放；未做大陆网络验收。")
PY
