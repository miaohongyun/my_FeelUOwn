#!/usr/bin/env bash
# K6.7 桌面网络验收脚本。
# desktop-direct: 强制 --noproxy '*'，用于确认本机直连是否可用。
# desktop-proxy: 使用本机代理取证，remote_ip=127.0.0.1，不冒充直连或大陆网络。
# 本脚本不执行 adb、不安装 APK、不做真机/模拟器播放。

set -u
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
MODE="${1:-desktop-proxy}"
STAMP="$(date +%Y%m%d-%H%M%S)"
REPORT_DIR="$ROOT/build/k6-7-acceptance"
mkdir -p "$REPORT_DIR"
REPORT="$REPORT_DIR/$STAMP-$MODE.txt"

python - "$MODE" "$ROOT" <<'PY' | tee "$REPORT"
import html
import json
import os
import re
import shutil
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
    if use_proxy:
        args += ["-x", proxy]
    else:
        args += ["--noproxy", "*"]
    return args

def fetch(url, output, range_bytes=None):
    args = curl_base() + [
        "-o", output,
        "-w", "%{http_code}|%{remote_ip}|%{content_type}|%{size_download}",
    ]
    if range_bytes is not None:
        args += ["-r", range_bytes]
    args.append(url)
    result = subprocess.run(args, text=True, capture_output=True)
    code, remote, content_type, size = (result.stdout.strip().split("|") + ["", "", "", ""])[:4]
    return int(code or 0), remote, content_type, int(size or 0), result.stderr.strip()

def fetch_json(url):
    path = os.path.join(root, "build", "k6-7-acceptance", "_body.json")
    code, remote, _, _, err = fetch(url, path)
    try:
        with open(path, "r", encoding="utf-8", errors="replace") as handle:
            body = handle.read()
    except OSError:
        body = ""
    return code, remote, body, err

def fetch_form(url, form):
    path = os.path.join(root, "build", "k6-7-acceptance", "_form.html")
    args = curl_base() + [
        "-X", "POST",
        "--data-urlencode", f"keyword={form['keyword']}",
        "--data-urlencode", f"searchterm={form['searchterm']}",
        "--data-urlencode", "Submit=Search",
        "-o", path,
        "-w", "%{http_code}|%{remote_ip}|%{content_type}|%{size_download}",
        url,
    ]
    result = subprocess.run(args, text=True, capture_output=True)
    code, remote, content_type, size = (result.stdout.strip().split("|") + ["", "", "", ""])[:4]
    try:
        with open(path, "r", encoding="utf-8", errors="replace") as handle:
            body = handle.read()
    except OSError:
        body = ""
    return int(code or 0), remote, body, result.stderr.strip()

def ffmpeg_ok(url):
    if shutil.which("ffmpeg") is None:
        return None, "ffmpeg 不可用"
    env = os.environ.copy()
    if use_proxy:
        env.update({"HTTP_PROXY": proxy, "HTTPS_PROXY": proxy, "http_proxy": proxy, "https_proxy": proxy})
    else:
        for key in ("HTTP_PROXY", "HTTPS_PROXY", "http_proxy", "https_proxy"):
            env.pop(key, None)
        env["NO_PROXY"] = "*"
        env["no_proxy"] = "*"
    args = ["ffmpeg", "-hide_banner", "-v", "error", "-t", "10", "-i", url, "-f", "null", "-"]
    try:
        done = subprocess.run(args, env=env, text=True, capture_output=True, timeout=90)
    except subprocess.TimeoutExpired:
        return False, "ffmpeg 解码超时"
    return done.returncode == 0, done.stderr.strip()[:200]

def check_audio(label, url, allow_octet=False):
    code, remote, ctype, size, err = fetch(url, os.path.join(root, "build", "k6-7-acceptance", "_audio.bin"), "0-15")
    type_ok = ("audio/" in ctype) or (allow_octet and "application/octet-stream" in ctype)
    if code != 206 or not type_ok or size != 16:
        report("FAIL", label, f"Range HTTP={code} remote={remote} type={ctype} bytes={size} err={err[:120]}")
        return
    decoded, detail = ffmpeg_ok(url)
    if decoded is None:
        report("SKIP", label + "-ffmpeg", detail)
    elif decoded:
        report("PASS", label, f"Range 206 {ctype} remote={remote} ffmpeg=10s")
    else:
        report("FAIL", label + "-ffmpeg", f"Range 206 但解码失败 remote={remote} err={detail}")

