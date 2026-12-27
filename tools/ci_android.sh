#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Runs on a dedicated Linux CI runner with KVM and an installed API 35 image.
set -euo pipefail
cd "$(dirname "$0")/.."
mkdir -p build/android-integration
AVD=protect-ci
SDK="${ANDROID_HOME:?ANDROID_HOME is required}"
ADB="$SDK/platform-tools/adb"
EMU="$SDK/emulator/emulator"
export ANDROID_SERIAL=emulator-5554
printf 'no\n' | avdmanager create avd --force --name "$AVD" --package 'system-images;android-35;google_apis;x86_64'
"$EMU" -avd "$AVD" -port 5554 -no-window -no-snapshot -no-boot-anim -no-audio -gpu swiftshader_indirect \
  >build/android-integration/emulator.log 2>&1 &
emulator_pid=$!
cleanup() {
  timeout 15 "$ADB" logcat -d -t 3000 >build/android-integration/logcat.log 2>&1 || true
  timeout 15 "$ADB" emu kill || true
  kill "$emulator_pid" 2>/dev/null || true
}
trap cleanup EXIT
timeout 180 "$ADB" wait-for-device
for attempt in $(seq 1 90); do
  if [[ "$(timeout 10 "$ADB" shell getprop sys.boot_completed | tr -d '\r' || true)" == 1 ]]; then break; fi
  if ! kill -0 "$emulator_pid" 2>/dev/null; then echo 'Emulator exited before boot' >&2; exit 1; fi
  if [[ "$attempt" == 90 ]]; then echo 'Android did not boot' >&2; exit 1; fi
  sleep 2
done
"$ADB" shell input keyevent 82
"$ADB" shell wm dismiss-keyguard || true
args=()
if [[ "${PROTECT_SOAK:-0}" == 1 ]]; then args+=(--soak); fi
python3 tools/test_android.py --serial "$ANDROID_SERIAL" "${args[@]}"
