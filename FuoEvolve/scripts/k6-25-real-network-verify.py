#!/usr/bin/env python3
"""
K6.25 真实网络与证据验证脚本（计划书第 5 节 v2，保留 k6-24 脚本不动）。

相对 k6-24 的关键改进：
- 5.1 直连组为主验收：显式空代理 opener + NO_PROXY="*"，防止 HTTP_PROXY/HTTPS_PROXY 环境变量劫持；
  同时支持 --proxy http://127.0.0.1:7897 代理对照组；开头探测公网出口并脱敏记录归属。
- 5.2 严格身份筛选：禁止裸取 songs[0]；每平台拉 Top10，用与包 A 生产同规则函数选原唱 ID，
  记录 selected_id / 实际 title / artist / duration_ms / Top3 / original_top1_platform_matched /
  platform_original_not_found；绝不把 A 平台 ID 塞给 B 平台后端。主 30 首 + 边界 6 首分开统计。
- 5.3 单后端预检 magic + Content-Range 总长对比期望时长（32kbps 试听拦截 + 假 FLAC 识别），
  至少 10 首（覆盖每后端 >=2 成功样本）全曲下载 + ffmpeg 全曲解码核验时长差 <= 3s / <=2%；
  生产等价端到端首条预检流 P50/P95/Max/<=8s 达成率与首曲可播率。
- 音质档双测：--quality 320k（主测）与 --quality flac（附加组，产出 flac-policy-*.json）。
- 证据严格分层：STREAM_VERIFIED / FULL_TRACK_FFMPEG 不冒充 PLAYER_PLAYBACK_VERIFIED / DEVICE_OUTPUT_VERIFIED；
  日志与 JSON 绝不落签名 URL / token / Cookie，只记 host + sha256_12 + 公开 songId + 状态码 + 耗时。

用法：
  python3 scripts/k6-25-real-network-verify.py --proxy "" --quality 320k --out docs/evidence/k6-25
  python3 scripts/k6-25-real-network-verify.py --proxy http://127.0.0.1:7897 --quality 320k --out docs/evidence/k6-25
  python3 scripts/k6-25-real-network-verify.py --proxy "" --quality flac --out docs/evidence/k6-25
"""
import argparse
import concurrent.futures
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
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

# 30 首经典/热门中文原唱（歌名 + 指定原唱歌手 + 期望时长 ms）。
SONGS_30 = [
    ("晴天", "周杰伦", 269_000), ("七里香", "周杰伦", 299_000), ("夜曲", "周杰伦", 226_000),
    ("告白气球", "周杰伦", 215_000), ("稻香", "周杰伦", 223_000), ("青花瓷", "周杰伦", 239_000),
    ("平凡之路", "朴树", 302_000), ("成都", "赵雷", 328_000), ("演员", "薛之谦", 261_000),
    ("丑八怪", "薛之谦", 252_000), ("模特", "李荣浩", 306_000), ("年少有为", "李荣浩", 279_000),
    ("孤勇者", "陈奕迅", 256_000), ("富士山下", "陈奕迅", 259_000), ("十年", "陈奕迅", 205_000),
    ("光年之外", "G.E.M.邓紫棋", 235_000), ("泡沫", "G.E.M.邓紫棋", 258_000), ("倒数", "G.E.M.邓紫棋", 229_000),
    ("后来", "刘若英", 300_000), ("倔强", "五月天", 263_000), ("知足", "五月天", 256_000),
    ("小幸运", "田馥甄", 263_000), ("起风了", "买辣椒也用券", 325_000), ("云烟成雨", "房东的猫", 240_000),
    ("漠河舞厅", "柳爽", 293_000), ("如愿", "王菲", 265_000), ("红豆", "王菲", 256_000),
    ("岁月神偷", "金玟岐", 244_000), ("慢慢喜欢你", "莫文蔚", 221_000), ("遇见", "孙燕姿", 210_000),
]

