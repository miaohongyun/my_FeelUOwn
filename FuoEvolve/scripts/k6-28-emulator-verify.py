#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""K6.28-D2.2 模拟器/Release 冒烟与仪器化结果收集脚本。

只做事实采集，不伪造 PASS：
1. 启动 AVD（若未运行）、等待 boot completed；
2. 卸载旧包并干净安装指定 Release APK；
3. 用 aapt2 dump badging 读取 versionName、apksigner verify --verbose 验证签名；
4. 首次启动后 `pm clear` 并截取零配置首屏截图；
5. 若存在 androidApp/src/androidTest/.../K628PlaybackInstrumentedTest.kt，则执行
   `:androidApp:connectedDebugAndroidTest`，解析 build/outputs/androidTest-results 下 XML
   写入 docs/evidence/k6-28/emulator-instrumented-results.json（tests/failures/errors 原样记录）；
   不存在时如实记录 instrumentationStatus = NOT_RUN；
6. 默认 `adb emu kill` 清理模拟器；`--keep-emulator` 时记录保留设备序列号。
"""
import argparse
import glob
import json
import os
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

SDK = os.environ.get("ANDROID_SDK_ROOT", r"D:/Android/SDK")
ADB = os.path.join(SDK, "platform-tools", "adb.exe")
EMULATOR = os.path.join(SDK, "emulator", "emulator.exe")
AAPT2 = os.path.join(SDK, "build-tools", "37.0.0", "aapt2.exe")
APKSIGNER = os.path.join(SDK, "build-tools", "37.0.0", "apksigner.bat")
PKG = "org.feeluown.mobile"
REPO = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
EVIDENCE_DIR = os.path.join(REPO, "docs", "evidence", "k6-28")
INSTRUMENTED_TEST = os.path.join(
    REPO, "androidApp", "src", "androidTest", "kotlin", "org", "feeluown", "mobile",
    "K628PlaybackInstrumentedTest.kt",
)


def run(cmd, timeout=120, cwd=None, env=None):
    r = subprocess.run(cmd, capture_output=True, text=True, encoding="utf-8",
                       errors="replace", timeout=timeout, cwd=cwd, env=env)
    return r.returncode, (r.stdout or "") + (r.stderr or "")


def adb(*args, timeout=60):
    _, out = run([ADB] + list(args), timeout=timeout)
    return out.strip()


def adb_shell(cmd, timeout=60):
    return adb("shell", cmd, timeout=timeout)


def devices():
    return [line.split()[0] for line in adb("devices").splitlines()[1:] if line.strip().endswith("device")]


def ensure_emulator(avd, headless=False):
    if devices():
        return devices()[0], False
    # 本机 Windows 环境直接运行 emulator.exe 启动 qemu 时 DLL 搜索路径缺失，
    # 因此显式补齐 lib64 与 qemu 目录后启动 headless qemu 后端（与 emulator.exe -verbose 参数一致）。
    qemu = os.path.join(SDK, "emulator", "qemu", "windows-x86_64", "qemu-system-x86_64-headless.exe")
    env = dict(os.environ)
    dll_paths = os.path.join(SDK, "emulator", "lib64") + os.pathsep + os.path.dirname(qemu)
    env["PATH"] = dll_paths + os.pathsep + env.get("PATH", "")
    cmd = [qemu, "-avd", avd, "-no-snapshot", "-no-boot-anim", "-no-window", "-gpu", "swiftshader_indirect"]
    subprocess.Popen(cmd, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, env=env)
    deadline = time.time() + 240
    while time.time() < deadline:
        if devices():
            boot = adb("shell", "getprop", "sys.boot_completed")
            if boot.strip() == "1":
                return devices()[0], True
        time.sleep(3)
    raise RuntimeError("emulator boot timeout")


def parse_androidtest_xml():
    pattern = os.path.join(REPO, "androidApp", "build", "outputs", "androidTest-results", "**", "TEST-*.xml")
    files = sorted(glob.glob(pattern, recursive=True))
    suites = []
    total = failures = errors = skipped = 0
    for f in files:
        root = ET.parse(f).getroot()
        t = int(root.attrib.get("tests", 0))
        fa = int(root.attrib.get("failures", 0))
        er = int(root.attrib.get("errors", 0))
        sk = int(root.attrib.get("skipped", 0))
        total += t
        failures += fa
        errors += er
        skipped += sk
        suites.append({
            "file": os.path.relpath(f, REPO).replace("\\", "/"),
            "name": root.attrib.get("name", ""),
            "tests": t, "failures": fa, "errors": er, "skipped": sk,
            "cases": [c.attrib.get("name", "") for c in root.iter("testcase")],
        })
    return suites, total, failures, errors, skipped


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--apk", required=True)
    ap.add_argument("--avd", default="Medium_Phone")
    ap.add_argument("--headless", action="store_true")
    ap.add_argument("--keep-emulator", action="store_true")
    ap.add_argument("--skip-instrumentation", action="store_true")
    ap.add_argument("--gradle", default=os.path.join(REPO, "gradlew.bat"))
    args = ap.parse_args()

    os.makedirs(EVIDENCE_DIR, exist_ok=True)
    apk = os.path.abspath(args.apk)
    result = {
        "generatedAt": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
        "apk": apk,
        "avd": args.avd,
        "instrumentationStatus": "NOT_RUN",
    }
    serial, started = ensure_emulator(args.avd, args.headless)
    result["emulatorStartedByScript"] = started
    result["serial"] = serial
    # 与本机真实网络证据一致：模拟器经宿主 10.0.2.2:7897 代理出网（非大陆直连），
    # 并保证 SystemUI 完成启动后再安装/首屏截图，避免冷启动 ANR 干扰首屏 Activity 判定。
    adb("shell", "settings", "put", "global", "http_proxy", "10.0.2.2:7897")
    result["emulatorHttpProxy"] = "10.0.2.2:7897"
    time.sleep(5)
    result["androidRelease"] = adb("shell", "getprop", "ro.build.version.release")
    result["sdkInt"] = adb("shell", "getprop", "ro.build.version.sdk")

    code, badging = run([AAPT2, "dump", "badging", apk], timeout=60)
    pkg_line = next((l for l in badging.splitlines() if l.startswith("package:")), "")
    m = re.search(r"versionName='([^']*)'", pkg_line)
    result["aapt2Exit"] = code
    result["packageLine"] = pkg_line
    result["versionName"] = m.group(1) if m else ""
    code, sign_out = run([APKSIGNER, "verify", "--verbose", apk], timeout=60)
    result["apksignerExit"] = code
    result["apksignerVerify"] = sign_out.strip()
    result["signatureVerifies"] = "Verifies" in sign_out
    result["v2Scheme"] = "Verified using v2 scheme (APK Signature Scheme v2): true" in sign_out

    adb("uninstall", PKG)
    code, install_out = run([ADB, "install", "-r", apk], timeout=180)
    result["installExit"] = code
    result["installOutput"] = install_out.strip()
    adb("shell", "pm", "clear", PKG)
    adb("shell", "am", "start", "-n", PKG + "/.MainActivity")
    time.sleep(6)
    shot = os.path.join(EVIDENCE_DIR, "emulator-v5-first-install.png")
    adb("shell", "screencap", "-p", "/data/local/tmp/k628_first.png")
    adb("pull", "/data/local/tmp/k628_first.png", shot)
    result["firstInstallScreenshot"] = os.path.relpath(shot, REPO).replace("\\", "/") if os.path.exists(shot) else ""
    result["firstLaunchTopActivity"] = (
        adb_shell('dumpsys window | grep -E "mCurrentFocus|mFocusedApp"')
        or adb_shell('dumpsys activity activities | grep -E "ResumedActivity|topResumedActivity"')
    )

    if args.skip_instrumentation or not os.path.exists(INSTRUMENTED_TEST):
        result["instrumentationStatus"] = "NOT_RUN"
        result["instrumentationNote"] = (
            "K628PlaybackInstrumentedTest.kt 不存在或 --skip-instrumentation 指定；未伪造任何 PASS"
        )
    else:
        adb("shell", "rm -f /sdcard/Android/media/" + PKG + "/additional_test_output/k628-instrumented/*.json")
        env = dict(os.environ)
        if os.path.isdir(r"C:/Users/alum/.gradle/jdks/jdk-25.0.5.1+2"):
            env.setdefault("JAVA_HOME", r"C:/Users/alum/.gradle/jdks/jdk-25.0.5.1+2")
        code, out = run([args.gradle, ":androidApp:connectedDebugAndroidTest",
                         "-Pandroid.testInstrumentationRunnerArguments.class=org.feeluown.mobile.K628PlaybackInstrumentedTest",
                         "--no-daemon", "--max-workers=1",
                         "-Dorg.gradle.jvmargs=-Xmx1600m -XX:MaxMetaspaceSize=512m -XX:+UseSerialGC",
                         "-Dkotlin.daemon.jvmargs=-Xmx1024m",
                         "-Dkotlin.compiler.execution.strategy=in-process"],
                        timeout=3600, cwd=REPO, env=env)
        log_path = os.path.join(REPO, "build", "k6-28-logs", "emulator-connectedDebugAndroidTest.log")
        os.makedirs(os.path.dirname(log_path), exist_ok=True)
        open(log_path, "w", encoding="utf-8").write(out)
        suites, total, failures, errors, skipped = parse_androidtest_xml()
        result["instrumentationStatus"] = "PASS" if code == 0 and total > 0 and failures == 0 and errors == 0 else "FAIL"
        result["connectedAndroidTestExit"] = code
        result["log"] = os.path.relpath(log_path, REPO).replace("\\", "/")
        result["suites"] = suites
        result["tests"] = total
        result["failures"] = failures
        result["errors"] = errors
        result["skipped"] = skipped
        # 严禁回退读取历史归档 XML 或历史断言载荷冒充本轮 PASS；
        # connectedAndroidTest 失败时如实保留 tests=0 与 instrumentationStatus=FAIL。
        if code == 0 and total > 0 and failures == 0 and errors == 0:
            import shutil as _shutil
            fresh_xml = glob.glob(os.path.join(
                REPO, "androidApp", "build", "outputs", "androidTest-results", "connected", "debug", "TEST-*.xml"))
            if fresh_xml:
                _shutil.copy2(fresh_xml[0], os.path.join(EVIDENCE_DIR, "instrumented-TEST-XML.xml"))
        result["suites"] = suites
        result["tests"] = total
        result["failures"] = failures
        result["errors"] = errors
        result["skipped"] = skipped

    # 仪器化断言数值写入 AndroidJUnitRunner additionalTestOutputDir，
    # 由 Gradle 在卸载被测 APK 前拉回 androidTest-results，此处同时尝试设备直拉兜底。
    local_inst = os.path.join(REPO, "build", "k6-28-logs", "instrumented-payloads")
    import shutil as _shutil
    _shutil.rmtree(local_inst, ignore_errors=True)
    os.makedirs(local_inst, exist_ok=True)
    inst_dir = "/sdcard/Android/media/" + PKG + "/additional_test_output/k628-instrumented"
    for name in [os.path.basename(x).strip() for x in adb("shell", "ls", inst_dir).splitlines() if x.strip().endswith(".json")]:
        adb("pull", inst_dir + "/" + name, os.path.join(local_inst, name))
    payload_files = sorted(set(
        glob.glob(
            os.path.join(REPO, "androidApp", "build", "outputs",
                         "connected_android_test_additional_output", "**",
                         "k628-instrumented", "*.json"),
            recursive=True,
        )
        + glob.glob(
            os.path.join(REPO, "androidApp", "build", "outputs", "androidTest-results", "**",
                         "k628-instrumented", "*.json"),
            recursive=True,
        )
        + glob.glob(os.path.join(local_inst, "*.json"))
    ))
    payload_files = sorted(set(payload_files))
    merged = {}
    for path in payload_files:
        try:
            data = json.load(open(path, encoding="utf-8"))
            merged[os.path.basename(path)[:-5]] = data
            if result.get("instrumentationStatus") == "PASS" and os.path.basename(path).startswith("v"):
                _shutil.copy2(path, os.path.join(EVIDENCE_DIR, os.path.basename(path)))
        except Exception as exc:
            merged[os.path.basename(path)[:-5]] = {"parseError": str(exc)}
    result["instrumentedPayloadFiles"] = [os.path.basename(p) for p in payload_files]
    result["instrumentedAssertions"] = merged
    if result.get("instrumentationStatus") == "PASS":
        expected_v = [
            "v1_searchAndClickSameSong_startsWithinBudgetAndProgressesSmoothly",
            "v2_singleRepeat_seeksToTailAndWrapsToStartOfSameTrack",
            "v3a_naturalEndAdvance_advancesExactlyOnceWithMeasuredGap",
            "v3b_naturalEnd_skipsConfirmedNoSource_andStopsAfterConsecutiveFailures",
            "v4_backgroundAndScreenOff_naturalAdvanceAndRepeatSwitchSurvive",
        ]
        missing_or_failed = [k for k in expected_v if not (merged.get(k, {}).get("pass") is True)]
        if missing_or_failed:
            result["instrumentationStatus"] = "FAIL"
            result["instrumentationNote"] = "断言载荷缺失或未通过: " + ", ".join(missing_or_failed)

    # 仪器化在真实断言点截取的 PNG 同样由 Gradle 拉回 additionalTestOutputDir，逐张复制到证据目录。
    png_files = sorted(set(glob.glob(
        os.path.join(REPO, "androidApp", "build", "outputs",
                     "connected_android_test_additional_output", "**",
                     "k628-instrumented", "*.png"),
        recursive=True,
    )))
    screenshots = []
    import shutil
    for src in png_files:
        dst = os.path.join(EVIDENCE_DIR, os.path.basename(src))
        shutil.copy2(src, dst)
        screenshots.append(os.path.relpath(dst, REPO).replace("\\", "/"))
    for existing in sorted(glob.glob(os.path.join(EVIDENCE_DIR, "emulator-*.png"))):
        rel = os.path.relpath(existing, REPO).replace("\\", "/")
        if rel not in screenshots:
            screenshots.append(rel)
    result["screenshots"] = screenshots

    adb("shell", "input", "keyevent", "KEYCODE_WAKEUP")
    if args.keep_emulator:
        result["emulatorFinalState"] = "kept serial=" + serial
    else:
        adb("emu", "kill")
        result["emulatorFinalState"] = "killed via adb emu kill"

    out_path = os.path.join(EVIDENCE_DIR, "emulator-instrumented-results.json")
    with open(out_path, "w", encoding="utf-8") as fh:
        json.dump(result, fh, ensure_ascii=False, indent=2)
    print(json.dumps(result, ensure_ascii=False, indent=2))
    return 0


if __name__ == "__main__":
    sys.exit(main())
