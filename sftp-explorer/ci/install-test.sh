#!/usr/bin/env bash
set -euo pipefail
adb shell getprop ro.build.version.release
adb shell getprop ro.build.version.sdk
echo "Previous v0.1.1 install result:"
if adb install --no-streaming previous-sftp/app-debug.apk; then
  adb shell pm path com.meengook.sftpexplorer
  adb uninstall com.meengook.sftpexplorer
else
  echo "Previous APK failed; collecting package manager diagnostics"
  adb logcat -d -t 3000 | grep -Ei 'PackageManager|PackageParser|ApkSignatureVerifier|INSTALL_' | tail -100 || true
fi
echo "New v0.1.2 install result:"
adb install --no-streaming output/SFTP-Explorer-v0.1.2.apk
adb shell pm path com.meengook.sftpexplorer
adb shell am start -W -n com.meengook.sftpexplorer/.MainActivity
sleep 3
adb shell pidof com.meengook.sftpexplorer
adb shell dumpsys activity activities | grep -E 'mResumedActivity|topResumedActivity' || true
echo "Installation and launcher process checks passed."
