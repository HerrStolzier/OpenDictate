#!/usr/bin/env bash
# Comprehensive, strict real-device Android keyboard E2E test runner (Mac mini + Pixel via adb).
# Fails loudly unless ALL 7 checks genuinely pass on physical hardware:
#   1. Offline JVM unit tests (50-case DACH replay, 300-trial swipe & latency guard)
#   2. Android instrumented KeyboardE2ETest (geometry, fullscreen-blowup guard, real APK assets,
#      hold-delete, swipe-delete, Spacebar cursor slide, one-handed mode, swipe traces, MainActivity)
#   3. Live IME activation + focusing exact EditText via UIAutomator (no blind coordinates!)
#   4. Live IME geometry + screenshot pixel check (rejects fullscreen blowup & hidden/clipped IME!)
#   5. Live typing roundtrip into EditText + real hold-to-repeat Backspace deletion check
#   6. Frame-timing latency assertion via `dumpsys gfxinfo` (rejects UI jank/freezes!)
#   7. Crash / ANR check via `adb logcat -b crash`
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
OUT_DIR="${1:-$ROOT_DIR/.e2e-android-artifacts}"
VERIFIER="$ROOT_DIR/scripts/verify-android-e2e.py"
mkdir -p "$OUT_DIR"

if command -v git >/dev/null 2>&1 && git -C "$ROOT_DIR" rev-parse --short HEAD >/dev/null 2>&1; then
  GIT_SHA="$(git -C "$ROOT_DIR" rev-parse --short HEAD)"
  GIT_SUBJ="$(git -C "$ROOT_DIR" log -1 --pretty=%s)"
  GIT_DIRTY="$(git -C "$ROOT_DIR" status --porcelain | wc -l | tr -d ' ')"
  echo "==> [0/7] Repo revision: $GIT_SHA ($GIT_SUBJ) [uncommitted files: $GIT_DIRTY]"
fi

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

echo "==> [1/7] Running JVM unit tests + DACH replay & swipe benchmarks + latency guard"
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

# Always pin ANDROID_SERIAL (preferring USB) so wireless adb flickering never breaks commands.
if [[ -z "${ANDROID_SERIAL:-}" ]]; then
  USB_SERIAL="$(adb devices | awk 'NR>1 && $2=="device" && $1 !~ /:/ {print $1; exit}')"
  if [[ -n "$USB_SERIAL" ]]; then
    export ANDROID_SERIAL="$USB_SERIAL"
  else
    export ANDROID_SERIAL="$(adb devices | awk 'NR>1 && $2=="device" {print $1; exit}')"
  fi
  echo "    Selected adb device: $ANDROID_SERIAL"
fi

echo "==> [2/7] Installing debug APK + AndroidTest APK on $ANDROID_SERIAL"
adb install -r "$ROOT_DIR/android/app/build/outputs/apk/debug/app-debug.apk"
adb install -r "$ROOT_DIR/android/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk"

echo "==> [3/7] Running instrumented KeyboardE2ETest on physical device"
adb shell am instrument -w -r \
  -e class app.opendictate.android.KeyboardE2ETest \
  app.opendictate.android.test/androidx.test.runner.AndroidJUnitRunner \
  | tee "$OUT_DIR/instrument.log"
grep -q "OK (" "$OUT_DIR/instrument.log"

echo "==> [4/7] Launching MainActivity, activating OpenDictate IME & locating test EditText"
adb logcat -c
adb shell dumpsys gfxinfo app.opendictate.android reset >/dev/null || true

# Launch MainActivity FIRST (never am force-stop after ime set — that kills OpenDictateImeService
# and makes Android silently fall back to Gboard!).
adb shell am start -W -n app.opendictate.android/.ui.MainActivity --activity-clear-top >/dev/null
sleep 1.2
adb shell ime enable app.opendictate.android/.ime.OpenDictateImeService || true
adb shell ime set app.opendictate.android/.ime.OpenDictateImeService
sleep 0.5
adb shell wm size > "$OUT_DIR/wm_size.txt"
# Scroll to the bottom card where test_input_normal lives.
adb shell input swipe 500 2000 500 300 250
sleep 0.6
adb shell input swipe 500 2000 500 300 250
sleep 0.8

adb shell uiautomator dump /sdcard/od_before.xml >/dev/null
adb pull /sdcard/od_before.xml "$OUT_DIR/ui_before.xml" >/dev/null
FIELD_COORDS="$(python3 "$VERIFIER" find-node --xml "$OUT_DIR/ui_before.xml" --desc test_input_normal)"
read -r FIELD_X FIELD_Y <<< "$FIELD_COORDS"
echo "    Found test_input_normal at (${FIELD_X}, ${FIELD_Y})"
adb shell input tap "$FIELD_X" "$FIELD_Y"
sleep 1.5

