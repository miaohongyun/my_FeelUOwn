#!/usr/bin/env bash
# K6.9 自动化与桌面真实网络验收脚本。
# 仅做 Gradle 测试/编译、Desktop opt-in 真实公开 API 与本机 ffmpeg 解码；
# 不执行真机、模拟器、adb、设备抓包、设备网络切换或中国大陆家庭网络验收。
#
# 注意：当前执行环境环境变量过多会让 gradlew 内部 xargs 报
# "environment is too large for exec"，导致 FUOE_REAL_VERIFY 传不到测试 JVM，
# opt-in 测试会被静默跳过。这里统一用 env -i 精简环境并显式传入必要变量。

set -u

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUT="$ROOT/build/k6-9-acceptance"
mkdir -p "$OUT"

# 当前 shell 的 JAVA_HOME 可能指向不存在的 JDK 8，这里强制使用已验证的 JDK 17。
export JAVA_HOME="D:\\Soft\\Java\\jdk-17.0.5"
export ANDROID_HOME="${ANDROID_HOME:-D:\\Android\\SDK}"
export FUOE_REAL_VERIFY=1
export FUOE_REAL_PROXY="${FUOE_REAL_PROXY:-127.0.0.1:7897}"

# 精简环境运行 Gradle，保证 ANDROID_HOME 等必要变量能进入 daemon/测试 JVM。
gradle_plain() {
  env -i \
    PATH="$PATH" \
    HOME="$HOME" \
    USERPROFILE="${USERPROFILE:-$HOME}" \
    TEMP="${TEMP:-/tmp}" \
    TMP="${TMP:-/tmp}" \
    ANDROID_HOME="$ANDROID_HOME" \
    JAVA_HOME="$JAVA_HOME" \
    "$ROOT/gradlew" -p "$ROOT" "$@"
}

# 真实网络 opt-in 测试专用：显式传入 FUOE_REAL_*，避免被 gradlew 的 xargs 环境截断。
gradle_real() {
  env -i \
    PATH="$PATH" \
    HOME="$HOME" \
    USERPROFILE="${USERPROFILE:-$HOME}" \
    TEMP="${TEMP:-/tmp}" \
    TMP="${TMP:-/tmp}" \
    ANDROID_HOME="$ANDROID_HOME" \
    JAVA_HOME="$JAVA_HOME" \
    FUOE_REAL_VERIFY="$FUOE_REAL_VERIFY" \
    FUOE_REAL_PROXY="$FUOE_REAL_PROXY" \
    "$ROOT/gradlew" -p "$ROOT" "$@"
}

run() {
  local name="$1"
  shift
  echo "== $name =="
  "$@" >"$OUT/$name.log" 2>&1
  local code=$?
  echo "$name exit=$code log=$OUT/$name.log"
  return $code
}

status=0
run all-tests gradle_plain allTests --max-workers=2 --no-daemon --console=plain || status=1
run android-debug gradle_plain :androidApp:assembleDebug --no-daemon --console=plain || status=1
run ios-compile gradle_plain :shared:compileKotlinIosSimulatorArm64 :shared:compileTestKotlinIosSimulatorArm64 --no-daemon --console=plain || status=1
run real-api gradle_real :provider:community:desktopTest \
  --tests 'org.feeluown.mobile.provider.community.K68ChineseSourcesRealApiTest' \
  --tests 'org.feeluown.mobile.provider.community.K69NewProvidersRealApiTest' \
  --no-daemon --console=plain || status=1
run real-metrics gradle_real :provider:community:desktopTest \
  --tests 'org.feeluown.mobile.provider.community.K69ChineseRealMetricsTest' \
  --no-daemon --console=plain || status=1

# 真实网络测试被静默跳过时视为失败，避免把 SKIP 当 PASS。
REAL_XML_DIR="$ROOT/provider/community/build/test-results/desktopTest"
if grep -l "SKIP K6.8 真实验证\|SKIP K6.9 真实验证\|SKIP K6.9 中文真实指标" \
  "$REAL_XML_DIR"/TEST-org.feeluown.mobile.provider.community.K6{8ChineseSourcesRealApiTest,9NewProvidersRealApiTest,9ChineseRealMetricsTest}.xml \
  >/dev/null 2>&1; then
  echo "ERROR: opt-in 真实网络测试出现 SKIP，FUOE_REAL_VERIFY 未传入测试 JVM"
  status=1
fi

# 保存关键证据 XML 与日志，便于报告追溯。
cp "$REAL_XML_DIR"/TEST-org.feeluown.mobile.provider.community.K68ChineseSourcesRealApiTest.xml "$OUT/" 2>/dev/null || true
cp "$REAL_XML_DIR"/TEST-org.feeluown.mobile.provider.community.K69NewProvidersRealApiTest.xml "$OUT/" 2>/dev/null || true
cp "$REAL_XML_DIR"/TEST-org.feeluown.mobile.provider.community.K69ChineseRealMetricsTest.xml "$OUT/" 2>/dev/null || true
cp "$REAL_XML_DIR"/TEST-org.feeluown.mobile.provider.community.K69InternetArchiveSecurityAndRightsTest.xml "$OUT/" 2>/dev/null || true
cp "$REAL_XML_DIR"/TEST-org.feeluown.mobile.provider.community.K69NewProvidersTest.xml "$OUT/" 2>/dev/null || true

exit "$status"
