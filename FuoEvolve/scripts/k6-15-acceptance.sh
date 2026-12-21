#!/usr/bin/env bash
# K6.15 自动化验证：全量测试、Android 单元测试、Android Debug 构建、iOS 共享代码编译。
# 不做真机、模拟器、adb、设备抓包、设备网络切换或中国大陆家庭网络验收。
# 与 K6.10 脚本相同：env -i 精简环境，避免 gradlew 内部 xargs 报 environment is too large。

set -u

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUT="$ROOT/docs/evidence/k6-15"
mkdir -p "$OUT"

export JAVA_HOME="D:\\Soft\\Java\\jdk-17.0.5"
export ANDROID_HOME="${ANDROID_HOME:-D:\\Android\\SDK}"

gradle_plain() {
  env -i \
    PATH="$PATH" HOME="$HOME" USERPROFILE="${USERPROFILE:-$HOME}" \
    TEMP="${TEMP:-/tmp}" TMP="${TMP:-/tmp}" TMPDIR="${TMPDIR:-/tmp}" \
    ANDROID_HOME="$ANDROID_HOME" JAVA_HOME="$JAVA_HOME" \
    GRADLE_OPTS="-Xmx1024m -XX:MaxMetaspaceSize=448m -Dfile.encoding=UTF-8" \
    "$ROOT/gradlew" -p "$ROOT" \
    --no-daemon --max-workers=1 --console=plain \
    -Dkotlin.compiler.execution.strategy=in-process "$@"
}

run() {
  local name="$1"
  shift
  echo "== $name =="
  "$@" >"$OUT/$name.log" 2>&1
  local code=$?
  echo "$name exit=$code log=docs/evidence/k6-15/$name.log"
  return $code
}

status=0
run all-tests gradle_plain allTests || status=1
run android-unit-tests gradle_plain :androidApp:testDebugUnitTest || status=1
run android-debug-build gradle_plain :androidApp:assembleDebug || status=1
run ios-shared-compile gradle_plain :shared:compileKotlinIosSimulatorArm64 :shared:compileTestKotlinIosSimulatorArm64 || status=1

exit "$status"