# 6 首边界样本：2 首网易 Top1 易被翻唱抢占、2 首酷我/QQ 侧更强、2 首 Live/同名易混淆。
SONGS_BOUNDARY_6 = [
    ("晴天 (原唱 周杰伦)", "周杰伦", 269_000, "netease_top1_cover_risk"),
    ("稻香", "周杰伦", 223_000, "netease_top1_cover_risk"),
    ("起风了", "买辣椒也用券", 325_000, "qq_kuwo_stronger"),
    ("光年之外", "G.E.M.邓紫棋", 235_000, "qq_kuwo_stronger"),
    ("晴天 (Live)", "周杰伦", 272_000, "live_version_confusion"),
    ("后来 (Live)", "刘若英", 305_000, "live_version_confusion"),
]

BACKENDS = ["gdstudio-wy", "vkeys-v3-tx", "xunhuisi-qq", "bileizhen-wy", "xinghai-wy", "xinghai-kg"]
BACKEND_PLATFORM = {
    "gdstudio-wy": "netease", "bileizhen-wy": "netease", "xinghai-wy": "netease",
    "vkeys-v3-tx": "qq", "xunhuisi-qq": "qq", "xinghai-kg": "kugou",
}


def make_opener(proxy: str | None):
    """显式空代理 opener：即使进程环境变量 HTTP_PROXY/HTTPS_PROXY 有值也不被劫持。"""
    handlers = []
    if proxy:
        handlers.append(urllib.request.ProxyHandler({"http": proxy, "https": proxy}))
    else:
        handlers.append(urllib.request.ProxyHandler({}))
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
    return {"host": parsed.hostname or "", "sha256_12": hashlib.sha256(url.encode()).hexdigest()[:12]}


def normalize_title(raw: str) -> str:
    low = raw.lower().strip()
    low = re.sub(r"[\s_\-—·:：（）()\[\]【】]", "", low)
    low = re.sub(r"\(原唱[^)]*\)|（原唱[^）]*）", "", low)
    return low


def artist_keys(raw: str) -> list[str]:
    parts = re.split(r"[/、,，;；&]", raw)
    return [p.strip().lower() for p in parts if p.strip()]


def is_cover_or_version(title: str, artist: str) -> bool:
    low = (title + " " + artist).lower()
    return any(m in low for m in (
        "live", "伴奏", "翻唱", "cover", "remix", "试听", "dj版", "原唱", "现场版", "演唱会", "纯音乐", " instrumental",
    ))


def duration_within(actual_ms: int | None, expected_ms: int | None) -> bool:
    if not actual_ms or not expected_ms:
        return True  # 期望时长缺失时不因时长否决
    return abs(actual_ms - expected_ms) <= max(3_000, int(expected_ms * 0.02))


def select_original_hit(songs: list[dict], query_title: str, expect_artist: str,
                        expected_ms: int, extractor) -> dict | None:
    """与包 A TrackIdentityAnchor.isBindable 同规则：标题规范化命中 + 歌手交集 + 非翻唱/版本冲突 + 时长阈值。"""
    want_title = normalize_title(re.sub(r"\(原唱[^)]*\)|（原唱[^）]*）", "", query_title))
    want_artists = set(artist_keys(expect_artist))
    for s in songs:
        t, a, dur, sid = extractor(s)
        if not sid or not t:
            continue
        title_key = normalize_title(t)
        if want_title not in title_key and title_key not in want_title:
            continue
        if is_cover_or_version(t, a):
            continue
        if not (want_artists & set(artist_keys(a))):
            continue
        if not duration_within(dur, expected_ms):
            continue
        return {"selected_id": str(sid), "title": t, "artist": a, "duration_ms": dur}
    return None


