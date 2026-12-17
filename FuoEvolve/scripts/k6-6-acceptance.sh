#!/usr/bin/env bash
# K6.6 真实网络与设备验收脚本（不伪造任何结果）
#
# 用法：
#   bash scripts/k6-6-acceptance.sh desktop
#       在当前主机使用 --noproxy '*' 直连验证 7 个公开来源：
#       Audius、Free Music Archive、ccMixter、open.audio、Scott Buckley、OpenGameArt、iTunes 试听。
#       每个来源验证：搜索 → 详情重取 → Range 206 音频响应 → ffmpeg 解码 2 秒（可选）。
#       报告写入 build/k6-6-acceptance/<时间戳>-desktop.txt。
#       注意：当前主机直连成功 ≠ 中国大陆家庭宽带/移动网络成功。
#
#   bash scripts/k6-6-acceptance.sh android [adb-serial]
#   bash scripts/k6-6-acceptance.sh emulator [adb-serial]
#       记录已连接 Android 设备/模拟器信息、网络状态并尝试启动应用；
#       真机/模拟器播放与网络切换恢复仍需按脚本末尾清单人工确认。
#
# 退出码：0=脚本内自动检查全部通过；1=存在自动检查失败或缺少 adb/设备；
#         2=自动检查通过但仍有必须人工确认的设备播放步骤。

set -u

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
STAMP="$(date +%Y%m%d-%H%M%S)"
OUT_DIR="$ROOT/build/k6-6-acceptance"
mkdir -p "$OUT_DIR"

MODE="${1:-desktop}"
SERIAL="${2:-}"
REPORT="$OUT_DIR/${STAMP}-${MODE}.txt"
TMP="$OUT_DIR/${STAMP}-${MODE}.tmp"
mkdir -p "$TMP"

PASS=0
FAIL=0
SKIP=0
PENDING=0

report() {
  printf '%s\n' "$*" | tee -a "$REPORT"
}

# 统一清理 Windows Python 输出的 CRLF，避免把 \r 拼进 URL 导致 curl 直接失败。
py() {
  python "$@" 2>/dev/null | tr -d '\r' || true
}

mark() {
  case "$1" in
    PASS) PASS=$((PASS + 1)) ;;
    FAIL) FAIL=$((FAIL + 1)) ;;
    SKIP) SKIP=$((SKIP + 1)) ;;
    PENDING) PENDING=$((PENDING + 1)) ;;
  esac
  report "[$1] $2"
}

http_get() {
  # $1=URL  $2=输出文件  $3...=额外 curl 参数；强制 --noproxy '*' 直连取证
  local url="$1"
  local out="$2"
  shift 2
  curl -sS -L --noproxy '*' --max-time 30 -o "$out" \
    -w '%{http_code}|%{content_type}|%{size_download}|%{remote_ip}|%{time_namelookup}|%{time_total}' \
    "$@" "$url" 2>"$out.err" || true
}

check_fetch() {
  # $1=标签  $2=阶段名  $3=URL  $4=输出文件  $5=校验方式(json|html_marker|html_text)  $6=marker
  local label="$1"
  local stage="$2"
  local url="$3"
  local out="$4"
  local kind="$5"
  local marker="${6:-}"
  local meta code ctype size remote dns total ok=0
  meta="$(http_get "$url" "$out")"
  IFS='|' read -r code ctype size remote dns total <<<"$meta"
  if [ "$code" = "200" ] && [ -s "$out" ]; then
    case "$kind" in
      json)
        python -c "import json,sys; json.load(open(sys.argv[1], encoding='utf-8'))" "$out" >/dev/null 2>&1 && ok=1
        ;;
      html_marker)
        grep -q -- "$marker" "$out" 2>/dev/null && ok=1
        ;;
      html_text)
        grep -qi -- "$marker" "$out" 2>/dev/null && ok=1
        ;;
    esac
  fi
  if [ "$ok" -eq 1 ]; then
    mark PASS "$label $stage: HTTP=$code type=$ctype bytes=$size remote=$remote dns=${dns}s total=${total}s"
    return 0
  fi
  mark FAIL "$label $stage: HTTP=$code type=$ctype bytes=$size remote=$remote total=${total}s"
  return 1
}