echo "==> [5/7] Strictly verifying live IME height (no fullscreen blowup!) & screenshot pixels"
adb exec-out screencap -p > "$OUT_DIR/keyboard_main_activity.png"
adb shell dumpsys input_method > "$OUT_DIR/input_method.txt"
adb shell dumpsys window windows > "$OUT_DIR/window_dump.txt"
GEO_OUT="$(python3 "$VERIFIER" check-geometry \
  --wm-size "$OUT_DIR/wm_size.txt" \
  --input-method "$OUT_DIR/input_method.txt" \
  --windows "$OUT_DIR/window_dump.txt" \
  --screenshot "$OUT_DIR/keyboard_main_activity.png")"
echo "    $GEO_OUT"

# Parse live IME bounds so every simulated tap lands on REAL keys (never blind coords!).
IME_TOP="$(echo "$GEO_OUT" | sed -n 's/.*IME_TOP=\([0-9]*\).*/\1/p')"
IME_HEIGHT="$(echo "$GEO_OUT" | sed -n 's/.*IME_HEIGHT=\([0-9]*\).*/\1/p')"
SCREEN_W="$(echo "$GEO_OUT" | sed -n 's/.*SCREEN_W=\([0-9]*\).*/\1/p')"

echo "==> [6/7] Live typing roundtrip + hold-to-repeat Backspace + gfxinfo latency check"
# Strip is 0..16%, Row 0 center ~24%, Row 1 center ~41%, Row 2 (Backspace on far right) ~63% (works with/without number row).
ROW1_Y=$((IME_TOP + IME_HEIGHT * 24 / 100))
ROW2_Y=$((IME_TOP + IME_HEIGHT * 41 / 100))
BACKSPACE_X=$((SCREEN_W * 92 / 100))
BACKSPACE_Y=$((IME_TOP + IME_HEIGHT * 63 / 100))

# Tap 8 real letter keys across rows 1 and 2.
for frac in 18 28 38 48 58 68 32 42; do
  adb shell input tap $((SCREEN_W * frac / 100)) "$ROW1_Y"
done
for frac in 22 44 62; do
  adb shell input tap $((SCREEN_W * frac / 100)) "$ROW2_Y"
done
sleep 0.6
adb shell uiautomator dump /sdcard/od_after_type.xml >/dev/null
adb pull /sdcard/od_after_type.xml "$OUT_DIR/ui_after_type.xml" >/dev/null

# Hold Backspace for 850 ms (same start/end coords = real long press!) to prove hold-to-repeat deletes >= 3 chars.
adb shell input swipe "$BACKSPACE_X" "$BACKSPACE_Y" "$BACKSPACE_X" "$BACKSPACE_Y" 850
sleep 0.5
adb shell uiautomator dump /sdcard/od_after_delete.xml >/dev/null
adb pull /sdcard/od_after_delete.xml "$OUT_DIR/ui_after_delete.xml" >/dev/null

TYPING_OUT="$(python3 "$VERIFIER" check-typing \
  --before-xml "$OUT_DIR/ui_before.xml" \
  --after-type-xml "$OUT_DIR/ui_after_type.xml" \
  --after-delete-xml "$OUT_DIR/ui_after_delete.xml" \
  --desc test_input_normal)"
echo "    $TYPING_OUT"

adb shell dumpsys gfxinfo app.opendictate.android > "$OUT_DIR/gfxinfo.txt"
GFX_OUT="$(python3 "$VERIFIER" check-gfx --gfxinfo "$OUT_DIR/gfxinfo.txt" --max-p95-ms 45)"
echo "    $GFX_OUT"

echo "==> [7/7] Checking logcat for FATAL EXCEPTION / ANR"
adb logcat -d -b crash > "$OUT_DIR/crash.log" || true
if grep -qE "FATAL EXCEPTION|ANR in app\.opendictate\.android" "$OUT_DIR/crash.log"; then
  echo "ERROR: Crash or ANR detected! See $OUT_DIR/crash.log" >&2
  cat "$OUT_DIR/crash.log"
  exit 1
fi

echo ""
echo "✅ ALL 7 STRICT ANDROID E2E CHECKS PASSED!"
echo "   - Geometry: $GEO_OUT"
echo "   - Typing:   $TYPING_OUT"
echo "   - Frames:   $GFX_OUT"
echo "   - Evidence: $OUT_DIR/keyboard_main_activity.png"