def search_platforms(opener, title: str, artist: str, expected_ms: int) -> dict:
    """每平台拉 Top10，严格按身份门禁挑原唱 ID；未命中记 platform_original_not_found。"""
    clean_title = re.sub(r"\(原唱[^)]*\)|（原唱[^）]*）", "", title).strip()
    kw = urllib.parse.quote(f"{clean_title} {artist}")
    result: dict = {
        "query_title": title, "expect_artist": artist, "expected_duration_ms": expected_ms,
        "ids": {}, "platform_selections": {}, "platform_original_not_found": [],
        "original_top1_platform_matched": False, "netease_top3": [],
    }

    # 网易云音乐
    try:
        st, _, body, _, _, _ = http_get(opener, f"https://music.163.com/api/search/get?s={kw}&type=1&offset=0&limit=10")
        songs = (json.loads(body.decode("utf-8", "ignore")).get("result") or {}).get("songs") or []
        top3 = [{"title": s.get("name", ""), "artist": "/".join(a.get("name", "") for a in (s.get("artists") or [])),
                 "duration_ms": s.get("duration")} for s in songs[:3]]
        result["netease_top3"] = top3
        pick = select_original_hit(
            songs, clean_title, artist, expected_ms,
            lambda s: (s.get("name", ""), "/".join(a.get("name", "") for a in (s.get("artists") or [])),
                       s.get("duration"), s.get("id")),
        )
        if pick:
            result["ids"]["netease"] = pick["selected_id"]
            result["platform_selections"]["netease"] = pick
        else:
            result["platform_original_not_found"].append("netease")
        first = songs[0] if songs else None
        if first:
            result["original_top1_platform_matched"] = bool(
                select_original_hit([first], clean_title, artist, expected_ms,
                                    lambda s: (s.get("name", ""), "/".join(a.get("name", "") for a in (s.get("artists") or [])),
                                               s.get("duration"), s.get("id")))
            )
    except Exception as e:
        result["platform_original_not_found"].append("netease")
        result["netease_search_error"] = type(e).__name__

    # QQ 音乐
    try:
        st, _, body, _, _, _ = http_get(opener, f"https://c.y.qq.com/soso/fcgi-bin/client_search_cp?w={kw}&p=1&n=10&format=json")
        raw = body.decode("utf-8", "ignore").strip()
        if raw.startswith("callback("):
            raw = raw[len("callback("):].rstrip(");")
        songs = (((json.loads(raw).get("data") or {}).get("song")) or {}).get("list") or []
        pick = select_original_hit(
            songs, clean_title, artist, expected_ms,
            lambda s: (s.get("songname", ""), "/".join(a.get("name", "") for a in (s.get("singer") or [])),
                       (s.get("interval") or 0) * 1000 or None, s.get("songmid")),
        )
        if pick:
            result["ids"]["qq"] = pick["selected_id"]
            result["platform_selections"]["qq"] = pick
        else:
            result["platform_original_not_found"].append("qq")
    except Exception as e:
        result["platform_original_not_found"].append("qq")
        result["qq_search_error"] = type(e).__name__

    # 酷狗音乐
    try:
        st, _, body, _, _, _ = http_get(opener, f"https://songsearch.kugou.com/song_search_v2?keyword={kw}&page=1&pagesize=10")
        songs = (json.loads(body.decode("utf-8", "ignore")).get("data") or {}).get("lists") or []
        pick = select_original_hit(
            songs, clean_title, artist, expected_ms,
            lambda s: (s.get("SongName", ""),
                       s.get("SingerName") or "/".join(x.get("name", "") for x in (s.get("Singers") or [])),
                       (s.get("Duration") or 0) * 1000 or None, s.get("FileHash")),
        )
        if pick:
            result["ids"]["kugou"] = pick["selected_id"]
            result["platform_selections"]["kugou"] = pick
        else:
            result["platform_original_not_found"].append("kugou")
    except Exception as e:
        result["platform_original_not_found"].append("kugou")
        result["kugou_search_error"] = type(e).__name__

    return result


