#!/usr/bin/env python3
"""汇总 K6.12 100 首中文歌曲六来源查询结果。

本脚本只统计搜索与元数据命中，不把命中计为播放成功。
"""

import json
import pathlib
import re

ROOT = pathlib.Path(__file__).resolve().parents[1]
RESULTS = ROOT / "query-results"
CATALOG = json.loads((ROOT / "chinese-catalog-100.json").read_text(encoding="utf-8"))
SOURCES = ["bilibili", "internet_archive", "audius", "ccmixter", "commons", "fma"]


def norm(text):
    """归一化中英文查询文本，仅用于元数据包含判断。"""
    text = str(text or "").lower()
    text = re.sub(r"[\s\u3000]+", "", text)
    text = re.sub(r"[，。！？、；：,.!?;:'\"“”‘’（）()【】\[\]｜|/\\-—_]+", "", text)
    return text


def parse_raw(source, raw, song):
    """解析单个来源原始响应，返回命中数与 top5 元数据条目。"""
    if source == "fma":
        return raw.decode("utf-8", "replace").count("data-track-info='"), []
    data = json.loads(raw.decode("utf-8"))
    if source == "bilibili":
        items = ((data.get("data") or {}).get("result") or [])
        return len(items), [
            {
                "id": x.get("bvid"),
                "title": x.get("title"),
                "text": " ".join([str(x.get("title") or ""), str(x.get("author") or ""), str(x.get("description") or "")]),
            }
            for x in items[:5]
        ]
    if source == "internet_archive":
        items = (data.get("response") or {}).get("docs") or []
        return len(items), [
            {
                "id": x.get("identifier"),
                "title": x.get("title"),
                "text": " ".join([str(x.get("title") or ""), str(x.get("creator") or "")]),
            }
            for x in items[:5]
        ]
    if source == "audius":
        items = data.get("data") or []
        return len(items), [
            {
                "id": x.get("id"),
                "title": x.get("title"),
                "text": " ".join([str(x.get("title") or ""), str((x.get("user") or {}).get("name") or "")]),
            }
            for x in items[:5]
        ]
    if source == "ccmixter":
        items = data if isinstance(data, list) else []
        return len(items), [
            {
                "id": str(x.get("upload_id")),
                "title": x.get("upload_name"),
                "text": " ".join([str(x.get("upload_name") or ""), str(x.get("user_name") or "")]),
            }
            for x in items[:5]
        ]
    if source == "commons":
        items = ((data.get("query") or {}).get("search") or [])
        return len(items), [
            {"id": x.get("title"), "title": x.get("title"), "text": str(x.get("title") or "")}
            for x in items[:5]
        ]
    return 0, []


def main():
    detail = []
    for song in CATALOG:
        for source in SOURCES:
            path = RESULTS / f"{source}-{song['id']}.raw"
            record = {"songId": song["id"], "query": song["query"], "source": source}
            if not path.exists():
                record.update({"status": "missing", "hits": None, "metadataAccurate": False})
                detail.append(record)
                continue
            raw = path.read_bytes()
            try:
                hits, items = parse_raw(source, raw, song)
                record["status"] = "ok"
                record["hits"] = hits
                accurate = 0
                for item in items:
                    text = norm(item["text"])
                    if norm(song["artist"]) in text and norm(song["title"]) in text:
                        accurate += 1
                record["top5MetadataAccurate"] = accurate
                record["metadataAccurate"] = accurate > 0
                record["top5Ids"] = [x["id"] for x in items]
            except Exception as exc:
                record.update({"status": "parse_error", "error": repr(exc), "hits": None, "metadataAccurate": False})
            detail.append(record)

    summary = {}
    for source in SOURCES:
        rows = [x for x in detail if x["source"] == source]
        ok = [x for x in rows if x["status"] == "ok"]
        hits = [x["hits"] for x in ok if isinstance(x.get("hits"), int)]
        hit_queries = sum(1 for h in hits if h > 0)
        ids = [i for x in ok for i in (x.get("top5Ids") or [])]
        summary[source] = {
            "queries": len(rows),
            "parseOk": len(ok),
            "searchHitRate": round(hit_queries / len(hits), 4) if hits else None,
            "averageHits": round(sum(hits) / len(hits), 3) if hits else None,
            "top5MetadataAccurateQueries": sum(1 for x in ok if x.get("metadataAccurate")),
            "top5MetadataAccuracy": round(sum(1 for x in ok if x.get("metadataAccurate")) / len(ok), 4) if ok else None,
            "top5DuplicateRate": round((len(ids) - len(set(ids))) / len(ids), 4) if ids else None,
            "authorizedPlayableRate": 0,
            "fullTrackPlayableRate": 0,
            "playbackFailureRate": "not_applicable_no_authorized_playback_attempts",
        }

    output = {
        "network": "本机代理 http://127.0.0.1:7897；非中国大陆直连",
        "catalogSize": len(CATALOG),
        "sources": summary,
        "detail": detail,
    }
    (ROOT / "catalog-query-summary.json").write_text(
        json.dumps(output, ensure_ascii=False, indent=2), encoding="utf-8"
    )
    print(json.dumps(summary, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
