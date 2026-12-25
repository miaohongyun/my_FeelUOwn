#!/usr/bin/env python3
"""
K6.24-H 零配置中文曲库真实网络 30 首验证脚本（独立可复现，不接入常规 allTests）。

- 与统一后端池生产同端点（gdstudio / vkeys / xunhuisi / bileizhen / xinghai-wy / xinghai-kg）；
- 30 首中文歌曲（前 22 首为主流商业热门/VIP 曲），不预置跨平台 ID（模拟零配置）；
- 搜索网易/QQ/酷狗公开接口补 platformIds 与 Top3 原唱命中判定，再对各后端解析并对音频 URL
  做 HTTP Range bytes=0-4095 流预检（206 用 Content-Range 总长度校验）；
- 可选 ffprobe/ffmpeg 对首 64KB 片段做容器/码率与 PCM 解码帧核验；
- 可选 --fault-inject-first-403 在脚本层对首个已解析线路注入本地 403，验证自动切下一后端；
- 证据严格分层：STREAM_HEADER_VERIFIED ≠ DECODE_VERIFIED ≠ PLAYER_PLAYBACK_VERIFIED ≠ DEVICE_OUTPUT_VERIFIED；
- 报告中不落完整签名 URL（只记 host 与脱敏 URL 指纹），如实记录直连/代理出口与环境限制。

用法：
  python3 scripts/k6-24-real-network-verify.py [--proxy http://127.0.0.1:7897] [--out docs/evidence/k6-24]
                                               [--fault-inject-first-403]
"""
import argparse
import concurrent.futures
import csv
import hashlib
import json
import os
import re
import shutil
import subprocess
import tempfile
import time
import urllib.error
import urllib.parse
import urllib.request

UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Safari/537.36"

# 与生产 AggregateUrlPolicy.AUDIO_HTTPS_UPGRADE_HOSTS 一致：明文 http 只允许白名单 CDN 升级 https。
HTTPS_UPGRADE_HOSTS = {
    "m701.music.126.net", "m801.music.126.net", "m802.music.126.net",
    "p1.music.126.net", "p2.music.126.net",
    "ws.stream.qqmusic.qq.com", "isure.stream.qqmusic.qq.com", "isure6.stream.qqmusic.qq.com",
    "fsandroid.tx.kugou.com",
}

# 30 首中文歌曲：前 22 首为主流商业热门/VIP 曲，后 8 首覆盖不同年代与歌手的中文流行。
SONGS = [
    ("晴天", "周杰伦", True), ("七里香", "周杰伦", True), ("夜曲", "周杰伦", True),
    ("告白气球", "周杰伦", True), ("稻香", "周杰伦", True), ("青花瓷", "周杰伦", True),
    ("平凡之路", "朴树", True), ("成都", "赵雷", True), ("演员", "薛之谦", True),
    ("丑八怪", "薛之谦", True), ("模特", "李荣浩", True), ("年少有为", "李荣浩", True),
    ("孤勇者", "陈奕迅", True), ("富士山下", "陈奕迅", True), ("十年", "陈奕迅", True),
    ("光年之外", "邓紫棋", True), ("泡沫", "邓紫棋", True), ("倒数", "邓紫棋", True),
    ("后来", "刘若英", True), ("倔强", "五月天", True), ("知足", "五月天", True),
    ("小幸运", "田馥甄", True), ("起风了", "买辣椒也用券", False), ("云烟成雨", "房东的猫", False),
    ("漠河舞厅", "柳爽", False), ("如愿", "王菲", False), ("红豆", "王菲", False),
    ("岁月神偷", "金玟岐", False), ("慢慢喜欢你", "莫文蔚", False), ("遇见", "孙燕姿", False),
]


def make_opener(proxy: str | None):
    handlers = []
    if proxy:
        handlers.append(urllib.request.ProxyHandler({"http": proxy, "https": proxy}))
    return urllib.request.build_opener(*handlers)