def resolve_backend(opener, backend: str, ids: dict, quality: str):
    """严格只用该后端声明的平台 ID，绝不跨喂 ID。"""
    plat = {"wy": ids.get("netease"), "tx": ids.get("qq"), "kg": ids.get("kugou")}
    headers = {}
    extra = {}
    is_flac = quality == "flac"
    if backend == "gdstudio-wy":
        if not plat["wy"]:
            return {"backend": backend, "ok": False, "stage": "resolve", "reason": "无严格身份命中的网易 ID"}
        br = "flac" if is_flac else "320"
        u = f"https://music-api.gdstudio.xyz/api.php?types=url&source=netease&id={plat['wy']}&br={br}"
        st, _, body, _, _, _ = http_get(opener, u)
        root = json.loads(body.decode("utf-8", "ignore"))
        url = root.get("url")
        headers = {"Referer": "https://music.163.com/"}
        extra = {"br": root.get("br"), "requested_quality": quality}
    elif backend == "vkeys-v3-tx":
        if not plat["tx"]:
            return {"backend": backend, "ok": False, "stage": "resolve", "reason": "无严格身份命中的 QQ mid"}
        q = 10 if is_flac else 8
        u = f"https://api.vkeys.cn/music/tencent/song/link?mid={plat['tx']}&quality={q}"
        st, _, body, _, _, _ = http_get(opener, u)
        root = json.loads(body.decode("utf-8", "ignore"))
        if root.get("code") != 0:
            return {"backend": backend, "ok": False, "stage": "resolve", "reason": f"code={root.get('code')}"}
        data = root.get("data") or {}
        url = data.get("url")
        headers = {"Referer": "https://y.qq.com/"}
        extra = {"kbps": data.get("kbps"), "requested_quality": quality}
    elif backend == "xunhuisi-qq":
        if not plat["tx"]:
            return {"backend": backend, "ok": False, "stage": "resolve", "reason": "无严格身份命中的 QQ mid"}
        u = f"https://api.xunhuisi.store/API/QQMusic/Song.php?mid={plat['tx']}&type=json"
        st, _, body, _, _, _ = http_get(opener, u)
        root = json.loads(body.decode("utf-8", "ignore"))
        if root.get("code") != 200:
            return {"backend": backend, "ok": False, "stage": "resolve", "reason": f"code={root.get('code')}"}
        url = root.get("music_url")
        headers = {"Referer": "https://y.qq.com/"}
        extra = {"quality": root.get("quality"), "duration": root.get("duration"), "requested_quality": quality}
    elif backend == "bileizhen-wy":
        if not plat["wy"]:
            return {"backend": backend, "ok": False, "stage": "resolve", "reason": "无严格身份命中的网易 ID"}
        level = "lossless" if is_flac else "exhigh"
        u = f"https://api.bileizhen.top/api/netease?id={plat['wy']}&level={level}"
        status, _, _, url, _, _ = http_get(opener, u, timeout=8.0)
        if status >= 400 or url == u:
            return {"backend": backend, "ok": False, "stage": "resolve", "reason": f"HTTP {status}"}
        extra = {"redirected_to_cdn": url != u, "requested_quality": quality}
    elif backend in ("xinghai-wy", "xinghai-kg"):
        source = "netease" if backend == "xinghai-wy" else "kugou"
        key = "wy" if source == "netease" else "kg"
        if not plat[key]:
            return {"backend": backend, "ok": False, "stage": "resolve", "reason": f"无严格身份命中的 {source} ID"}
        br = "flac" if is_flac else "320"
        u = f"https://yy.kxwa.top/lx/api/?types=url&source={source}&id={plat[key]}&br={br}"
        st, _, body, _, _, _ = http_get(opener, u)
        root = json.loads(body.decode("utf-8", "ignore"))
        if root.get("code") != 200:
            return {"backend": backend, "ok": False, "stage": "resolve", "reason": f"code={root.get('code')}"}
        url = root.get("url")
        extra = {"format": root.get("format"), "br": root.get("br"), "requested_quality": quality}
    else:
        return {"backend": backend, "ok": False, "stage": "resolve", "reason": "未知后端"}

    if not url or not url.startswith("http"):
        return {"backend": backend, "ok": False, "stage": "resolve", "reason": "未返回有效 url", **extra}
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