check_range() {
  # $1=标签  $2=URL  $3...=额外 curl 参数
  local label="$1"
  local url="$2"
  shift 2
  local out="$TMP/range-${label}.bin"
  local meta code ctype size remote dns total bytes
  meta="$(http_get "$url" "$out" -r 0-15 "$@")"
  IFS='|' read -r code ctype size remote dns total <<<"$meta"
  bytes=0
  if [ -f "$out" ]; then
    bytes="$(wc -c <"$out" | tr -d ' ')"
  fi
  if [ "$code" = "206" ] && printf '%s' "$ctype" | grep -qi '^audio/' && [ "$bytes" -eq 16 ]; then
    mark PASS "$label 音频 Range: HTTP=$code type=$ctype bytes=$bytes remote=$remote"
    return 0
  fi
  mark FAIL "$label 音频 Range: HTTP=$code type=$ctype bytes=$bytes remote=$remote"
  return 1
}

check_decode() {
  # $1=标签  $2=URL  $3=可选 Referer
  local label="$1"
  local url="$2"
  local referer="${3:-}"
  if ! command -v ffmpeg >/dev/null 2>&1; then
    mark SKIP "$label ffmpeg 解码: ffmpeg 不可用"
    return 0
  fi
  local log="$TMP/ffmpeg-${label}.log"
  local ok=0
  # 清除代理环境变量，避免 ffmpeg 走本机代理而报告写成直连。
  if [ -n "$referer" ]; then
    env -u http_proxy -u https_proxy -u HTTP_PROXY -u HTTPS_PROXY -u all_proxy -u ALL_PROXY \
      ffmpeg -hide_banner -v error -t 2 \
      -headers $'Referer: '"$referer"$'\r\n' \
      -i "$url" -f null - >"$log" 2>&1 && ok=1
  else
    env -u http_proxy -u https_proxy -u HTTP_PROXY -u HTTPS_PROXY -u all_proxy -u ALL_PROXY \
      ffmpeg -hide_banner -v error -t 2 -i "$url" -f null - >"$log" 2>&1 && ok=1
  fi
  if [ "$ok" -eq 1 ]; then
    mark PASS "$label ffmpeg 解码 2s 成功（仅本机解码，不等于 App/真机播放）"
  else
    mark FAIL "$label ffmpeg 解码失败：$(head -n 3 "$log" | tr '\n' ' ')"
  fi
}

py_fma_first_page() {
  py - "$1" <<'PY' 2>/dev/null || true
import html
import json
import re
import sys

raw = open(sys.argv[1], encoding="utf-8", errors="replace").read()
for match in re.finditer(r"data-track-info='([^']+)'", raw):
    try:
        obj = json.loads(html.unescape(match.group(1)))
    except Exception:
        continue
    page = str(obj.get("url", ""))
    audio = str(obj.get("playbackUrl", "")) or str(obj.get("fileUrl", ""))
    if page.startswith("https://freemusicarchive.org/") and audio.startswith("https://"):
        print(page)
        break
PY
}

py_fma_audio() {
  py - "$1" <<'PY' 2>/dev/null || true
import html
import json
import re
import sys

raw = open(sys.argv[1], encoding="utf-8", errors="replace").read()
for match in re.finditer(r"data-track-info='([^']+)'", raw):
    try:
        obj = json.loads(html.unescape(match.group(1)))
    except Exception:
        continue
    audio = str(obj.get("playbackUrl", "")) or str(obj.get("fileUrl", ""))
    if audio.startswith("https://freemusicarchive.org/track/") or audio.startswith("https://files.freemusicarchive.org/"):
        print(audio)
        break
PY
}

py_fma_license() {
  py - "$1" <<'PY' 2>/dev/null || true
import re
import sys

raw = open(sys.argv[1], encoding="utf-8", errors="replace").read()
match = re.search(r'href=["\'](https?://creativecommons\.org/[^"\']+)["\']', raw, re.I)
print(match.group(1) if match else "")
PY
}

py_scott_first_id() {
  py - "$1" <<'PY' 2>/dev/null || true
import json
import re
import sys

data = json.load(open(sys.argv[1], encoding="utf-8"))
for item in data if isinstance(data, list) else []:
    link = str(item.get("link", ""))
    content = str((item.get("content") or {}).get("rendered", ""))
    if not link.startswith("https://www.scottbuckley.com.au/"):
        continue
    if re.search(r"https://www\.scottbuckley\.com\.au/[^\s\"'<>]+\.mp3", content, re.I):
        print(item.get("id", ""))
        break
PY
}