def check_internet_archive():
    label = "changqing-internetarchive"
    # 与生产 InternetArchiveCatalogApi.buildSearchUrl 保持一致：
    # 有许可音频 + 中文音乐语境 + 关键词扩展 + 排除 jamendo-* 镜像。
    terms = '"古筝" OR "古箏" OR "guzheng" OR "zheng"'
    context = " OR ".join(f'subject:"{c}"' for c in (
        "Chinese music", "Chinese instrumental music", "Chinese traditional music",
        "Chinese folk music", "Guzheng", "Erhu", "Pipa", "Dizi", "C-pop", "Mandopop",
    ))
    q = (
        f"mediatype:audio AND licenseurl:* AND ({context}) "
        f"AND (title:({terms}) OR subject:({terms})) AND NOT identifier:jamendo-*"
    )
    url = (
        "https://archive.org/advancedsearch.php?q=" + urllib.parse.quote(q)
        + "&fl%5B%5D=identifier&fl%5B%5D=title&fl%5B%5D=creator&fl%5B%5D=subject&fl%5B%5D=licenseurl&rows=20&page=1&output=json"
    )
    code, remote, body, err = fetch_json(url)
    if code != 200:
        report("FAIL", label + "-search", f"HTTP={code} remote={remote} err={err[:120]}")
        return
    try:
        docs = json.loads(body)["response"]["docs"]
        item = next(doc for doc in docs if doc.get("licenseurl") and not str(doc.get("identifier", "")).startswith("jamendo-"))
        identifier = item["identifier"]
    except Exception as exc:
        report("FAIL", label + "-search", f"解析失败 {exc}")
        return
    report(
        "PASS",
        label + "-search",
        f"identifier={identifier} title={item.get('title')} license={item.get('licenseurl')} remote={remote}",
    )
    meta_url = "https://archive.org/metadata/" + urllib.parse.quote(identifier)
    code, remote, body, err = fetch_json(meta_url)
    if code != 200:
        report("FAIL", label + "-metadata", f"HTTP={code} remote={remote} err={err[:120]}")
        return
    try:
        meta = json.loads(body)
        # 真实 /metadata/{id} 响应把下载节点与目录放在顶层，不在 metadata 对象内。
        directory = meta["dir"]
        server = meta.get("d1") or meta.get("d2") or meta.get("server")
        files = meta["files"]
        name = next(
            f["name"] for f in files
            if f.get("source") != "derivative" and f["name"].lower().endswith(".mp3")
        )
        audio = f"https://{server}{directory}/{urllib.parse.quote(name)}"
    except Exception as exc:
        report("FAIL", label + "-metadata", f"解析失败 {exc}")
        return
    report("PASS", label + "-resolve", f"file={name} host={urllib.parse.urlparse(audio).hostname} remote={remote}")
    check_audio(label + "-audio", audio)

def check_wikimedia():
    label = "tongyi-wikimedia"
    url = (
        "https://commons.wikimedia.org/w/api.php?action=query&generator=categorymembers"
        "&gcmtitle=Category%3AChinese%20traditional%20music&gcmnamespace=6&gcmlimit=50"
        "&prop=imageinfo&iiprop=url%7Cmime%7Csize%7Cextmetadata"
        "&iiextmetadatafilter=LicenseShortName%7CLicenseUrl%7CArtist&format=json"
    )
    code, remote, body, err = fetch_json(url)
    if code != 200:
        report("FAIL", label + "-search", f"HTTP={code} remote={remote} err={err[:120]}")
        return
    try:
        pages = json.loads(body)["query"]["pages"]
        page = next(
            p for p in pages.values()
            if (p.get("imageinfo") or [{}])[0].get("mime", "").startswith("audio/")
        )
        info = page["imageinfo"][0]
        audio = info["url"]
        license_name = info.get("extmetadata", {}).get("LicenseShortName", {}).get("value", "")
    except Exception as exc:
        report("FAIL", label + "-search", f"解析失败 {exc}")
        return
    report("PASS", label + "-search", f"title={page['title']} license={license_name} remote={remote}")
    check_audio(label + "-audio", audio)

