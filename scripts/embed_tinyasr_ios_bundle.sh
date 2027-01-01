#!/usr/bin/env bash
# Embeds optional zero-dependency TinyAsr.framework (Apache-2.0) and local 31-MB
# TinyASR-DACH v2 model bundle into OpenDictateiOS.app when present on the build host.
# Exits 0 cleanly on lightweight CI runners where local native/model artifacts are absent.

set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

if [[ -z "${TARGET_BUILD_DIR:-}" || -z "${UNLOCALIZED_RESOURCES_FOLDER_PATH:-}" ]]; then
  echo "embed_tinyasr_ios_bundle.sh must run inside an Xcode build phase." >&2
  exit 1
fi

PLATFORM="${PLATFORM_NAME:-iphonesimulator}"
if [[ "$PLATFORM" == "iphoneos" ]]; then
  RUST_TARGET="aarch64-apple-ios"
  MIN_FLAG="-mios-version-min=${IPHONEOS_DEPLOYMENT_TARGET:-18.0}"
else
  RUST_TARGET="aarch64-apple-ios-sim"
  MIN_FLAG="-miphonesimulator-version-min=${IPHONEOS_DEPLOYMENT_TARGET:-18.0}"
fi

STATIC_LIB="$ROOT/.build/tinyasr-native/ios/$RUST_TARGET/libtinyasr.a"
if [[ ! -f "$STATIC_LIB" ]] && command -v cargo >/dev/null 2>&1 && command -v rustup >/dev/null 2>&1; then
  if rustup target list --installed 2>/dev/null | grep -qx "$RUST_TARGET"; then
    "$ROOT/scripts/build_tinyasr_native.sh" --if-available --ios-out "$ROOT/.build/tinyasr-native/ios"
  fi
fi

if [[ -f "$STATIC_LIB" ]]; then
  FW_ROOT="${TARGET_BUILD_DIR}/${FRAMEWORKS_FOLDER_PATH:-OpenDictateiOS.app/Frameworks}/TinyAsr.framework"
  mkdir -p "$FW_ROOT"
  xcrun --sdk "$PLATFORM" clang \
    -dynamiclib \
    -arch arm64 \
    "$MIN_FLAG" \
    -Wl,-force_load,"$STATIC_LIB" \
    -install_name "@rpath/TinyAsr.framework/TinyAsr" \
    -o "$FW_ROOT/TinyAsr"

  cat > "$FW_ROOT/Info.plist" << 'PLIST'
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
  <key>CFBundleDevelopmentRegion</key>
  <string>en</string>
  <key>CFBundleExecutable</key>
  <string>TinyAsr</string>
  <key>CFBundleIdentifier</key>
  <string>app.opendictate.ios.tinyasr</string>
  <key>CFBundleInfoDictionaryVersion</key>
  <string>6.0</string>
  <key>CFBundleName</key>
  <string>TinyAsr</string>
  <key>CFBundlePackageType</key>
  <string>FMWK</string>
  <key>CFBundleShortVersionString</key>
  <string>2.0.0</string>
  <key>CFBundleVersion</key>
  <string>2</string>
  <key>MinimumOSVersion</key>
  <string>18.0</string>
</dict>
</plist>
PLIST

  SIGN_ID="${EXPANDED_CODE_SIGN_IDENTITY:--}"
  if [[ -z "$SIGN_ID" ]]; then SIGN_ID="-"; fi
  /usr/bin/codesign --force --sign "$SIGN_ID" --timestamp=none "$FW_ROOT"
  echo "tinyasr-ios: embedded signed TinyAsr.framework ($PLATFORM / $RUST_TARGET)"
else
  echo "tinyasr-ios: $STATIC_LIB not present; skipping optional TinyAsr.framework embed."
fi

MODEL_DST="${TARGET_BUILD_DIR}/${UNLOCALIZED_RESOURCES_FOLDER_PATH}/TinyASRModels"
STAGING_V2="${OPENDICTATE_TINYASR_IOS_MODEL_DIR:-$HOME/opendictate-models/release-staging-tinyasr-dach-v2/github-release}"
ASR_SRC=""
VAD_SRC=""

if [[ -f "$STAGING_V2/opendictate-tinyasr-dach-v2.tzf.gz" && -f "$STAGING_V2/silero_vad.onnx" ]]; then
  ASR_SRC="$STAGING_V2/opendictate-tinyasr-dach-v2.tzf.gz"
  VAD_SRC="$STAGING_V2/silero_vad.onnx"
elif [[ -f "$HOME/opendictate-models/opendictate-tinyasr-dach-pro-v2/opendictate-tinyasr-dach-allrounder-31mb.tzf.gz" && -f "$HOME/opendictate-models/tinyasr-dach-phase0-bench/models/silero_vad.onnx" ]]; then
  ASR_SRC="$HOME/opendictate-models/opendictate-tinyasr-dach-pro-v2/opendictate-tinyasr-dach-allrounder-31mb.tzf.gz"
  VAD_SRC="$HOME/opendictate-models/tinyasr-dach-phase0-bench/models/silero_vad.onnx"
fi

if [[ -n "$ASR_SRC" && -n "$VAD_SRC" ]]; then
  mkdir -p "$MODEL_DST"
  cp -f "$ASR_SRC" "$MODEL_DST/opendictate-tinyasr-dach-v2.tzf.gz"
  cp -f "$VAD_SRC" "$MODEL_DST/silero_vad.onnx"
  echo "tinyasr-ios: bundled 31-MB TinyASR-DACH v2 + Silero VAD into TinyASRModels/"
else
  echo "tinyasr-ios: local v2 model staging not present; skipping optional model bundle."
fi