py_scott_audio() {
  py - "$1" <<'PY' 2>/dev/null || true
import json
import re
import sys

data = json.load(open(sys.argv[1], encoding="utf-8"))
item = data[0] if isinstance(data, list) else data
content = str((item.get("content") or {}).get("rendered", ""))
match = re.search(r"https://www\.scottbuckley\.com\.au/[^\s\"'<>]+\.mp3", content, re.I)
print(match.group(0) if match else "")
PY
}

py_scott_license() {
  py - "$1" <<'PY' 2>/dev/null || true
import json
import re
import sys

data = json.load(open(sys.argv[1], encoding="utf-8"))
item = data[0] if isinstance(data, list) else data
content = str((item.get("content") or {}).get("rendered", ""))
match = re.search(r"https?://creativecommons\.org/licenses/[a-z-]+/\d\.\d", content, re.I)
print(match.group(0) if match else "")
PY
}

py_oga_slugs() {
  py - "$1" <<'PY' 2>/dev/null || true
import re
import sys

raw = open(sys.argv[1], encoding="utf-8", errors="replace").read()
seen = []
for match in re.finditer(r'<a href="/content/([^"]+)"[^>]*>([^<]{2,160})</a>', raw):
    slug = match.group(1).strip()
    if slug == "faq" or not re.fullmatch(r"[A-Za-z0-9_-]{1,120}", slug) or slug in seen:
        continue
    seen.append(slug)
print("\n".join(seen[:8]))
PY
}

py_oga_audio() {
  py - "$1" <<'PY' 2>/dev/null || true
import re
import sys

raw = open(sys.argv[1], encoding="utf-8", errors="replace").read()
urls = re.findall(r'https?://opengameart\.org/sites/default/files/[^"\'\s<>]+\.(?:mp3|ogg)(?:\?[^"\'\s<>]*)?', raw, re.I)
urls = [u for u in urls if "/styles/" not in u and "audio_preview" not in u]
mp3 = [u for u in urls if u.lower().endswith(".mp3")]
print((mp3 or urls or [""])[0])
PY
}

py_oga_license() {
  py - "$1" <<'PY' 2>/dev/null || true
import re
import sys

raw = open(sys.argv[1], encoding="utf-8", errors="replace").read()
idx = raw.find("field-name-field-art-licenses")
block = raw[idx:idx + 2000] if idx >= 0 else raw
match = re.search(r"href=['\"]([^'\"]*creativecommons\.org[^'\"]*)['\"]", block, re.I)
print(match.group(1) if match else "")
PY
}