def preflight(opener, resolved: dict, expected_ms: int) -> dict:
    """5.3 单后端预检：magic + Content-Range 总长对比期望时长，32kbps 试听拦截 + 假 FLAC 识别。"""
    out = {k: v for k, v in resolved.items() if k not in ("audio_url", "req_headers")}
    url = resolved["audio_url"]
    out["url_info"] = url_fingerprint(url)
    try:
        headers = dict(resolved.get("req_headers") or {})
        headers["Range"] = "bytes=0-4095"
        st, resp_headers, body, _, length, content_range = http_get(
            opener, url, headers, max_bytes=8192, timeout=7.0,
        )
        container = detect_container(body)
        total_bytes = None
        if content_range:
            m = re.search(r"/(\d+|\*)$", content_range.strip())
            if m and m.group(1).isdigit():
                total_bytes = int(m.group(1))
        effective = total_bytes if st == 206 and total_bytes is not None else length
        estimated_bps = None
        if effective and expected_ms:
            estimated_bps = effective * 8_000 / expected_ms
        trial_by_bitrate = estimated_bps is not None and expected_ms >= 60_000 and estimated_bps < 32_000
        fake_flac = bool(resolved.get("requested_quality") == "flac" and container and container != "flac")
        length_ok = (
            (st == 200 and (effective is None or effective >= 32768))
            or (st == 206 and ((total_bytes is None and (length is None or length >= 4096))
                               or (total_bytes is not None and total_bytes >= 32768)))
        )
        ok = (st in (200, 206) and container is not None and length_ok
              and not trial_by_bitrate and not fake_flac)
        out.update({
            "stream_verified": ok,
            "container": container,
            "http_status": st,
            "content_length": effective,
            "content_range": content_range,
            "estimated_bitrate_kbps": round(estimated_bps / 1000, 1) if estimated_bps else None,
            "length_unverified": effective is None,
            "fake_flac_rejected": fake_flac,
            "trial_by_bitrate_rejected": trial_by_bitrate,
            "reason": "ok" if ok else f"status={st},container={container},len={effective},bps={estimated_bps},fake_flac={fake_flac}",
        })
    except Exception as e:
        out.update({"stream_verified": False, "reason": f"preflight_err={type(e).__name__}"})
    return out


def full_track_ffmpeg_decode(opener, resolved: dict, expected_ms: int) -> dict:
    """5.3 全曲下载 + ffmpeg 全曲解码（非首 64KB）：ffmpeg exit=0、时长差 <=3s 或 <=2%、非 30s 试听。"""
    out = {"full_track_ffmpeg": False, "decode_duration_s": None, "duration_diff_s": None, "exit_code": None}
    ffmpeg, ffprobe = shutil.which("ffmpeg"), shutil.which("ffprobe")
    if not ffmpeg or not ffprobe:
        out["reason"] = "本机无 ffmpeg/ffprobe"
        return out
    try:
        headers = dict(resolved.get("req_headers") or {})
        st, _, body, _, _, _ = http_get(opener, resolved["audio_url"], headers,
                                        max_bytes=64 * 1024 * 1024, timeout=90.0)
        if st not in (200, 206) or len(body) < 32768:
            out["reason"] = f"全曲下载失败 status={st} bytes={len(body)}"
            return out
        fd, tmp_path = tempfile.mkstemp(suffix=".bin")
        try:
            with os.fdopen(fd, "wb") as f:
                f.write(body)
            probe = subprocess.run(
                [ffprobe, "-v", "error", "-show_entries", "format=duration", "-of", "default=nw=1:nk=1", tmp_path],
                capture_output=True, text=True, timeout=30,
            )
            dur = float(probe.stdout.strip()) if probe.stdout.strip().replace(".", "", 1).isdigit() else None
            dec = subprocess.run([ffmpeg, "-hide_banner", "-loglevel", "error", "-i", tmp_path,
                                  "-f", "null", "-"], capture_output=True, timeout=120)
            out["exit_code"] = dec.returncode
            out["decode_duration_s"] = dur
            out["downloaded_bytes"] = len(body)
            if dur is not None:
                diff = abs(dur - expected_ms / 1000.0)
                out["duration_diff_s"] = round(diff, 2)
                within = diff <= 3.0 or diff / (expected_ms / 1000.0) <= 0.02
                out["full_track_ffmpeg"] = dec.returncode == 0 and within and dur >= 45.0
                out["trial_rejected"] = dur < 45.0
                out["duration_within_tolerance"] = within
        finally:
            os.unlink(tmp_path)
    except Exception as e:
        out["reason"] = type(e).__name__
    return out


