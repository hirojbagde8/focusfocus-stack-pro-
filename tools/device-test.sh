#!/usr/bin/env bash
# Runs the instrumented tests on the connected device and collects screenshots and logs in test-output/.
set -u
PKG=io.github.hirojbagde8.focusstackpro
mkdir -p test-output
adb install -r -g app/build/outputs/apk/debug/app-debug.apk
adb install -r -g app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb logcat -c
adb shell am instrument -w "$PKG.test/androidx.test.runner.AndroidJUnitRunner" | tee test-output/result.txt
adb logcat -d > test-output/logcat.txt
adb pull "/sdcard/Android/data/$PKG/files/test-output/." test-output/ || true
grep -E "FocusStackTest|FocusStackPro|CameraController|AndroidRuntime" test-output/logcat.txt | tail -80
grep -q "^OK (" test-output/result.txt
