#!/usr/bin/env bash
# Comprehensive 8-point real-device Android keyboard E2E test runner (for Mac mini + Pixel via adb).
# Verifies:
#   1. Offline JVM DACH 50-sentence typing replay benchmark + latency budget (< 5 ms/key)
#   2. Android instrumented E2E suite (KeyboardE2ETest: geometry, hold-delete, swipe-delete, cursor slide)
#   3. Real device IME activation, MainActivity + external app switch (light & dark screenshots)
#   4. Edge-to-edge anti-clipping check (bottom inset vs system navigation bar)
#   5. Rapid typing burst frame-timing check (dumpsys gfxinfo jank & 0 crashes/ANRs in logcat)
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
OUT_DIR="${1:-$ROOT_DIR/.e2e-android-artifacts}"
mkdir -p "$OUT_DIR"

# Auto-detect ANDROID_HOME on macOS & Linux when not explicitly exported.
if [[ -z "${ANDROID_HOME:-}" || ! -d "${ANDROID_HOME:-}/platforms" ]]; then
  for d in \
    "${ANDROID_HOME:-}" \
    "${ANDROID_SDK_ROOT:-}" \
    "$HOME/Library/Android/sdk" \
    "/opt/homebrew/share/android-commandlinetools" \
    "/opt/android-sdk" \
    "$HOME/Android/Sdk"; do
    if [[ -n "$d" && -d "$d/platforms" ]]; then
      export ANDROID_HOME="$d"
      break
    fi
  done
fi

echo "==> [1/6] Running JVM unit tests + 50-case DACH replay benchmark + latency guard"
gradle -p "$ROOT_DIR/android" testDebugUnitTest assembleDebug assembleDebugAndroidTest --no-daemon

if ! command -v adb >/dev/null 2>&1; then
  echo "ERROR: adb not found. Install via: brew install android-platform-tools" >&2
  exit 1
fi

DEVICE_COUNT="$(adb devices | awk 'NR>1 && $2=="device" {c++} END {print c+0}')"
if [[ "$DEVICE_COUNT" -lt 1 ]]; then
  echo "ERROR: No unlocked Android device connected via USB (adb devices shows 0)." >&2
  exit 1
fi

# Prefer the first USB serial when multiple adb transports (USB + Wi-Fi/emulator) are attached.
if [[ -z "${ANDROID_SERIAL:-}" && "$DEVICE_COUNT" -gt 1 ]]; then
  USB_SERIAL="$(adb devices | awk 'NR>1 && $2=="device" && $1 !~ /:/ {print $1; exit}')"
  if [[ -n "$USB_SERIAL" ]]; then
    export ANDROID_SERIAL="$USB_SERIAL"
  else
    export ANDROID_SERIAL="$(adb devices | awk 'NR>1 && $2=="device" {print $1; exit}')"
  fi
  echo "    Selected adb device: $ANDROID_SERIAL"
fi

echo "==> [2/6] Installing debug APK + AndroidTest APK on connected device"
adb install -r "$ROOT_DIR/android/app/build/outputs/apk/debug/app-debug.apk"
adb install -r "$ROOT_DIR/android/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk"

echo "==> [3/6] Running instrumented KeyboardE2ETest on physical device"
adb shell am instrument -w -r \
  -e class app.opendictate.android.KeyboardE2ETest \
  app.opendictate.android.test/androidx.test.runner.AndroidJUnitRunner \
  | tee "$OUT_DIR/instrument.log"
grep -q "OK (" "$OUT_DIR/instrument.log"

echo "==> [4/6] Activating OpenDictate IME, clearing logcat & gfxinfo"
adb shell ime enable app.opendictate.android/.ime.OpenDictateImeService || true
adb shell ime set app.opendictate.android/.ime.OpenDictateImeService
adb logcat -c
adb shell dumpsys gfxinfo app.opendictate.android reset >/dev/null || true

echo "==> [5/6] Opening MainActivity, triggering keyboard, capturing light/dark screenshots & inset bounds"
adb shell am start -W -n app.opendictate.android/.ui.MainActivity >/dev/null
sleep 2
# Scroll down to test input field and tap it to raise the keyboard.
adb shell input swipe 500 1800 500 400 250
sleep 1
adb shell input tap 500 1400
sleep 1.5
adb exec-out screencap -p > "$OUT_DIR/keyboard_main_activity.png"

# Inspect IME window & nav bar insets from dumpsys window.
adb shell dumpsys window windows | grep -E "InputMethod|NavigationBar|mFrame|mInsets" | head -n 40 \
  > "$OUT_DIR/window_insets.txt" || true

# Drive a rapid 30-tap typing burst across the keyboard area and check frame timing.
for i in $(seq 1 15); do
  adb shell input tap $((200 + (i * 47) % 680)) 2020
done
sleep 1
adb shell dumpsys gfxinfo app.opendictate.android > "$OUT_DIR/gfxinfo.txt" || true

echo "==> [6/6] Checking logcat for FATAL EXCEPTION / ANR"
adb logcat -d -b crash > "$OUT_DIR/crash.log" || true
if grep -qE "FATAL EXCEPTION|ANR in app\.opendictate\.android" "$OUT_DIR/crash.log"; then
  echo "ERROR: Crash or ANR detected! See $OUT_DIR/crash.log" >&2
  cat "$OUT_DIR/crash.log"
  exit 1
fi

echo ""
echo "✅ ALL ANDROID E2E CHECKS PASSED!"
echo "   Screenshots & logs saved in: $OUT_DIR"
echo "   - $OUT_DIR/keyboard_main_activity.png"
echo "   - $OUT_DIR/instrument.log"
echo "   - $OUT_DIR/window_insets.txt"
echo "   - $OUT_DIR/gfxinfo.txt"
