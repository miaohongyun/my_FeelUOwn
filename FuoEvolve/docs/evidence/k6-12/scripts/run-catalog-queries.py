#!/usr/bin/env python3
"""K6.12 中文曲库真实查询脚本。

仅用于调查取证；不修改生产代码、不写默认配置、不使用 Cookie/Token/会员凭据。
网络环境固定为本机代理 http://127.0.0.1:7897，不冒充中国大陆直连。
"""

import json
import os
import pathlib
import time
import urllib.error
import urllib.parse
import urllib.request

ROOT = pathlib.Path(__file__).resolve().parents[1]
CATALOG = ROOT / "chinese-catalog-100.json"
RESULTS = ROOT / "query-results"
PROXY = "http://127.0.0.1:7897"
OPENER = urllib.request.build_opener(
    urllib.request.ProxyHandler({"http": PROXY, "https": PROXY})
)
HEADERS = {
    "User-Agent": "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/131.0.0.0 Safari/537.36",
    "Accept": "application/json, text/plain, */*",
}


def build_urls(query):
    """为单个歌曲查询构造各来源的公开查询 URL。"""
    q = urllib.parse.quote(query)
    ia_q = urllib.parse.quote(f'title:("{query}") AND mediatype:audio')
    return {
        "bilibili": (
            "https://api.bilibili.com/x/web-interface/search/type?"
            f"search_type=video&keyword={q}&page=1&order=click"
        ),
        "internet_archive": (
            "https://archive.org/advancedsearch.php?"
            f"q={ia_q}&fl[]=identifier&fl[]=title&fl[]=creator&fl[]=licenseurl"
            "&rows=10&page=1&output=json"
        ),
        "audius": (
            "https://api.audius.co/v1/tracks/search?"
            + urllib.parse.urlencode({"query": query, "app_name": "FuoEvolveResearch"})
        ),
        "ccmixter": (
            "https://ccmixter.org/api/query?"
            + urllib.parse.urlencode({"f": "js", "q": query, "limit": 10})
        ),
        "commons": (
            "https://commons.wikimedia.org/w/api.php?"
            + urllib.parse.urlencode(
                {
                    "action": "query",
                    "format": "json",
                    "list": "search",
                    "srsearch": query,
                    "srnamespace": 6,
                    "srlimit": 10,
                }
            )
        ),
        "fma": f"https://freemusicarchive.org/search?quicksearch={q}",
    }


def fetch(name, song_id, url):
    """请求单个来源并保存原始响应，返回结构化状态记录。"""
    headers = dict(HEADERS)
    if name == "bilibili":
        headers["Referer"] = "https://www.bilibili.com/"
    if name == "ccmixter":
        headers["Referer"] = "https://ccmixter.org/"
    started = time.monotonic()
    record = {"source": name, "songId": song_id, "url": url}
    try:
        request = urllib.request.Request(url, headers=headers)
        with OPENER.open(request, timeout=25) as response:
            raw = response.read()
            record["status"] = response.status
        path = RESULTS / f"{name}-{song_id}.raw"
        path.write_bytes(raw)
        record["rawFile"] = path.name
        record["bytes"] = len(raw)
        record["hits"] = extract_hits(name, raw)
    except urllib.error.HTTPError as exc:
        record["status"] = exc.code
        record["error"] = repr(exc)
        try:
            body = exc.read()[:500]
            (RESULTS / f"{name}-{song_id}.error").write_bytes(body)
        except Exception:
            pass
    except Exception as exc:
        record["error"] = repr(exc)
    record["latencyMs"] = int((time.monotonic() - started) * 1000)
    return record


def extract_hits(name, raw):
    """按来源解析命中数量；解析失败返回 None，不猜测。"""
    try:
        if name == "fma":
            return raw.decode("utf-8", "replace").count("data-track-info='")
        data = json.loads(raw.decode("utf-8"))
        if name == "bilibili":
            return len(((data.get("data") or {}).get("result") or []))
        if name == "internet_archive":
            return (data.get("response") or {}).get("numFound")
        if name == "audius":
            return len(data.get("data") or [])
        if name == "ccmixter":
            return len(data) if isinstance(data, list) else 0
        if name == "commons":
            return len(((data.get("query") or {}).get("search") or []))
    except Exception:
        return None
    return None


def main():
    songs = json.loads(CATALOG.read_text(encoding="utf-8"))
    start = int(os.environ.get("K6_START", "1"))
    end = int(os.environ.get("K6_END", str(len(songs))))
    songs = songs[start - 1 : end]
    all_records = []
    for song in songs:
        for source, url in build_urls(song["query"]).items():
            record = fetch(source, song["id"], url)
            record["query"] = song["query"]
            all_records.append(record)
        print(song["id"], song["query"], "done", flush=True)
    suffix = f"-{start:03d}-{end:03d}" if (start != 1 or end != len(songs)) else ""
    (ROOT / f"catalog-query-results{suffix}.json").write_text(
        json.dumps(all_records, ensure_ascii=False, indent=2), encoding="utf-8"
    )
    print("records", len(all_records))


if __name__ == "__main__":
    main()
