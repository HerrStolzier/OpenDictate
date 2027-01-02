#!/usr/bin/env bash
# Builds zero-dependency TinyASR native libraries (Apache-2.0) from third_party/tinyasr{,-jni}
# for host (macOS/Linux JVM + dlopen), Android JNI (arm64-v8a / x86_64), and iOS staticlibs.
#
# If Cargo or an optional cross-target/NDK is absent (for example on lightweight CI runners),
# `--if-available` exits 0 cleanly without producing artifacts.

set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
JNI_MANIFEST="$ROOT/third_party/tinyasr-jni/Cargo.toml"
CORE_MANIFEST="$ROOT/third_party/tinyasr/Cargo.toml"

IF_AVAILABLE=0
BUILD_HOST=0
ANDROID_OUT=""
IOS_OUT=""
WINDOWS_OUT=""

while [[ $# -gt 0 ]]; do
  case "$1" in
    --if-available)
      IF_AVAILABLE=1
      shift
      ;;
    --host)
      BUILD_HOST=1
      shift
      ;;
    --android-out)
      ANDROID_OUT="$2"
      shift 2
      ;;
    --ios-out)
      IOS_OUT="$2"
      shift 2
      ;;
    --windows-out)
      WINDOWS_OUT="$2"
      shift 2
      ;;
    *)
      echo "Unknown argument: $1" >&2
      echo "Usage: $0 [--if-available] [--host] [--android-out DIR] [--ios-out DIR] [--windows-out DIR]" >&2
      exit 2
      ;;
  esac
done

if [[ "$BUILD_HOST" -eq 0 && -z "$ANDROID_OUT" && -z "$IOS_OUT" && -z "$WINDOWS_OUT" ]]; then
  BUILD_HOST=1
fi

if ! command -v cargo >/dev/null 2>&1; then
  if [[ "$IF_AVAILABLE" -eq 1 ]]; then
    echo "tinyasr-native: cargo not installed; skipping optional native build."
    exit 0
  fi
  echo "cargo is required to build TinyASR native libraries." >&2
  exit 1
fi

if [[ "$BUILD_HOST" -eq 1 ]]; then
  HOST_OUT="$ROOT/.build/tinyasr-native/host"
  mkdir -p "$HOST_OUT"
  cargo build --release --manifest-path "$JNI_MANIFEST"
  JNI_TARGET_DIR="$ROOT/third_party/tinyasr-jni/target/release"
  for ext in dylib so dll; do
    for candidate in "$JNI_TARGET_DIR/libopendictate_tinyasr_jni.$ext" "$JNI_TARGET_DIR/opendictate_tinyasr_jni.$ext"; do
      if [[ -f "$candidate" ]]; then
        cp "$candidate" "$HOST_OUT/"
      fi
    done
  done
  cp "$ROOT/third_party/tinyasr/include/tinyasr.h" "$HOST_OUT/"
  cp "$ROOT/third_party/tinyasr/include/tinylid.h" "$HOST_OUT/"
fi

find_android_ndk() {
  if [[ -n "${ANDROID_NDK_HOME:-}" && -d "$ANDROID_NDK_HOME" ]]; then
    printf '%s\n' "$ANDROID_NDK_HOME"
    return 0
  fi
  local roots=(
    "${ANDROID_HOME:-}"
    "${ANDROID_SDK_ROOT:-}"
    "/opt/homebrew/share/android-commandlinetools"
    "$HOME/Library/Android/sdk"
    "$HOME/Android/Sdk"
  )
  for sdk in "${roots[@]}"; do
    [[ -n "$sdk" && -d "$sdk/ndk" ]] || continue
    local latest
    latest="$(find "$sdk/ndk" -mindepth 1 -maxdepth 1 -type d | sort -V | tail -n 1)"
    if [[ -n "$latest" ]]; then
      printf '%s\n' "$latest"
      return 0
    fi
  done
  return 1
}