def detect_exit(opener, proxy: str | None) -> dict:
    """脱敏记录出口 IP 归属：只保留前 2 段，不落完整 IP。"""
    raw = None
    for probe in ("https://myip.ipip.net", "https://api.ipify.org", "https://ifconfig.me/ip"):
        try:
            st, _, body, _, _, _ = http_get(opener, probe, timeout=6.0)
            if st == 200:
                raw = body.decode("utf-8", "ignore").strip()
                break
        except Exception:
            continue
    ip_match = re.search(r"(\d+\.\d+)\.\d+\.\d+", raw or "")
    return {
        "exit_ip_prefix2": (ip_match.group(1) + ".x.x") if ip_match else "unknown",
        "proxy": proxy or "",
        "bypass_env_proxy": proxy is None,
        "note": ("经本机代理出网（非大陆家庭宽带直连、非实体手机网络）" if proxy
                 else "显式空代理直连出网（未被 HTTP_PROXY/HTTPS_PROXY 劫持；未验证是否为大陆运营商网络）"),
    }


def staged_race_latency_ms(opener, id_based_backends: list[tuple], expected_ms: int,
                           total_budget_ms: int = 8_000, stagger_ms: int = 2_000) -> dict:
    """5.3 生产等价端到端首条通过预检流耗时：阶梯并发 + 首个通过预检即胜出。

    与生产 runStagedRace 同语义：每批 launch 的在途 leader 不因阶梯推进而取消，
    非末批等待 min(stagger, 剩余预算) 内有任一结果就绪即推进，末批等待至预算耗尽；
    首个 stream_verified 出现即记录 winner 耗时（不取消兄弟线程，仅停止等待）。
    """
    t0 = time.monotonic()

    def budget_left_ms() -> int:
        return total_budget_ms - int((time.monotonic() - t0) * 1000)

    def run_one(backend, ids):
        s = time.monotonic()
        try:
            r = resolve_backend(opener, backend, ids, "320k")
            if r.get("ok"):
                r = preflight(opener, r, expected_ms)
        except Exception as e:
            r = {"backend": backend, "ok": False, "stage": "exception", "reason": type(e).__name__}
        r["elapsed_ms"] = int((time.monotonic() - s) * 1000)
        return r

    results = []
    winner = None
    pending: dict = {}
    pool = concurrent.futures.ThreadPoolExecutor(max_workers=max(1, len(id_based_backends)))

    def harvest(timeout_s: float):
        nonlocal winner
        if not pending or timeout_s <= 0:
            return
        done, _ = concurrent.futures.wait(list(pending.values()), timeout=timeout_s)
        for b, f in list(pending.items()):
            if f in done:
                r = f.result()
                results.append({"backend": b, "stream_verified": bool(r.get("stream_verified")),
                                "elapsed_ms": r.get("elapsed_ms"), "reason": r.get("reason", "")})
                del pending[b]
                if r.get("stream_verified") and winner is None:
                    winner = int((time.monotonic() - t0) * 1000)

    try:
        for wave_start in range(0, len(id_based_backends), 3):
            if winner is not None or budget_left_ms() <= 0:
                break
            for b, ids in id_based_backends[wave_start:wave_start + 3]:
                pending[b] = pool.submit(run_one, b, ids)
            harvest(min(stagger_ms, budget_left_ms()) / 1000.0)
        if winner is None and pending:
            harvest(budget_left_ms() / 1000.0)
        for b in list(pending.keys()):
            results.append({"backend": b, "stream_verified": False, "elapsed_ms": None,
                            "reason": "cancelled_by_budget"})
            del pending[b]
    finally:
        pool.shutdown(wait=False, cancel_futures=True)
    total_ms = int((time.monotonic() - t0) * 1000)
    return {"first_verified_ms": winner, "total_wave_ms": min(total_ms, total_budget_ms + 500),
            "within_8s": winner is not None and winner <= 8_000, "attempts": results}


