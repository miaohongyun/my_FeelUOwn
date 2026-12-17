#!/usr/bin/env bash
# K6.5 真实网络与设备验收脚本（不伪造任何结果）
#
# 用法：
#   bash scripts/k6-5-acceptance.sh desktop
#       在当前主机直连验证 4 个公开来源：搜索 → 详情重取 → Range 音频响应 → 可选 ffmpeg 解码。
#       报告写入 build/k6-5-acceptance/<时间戳>-desktop.txt。
#       注意：当前主机直连成功 ≠ 中国大陆家庭宽带/移动网络成功。
#
#   bash scripts/k6-5-acceptance.sh android [adb-serial]
#       记录已连接 Android 设备/模拟器信息、网络状态并尝试启动应用；
#       真机/模拟器持续播放与网络切换恢复仍需按脚本末尾清单人工确认。
#
#   bash scripts/k6-5-acceptance.sh emulator [adb-serial]
#       同 android，用于模拟器验收记录。
#
# 退出码：0=脚本内自动检查全部通过；1=存在自动检查失败或缺少 adb/设备；
#         2=自动检查通过但仍有必须人工确认的设备播放步骤。

set -u

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
STAMP="$(date +%Y%m%d-%H%M%S)"
OUT_DIR="$ROOT/build/k6-5-acceptance"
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

mark() {
  case "$1" in
    PASS) PASS=$((PASS + 1)) ;;
    FAIL) FAIL=$((FAIL + 1)) ;;
    SKIP) SKIP=$((SKIP + 1)) ;;
    PENDING) PENDING=$((PENDING + 1)) ;;
  esac
  report "[$1] $2"
}

json_query() {
  # $1=JSON 文件  $2=对变量 d 的 Python 表达式（脚本内硬编码，不接收外部输入）
  python - "$1" "$2" <<'PY' 2>/dev/null || true
import json
import sys

with open(sys.argv[1], encoding="utf-8") as handle:
    d = json.load(handle)
value = eval(sys.argv[2], {"d": d, "next": next, "any": any, "len": len})
if value is not None:
    print(value)
PY
}

http_get() {
  # $1=URL  $2=输出文件  $3...=额外 curl 参数
  local url="$1"
  local out="$2"
  shift 2
  curl -sS -L --max-time 25 -o "$out" \
    -w '%{http_code}|%{content_type}|%{size_download}|%{remote_ip}|%{time_namelookup}|%{time_total}' \
    "$@" "$url" 2>"$out.err" || true
}

check_search() {
  # $1=标签  $2=URL  $3=输出文件
  local label="$1"
  local url="$2"
  local out="$3"
  local meta code ctype size remote dns total
  meta="$(http_get "$url" "$out")"
  IFS='|' read -r code ctype size remote dns total <<<"$meta"
  if [ "$code" = "200" ] && python -c "import json,sys; json.load(open(sys.argv[1], encoding='utf-8'))" "$out" >/dev/null 2>&1; then
    mark PASS "$label 搜索: HTTP=$code type=$ctype bytes=$size remote=$remote dns=${dns}s total=${total}s"
  else
    mark FAIL "$label 搜索: HTTP=$code type=$ctype bytes=$size remote=$remote total=${total}s"
    return 1
  fi
}

check_detail() {
  # $1=标签  $2=URL  $3=输出文件
  local label="$1"
  local url="$2"
  local out="$3"
  local meta code ctype size remote dns total
  meta="$(http_get "$url" "$out")"
  IFS='|' read -r code ctype size remote dns total <<<"$meta"
  if [ "$code" = "200" ] && python -c "import json,sys; json.load(open(sys.argv[1], encoding='utf-8'))" "$out" >/dev/null 2>&1; then
    mark PASS "$label 详情重取: HTTP=$code type=$ctype bytes=$size remote=$remote"
  else
    mark FAIL "$label 详情重取: HTTP=$code type=$ctype bytes=$size remote=$remote"
    return 1
  fi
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
  if [ -n "$referer" ]; then
    ffmpeg -hide_banner -v error -t 2 \
      -headers $'Referer: '"$referer"$'\r\n' \
      -i "$url" -f null - >"$log" 2>&1 && ok=1
  else
    ffmpeg -hide_banner -v error -t 2 -i "$url" -f null - >"$log" 2>&1 && ok=1
  fi
  if [ "$ok" -eq 1 ]; then
    mark PASS "$label ffmpeg 解码 2s 成功（仅本机解码，不等于 App/真机播放）"
  else
    mark FAIL "$label ffmpeg 解码失败：$(head -n 3 "$log" | tr '\n' ' ')"
  fi
}

