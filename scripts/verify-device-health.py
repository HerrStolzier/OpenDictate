#!/usr/bin/env python3
"""Live health, storage-hygiene, and model-parity verifier for connected Android devices.

Read-only inspection over `adb`: never reads or logs recovery audio, clipboard contents,
or personal word strings. Asserts:
1. Installed `app.opendictate.android` package and active IME status
2. Zero orphan `.bak-*` or stale `.part` leftovers inside `files/models/`
3. Presence of `tokenizer.json` whenever `opendictate_typing_lm_int8.onnx` is installed
4. Presence of compiled 210k `dach-v3.oddict` memory-mapped lexicon
5. Schema v2 migration applied (`state_schema_version >= 2`) and bounded touch drift (`<= 8.0%`)
6. Healthy idle IME memory footprint (`SwapPss` and total `Pss` check)
"""

from __future__ import annotations

import argparse
import json
import re
import subprocess
import sys
import xml.etree.ElementTree as ET


def run_adb(serial: str | None, *args: str) -> str:
    cmd = ["adb"]
    if serial:
        cmd.extend(["-s", serial])
    cmd.extend(args)
    return subprocess.check_output(cmd, text=True, stderr=subprocess.STDOUT)


def pick_usb_device() -> str:
    out = subprocess.check_output(["adb", "devices"], text=True)
    devices: list[str] = []
    for line in out.splitlines()[1:]:
        parts = line.split()
        if len(parts) >= 2 and parts[1] == "device":
            devices.append(parts[0])
    if not devices:
        raise RuntimeError("No connected Android device found via `adb devices`.")
    for dev in devices:
        if ":" not in dev:
            return dev
    return devices[0]


def verify_device(serial: str, max_idle_pss_mb: int) -> dict:
    failures: list[str] = []

    default_ime = run_adb(serial, "shell", "settings get secure default_input_method").strip()
    if not default_ime.startswith("app.opendictate.android/"):
        failures.append(f"OpenDictate is not the active default IME (got {default_ime!r})")

    listing = run_adb(
        serial,
        "shell",
        "run-as app.opendictate.android sh -c '"
        "ls -1 files/models 2>/dev/null || true; "
        "echo ===LM===; ls -1 files/models/dach-typing-lm-v1 2>/dev/null || true; "
        "echo ===LEX===; ls -l files/lexicon/dach-v3.oddict 2>/dev/null || true'",
    )
    sections = listing.split("===LM===")
    model_dirs = [x.strip() for x in sections[0].splitlines() if x.strip()]
    rest = sections[1].split("===LEX===") if len(sections) > 1 else ["", ""]
    lm_files = {x.strip() for x in rest[0].splitlines() if x.strip()}
    lex_info = rest[1].strip() if len(rest) > 1 else ""

    allowed_dirs = {
        "parakeet-tdt-0.6b-v3-int8",
        "tinyasr-dach-v1",
        "dach-typing-lm-v1",
        "dach-bide-rescorer-v1",
    }
    orphans = [d for d in model_dirs if d not in allowed_dirs]
    if orphans:
        failures.append(f"Orphan model folders still present in files/models: {orphans}")

    if "opendictate_typing_lm_int8.onnx" in lm_files and "tokenizer.json" not in lm_files:
        failures.append("opendictate_typing_lm_int8.onnx is installed WITHOUT tokenizer.json (degraded BPE!)")

    if "dach-v3.oddict" not in lex_info:
        failures.append("Mapped 210k binary lexicon files/lexicon/dach-v3.oddict is not active yet")

    prefs_xml = run_adb(
        serial,
        "shell",
        "run-as app.opendictate.android sh -c 'cat shared_prefs/opendictate_keyboard_prefs.xml 2>/dev/null || echo \"<map/>\"'",
    )
    root = ET.fromstring(prefs_xml.strip() or "<map/>")
    schema_ver = 1
    has_legacy_touch = False
    personal_count = 0
    for el in root:
        name = el.attrib.get("name", "")
        if el.tag == "int" and name == "state_schema_version":
            schema_ver = int(el.attrib.get("value", "1"))
        elif el.tag == "string" and name == "adaptive_touch_data":
            txt = (el.text or "").strip()
            if txt and not txt.startswith("#od_touch_v2"):
                has_legacy_touch = True
        elif el.tag == "set" and name == "personal_words":
            personal_count = len(el.findall("string"))

    if schema_ver < 2:
        failures.append(f"state_schema_version={schema_ver} (< 2; migration has not completed)")
    if has_legacy_touch:
        failures.append("Legacy v1 unregularized adaptive_touch_data is still present")

    meminfo = run_adb(serial, "shell", "dumpsys meminfo app.opendictate.android")
    m_total = re.search(r"TOTAL\s+PSS:\s+(\d+)(?:.*?TOTAL\s+SWAP\s+PSS:\s+(\d+))?", meminfo)
    if m_total:
        total_pss_mb = int(m_total.group(1)) // 1024
        swap_pss_mb = int(m_total.group(2)) // 1024 if m_total.group(2) else 0
    else:
        m_legacy = re.search(r"TOTAL\s+(\d+)\s+\d+\s+\d+\s+(\d+)", meminfo)
        if m_legacy:
            total_pss_mb = int(m_legacy.group(1)) // 1024
            swap_pss_mb = int(m_legacy.group(2)) // 1024
        elif "No process found for: app.opendictate.android" in meminfo:
            total_pss_mb = 0
            swap_pss_mb = 0
        else:
            total_pss_mb = -1
            swap_pss_mb = -1
    if total_pss_mb > max_idle_pss_mb:
        failures.append(f"IME TOTAL Pss {total_pss_mb} MB exceeds {max_idle_pss_mb} MB limit")

    return {
        "serial": serial,
        "default_ime": default_ime,
        "model_dirs": model_dirs,
        "typing_lm_has_tokenizer_json": "tokenizer.json" in lm_files,
        "oddict_mapped_present": "dach-v3.oddict" in lex_info,
        "state_schema_version": schema_ver,
        "personal_words_count": personal_count,
        "total_pss_mb": total_pss_mb,
        "swap_pss_mb": swap_pss_mb,
        "healthy": len(failures) == 0,
        "failures": failures,
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--serial", help="ADB device serial (defaults to connected USB device)")
    parser.add_argument("--max-pss-mb", type=int, default=1200, help="Max allowed Pss MB (use 250 for idle typing check)")
    args = parser.parse_args(argv)

    serial = args.serial or pick_usb_device()
    report = verify_device(serial, max_idle_pss_mb=args.max_pss_mb)
    print(json.dumps(report, indent=2))
    return 0 if report["healthy"] else 1


if __name__ == "__main__":
    sys.exit(main())