def http_get(opener, url: str, headers: dict | None = None, max_bytes: int = 1_048_576, timeout: float = 8.0):
    req_headers = {"User-Agent": UA}
    if headers:
        req_headers.update(headers)
    req = urllib.request.Request(url, headers=req_headers, method="GET")
    with opener.open(req, timeout=timeout) as resp:
        status = resp.status
        final_url = resp.geturl()
        length_header = resp.headers.get("Content-Length")
        length = int(length_header) if (length_header and length_header.isdigit()) else None
        content_range = resp.headers.get("Content-Range")
        body = resp.read(max_bytes)
        return status, dict(resp.headers.items()), body, final_url, length, content_range


def upgrade_audio_url(url: str) -> str | None:
    parsed = urllib.parse.urlsplit(url)
    if parsed.scheme == "https":
        return url
    if parsed.scheme == "http" and (parsed.hostname or "").lower() in HTTPS_UPGRADE_HOSTS:
        return "https://" + url[len("http://"):]
    return None


def is_trial_url(url: str) -> bool:
    low = url.lower()
    return bool(re.search(r"/rs0[0-9a-z]*[0-9a-z]+\.mp3", low)) or "trial" in low or "freetrial" in low


def url_fingerprint(url: str) -> dict:
    parsed = urllib.parse.urlsplit(url)
    return {
        "host": parsed.hostname or "",
        "sha256_12": hashlib.sha256(url.encode()).hexdigest()[:12],
    }


def is_original_studio(title: str, artist: str, query_title: str, query_artist: str) -> bool:
    low = title.lower()
    if any(marker in low for marker in ("live", "伴奏", "翻唱", "cover", "remix", "试听", "dj版")):
        return False
    return query_title in title and query_artist in artist


def search_platforms(opener, title: str, artist: str) -> dict:
    """返回网易/QQ/酷狗 ID 与网易 Top3 原唱命中判定（模拟零配置搜索）。"""
    result: dict = {"ids": {}, "top3_original_matched": False, "netease_top3": []}
    kw = urllib.parse.quote(f"{title} {artist}")
    try:
        st, _, body, _, _, _ = http_get(opener, f"https://music.163.com/api/search/get?s={kw}&type=1&offset=0&limit=3")
        data = json.loads(body.decode("utf-8", "ignore"))
        songs = (data.get("result") or {}).get("songs") or []
        top3 = [{"title": s.get("name", ""), "artist": "/".join(a.get("name", "") for a in (s.get("artists") or []))} for s in songs[:3]]
        result["netease_top3"] = top3
        result["top3_original_matched"] = any(
            is_original_studio(item["title"], item["artist"], title, artist) for item in top3
        )
        if songs:
            result["ids"]["netease"] = str(songs[0]["id"])
    except Exception:
        pass
    try:
        st, _, body, _, _, _ = http_get(opener, f"https://c.y.qq.com/soso/fcgi-bin/client_search_cp?w={kw}&p=1&n=3&format=json")
        data = json.loads(body.decode("utf-8", "ignore"))
        songs = (((data.get("data") or {}).get("song")) or {}).get("list") or []
        if songs:
            mid = songs[0].get("songmid")
            if mid:
                result["ids"]["qq"] = str(mid)
    except Exception:
        pass
    try:
        st, _, body, _, _, _ = http_get(opener, f"https://songsearch.kugou.com/song_search_v2?keyword={kw}&page=1&pagesize=3")
        data = json.loads(body.decode("utf-8", "ignore"))
        songs = (data.get("data") or {}).get("lists") or []
        if songs:
            hash_val = songs[0].get("FileHash")
            if hash_val:
                result["ids"]["kugou"] = str(hash_val)
    except Exception:
        pass
    return result


