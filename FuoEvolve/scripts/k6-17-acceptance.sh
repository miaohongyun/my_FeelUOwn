#!/usr/bin/env bash
# K6.17 自动化验证：全量测试、Android 单元测试、Debug/Release 构建、静态检查与 Android Lint。
# 不做真机、模拟器、adb、设备抓包、设备网络切换或中国大陆网络验收。
# 与 K6.16 相同：env -i 精简环境，避免 gradlew 内部 xargs 报 environment is too large。

set -u

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUT="$ROOT/docs/evidence/k6-17"
mkdir -p "$OUT"

export JAVA_HOME="D:\\Soft\\Java\\jdk-17.0.5"
export ANDROID_HOME="${ANDROID_HOME:-D:\\Android\\SDK}"

# 本机 16GB 内存：测试/静态检查用保守堆与 SerialGC；Release R8 用 G1 + 1800m。
DAEMON_JVMARGS="-Xmx640m -XX:MaxMetaspaceSize=320m -XX:+UseSerialGC -XX:-UsePerfData -Dfile.encoding=UTF-8"
RELEASE_JVMARGS="-Xmx1800m -XX:MaxMetaspaceSize=512m -Dfile.encoding=UTF-8"
LINT_JVMARGS="-Xmx1200m -XX:MaxMetaspaceSize=512m -Dfile.encoding=UTF-8"

gradle_plain() {
  local jvmargs="$1"
  shift
  env -i \
    PATH="$PATH" HOME="$HOME" USERPROFILE="${USERPROFILE:-$HOME}" \
    TEMP="${TEMP:-/tmp}" TMP="${TMP:-/tmp}" TMPDIR="${TMPDIR:-/tmp}" \
    ANDROID_HOME="$ANDROID_HOME" JAVA_HOME="$JAVA_HOME" \
    GRADLE_OPTS="$jvmargs" \
    "$ROOT/gradlew" -p "$ROOT" \
    -I "$ROOT/scripts/k6-16-test-jvm.init.gradle.kts" \
    --no-daemon --max-workers=1 --console=plain \
    -Dorg.gradle.jvmargs="$jvmargs" \
    -Dkotlin.compiler.execution.strategy=in-process "$@"
}

gradle_release() {
  env -i \
    PATH="$PATH" HOME="$HOME" USERPROFILE="${USERPROFILE:-$HOME}" \
    TEMP="${TEMP:-/tmp}" TMP="${TMP:-/tmp}" TMPDIR="${TMPDIR:-/tmp}" \
    ANDROID_HOME="$ANDROID_HOME" JAVA_HOME="$JAVA_HOME" \
    GRADLE_OPTS="$RELEASE_JVMARGS" \
    "$ROOT/gradlew" -p "$ROOT" \
    --no-daemon --max-workers=1 --console=plain \
    -Dorg.gradle.jvmargs="$RELEASE_JVMARGS" "$@"
}

run() {
  local name="$1"
  shift
  echo "== $name =="
  "$@" >"$OUT/$name.log" 2>&1
  local code=$?
  echo "$name exit=$code log=docs/evidence/k6-17/$name.log"
  return $code
}

status=0
run all-tests gradle_plain "$DAEMON_JVMARGS" allTests || status=1
run android-unit-tests gradle_plain "$DAEMON_JVMARGS" :androidApp:testDebugUnitTest || status=1
run android-debug-build gradle_plain "-Xmx1024m -XX:MaxMetaspaceSize=512m -XX:-UsePerfData -Dfile.encoding=UTF-8" :androidApp:assembleDebug || status=1
run android-release-build gradle_release :androidApp:assembleRelease || status=1
run static-checks gradle_plain "$DAEMON_JVMARGS" ciArchitectureCheck ciAndroidTest || status=1
run android-lint gradle_plain "$LINT_JVMARGS" :androidApp:lintDebug || status=1

exit "$status"
