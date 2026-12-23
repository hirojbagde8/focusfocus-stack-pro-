#!/usr/bin/env bash
# Tests the app on the connected device or emulator. Screenshots and logs end up in test-output/.
# usage: device-test.sh DIR   where DIR holds app-debug.apk, app-debug-androidTest.apk and FocusStackPro.apk
set -u
DIR=${1:?folder with the APKs}
PKG=io.github.hirojbagde8.focusstackpro
mkdir -p test-output

adb install -r -g "$DIR/app-debug.apk"
adb install -r -g "$DIR/app-debug-androidTest.apk"
adb logcat -c
adb shell am instrument -w "$PKG.test/androidx.test.runner.AndroidJUnitRunner" | tee test-output/result.txt
adb logcat -d > test-output/logcat.txt
adb pull "/sdcard/Android/data/$PKG/files/test-output/." test-output/ || true
grep -E "FocusStackTest|FocusStackPro|CameraController|AndroidRuntime" test-output/logcat.txt | tail -80
grep -q "^OK (" test-output/result.txt || exit 1

# The release build is shrunk, so check that exact file too: open it and take a bracket with the volume key.
adb uninstall "$PKG.test"; adb uninstall "$PKG"
adb install -g "$DIR/FocusStackPro.apk" || exit 1
adb logcat -b all -c
adb shell am start -W -n "$PKG/.MainActivity"
sleep 8
adb shell input keyevent KEYCODE_VOLUME_DOWN
for _ in $(seq 60); do
  sleep 3
  if adb shell uiautomator dump /sdcard/ui.xml > /dev/null 2>&1 && adb shell cat /sdcard/ui.xml | grep -q "Stack again"; then found=1; break; fi
done
adb exec-out screencap -p > test-output/release_build.png
adb logcat -d > test-output/logcat-release.txt
adb logcat -b crash -d | tail -60
grep -E "FocusStackPro|CameraController|focusstackpro.*(died|killed|crash)" test-output/logcat-release.txt | tail -30
if [ -z "${found:-}" ]; then echo "The release build did not finish a stack"; exit 1; fi
if grep -q "FATAL EXCEPTION" test-output/logcat-release.txt; then exit 1; fi
echo "Release build finished a stack"
