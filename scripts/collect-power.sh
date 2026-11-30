#!/usr/bin/env bash
set -euo pipefail
out=${1:?Usage: collect-power.sh OUTPUT_DIRECTORY}
mkdir -p "$out"
adb get-state >/dev/null
adb shell date > "$out/device-time.txt"
adb shell getprop ro.build.fingerprint > "$out/build.txt"
adb shell dumpsys battery > "$out/battery.txt"
adb shell dumpsys batterystats --charged org.openride.app > "$out/batterystats.txt"
adb shell dumpsys bluetooth_manager > "$out/bluetooth.txt"
adb shell dumpsys deviceidle > "$out/deviceidle.txt"
adb shell dumpsys activity services org.openride.app > "$out/services.txt"
adb shell dumpsys package org.openride.app > "$out/package.txt"
printf 'Power diagnostic data: %s\n' "$out"
