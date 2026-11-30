#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$ROOT"

# The iPhone app (ios/README.md). The September keyboard prototype in
# ios/OpenDictateKeyboardDemo.xcodeproj is superseded and no longer built here.
PROJECT="ios/OpenDictate.xcodeproj"
SCHEME="OpenDictateiOS"
if [[ ! -d "$PROJECT" ]]; then
  echo "SKIP: $PROJECT is absent from this ref; no iOS build was performed."
  exit 0
fi
if [[ ! -f "$PROJECT/xcshareddata/xcschemes/$SCHEME.xcscheme" ]]; then
  echo "The iOS project exists but its shared $SCHEME scheme is missing." >&2
  exit 1
fi
if ! command -v xcodebuild >/dev/null || ! command -v swift >/dev/null || ! command -v xcrun >/dev/null; then
  echo "xcodebuild, xcrun and Swift are required when the iOS project exists." >&2
  exit 1
fi

xcodebuild -version
swift format lint --strict --configuration .swift-format --recursive \
  ios/App ios/Shared ios/Widgets ios/Keyboard ios/KeyboardShared ios/UnitTests ios/UITests

simulator_id="$(python3 - <<'PY'
import json
import os
import subprocess
import sys

preferred = os.environ.get("OPENDICTATE_IOS_SIMULATOR", "").strip()
data = json.loads(subprocess.check_output(["xcrun", "simctl", "list", "devices", "available", "-j"]))
candidates = []
preferred_matches = []
for runtime, devices in data.get("devices", {}).items():
    if "SimRuntime.iOS-" not in runtime:
        continue
    version = tuple(int(p) for p in runtime.split("SimRuntime.iOS-", 1)[1].split("-") if p.isdigit())
    for dev in devices:
        if not dev.get("isAvailable"):
            continue
        name = dev.get("name", "")
        udid = dev.get("udid", "")
        booted = 1 if dev.get("state") == "Booted" else 0
        if preferred and (udid == preferred or name == preferred):
            preferred_matches.append((version, booted, name, udid))
            continue
        if "iPhone" not in name:
            continue
        is_beta = 1 if name == "OpenDictate iOS Beta" else 0
        candidates.append((is_beta, version, booted, name, udid))

if preferred:
    if not preferred_matches:
        sys.exit(f"Requested iOS Simulator {preferred!r} is not available.")
    preferred_matches.sort(reverse=True)
    print(preferred_matches[0][-1])
    sys.exit(0)
if not candidates:
    sys.exit("No available iPhone Simulator device found.")
candidates.sort(reverse=True)
print(candidates[0][-1])
PY
)"
echo "Using iOS Simulator: $simulator_id"

derived_data="$(mktemp -d "${TMPDIR:-/tmp}/opendictate-ios-derived.XXXXXX")"
cleanup() {
  python3 -c 'import shutil, sys; shutil.rmtree(sys.argv[1])' "$derived_data"
}
trap cleanup EXIT

xcodebuild \
  -project "$PROJECT" \
  -scheme "$SCHEME" \
  -destination "platform=iOS Simulator,id=$simulator_id" \
  -derivedDataPath "$derived_data" \
  -only-testing:OpenDictateiOSTests \
  test
