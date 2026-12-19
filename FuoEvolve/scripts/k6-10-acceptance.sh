#!/usr/bin/env bash
# K6.10 自动化与桌面真实网络验收脚本。
# 只做 Gradle 测试/编译、Desktop opt-in 真实公开 API 与本机 ffmpeg 解码；
# 不执行真机、模拟器、adb、设备抓包、设备网络切换或中国大陆家庭网络验收。
#
# 环境变量过多会让 gradlew 内部 xargs 报 "environment is too large for exec"，
# 导致 FUOE_REAL_VERIFY 传不到测试 JVM，opt-in 测试被静默跳过。
# 因此统一用 env -i 精简环境并显式传入 JAVA_HOME / ANDROID_HOME / FUOE_REAL_*。

set -u

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUT="$ROOT/docs/evidence/k6-10"
mkdir -p "$OUT"

export JAVA_HOME="D:\\Soft\\Java\\jdk-17.0.5"
export ANDROID_HOME="${ANDROID_HOME:-D:\\Android\\SDK}"
export FUOE_REAL_VERIFY=1
export FUOE_REAL_PROXY="${FUOE_REAL_PROXY:-127.0.0.1:7897}"

gradle_plain() {
  env -i \
    PATH="$PATH" HOME="$HOME" USERPROFILE="${USERPROFILE:-$HOME}" \
    TEMP="${TEMP:-/tmp}" TMP="${TMP:-/tmp}" \
    ANDROID_HOME="$ANDROID_HOME" JAVA_HOME="$JAVA_HOME" \
    "$ROOT/gradlew" -p "$ROOT" "$@"
}

gradle_real() {
  env -i \
    PATH="$PATH" HOME="$HOME" USERPROFILE="${USERPROFILE:-$HOME}" \
    TEMP="${TEMP:-/tmp}" TMP="${TMP:-/tmp}" \
    ANDROID_HOME="$ANDROID_HOME" JAVA_HOME="$JAVA_HOME" \
    FUOE_REAL_VERIFY="$FUOE_REAL_VERIFY" FUOE_REAL_PROXY="$FUOE_REAL_PROXY" \
    "$ROOT/gradlew" -p "$ROOT" "$@"
}

run() {
  local name="$1"
  shift
  echo "== $name =="
  "$@" >"$OUT/$name.log" 2>&1
  local code=$?
  echo "$name exit=$code log=docs/evidence/k6-10/$name.log"
  return $code
}

status=0
run all-tests gradle_plain allTests --max-workers=2 --no-daemon --console=plain || status=1
run android-debug gradle_plain :androidApp:assembleDebug --no-daemon --console=plain || status=1
run ios-compile gradle_plain :shared:compileKotlinIosSimulatorArm64 :shared:compileTestKotlinIosSimulatorArm64 --no-daemon --console=plain || status=1

XML_DIR="$ROOT/provider/community/build/test-results/desktopTest"
run real-k67 gradle_real :provider:community:desktopTest \
  --tests 'org.feeluown.mobile.provider.community.K67CommunityProvidersRealApiTest' \
  --no-daemon --console=plain || status=1
cp "$XML_DIR/TEST-org.feeluown.mobile.provider.community.K67CommunityProvidersRealApiTest.xml" "$OUT/real-k67.xml" 2>/dev/null || true

run real-k68-chinese gradle_real :provider:community:desktopTest \
  --tests 'org.feeluown.mobile.provider.community.K68ChineseSourcesRealApiTest' \
  --no-daemon --console=plain || status=1
cp "$XML_DIR/TEST-org.feeluown.mobile.provider.community.K68ChineseSourcesRealApiTest.xml" "$OUT/real-k68-chinese.xml" 2>/dev/null || true

run real-k69-new gradle_real :provider:community:desktopTest \
  --tests 'org.feeluown.mobile.provider.community.K69NewProvidersRealApiTest' \
  --no-daemon --console=plain || status=1
cp "$XML_DIR/TEST-org.feeluown.mobile.provider.community.K69NewProvidersRealApiTest.xml" "$OUT/real-k69-new.xml" 2>/dev/null || true

run real-metrics gradle_real :provider:community:desktopTest \
  --tests 'org.feeluown.mobile.provider.community.K69ChineseRealMetricsTest' \
  --no-daemon --console=plain || status=1
cp "$XML_DIR/TEST-org.feeluown.mobile.provider.community.K69ChineseRealMetricsTest.xml" "$OUT/real-metrics.xml" 2>/dev/null || true

# 真实网络测试出现 SKIP 一律视为失败，不把静默跳过冒充通过。
if grep -l "SKIP" "$OUT"/real-{k67,k68-chinese,k69-new,metrics}.xml >/dev/null 2>&1; then
  echo "ERROR: opt-in 真实网络测试出现 SKIP，FUOE_REAL_VERIFY 未传入测试 JVM"
  status=1
fi

exit "$status"
