#!/usr/bin/env bash
# Tests the app on the connected device or emulator. Screenshots and logs end up in test-output/.
# usage: device-test.sh DIR   where DIR holds app-debug.apk, app-debug-androidTest.apk and FocusStackPro.apk
set -u
DIR=${1:?folder with the APKs}
PKG=io.github.hirojbagde8.focusstackpro
mkdir -p test-output
# A slow emulator's home screen can hang and put a system message over the app, which swallows key presses.
adb shell settings put global hide_error_dialogs 1

adb install -r -g "$DIR/app-debug.apk"
adb install -r -g "$DIR/app-debug-androidTest.apk"
adb logcat -c
adb shell am instrument -w "$PKG.test/androidx.test.runner.AndroidJUnitRunner" | tee test-output/result.txt
adb logcat -d > test-output/logcat.txt
adb pull "/sdcard/Android/data/$PKG/files/test-output/." test-output/ || true
grep -E "FocusStackTest|FocusStackPro|CameraController|AndroidRuntime" test-output/logcat.txt | tail -80
if ! grep -q "^OK (" test-output/result.txt; then
  adb logcat -b crash -d | tail -80
  exit 1
fi

# The release build is shrunk, so check that exact file too: open it and take a bracket with the volume key.
adb uninstall "$PKG.test"; adb uninstall "$PKG"
adb install -g "$DIR/FocusStackPro.apk" || exit 1
adb logcat -b all -c
for round in 1 2 3 4 5; do
  adb shell am start -W -n "$PKG/.MainActivity" > /dev/null
  sleep 7
  adb shell input keyevent KEYCODE_VOLUME_DOWN
  found=
  pressed=
  for _ in $(seq 40); do
    sleep 3
    # The emulated camera never blurs, so the app can take the subject for too close. It then asks to press again.
    if [ -z "$pressed" ] && adb logcat -d | grep -q "Told the user: Too close"; then
      echo "Round $round: the app said the subject is too close, pressing again"
      pressed=1
      adb shell input keyevent KEYCODE_VOLUME_DOWN
    fi
    if adb shell uiautomator dump /sdcard/ui.xml > /dev/null 2>&1 && adb shell cat /sdcard/ui.xml | grep -q "Restack"; then found=1; break; fi
  done
  adb exec-out screencap -p > test-output/release_build.png
  if [ -z "$found" ] || [ -n "$(adb logcat -b crash -d | grep "$PKG")" ]; then
    adb logcat -b crash -d | tail -80
    adb logcat -d | grep -E "AppViewModel|FocusStackPro|CameraController|focusstackpro.*(died|killed|crash)" | tail -30
    echo "The release build failed in round $round"
    exit 1
  fi
  echo "Release build finished stack $round"
  adb logcat -b all -c
  adb shell am force-stop "$PKG"
done