run_desktop_checks() {
  local safe_host
  safe_host="$(hostname 2>/dev/null | tr -cd 'A-Za-z0-9._-' || true)"
  [ -n "$safe_host" ] || safe_host="unknown"
  report "K6.6 桌面直连验收 时间=$STAMP 主机=$safe_host"
  report "说明：本脚本全部使用 curl --noproxy '*' 直连并记录真实 remote_ip；"
  report "      当前主机直连成功 ≠ 中国大陆家庭宽带或移动网络成功，也不等于 Android 播放器验收。"
  report "本机代理环境变量：HTTP_PROXY=${HTTP_PROXY:-<unset>} HTTPS_PROXY=${HTTPS_PROXY:-<unset>}"

  # 1) Audius（长青替代）
  report ""
  report "== 1/7 Audius（changqing-independent）=="
  if check_fetch "audius" "搜索" "https://api.audius.co/v1/tracks/search?query=open%20wide&app_name=feeluown&limit=5" "$TMP/audius-search.json" json; then
    audius_id="$(py - "$TMP/audius-search.json" <<'PY' 2>/dev/null || true
import json, sys
d = json.load(open(sys.argv[1], encoding="utf-8"))
print(next((str(t.get("id")) for t in d.get("data", []) if t.get("is_streamable") and t.get("is_available")), ""))
PY
)"
    if [ -n "$audius_id" ]; then
      report "audius track id=$audius_id"
      if check_fetch "audius" "详情重取" "https://api.audius.co/v1/tracks/${audius_id}?app_name=feeluown" "$TMP/audius-detail.json" json; then
        audius_stream="https://api.audius.co/v1/tracks/${audius_id}/stream?app_name=feeluown"
        check_range "audius" "$audius_stream" || true
        check_decode "audius" "$audius_stream"
      fi
    else
      mark FAIL "audius 搜索无可用可播放曲目"
    fi
  fi

  # 2) Free Music Archive（长青第二来源）
  report ""
  report "== 2/7 Free Music Archive（changqing-fma）=="
  if check_fetch "fma" "搜索" "https://freemusicarchive.org/search?quicksearch=piano" "$TMP/fma-search.html" html_marker "data-track-info="; then
    fma_page="$(py_fma_first_page "$TMP/fma-search.html")"
    if [ -n "$fma_page" ]; then
      report "fma track page host=$(printf '%s' "$fma_page" | sed -E 's#^https?://([^/]+).*#\1#')"
      if check_fetch "fma" "详情重取" "$fma_page" "$TMP/fma-detail.html" html_marker "data-track-info="; then
        fma_audio="$(py_fma_audio "$TMP/fma-detail.html")"
        fma_license="$(py_fma_license "$TMP/fma-detail.html")"
        report "fma license=$fma_license"
        if [ -n "$fma_audio" ]; then
          report "fma audio host=$(printf '%s' "$fma_audio" | sed -E 's#^https?://([^/]+).*#\1#')"
          check_range "fma" "$fma_audio" || true
          check_decode "fma" "$fma_audio"
        else
          mark FAIL "fma 曲目页未找到音频地址"
        fi
      fi
    else
      mark FAIL "fma 搜索页未解析出可用曲目"
    fi
  fi

  # 3) ccMixter（星澜替代）
  report ""
  report "== 3/7 ccMixter（stellarwave-independent）=="
  if check_fetch "ccmixter" "搜索" "https://ccmixter.org/api/query?f=json&search=piano&limit=5&sort=rank" "$TMP/ccmixter-search.json" json; then
    ccmixter_id="$(py - "$TMP/ccmixter-search.json" <<'PY' 2>/dev/null || true
import json, sys
d = json.load(open(sys.argv[1], encoding="utf-8"))
print(next((str(t.get("upload_id")) for t in d if any(f.get("file_nicname") == "mp3" and str(f.get("download_url", "")).startswith("https://") for f in t.get("files", []))), ""))
PY
)"
    if [ -n "$ccmixter_id" ]; then
      report "ccmixter upload_id=$ccmixter_id"
      if check_fetch "ccmixter" "详情重取" "https://ccmixter.org/api/query?f=json&ids=${ccmixter_id}" "$TMP/ccmixter-detail.json" json; then
        ccmixter_audio="$(py - "$TMP/ccmixter-detail.json" "$ccmixter_id" <<'PY' 2>/dev/null || true
import json, sys
d = json.load(open(sys.argv[1], encoding="utf-8"))
print(next((f.get("download_url", "") for t in d if str(t.get("upload_id")) == sys.argv[2] for f in t.get("files", []) if f.get("file_nicname") == "mp3" and str(f.get("download_url", "")).startswith("https://")), ""))
PY
)"
        if [ -n "$ccmixter_audio" ]; then
          report "ccmixter audio host=$(printf '%s' "$ccmixter_audio" | sed -E 's#^https?://([^/]+).*#\1#')"
          check_range "ccmixter" "$ccmixter_audio" -H "Referer: https://ccmixter.org/" || true
          check_decode "ccmixter" "$ccmixter_audio" "https://ccmixter.org/"
        else
          mark FAIL "ccmixter 详情中未找到 mp3 音频地址"
        fi
      fi
    else
      mark FAIL "ccmixter 搜索无带 mp3 的可用曲目"
    fi
  fi

  # 4) open.audio（元力菌替代）
  report ""
  report "== 4/7 open.audio（yuanli-independent）=="
  if check_fetch "open.audio" "搜索" "https://open.audio/api/v2/tracks/?q=piano&page_size=10" "$TMP/openaudio-search.json" json; then
    openaudio_id="$(py - "$TMP/openaudio-search.json" <<'PY' 2>/dev/null || true