if [[ -n "$ANDROID_OUT" ]]; then
  NDK_DIR="$(find_android_ndk || true)"
  if [[ -z "$NDK_DIR" ]]; then
    if [[ "$IF_AVAILABLE" -eq 1 ]]; then
      echo "tinyasr-native: Android NDK not found; skipping optional JNI build."
      exit 0
    fi
    echo "Android NDK not found. Set ANDROID_NDK_HOME or install NDK via sdkmanager." >&2
    exit 1
  fi
  PREBUILT_BIN="$(find "$NDK_DIR/toolchains/llvm/prebuilt" -maxdepth 2 -type d -name bin | head -n 1)"
  INSTALLED_TARGETS="$(rustup target list --installed 2>/dev/null || true)"

  mkdir -p "$ANDROID_OUT"
  BUILT_ANY=0

  if grep -qx "aarch64-linux-android" <<<"$INSTALLED_TARGETS"; then
    CC_ARM64="$PREBUILT_BIN/aarch64-linux-android29-clang"
    CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$CC_ARM64" \
      CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS="-C link-arg=-Wl,-z,max-page-size=16384" \
      CC_aarch64_linux_android="$CC_ARM64" \
      cargo build --release --manifest-path "$JNI_MANIFEST" --target aarch64-linux-android
    mkdir -p "$ANDROID_OUT/arm64-v8a"
    cp "$ROOT/third_party/tinyasr-jni/target/aarch64-linux-android/release/libopendictate_tinyasr_jni.so" \
      "$ANDROID_OUT/arm64-v8a/libopendictate_tinyasr_jni.so"
    BUILT_ANY=1
  fi

  if grep -qx "x86_64-linux-android" <<<"$INSTALLED_TARGETS"; then
    CC_X64="$PREBUILT_BIN/x86_64-linux-android29-clang"
    CARGO_TARGET_X86_64_LINUX_ANDROID_LINKER="$CC_X64" \
      CARGO_TARGET_X86_64_LINUX_ANDROID_RUSTFLAGS="-C link-arg=-Wl,-z,max-page-size=16384" \
      CC_x86_64_linux_android="$CC_X64" \
      cargo build --release --manifest-path "$JNI_MANIFEST" --target x86_64-linux-android
    mkdir -p "$ANDROID_OUT/x86_64"
    cp "$ROOT/third_party/tinyasr-jni/target/x86_64-linux-android/release/libopendictate_tinyasr_jni.so" \
      "$ANDROID_OUT/x86_64/libopendictate_tinyasr_jni.so"
    BUILT_ANY=1
  fi

  if [[ "$BUILT_ANY" -eq 0 && "$IF_AVAILABLE" -eq 0 ]]; then
    echo "Neither aarch64-linux-android nor x86_64-linux-android Rust target is installed." >&2
    exit 1
  fi
fi

if [[ -n "$IOS_OUT" ]]; then
  INSTALLED_TARGETS="$(rustup target list --installed 2>/dev/null || true)"
  mkdir -p "$IOS_OUT"
  for ios_target in aarch64-apple-ios aarch64-apple-ios-sim; do
    if grep -qx "$ios_target" <<<"$INSTALLED_TARGETS"; then
      cargo build --release --manifest-path "$CORE_MANIFEST" --features c-api --target "$ios_target"
      mkdir -p "$IOS_OUT/$ios_target"
      cp "$ROOT/third_party/tinyasr/target/$ios_target/release/libtinyasr.a" "$IOS_OUT/$ios_target/libtinyasr.a"
    elif [[ "$IF_AVAILABLE" -eq 0 ]]; then
      echo "Missing Rust target $ios_target" >&2
      exit 1
    fi
  done
  cp "$ROOT/third_party/tinyasr/include/tinyasr.h" "$IOS_OUT/"
  cp "$ROOT/third_party/tinyasr/include/tinylid.h" "$IOS_OUT/"
fi

if [[ -n "$WINDOWS_OUT" ]]; then
  INSTALLED_TARGETS="$(rustup target list --installed 2>/dev/null || true)"
  if ! grep -qx "x86_64-pc-windows-gnu" <<<"$INSTALLED_TARGETS"; then
    if [[ "$IF_AVAILABLE" -eq 1 ]]; then
      echo "tinyasr-native: Rust target x86_64-pc-windows-gnu not installed; skipping Windows build."
      exit 0
    fi
    echo "Missing Rust target x86_64-pc-windows-gnu" >&2
    exit 1
  fi
  if ! command -v x86_64-w64-mingw32-gcc >/dev/null 2>&1; then
    if [[ "$IF_AVAILABLE" -eq 1 ]]; then
      echo "tinyasr-native: x86_64-w64-mingw32-gcc not installed; skipping Windows build."
      exit 0
    fi
    echo "x86_64-w64-mingw32-gcc is required for --windows-out (brew install mingw-w64)." >&2
    exit 1
  fi
  mkdir -p "$WINDOWS_OUT"
  CARGO_TARGET_X86_64_PC_WINDOWS_GNU_LINKER="x86_64-w64-mingw32-gcc" \
    cargo build --release --manifest-path "$JNI_MANIFEST" --target x86_64-pc-windows-gnu
  cp "$ROOT/third_party/tinyasr-jni/target/x86_64-pc-windows-gnu/release/opendictate_tinyasr_jni.dll" \
    "$WINDOWS_OUT/opendictate_tinyasr_jni.dll"
  cp "$ROOT/third_party/tinyasr/include/tinyasr.h" "$WINDOWS_OUT/"
  cp "$ROOT/third_party/tinyasr/include/tinylid.h" "$WINDOWS_OUT/"
fi