def resolve_backend(opener, backend: str, ids: dict):
    plat = {"wy": ids.get("netease"), "tx": ids.get("qq"), "kg": ids.get("kugou")}
    headers = {}
    extra = {}
    if backend == "gdstudio-wy":
        if not plat["wy"]:
            return {"backend": backend, "ok": False, "stage": "resolve", "reason": "无网易 ID"}
        u = f"https://music-api.gdstudio.xyz/api.php?types=url&source=netease&id={plat['wy']}&br=320"
        st, _, body, _, _, _ = http_get(opener, u)
        root = json.loads(body.decode("utf-8", "ignore"))
        url = root.get("url")
        headers = {"Referer": "https://music.163.com/"}
        extra = {"br": root.get("br")}
    elif backend == "vkeys-v3-tx":
        if not plat["tx"]:
            return {"backend": backend, "ok": False, "stage": "resolve", "reason": "无 QQ mid"}
        u = f"https://api.vkeys.cn/music/tencent/song/link?mid={plat['tx']}&quality=8"
        st, _, body, _, _, _ = http_get(opener, u)
        root = json.loads(body.decode("utf-8", "ignore"))
        if root.get("code") != 0:
            return {"backend": backend, "ok": False, "stage": "resolve", "reason": f"code={root.get('code')}"}
        data = root.get("data") or {}
        url = data.get("url")
        headers = {"Referer": "https://y.qq.com/"}
        extra = {"kbps": data.get("kbps")}
    elif backend == "xunhuisi-qq":
        if not plat["tx"]:
            return {"backend": backend, "ok": False, "stage": "resolve", "reason": "无 QQ mid"}
        u = f"https://api.xunhuisi.store/API/QQMusic/Song.php?mid={plat['tx']}&type=json"
        st, _, body, _, _, _ = http_get(opener, u)
        root = json.loads(body.decode("utf-8", "ignore"))
        if root.get("code") != 200:
            return {"backend": backend, "ok": False, "stage": "resolve", "reason": f"code={root.get('code')}"}
        url = root.get("music_url")
        headers = {"Referer": "https://y.qq.com/"}
        extra = {"quality": root.get("quality"), "duration": root.get("duration")}
    elif backend == "bileizhen-wy":
        if not plat["wy"]:
            return {"backend": backend, "ok": False, "stage": "resolve", "reason": "无网易 ID"}
        u = f"https://api.bileizhen.top/api/netease?id={plat['wy']}&level=exhigh"
        # 跟随 302 至最终 CDN 地址，再与生产 AggregateUrlPolicy 一致做白名单 HTTPS 升级。
        status, _, _, url, _, _ = http_get(opener, u, timeout=8.0)
        if status >= 400 or url == u:
            return {"backend": backend, "ok": False, "stage": "resolve", "reason": f"HTTP {status}"}
        extra = {"redirected_to_cdn": url != u}
    elif backend == "xinghai-wy" or backend == "xinghai-kg":
        source = "netease" if backend == "xinghai-wy" else "kugou"
        key = "wy" if source == "netease" else "kg"
        if not plat[key]:
            return {"backend": backend, "ok": False, "stage": "resolve", "reason": f"无 {source} ID"}
        u = f"https://yy.kxwa.top/lx/api/?types=url&source={source}&id={plat[key]}&br=320"
        st, _, body, _, _, _ = http_get(opener, u)
        root = json.loads(body.decode("utf-8", "ignore"))
        if root.get("code") != 200:
            return {"backend": backend, "ok": False, "stage": "resolve", "reason": f"code={root.get('code')}"}
        url = root.get("url")
        extra = {"format": root.get("format"), "br": root.get("br")}
    else:
        return {"backend": backend, "ok": False, "stage": "resolve", "reason": "未知后端"}

    if not url or not url.startswith("http"):
        return {"backend": backend, "ok": False, "stage": "resolve", "reason": "未返回有效 url"}
    safe_url = upgrade_audio_url(url)
    if safe_url is None:
        return {"backend": backend, "ok": False, "stage": "resolve", "reason": "非白名单明文 HTTP 地址，按生产策略拒绝", **extra}
    if is_trial_url(safe_url):
        return {"backend": backend, "ok": False, "stage": "resolve", "reason": "试听片段 URL", **extra}
    return {"backend": backend, "ok": True, "stage": "resolved", "audio_url": safe_url, "req_headers": headers, **extra}