def verify_song(idx: int, proxy: str | None, song: tuple, quality: str, full_decode: bool) -> dict:
    title, artist, expected_ms = song[0], song[1], song[2]
    group = song[3] if len(song) > 3 else "main30"
    opener = make_opener(proxy)
    search = search_platforms(opener, title, artist, expected_ms)
    ids = search["ids"]
    id_based = [(b, {"netease": ids.get("netease"), "qq": ids.get("qq"), "kugou": ids.get("kugou")})
                for b in BACKENDS if BACKEND_PLATFORM[b] in ids]
    single_backend = []
    resolved_raw_by_backend = {}
    for backend in BACKENDS:
        s = time.monotonic()
        try:
            r = resolve_backend(opener, backend, ids, quality)
            if r.get("ok"):
                resolved_raw_by_backend[backend] = r
                r = preflight(opener, r, expected_ms)
            r["resolve_latency_ms"] = int((time.monotonic() - s) * 1000)
            single_backend.append(r)
        except Exception as e:
            single_backend.append({
                "backend": backend, "ok": False, "stage": "exception", "reason": type(e).__name__,
                "resolve_latency_ms": int((time.monotonic() - s) * 1000),
            })
    verified = [r["backend"] for r in single_backend if r.get("stream_verified")]
    race = staged_race_latency_ms(opener, id_based, expected_ms)
    full_decodes = []
    if full_decode:
        for r in single_backend:
            if r.get("stream_verified") and len(full_decodes) < 2:
                raw = resolved_raw_by_backend.get(r["backend"], r)
                d = full_track_ffmpeg_decode(opener, raw, expected_ms)
                d["backend"] = r["backend"]
                full_decodes.append(d)
    return {
        "index": idx, "group": group, "title": title, "expect_artist": artist,
        "expected_duration_ms": expected_ms,
        "selected_platform_ids": ids,
        "platform_selections": search["platform_selections"],
        "platform_original_not_found": search["platform_original_not_found"],
        "netease_top3": search["netease_top3"],
        "original_top1_platform_matched": search["original_top1_platform_matched"],
        "stream_verified_backends": verified,
        "playable_stream_verified": len(verified) > 0,
        "multi_upstream_available": len(verified) >= 2,
        "first_verified_ms": race["first_verified_ms"],
        "within_8s": race["within_8s"],
        "single_backend_details": single_backend,
        "staged_race": race,
        "full_track_ffmpegs": full_decodes,
    }