import json, sys
d = json.load(open(sys.argv[1], encoding="utf-8"))
print(next((str(t.get("id")) for t in d.get("results", []) if t.get("content_category") == "music" and t.get("is_playable") and t.get("listen_url")), ""))
PY
)"
    if [ -n "$openaudio_id" ]; then
      report "open.audio track id=$openaudio_id"
      if check_fetch "open.audio" "详情重取" "https://open.audio/api/v2/tracks/${openaudio_id}/" "$TMP/openaudio-detail.json" json; then
        openaudio_listen="$(py - "$TMP/openaudio-detail.json" <<'PY' 2>/dev/null || true
import json, sys
d = json.load(open(sys.argv[1], encoding="utf-8"))
raw = str(d.get("listen_url") or "").strip()
print(raw if raw.startswith("http") else ("https://open.audio" + raw if raw else ""))
PY
)"
        if [ -n "$openaudio_listen" ]; then
          report "open.audio listen host=$(printf '%s' "$openaudio_listen" | sed -E 's#^https?://([^/]+).*#\1#')"
          check_range "open.audio" "$openaudio_listen" || true
          check_decode "open.audio" "$openaudio_listen"
        else
          mark FAIL "open.audio 详情中未找到 listen_url"
        fi
      fi
    else
      mark FAIL "open.audio 搜索无可用 music 曲目"
    fi
  fi

  # 5) Scott Buckley（念心完整曲目替代）
  report ""
  report "== 5/7 Scott Buckley（nianxin-scottbuckley）=="
  if check_fetch "scottbuckley" "搜索" "https://www.scottbuckley.com.au/library/wp-json/wp/v2/posts?search=piano&per_page=5&_fields=id,link,title,content" "$TMP/scott-search.json" json; then
    scott_id="$(py_scott_first_id "$TMP/scott-search.json")"
    if [ -n "$scott_id" ]; then
      report "scottbuckley post id=$scott_id"
      if check_fetch "scottbuckley" "详情重取" "https://www.scottbuckley.com.au/library/wp-json/wp/v2/posts/${scott_id}?_fields=id,link,title,content" "$TMP/scott-detail.json" json; then
        scott_audio="$(py_scott_audio "$TMP/scott-detail.json")"
        scott_license="$(py_scott_license "$TMP/scott-detail.json")"
        report "scottbuckley license=$scott_license"
        if [ -n "$scott_audio" ]; then
          report "scottbuckley audio host=$(printf '%s' "$scott_audio" | sed -E 's#^https?://([^/]+).*#\1#')"
          check_range "scottbuckley" "$scott_audio" || true
          check_decode "scottbuckley" "$scott_audio"
        else
          mark FAIL "scottbuckley 详情中未找到 mp3 音频地址"
        fi
      fi
    else
      mark FAIL "scottbuckley 搜索无带官方 mp3 的可用文章"
    fi
  fi

  # 6) OpenGameArt（全豆要独立替代）
  report ""
  report "== 6/7 OpenGameArt（qdy-opengameart）=="
  if check_fetch "opengameart" "搜索" "https://opengameart.org/art-search?keys=piano" "$TMP/oga-search.html" html_marker "/content/"; then
    oga_audio=""
    oga_slug=""
    oga_license=""
    while IFS= read -r slug; do
      [ -n "$slug" ] || continue
      if check_fetch "opengameart" "作品页(${slug})" "https://opengameart.org/content/${slug}" "$TMP/oga-${slug}.html" html_text "OpenGameArt"; then
        candidate="$(py_oga_audio "$TMP/oga-${slug}.html")"
        if [ -n "$candidate" ]; then
          oga_audio="$candidate"
          oga_slug="$slug"
          oga_license="$(py_oga_license "$TMP/oga-${slug}.html")"
          break
        fi
      fi
    done < <(py_oga_slugs "$TMP/oga-search.html")
    if [ -n "$oga_audio" ]; then
      report "opengameart slug=$oga_slug license=$oga_license"
      report "opengameart audio host=$(printf '%s' "$oga_audio" | sed -E 's#^https?://([^/]+).*#\1#')"
      check_range "opengameart" "$oga_audio" || true
      check_decode "opengameart" "$oga_audio"
    else
      mark FAIL "opengameart 前几个作品页均未找到完整音频（排除 audio_preview/styles）"
    fi
  fi

  # 7) Apple iTunes 30 秒试听（念心独立预览能力，非完整曲目）
  report ""
  report "== 7/7 Apple iTunes 30 秒试听（nianxin-preview，仅试听，不默认启用）=="
  if check_fetch "itunes" "搜索" "https://itunes.apple.com/search?term=%E5%91%A8%E6%9D%B0%E4%BC%A6&media=music&entity=song&limit=5" "$TMP/itunes-search.json" json; then
    itunes_id="$(py - "$TMP/itunes-search.json" <<'PY' 2>/dev/null || true