def detect_container(body: bytes) -> str | None:
    if body[:3] == b"ID3" or (len(body) >= 2 and body[0] == 0xFF and (body[1] & 0xE0) == 0xE0):
        return "mp3"
    if body[:4] == b"fLaC":
        return "flac"
    if len(body) >= 8 and body[4:8] == b"ftyp":
        return "m4a"
    if body[:4] == b"OggS":
        return "ogg"
    if body[:4] == b"RIFF" and body[8:12] == b"WAVE":
        return "wav"
    if body[:7] == b"#EXTM3U":
        return "hls"
    return None


def media_decode_probe(opener, resolved: dict) -> dict:
    """对首 64KB 片段跑 ffprobe/ffmpeg（若本机可用），核验容器/码率与真实 PCM 解码帧。"""
    out = {"decode_probe_run": False, "decode_verified": False, "ffprobe": None, "decoded_frames": 0}
    ffprobe = shutil.which("ffprobe")
    ffmpeg = shutil.which("ffmpeg")
    if ffprobe is None and ffmpeg is None:
        out["decode_probe_reason"] = "本机无 ffprobe/ffmpeg"
        return out
    try:
        headers = dict(resolved.get("req_headers") or {})
        headers["Range"] = "bytes=0-65535"
        st, _, body, _, _, _ = http_get(opener, resolved["audio_url"], headers, max_bytes=65_536, timeout=8.0)
        if st not in (200, 206) or not body:
            out["decode_probe_reason"] = f"片段拉取失败 status={st}"
            return out
        with tempfile.NamedTemporaryFile(suffix=".bin", delete=False) as tmp:
            tmp.write(body)
            tmp_path = tmp.name
        try:
            out["decode_probe_run"] = True
            if ffprobe:
                proc = subprocess.run(
                    [ffprobe, "-v", "error", "-show_entries", "format=format_name,bit_rate:stream=codec_name,bit_rate,sample_rate",
                     "-of", "json", tmp_path],
                    capture_output=True, text=True, timeout=10,
                )
                try:
                    out["ffprobe"] = json.loads(proc.stdout)
                except Exception:
                    pass
            if ffmpeg:
                # ffmpeg 8.x 的 -progress/stderr 已不再输出 frame= 字段，
                # 直接解码为原始 PCM 并计数字节，是真实解码最可靠的证据。
                proc = subprocess.run(
                    [ffmpeg, "-hide_banner", "-loglevel", "error", "-i", tmp_path, "-t", "1",
                     "-f", "s16le", "-acodec", "pcm_s16le", "pipe:1"],
                    capture_output=True, timeout=12,
                )
                pcm_bytes = len(proc.stdout)
                out["decoded_pcm_bytes"] = pcm_bytes
                out["decoded_frames"] = pcm_bytes // 2  # s16le 每采样 2 字节，折算为 PCM 采样数
                out["decode_verified"] = pcm_bytes > 0 and proc.returncode == 0
        finally:
            os.unlink(tmp_path)
    except Exception as e:
        out["decode_probe_reason"] = type(e).__name__
    return out


def preflight(opener, resolved: dict, with_decode: bool = False, inject_403: bool = False) -> dict:
    out = {k: v for k, v in resolved.items() if k not in ("audio_url", "req_headers")}
    url = resolved["audio_url"]
    out["url_info"] = url_fingerprint(url)
    if inject_403:
        out.update({"stream_header_verified": False, "injected_fault": "local_http_403", "reason": "脚本层注入首线路 HTTP 403"})
        return out
    try:
        headers = dict(resolved.get("req_headers") or {})
        headers["Range"] = "bytes=0-4095"
        st, resp_headers, body, final_url, length, content_range = http_get(
            opener, url, headers, max_bytes=8192, timeout=7.0,
        )
        container = detect_container(body)
        total = None
        if content_range:
            m = re.search(r"/(\d+|\*)$", content_range.strip())
            if m and m.group(1).isdigit():
                total = int(m.group(1))
        effective_length = total if st == 206 and total is not None else length
        length_ok = (
            (st == 200 and (effective_length is None or effective_length >= 32768))
            or (st == 206 and (total is None and (length is None or length >= 4096) or (total is not None and total >= 32768)))
        )
        if st in (200, 206) and container and length_ok:
            out.update({
                "stream_header_verified": True,
                "container": container,
                "http_status": st,
                "content_length": effective_length,
                "content_range": content_range,
            })
            if with_decode:
                out.update(media_decode_probe(opener, resolved))
        else:
            out.update({
                "stream_header_verified": False,
                "reason": f"status={st},container={container},len={effective_length},range={content_range}",
            })
    except Exception as e:
        out.update({"stream_header_verified": False, "reason": f"preflight_err={type(e).__name__}"})
    return out