def check_openverse():
    label = "fish-music-openverse"
    url = (
        "https://api.openverse.org/v1/audio/?q=" + urllib.parse.quote("中文音乐")
        + "&license=cc0%2Cpdm%2Cby%2Cby-sa&page_size=10"
    )
    code, remote, body, err = fetch_json(url)
    if code != 200:
        report("FAIL", label + "-search", f"HTTP={code} remote={remote} err={err[:120]}")
        return
    try:
        result = json.loads(body)
        results = result.get("results", [])
        if not results:
            report(
                "FAIL",
                label + "-search",
                f"HTTP=200 result_count={result.get('result_count', 0)}（匿名检索空结果，未通过验收） remote={remote}",
            )
            return
        item = next(r for r in results if r.get("url", "").startswith("http") and r.get("license"))
        detail_url = "https://api.openverse.org/v1/audio/" + urllib.parse.quote(item["id"]) + "/"
    except Exception as exc:
        report("FAIL", label + "-search", f"解析失败 {exc}")
        return
    report("PASS", label + "-search", f"id={item.get('id')} license={item.get('license')} source={item.get('source')} remote={remote}")
    code, remote, body, err = fetch_json(detail_url)
    if code != 200:
        report("FAIL", label + "-resolve", f"HTTP={code} remote={remote} err={err[:120]}")
        return
    try:
        audio = json.loads(body)["url"]
    except Exception as exc:
        report("FAIL", label + "-resolve", f"解析失败 {exc}")
        return
    report("PASS", label + "-resolve", f"host={urllib.parse.urlparse(audio).hostname} remote={remote}")
    check_audio(label + "-audio", audio)

def check_incompetech():
    label = "yuningxi-incompetech"
    url = "https://incompetech.com/music/royalty-free/pieces.json"
    code, remote, body, err = fetch_json(url)
    if code != 200:
        report("FAIL", label + "-search", f"HTTP={code} remote={remote} err={err[:120]}")
        return
    try:
        pieces = json.loads(body)
        keywords = ("guzheng", "erhu", "pipa", "dizi", "chinese", "yangqin")
        hits = [
            p for p in pieces
            if any(k in " ".join(str(p.get(k, "") or "") for k in ("title", "instruments", "description")).lower() for k in keywords)
        ]
        piece = next(p for p in hits if p.get("title") == "Shenyang")
        filename = piece["filename"]
        audio = "https://incompetech.com/music/royalty-free/mp3-royaltyfree/" + urllib.parse.quote(filename)
    except Exception as exc:
        report("FAIL", label + "-search", f"解析失败 {exc}")
        return
    report(
        "PASS",
        label + "-search",
        f"pieces={len(pieces)} chinese_hits={len(hits)} pick={piece['title']} instruments={piece.get('instruments')} remote={remote}",
    )
    check_audio(label + "-audio", audio, allow_octet=True)

def check_openmusicarchive():
    label = "fish-music-openmusicarchive"
    code, remote, body, err = fetch_form(
        "https://www.openmusicarchive.org/search.php",
        {"keyword": "blues", "searchterm": "SongTitle"},
    )
    if code != 200:
        report("FAIL", label + "-search", f"HTTP={code} remote={remote} err={err[:120]}")
        return
    blocks = re.split(r'<p\s+align="left">', body)[1:]
    entries = []
    for block in blocks:
        block = block.split("</p>")[0]
        title = re.search(r'<span class="bodytrackname">(.*?)</span>', block, re.S)
        audio = re.search(r'href="(audio/[^"]+?\.mp3)"', block, re.I)
        lic = re.search(r'License:\s*<a\s+href="([^"]+)"[^>]*>(.*?)</a>', block, re.I | re.S)
        if not (title and audio and lic):
            continue
        lic_text = html.unescape(re.sub(r"<[^>]+>", "", lic.group(2))).strip()
        if "public domain" not in lic_text.lower() and "creativecommons.org/licenses/" not in lic.group(1):
            continue
        entries.append((html.unescape(re.sub(r"<[^>]+>", "", title.group(1))).strip(), audio.group(1), lic_text))
    if not entries:
        report("FAIL", label + "-search", "未解析到许可明确的录音条目")
        return
    title, audio_path, lic_text = entries[0]
    audio = "https://www.openmusicarchive.org/" + "/".join(
        urllib.parse.quote(part) for part in audio_path.lstrip("/").split("/")
    )
    report("PASS", label + "-search", f"entries={len(entries)} pick={title} license={lic_text} remote={remote}")
    check_audio(label + "-audio", audio)

print(f"MODE={mode}")
print(f"PROXY={proxy if use_proxy else 'disabled (--noproxy *)'}")
check_internet_archive()
check_wikimedia()
check_openverse()
check_incompetech()
check_openmusicarchive()
print("NOTE: ffmpeg 解码只是本机解码，不是 App 播放器、真机播放或中国大陆网络验收。")
print(f"PASS={counts['PASS']} FAIL={counts['FAIL']} SKIP={counts['SKIP']}")
PY

printf 'REPORT=%s\n' "$REPORT"