import json, sys
d = json.load(open(sys.argv[1], encoding="utf-8"))
print(next((str(t.get("trackId")) for t in d.get("results", []) if t.get("kind") == "song" and str(t.get("previewUrl", "")).startswith("https://")), ""))
PY
)"
    if [ -n "$itunes_id" ]; then
      report "itunes trackId=$itunes_id previewOnly=true"
      if check_fetch "itunes" "详情重取" "https://itunes.apple.com/lookup?id=${itunes_id}&entity=song" "$TMP/itunes-lookup.json" json; then
        itunes_preview="$(py - "$TMP/itunes-lookup.json" "$itunes_id" <<'PY' 2>/dev/null || true
import json, sys
d = json.load(open(sys.argv[1], encoding="utf-8"))
print(next((t.get("previewUrl", "") for t in d.get("results", []) if str(t.get("trackId")) == sys.argv[2]), ""))
PY
)"
        if [ -n "$itunes_preview" ]; then
          report "itunes preview host=$(printf '%s' "$itunes_preview" | sed -E 's#^https?://([^/]+).*#\1#')"
          check_range "itunes" "$itunes_preview" || true
          check_decode "itunes" "$itunes_preview"
        else
          mark FAIL "itunes lookup 中未找到 previewUrl"
        fi
      fi
    else
      mark FAIL "itunes 搜索无可用试听曲目"
    fi
  fi
}

