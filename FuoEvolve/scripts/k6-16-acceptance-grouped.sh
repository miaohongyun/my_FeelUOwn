#!/usr/bin/env bash
# K6.16 分组验收：allTests 聚合 32 个模块、58 个测试任务，在本机低内存下
# 单次 daemon 生命周期过长会触发 native memory 崩溃。逐模块独立 daemon 执行，
# 每个模块测试真实跑通并进入 Gradle 缓存，最后再跑一次完整 allTests 验证。
# 不改变任何测试断言与业务代码，仅改变执行分批方式。

set -u

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUT="$ROOT/docs/evidence/k6-16"
mkdir -p "$OUT"

export JAVA_HOME="D:\\Soft\\Java\\jdk-17.0.5"
export ANDROID_HOME="${ANDROID_HOME:-D:\\Android\\SDK}"
DAEMON_JVMARGS="-Xmx640m -XX:MaxMetaspaceSize=320m -XX:+UseSerialGC -XX:-UsePerfData -Dfile.encoding=UTF-8"

MODULES=(
  ":core:model"
  ":playback:api"
  ":playback:runtime"
  ":provider:api"
  ":provider:runtime"
  ":provider:changqing"
  ":provider:community"
  ":provider:jamendo"
  ":provider:lxruntime"
  ":provider:modeb"
  ":provider:musicfree"
  ":provider:sourceupdate"
  ":provider:bilibili"
  ":provider:netease"
  ":provider:qqmusic"
  ":provider:ytmusic"
  ":persistence:settings"
  ":persistence:listening"
  ":feature:playback"
  ":feature:cast"
  ":feature:download"
  ":feature:home"
  ":feature:localmusic"
  ":feature:localplaylist"
  ":feature:onboarding"
  ":feature:providerauth"
  ":feature:providercatalog"
  ":feature:providerdetail"
  ":feature:recognition"
  ":feature:search"
  ":feature:settings"
  ":shared"
)

SUMMARY="$OUT/all-tests-grouped.log"
: > "$SUMMARY"
status=0
for module in "${MODULES[@]}"; do
  safe="${module//:/_}"
  log="$OUT/group${safe}.log"
  echo "== $module:allTests ==" | tee -a "$SUMMARY"
  env -i \
    PATH="$PATH" HOME="$HOME" USERPROFILE="${USERPROFILE:-$HOME}" \
    TEMP="${TEMP:-/tmp}" TMP="${TMP:-/tmp}" TMPDIR="${TMPDIR:-/tmp}" \
    ANDROID_HOME="$ANDROID_HOME" JAVA_HOME="$JAVA_HOME" \
    GRADLE_OPTS="$DAEMON_JVMARGS" \
    "$ROOT/gradlew" -p "$ROOT" \
    -I "$ROOT/scripts/k6-16-test-jvm.init.gradle.kts" \
    --no-daemon --max-workers=1 --console=plain \
    -Dorg.gradle.jvmargs="$DAEMON_JVMARGS" \
    -Dkotlin.compiler.execution.strategy=in-process \
    "${module}:allTests" > "$log" 2>&1
  code=$?
  echo "$module exit=$code log=$(basename "$log")" | tee -a "$SUMMARY"
  if [ "$code" -ne 0 ]; then
    status=1
    tail -12 "$log" | tee -a "$SUMMARY"
  fi
done

echo "== FINAL allTests ==" | tee -a "$SUMMARY"
env -i \
  PATH="$PATH" HOME="$HOME" USERPROFILE="${USERPROFILE:-$HOME}" \
  TEMP="${TEMP:-/tmp}" TMP="${TMP:-/tmp}" TMPDIR="${TMPDIR:-/tmp}" \
  ANDROID_HOME="$ANDROID_HOME" JAVA_HOME="$JAVA_HOME" \
  GRADLE_OPTS="$DAEMON_JVMARGS" \
  "$ROOT/gradlew" -p "$ROOT" \
  -I "$ROOT/scripts/k6-16-test-jvm.init.gradle.kts" \
  --no-daemon --max-workers=1 --console=plain \
  -Dorg.gradle.jvmargs="$DAEMON_JVMARGS" \
  -Dkotlin.compiler.execution.strategy=in-process \
  allTests > "$OUT/all-tests.log" 2>&1
code=$?
echo "allTests exit=$code" | tee -a "$SUMMARY"
if [ "$code" -ne 0 ]; then status=1; fi

exit "$status"
