#!/usr/bin/env bash
# Runs inside the CI emulator: installs the check build, hands it a sample magazine,
# converts it in Quick mode and checks that articles come out.
set -uo pipefail
PKG=com.yesvarun.patrika.check
APK=$(ls build/outputs/apk/debug/*.apk | head -1)
adb install -r "$APK"
adb push selftest/sample.pdf /data/local/tmp/sample.pdf
adb shell "run-as $PKG sh -c 'mkdir -p cache/shared && cat /data/local/tmp/sample.pdf > cache/shared/current.pdf'"
adb logcat -c
adb shell am start -n $PKG/com.yesvarun.patrika.MainActivity --ez selftest true --es selftest_share "Sample magazine.pdf"
sleep 95
adb exec-out screencap -p > /tmp/screen.png || true
adb logcat -d > /tmp/logcat.txt
echo "===== self-test"
grep -E "PatrikaSelfTest" /tmp/logcat.txt | tail -20
echo "===== page console errors"
grep -E "chromium.*(Uncaught|ERROR|Error)" /tmp/logcat.txt | tail -20
echo "===== crashes"
grep -E "FATAL EXCEPTION|AndroidRuntime: " /tmp/logcat.txt | tail -20
PID=$(adb shell pidof $PKG || true); echo "pid=$PID"
ok=1
[ -n "$PID" ] || { echo "FAIL: app is not running"; ok=0; }
grep -q "PatrikaSelfTest: PAGE \"boot=true" /tmp/logcat.txt || { echo "FAIL: the page did not start"; ok=0; }
grep -E "PatrikaSelfTest: PAGE .*arts=[1-9]" /tmp/logcat.txt >/dev/null || { echo "FAIL: the sample magazine was not converted"; ok=0; }
[ $ok = 1 ] && echo "CHECK PASSED" || exit 1