run_android_checks() {
  local scope="$1"
  report "K6.6 Android ${scope} 验收记录 时间=$STAMP"
  report "说明：本脚本只记录设备/网络信息并启动应用；持续播放、网络切换恢复必须按清单人工确认，不得由脚本伪造。"
  report "环境标识要求：报告必须分别记录 模拟器/真机 与 中国大陆家庭 Wi-Fi/大陆移动数据，不能互相替代。"

  if ! command -v adb >/dev/null 2>&1; then
    mark FAIL "adb 不可用：请安装 Android platform-tools 并加入 PATH"
    return
  fi

  if [ -z "$SERIAL" ]; then
    SERIAL="$(adb devices | awk 'NR>1 && $2=="device" {print $1; exit}')"
  fi
  if [ -z "$SERIAL" ]; then
    mark FAIL "未发现已授权的 Android 设备或模拟器（adb devices 无 device 状态条目）"
    report "设备阻塞说明：本次未执行 Android 播放器验收；不得把桌面 ffmpeg 解码或 Mock 测试写成设备播放成功。"
    return
  fi
  mark PASS "发现设备 serial=$SERIAL"

  local model version sdk abi
  model="$(adb -s "$SERIAL" shell getprop ro.product.model 2>/dev/null | tr -d '\r')"
  version="$(adb -s "$SERIAL" shell getprop ro.build.version.release 2>/dev/null | tr -d '\r')"
  sdk="$(adb -s "$SERIAL" shell getprop ro.build.version.sdk 2>/dev/null | tr -d '\r')"
  abi="$(adb -s "$SERIAL" shell getprop ro.product.cpu.abi 2>/dev/null | tr -d '\r')"
  report "device model=$model android=$version sdk=$sdk abi=$abi"

  local airplane
  airplane="$(adb -s "$SERIAL" shell settings get global airplane_mode_on 2>/dev/null | tr -d '\r')"
  report "airplane_mode_on=$airplane"

  report "-- connectivity（节选）--"
  adb -s "$SERIAL" shell dumpsys connectivity 2>/dev/null | grep -m 6 -E "Active default network|NetworkAgentInfo|VALIDATED" | tr -d '\r' | tee -a "$REPORT" || true
  report "-- wifi（节选）--"
  adb -s "$SERIAL" shell dumpsys wifi 2>/dev/null | grep -m 4 -E "Wi-Fi is|mNetworkInfo|SSID" | tr -d '\r' | tee -a "$REPORT" || true

  report "-- 设备侧 DNS/连通探测（仅记录原始结果，ICMP 被禁不代表 HTTPS 不可用）--"
  adb -s "$SERIAL" shell ping -c 1 -W 3 api.audius.co 2>&1 | tr -d '\r' | head -n 4 | tee -a "$REPORT" || true
  adb -s "$SERIAL" shell ping -c 1 -W 3 freemusicarchive.org 2>&1 | tr -d '\r' | head -n 4 | tee -a "$REPORT" || true
  adb -s "$SERIAL" shell ping -c 1 -W 3 ccmixter.org 2>&1 | tr -d '\r' | head -n 4 | tee -a "$REPORT" || true
  adb -s "$SERIAL" shell ping -c 1 -W 3 open.audio 2>&1 | tr -d '\r' | head -n 4 | tee -a "$REPORT" || true
  adb -s "$SERIAL" shell ping -c 1 -W 3 www.scottbuckley.com.au 2>&1 | tr -d '\r' | head -n 4 | tee -a "$REPORT" || true
  adb -s "$SERIAL" shell ping -c 1 -W 3 opengameart.org 2>&1 | tr -d '\r' | head -n 4 | tee -a "$REPORT" || true
  adb -s "$SERIAL" shell ping -c 1 -W 3 itunes.apple.com 2>&1 | tr -d '\r' | head -n 4 | tee -a "$REPORT" || true

  report "-- 启动应用 --"
  adb -s "$SERIAL" shell am start -n org.feeluown.mobile/.MainActivity 2>&1 | tr -d '\r' | tee -a "$REPORT" || true
  sleep 2
  local resumed
  resumed="$(adb -s "$SERIAL" shell dumpsys activity activities 2>/dev/null | grep -m 1 -E "mResumedActivity|topResumedActivity" | tr -d '\r')"
  if printf '%s' "$resumed" | grep -q "org.feeluown.mobile"; then
    mark PASS "应用已启动：$resumed"
  else
    mark FAIL "应用未进入前台：$resumed"
  fi

  report ""
  report "== 必须人工确认的设备播放清单（脚本不代填结果）=="
  report "1. Debug APK 全新安装后不导入脚本、不填服务器，检查设置页默认启用 11 个来源（含 changqing-fma / nianxin-scottbuckley / qdy-opengameart）。"
  report "2. 分别搜索 piano（长青替代·FMA / 念心替代·Scott Buckley / 全豆要替代·OpenGameArt）与 open wide / 周杰伦，确认结果带真实来源名。"
  report "3. 分别播放 Audius、FMA、ccMixter、open.audio、Scott Buckley、OpenGameArt 曲目各持续 60 秒以上，确认进度推进、无中途停止。"
  report "4. 执行暂停 / 继续 / 切歌 / 停止，确认状态与界面一致、无假成功。"
  report "5. 锁屏与切到后台，确认后台持续播放与通知控制正常。"
  report "6. 断开网络再恢复，确认错误提示真实、恢复后可继续播放或明确重试。"
  report "7. 在 Wi-Fi 与移动数据之间切换，确认播放恢复或给出真实错误，不静默假成功。"
  report "8. 构造首源失败场景（如禁用网络或使用不可用来源），确认自动回退到其它来源且来源名准确。"
  report "9. 检查未知下载许可曲目（FMA / Scott Buckley / OpenGameArt 搜索结果）界面显示待核实/不可下载，不能误判可下载。"
  report "10. 分别记录 模拟器 / 真机 与 中国大陆家庭 Wi-Fi / 中国大陆移动数据 的结果；未执行的项必须写未执行。"
  mark PENDING "${scope} 人工播放清单尚未由脚本自动确认"
}

case "$MODE" in
  desktop)
    run_desktop_checks
    ;;
  android|emulator)
    run_android_checks "$MODE"
    ;;
  *)
    echo "用法: bash scripts/k6-6-acceptance.sh [desktop|android [serial]|emulator [serial]]" >&2
    exit 1
    ;;
esac

report ""
report "== 汇总 =="
report "PASS=$PASS FAIL=$FAIL SKIP=$SKIP PENDING=$PENDING"
report "报告文件：$REPORT"
if [ "$FAIL" -gt 0 ]; then
  exit 1
fi
if [ "$PENDING" -gt 0 ]; then
  exit 2
fi
exit 0
