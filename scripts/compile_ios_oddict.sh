#!/usr/bin/env bash
# Compiles ios/Keyboard/dach-lexicon-v3.tsv.gz into a zero-copy mmap ODDC v1 binary
# (dach-v3.oddict) inside the app/extension bundle resources directory.

set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

if [[ -z "${TARGET_BUILD_DIR:-}" || -z "${UNLOCALIZED_RESOURCES_FOLDER_PATH:-}" ]]; then
  echo "compile_ios_oddict.sh must run inside an Xcode build phase." >&2
  exit 1
fi

TSV_GZ="$ROOT/ios/Keyboard/dach-lexicon-v3.tsv.gz"
if [[ ! -f "$TSV_GZ" ]]; then
  echo "compile_ios_oddict: $TSV_GZ not found; skipping oddict compilation."
  exit 0
fi

CACHE_DIR="$ROOT/.build/ios-oddict"
CACHED_ODDICT="$CACHE_DIR/dach-v3.oddict"
mkdir -p "$CACHE_DIR"

if [[ ! -f "$CACHED_ODDICT" || "$TSV_GZ" -nt "$CACHED_ODDICT" || "$ROOT/scripts/build_dach_lexicon_v3.py" -nt "$CACHED_ODDICT" ]]; then
  TMP_OUT="$CACHE_DIR/dach-v3.oddict.tmp.$$"
  python3 "$ROOT/scripts/build_dach_lexicon_v3.py" \
    --tsv-gz "$TSV_GZ" \
    --compile-oddict "$TMP_OUT"
  mv -f "$TMP_OUT" "$CACHED_ODDICT"
fi

DST_DIR="${TARGET_BUILD_DIR}/${UNLOCALIZED_RESOURCES_FOLDER_PATH}"
mkdir -p "$DST_DIR"
cp -f "$CACHED_ODDICT" "$DST_DIR/dach-v3.oddict"
echo "compile_ios_oddict: bundled dach-v3.oddict into $DST_DIR"