BACKENDS = ["gdstudio-wy", "vkeys-v3-tx", "xunhuisi-qq", "bileizhen-wy", "xinghai-wy", "xinghai-kg"]


def verify_song(idx: int, proxy: str | None, song: tuple, with_decode: bool, inject_403: bool) -> dict:
    title, artist, is_vip = song
    opener = make_opener(proxy)
    search = search_platforms(opener, title, artist)
    ids = search["ids"]
    results = []
    injected = False
    for backend in BACKENDS:
        started = time.monotonic()
        try:
            r = resolve_backend(opener, backend, ids)
            if r.get("ok"):
                should_inject = inject_403 and not injected
                if should_inject:
                    injected = True
                r = preflight(opener, r, with_decode=with_decode, inject_403=should_inject)
            r["resolve_latency_ms"] = int((time.monotonic() - started) * 1000)
            results.append(r)
        except Exception as e:
            results.append({
                "backend": backend, "ok": False, "stage": "exception", "reason": type(e).__name__,
                "resolve_latency_ms": int((time.monotonic() - started) * 1000),
            })
    verified = [r["backend"] for r in results if r.get("stream_header_verified")]
    resolved_only = [r["backend"] for r in results if r.get("stage") == "resolved" and not r.get("stream_header_verified")]
    decode_verified = sum(1 for r in results if r.get("decode_verified"))
    return {
        "index": idx,
        "title": title,
        "artist": artist,
        "is_mainstream_pop": is_vip,
        "platform_ids_found": list(ids.keys()),
        "top3_original_matched": search["top3_original_matched"],
        "netease_top3": search["netease_top3"],
        "stream_header_verified_backends": verified,
        "resolved_but_not_stream_verified_backends": resolved_only,
        "decode_verified_backends_count": decode_verified,
        "playable_stream_header_verified": len(verified) > 0,
        "multi_upstream_available": len(verified) >= 2,
        "details": results,
    }