def percentile(values: list[int], p: float) -> int | None:
    if not values:
        return None
    s = sorted(values)
    return s[min(len(s) - 1, int(len(s) * p))]


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--proxy", default="", help="空字符串=显式直连；http://127.0.0.1:7897=代理对照组")
    parser.add_argument("--quality", default="320k", choices=["320k", "flac"])
    parser.add_argument("--out", default="docs/evidence/k6-25")
    parser.add_argument("--full-decode", action="store_true", help="对已验证流做全曲下载 + ffmpeg 解码（默认开启）")
    parser.add_argument("--workers", type=int, default=4)
    args = parser.parse_args()
    proxy = args.proxy or None
    os.makedirs(args.out, exist_ok=True)
    exit_info = detect_exit(make_opener(proxy), proxy)

    started = time.time()
    songs = list(SONGS_30) + list(SONGS_BOUNDARY_6)
    with concurrent.futures.ThreadPoolExecutor(max_workers=args.workers) as pool:
        futures = [pool.submit(verify_song, i + 1, proxy, s, args.quality, True) for i, s in enumerate(songs)]
        items = [f.result() for f in futures]
    items.sort(key=lambda x: x["index"])
    main30, boundary6 = items[:30], items[30:]
    elapsed = round(time.time() - started, 1)

    def summarize(group_items):
        lat = [x["first_verified_ms"] for x in group_items if x["first_verified_ms"] is not None]
        return {
            "count": len(group_items),
            "top1_original_matched": sum(1 for x in group_items if x["original_top1_platform_matched"]),
            "strict_identity_selected_songs": sum(1 for x in group_items if x["selected_platform_ids"]),
            "stream_verified_songs": sum(1 for x in group_items if x["playable_stream_verified"]),
            "multi_upstream_songs": sum(1 for x in group_items if x["multi_upstream_available"]),
            "first_verified_p50_ms": percentile(lat, 0.50),
            "first_verified_p95_ms": percentile(lat, 0.95),
            "first_verified_max_ms": max(lat) if lat else None,
            "within_8s_count": sum(1 for x in group_items if x["within_8s"]),
            "full_track_ffmpeg_samples": sum(len(x["full_track_ffmpegs"]) for x in group_items),
            "full_track_ffmpeg_ok": sum(1 for x in group_items for d in x["full_track_ffmpegs"] if d.get("full_track_ffmpeg")),
            "max_duration_diff_s": max((d["duration_diff_s"] for x in group_items for d in x["full_track_ffmpegs"]
                                        if d.get("duration_diff_s") is not None), default=None),
            "fake_flac_rejected": sum(1 for x in group_items for d in x["single_backend_details"] if d.get("fake_flac_rejected")),
            "trial_by_bitrate_rejected": sum(1 for x in group_items for d in x["single_backend_details"] if d.get("trial_by_bitrate_rejected")),
        }

    suffix = "direct" if proxy is None else "proxy"
    tag = f"{suffix}-30x-{args.quality}"
    doc = {
        "stage": "K6.25-5", "tag": tag, "quality": args.quality,
        "timestamp_local": time.strftime("%Y-%m-%d %H:%M:%S %z"),
        "network_environment": exit_info,
        "identity_gate": "Top10 标题规范化 + 歌手交集 + 非 COVER/Live/原唱注记 + 时长差 <= max(3s,2%)，禁止裸取 songs[0]",
        "evidence_levels": {
            "stream_verified": "预检 magic + 非试听长度 + Content-Range 总长对比期望时长（32kbps 阈值）",
            "full_track_ffmpeg": "全曲下载 + ffmpeg exit=0 且解码时长与期望差 <= 3s 或 <= 2%，非 30s 试听",
            "explicitly_not_proven": ["PLAYER_PLAYBACK_VERIFIED", "DEVICE_OUTPUT_VERIFIED", "LOSSLESS_VERIFIED"],
        },
        "summary_main30": summarize(main30),
        "summary_boundary6": summarize(boundary6),
        "elapsed_seconds": elapsed,
        "songs": items,
    }
    json_path = os.path.join(args.out, f"{tag}.json")
    with open(json_path, "w", encoding="utf-8") as f:
        json.dump(doc, f, ensure_ascii=False, indent=2)
    print(json.dumps({"tag": tag, "main30": doc["summary_main30"], "boundary6": doc["summary_boundary6"],
                      "network": exit_info, "elapsed": elapsed}, ensure_ascii=False, indent=2))
    print("json:", json_path)


if __name__ == "__main__":
    main()