run_desktop_checks() {
  # 主机名可能包含非 UTF-8 字符（Windows 中文主机名），只保留 ASCII 安全字符，避免报告出现乱码。
  local safe_host
  safe_host="$(hostname 2>/dev/null | tr -cd 'A-Za-z0-9._-' || true)"
  [ -n "$safe_host" ] || safe_host="unknown"
  report "K6.5 桌面直连验收 时间=$STAMP 主机=$safe_host"
  report "说明：以下为当前主机直连结果；代理/当前主机成功不等于中国大陆家庭宽带或移动网络成功。"

  # 1) Audius（长青替代）
  report ""
  report "== 1/4 Audius（changqing-independent）=="
  if check_search "audius" "https://api.audius.co/v1/tracks/search?query=open%20wide&app_name=feeluown&limit=5" "$TMP/audius-search.json"; then
    audius_id="$(json_query "$TMP/audius-search.json" "next((t['id'] for t in d.get('data', []) if t.get('is_streamable') and t.get('is_available')), '')")"
    if [ -n "$audius_id" ]; then
      report "audius track id=$audius_id"
      if check_detail "audius" "https://api.audius.co/v1/tracks/${audius_id}?app_name=feeluown" "$TMP/audius-detail.json"; then
        audius_stream="https://api.audius.co/v1/tracks/${audius_id}/stream?app_name=feeluown"
        check_range "audius" "$audius_stream" || true
        check_decode "audius" "$audius_stream"
      fi
    else
      mark FAIL "audius 搜索无可用可播放曲目"
    fi
  fi

  # 2) ccMixter（星澜替代）
  report ""
  report "== 2/4 ccMixter（stellarwave-independent）=="
  if check_search "ccmixter" "https://ccmixter.org/api/query?f=json&search=piano&limit=5&sort=rank" "$TMP/ccmixter-search.json"; then
    ccmixter_id="$(json_query "$TMP/ccmixter-search.json" "next((str(t['upload_id']) for t in d if any(f.get('file_nicname') == 'mp3' and str(f.get('download_url', '')).startswith('https://') for f in t.get('files', []))), '')")"
    if [ -n "$ccmixter_id" ]; then
      report "ccmixter upload_id=$ccmixter_id"
      if check_detail "ccmixter" "https://ccmixter.org/api/query?f=json&ids=${ccmixter_id}" "$TMP/ccmixter-detail.json"; then
        ccmixter_audio="$(json_query "$TMP/ccmixter-detail.json" "next((f.get('download_url', '') for t in d if str(t.get('upload_id')) == '${ccmixter_id}' for f in t.get('files', []) if f.get('file_nicname') == 'mp3' and str(f.get('download_url', '')).startswith('https://')), '')")"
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

  # 3) open.audio（元力菌替代）
  report ""
  report "== 3/4 open.audio（yuanli-independent）=="
  if check_search "open.audio" "https://open.audio/api/v2/tracks/?q=piano&page_size=10" "$TMP/openaudio-search.json"; then
    openaudio_id="$(json_query "$TMP/openaudio-search.json" "next((str(t['id']) for t in d.get('results', []) if t.get('content_category') == 'music' and t.get('is_playable') and t.get('listen_url')), '')")"
    if [ -n "$openaudio_id" ]; then
      report "open.audio track id=$openaudio_id"
      if check_detail "open.audio" "https://open.audio/api/v2/tracks/${openaudio_id}/" "$TMP/openaudio-detail.json"; then
        openaudio_listen="$(json_query "$TMP/openaudio-detail.json" "((d.get('listen_url') or '').strip() if str(d.get('listen_url') or '').startswith('http') else ('https://open.audio' + str(d.get('listen_url') or '')))")"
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

  # 4) Apple iTunes 30 秒试听（念心部分替代）
  report ""
  report "== 4/4 Apple iTunes 30 秒试听（nianxin-preview，仅试听）=="
  if check_search "itunes" "https://itunes.apple.com/search?term=%E5%91%A8%E6%9D%B0%E4%BC%A6&media=music&entity=song&limit=5" "$TMP/itunes-search.json"; then
    itunes_id="$(json_query "$TMP/itunes-search.json" "next((str(t['trackId']) for t in d.get('results', []) if t.get('kind') == 'song' and str(t.get('previewUrl', '')).startswith('https://')), '')")"
    if [ -n "$itunes_id" ]; then
      report "itunes trackId=$itunes_id previewOnly=true"
      if check_detail "itunes" "https://itunes.apple.com/lookup?id=${itunes_id}&entity=song" "$TMP/itunes-lookup.json"; then
        itunes_preview="$(json_query "$TMP/itunes-lookup.json" "next((t.get('previewUrl', '') for t in d.get('results', []) if str(t.get('trackId')) == '${itunes_id}'), '')")"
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
  report "K6.5 Android ${scope} 验收记录 时间=$STAMP"
  report "说明：本脚本只记录设备/网络信息并启动应用；持续播放、网络切换恢复必须按清单人工确认，不得由脚本伪造。"

  if ! command -v adb >/dev/null 2>&1; then
    mark FAIL "adb 不可用：请安装 Android platform-tools 并加入 PATH"
    return
  fi

  if [ -z "$SERIAL" ]; then
    SERIAL="$(adb devices | awk 'NR>1 && $2=="device" {print $1; exit}')"
  fi
  if [ -z "$SERIAL" ]; then
    mark FAIL "未发现已授权的 Android 设备或模拟器（adb devices 无 device 状态条目）"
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
  adb -s "$SERIAL" shell ping -c 1 -W 3 ccmixter.org 2>&1 | tr -d '\r' | head -n 4 | tee -a "$REPORT" || true
  adb -s "$SERIAL" shell ping -c 1 -W 3 open.audio 2>&1 | tr -d '\r' | head -n 4 | tee -a "$REPORT" || true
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
  report "1. 全新安装后进入搜索，不导入脚本、不填服务器，确认默认已启用来源可搜到结果。"
  report "2. 分别搜索 open wide / piano / 周杰伦，确认结果带来源名（长青替代/星澜替代/元力菌替代/念心替代）。"
  report "3. 播放 Audius、ccMixter、open.audio 曲目各持续 60 秒以上，确认进度推进、无中途停止、可切歌。"
  report "4. 播放念心替代曲目，确认只播放约 30 秒试听且界面标明 30 秒试听。"
  report "5. 在 Wi-Fi 与移动数据之间切换（或开关飞行模式），确认播放恢复/错误提示真实且不静默假成功。"
  report "6. 关闭全部来源后重启应用，确认仍为全部关闭；再打开单一来源，确认只搜索该来源。"
  report "7. 记录 DNS 解析、HTTPS 证书、Range 支持、断网重试与错误提示；任何失败如实记录。"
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
    echo "用法: bash scripts/k6-5-acceptance.sh [desktop|android [serial]|emulator [serial]]" >&2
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