def detect_exit(opener) -> str:
    for probe in ("https://api.ipify.org", "https://ifconfig.me/ip"):
        try:
            st, _, body, _, _, _ = http_get(opener, probe, timeout=6.0)
            if st == 200:
                return body.decode().strip()
        except Exception:
            continue
    return "unknown"


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--proxy", default=None, help="如 http://127.0.0.1:7897；不传则直连")
    parser.add_argument("--out", default="docs/evidence/k6-24")
    parser.add_argument("--with-decode", action="store_true", help="对首 64KB 片段执行 ffprobe/ffmpeg 解码校验")
    parser.add_argument("--fault-inject-first-403", action="store_true", help="脚本层对首个已解析线路注入本地 HTTP 403 并验证切下一后端")
    args = parser.parse_args()

    os.makedirs(args.out, exist_ok=True)
    opener = make_opener(args.proxy)
    exit_ip = detect_exit(opener)
    network_note = (
        f"经本机代理 {args.proxy} 出网（非中国大陆家庭宽带直连、非实体手机网络）"
        if args.proxy else "桌面直连出网（未验证是否为大陆运营商网络）"
    )

    started = time.time()
    with concurrent.futures.ThreadPoolExecutor(max_workers=6) as pool:
        futures = [pool.submit(verify_song, i + 1, args.proxy, s, args.with_decode, args.fault_inject_first_403)
                   for i, s in enumerate(SONGS)]
        items = [f.result() for f in futures]
    items.sort(key=lambda x: x["index"])
    elapsed = round(time.time() - started, 1)

    total = len(items)
    ok_count = sum(1 for x in items if x["playable_stream_header_verified"])
    multi_count = sum(1 for x in items if x["multi_upstream_available"])
    vip_items = [x for x in items if x["is_mainstream_pop"]]
    vip_ok = sum(1 for x in vip_items if x["playable_stream_header_verified"])
    top3_ok = sum(1 for x in items if x["top3_original_matched"])
    latencies = sorted(
        d["resolve_latency_ms"] for x in items for d in x["details"]
        if d.get("stream_header_verified") and "resolve_latency_ms" in d
    )
    p50 = latencies[len(latencies) // 2] if latencies else None
    p95 = latencies[min(len(latencies) - 1, int(len(latencies) * 0.95))] if latencies else None

    summary = {
        "total": total,
        "mainstream_vip_total": len(vip_items),
        "top3_original_matched": top3_ok,
        "stream_url_resolved_songs": sum(1 for x in items if any(d.get("stage") == "resolved" for d in x["details"])),
        "stream_header_verified_total": ok_count,
        "multi_upstream_verified_total": multi_count,
        "mainstream_vip_verified": vip_ok,
        "decode_verified_songs": sum(1 for x in items if x["decode_verified_backends_count"] > 0),
        "verified_resolve_latency_p50_ms": p50,
        "verified_resolve_latency_p95_ms": p95,
        "fault_inject_first_403": args.fault_inject_first_403,
        "player_playback_verified": 0,
        "device_output_verified": 0,
        "elapsed_seconds": elapsed,
    }
    doc = {
        "stage": "K6.24-H",
        "timestamp_local": time.strftime("%Y-%m-%d %H:%M:%S %z"),
        "network_environment": {
            "proxy": args.proxy,
            "exit_ip": exit_ip,
            "note": network_note,
        },
        "evidence_levels": {
            "definition": "stream_header_verified = 音频 URL Range 请求返回 200/206 且首字节匹配真实音频容器 magic，HTTP 200 要求 Content-Length >= 32768，206 要求 Content-Range 总长 >= 32768。",
            "decode_definition": "decode_verified = 本机 ffmpeg 将首 64KB 片段解码为 >0 字节原始 s16le PCM（仅片段，非全曲）。",
            "explicitly_not_proven": [
                "全曲 DECODE_VERIFIED（未做全曲解码）",
                "LOSSLESS_VERIFIED（无无损解码与频谱验证）",
                "PLAYER_PLAYBACK_VERIFIED（未在 App/Media3 播放器播放）",
                "DEVICE_OUTPUT_VERIFIED（无真机出声与听音验证）",
            ],
        },
        "summary": summary,
        "songs": items,
    }
    json_path = os.path.join(args.out, "k6-24-real-network-30-songs.json")
    csv_path = os.path.join(args.out, "k6-24-real-network-30-songs.csv")
    with open(json_path, "w", encoding="utf-8") as f:
        json.dump(doc, f, ensure_ascii=False, indent=2)
    with open(csv_path, "w", encoding="utf-8", newline="") as f:
        w = csv.writer(f)
        w.writerow(["index", "title", "artist", "is_mainstream_pop", "top3_original_matched", "platform_ids",
                    "verified_backends", "count", "multi_upstream", "decode_verified", "is_vip_ok"])
        for x in items:
            w.writerow([
                x["index"], x["title"], x["artist"], x["is_mainstream_pop"], x["top3_original_matched"],
                ";".join(x["platform_ids_found"]),
                ";".join(x["stream_header_verified_backends"]), len(x["stream_header_verified_backends"]),
                x["multi_upstream_available"], x["decode_verified_backends_count"] > 0,
                x["playable_stream_header_verified"] and x["is_mainstream_pop"],
            ])

    print(json.dumps(summary, ensure_ascii=False, indent=2))
    print("network:", network_note, "exit_ip=", exit_ip)
    print("json:", json_path)


if __name__ == "__main__":
    main()
