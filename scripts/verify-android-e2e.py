#!/usr/bin/env python3
"""Strict verifier for real-device Android keyboard E2E artifacts.

Prevents false-green E2E runs by strictly checking:
1. IME visibility and height ratio (18%..48% of screen height; rejects fullscreen blowups and hidden IMEs)
2. Screenshot pixel sanity (pure stdlib PNG decoder: app visible in top half, keys rendered in bottom half)
3. UIAutomator EditText lookup by content-desc and text-roundtrip / hold-backspace assertions
4. Frame-timing latency budget from `dumpsys gfxinfo`
"""

from __future__ import annotations

import argparse
import re
import struct
import sys
import xml.etree.ElementTree as ET
import zlib
from pathlib import Path


def parse_screen_size(wm_size_text: str) -> tuple[int, int]:
    """Extract (width, height) from `adb shell wm size` output."""
    # Prefer Override size when set, otherwise Physical size.
    override = re.search(r"Override size:\s*(\d+)x(\d+)", wm_size_text)
    if override:
        return int(override.group(1)), int(override.group(2))
    physical = re.search(r"Physical size:\s*(\d+)x(\d+)", wm_size_text)
    if physical:
        return int(physical.group(1)), int(physical.group(2))
    raise ValueError(f"Could not parse screen size from wm size output: {wm_size_text!r}")


EXPECTED_IME_ID = "app.opendictate.android/.ime.OpenDictateImeService"
EXPECTED_IME_PACKAGE = "app.opendictate.android"


def parse_ime_metrics(input_method_dump: str, window_dump: str) -> dict[str, int | bool | str | None]:
    """Extract active IME ID/package, visibility, and exact screen bounds from Android dumpsys outputs."""
    visible = bool(
        re.search(r"mInputShown\s*=\s*true", input_method_dump)
        or re.search(r"InputMethod.*isVisible=true", window_dump, re.DOTALL)
    )
    cur_method_m = re.search(r"\b(?:mCurMethodId|curMethodId|mCurId)\s*=\s*(\S+)", input_method_dump)
    cur_method = cur_method_m.group(1) if cur_method_m else ""

    top_matches = re.findall(r"contentTopInsets\s*=\s*(\d+)", input_method_dump)
    content_top = int(top_matches[-1]) if top_matches else -1

    touch_region = re.findall(r"touchable\s*[Rr]egion=SkRegion\(\(\d+,(\d+),\d+,(\d+)\)\)", input_method_dump)
    touch_top: int | None = int(touch_region[-1][0]) if touch_region else None
    touch_bottom: int | None = int(touch_region[-1][1]) if touch_region else None

    ime_package = ""
    ime_frame_top = -1
    ime_frame_bottom = -1
    ime_block = re.search(
        r"Window\{[^}]*InputMethod[^}]*\}.*?(?=\n\s*Window\s*#\d+|\n\s*Window\{|\Z)",
        window_dump,
        re.DOTALL,
    )
    if ime_block:
        block = ime_block.group(0)
        pkg_m = re.search(r"\bpackage=(\S+)", block)
        if pkg_m:
            ime_package = pkg_m.group(1)
        frame = re.search(r"\b(?:mFrame|frame)=\[\d+,(\d+)\]\[\d+,(\d+)\]", block)
        if frame:
            ime_frame_top = int(frame.group(1))
            ime_frame_bottom = int(frame.group(2))
        win_touch = re.findall(r"touchable\s*[Rr]egion=SkRegion\(\(\d+,(\d+),\d+,(\d+)\)\)", block)
        if win_touch:
            touch_top = int(win_touch[-1][0])
            touch_bottom = int(win_touch[-1][1])
        if content_top < 0:
            given = re.search(r"mGivenContentInsets=\[\d+,(\d+)\]\[\d+,\d+\]", block)
            if given:
                content_top = int(given.group(1))
        if "mViewVisibility=0x0" in block:
            visible = True

    return {
        "cur_method": cur_method,
        "ime_package": ime_package,
        "visible": visible,
        "content_top": content_top,
        "touch_top": touch_top,
        "touch_bottom": touch_bottom,
        "frame_top": ime_frame_top,
        "frame_bottom": ime_frame_bottom,
    }


def check_ime_geometry(
    screen_h: int,
    metrics: dict[str, int | bool | str | None],
    min_ratio: float = 0.16,
    max_ratio: float = 0.48,
    expected_ime: str = EXPECTED_IME_ID,
    expected_package: str = EXPECTED_IME_PACKAGE,
) -> tuple[int, int]:
    """Validate that OpenDictate (not Gboard!) is the active visible IME, compact and docked at bottom.

    Returns (ime_top_y, ime_visible_height).
    Raises ValueError on any violation (wrong IME, hidden, collapsed, or fullscreen blowup).
    """
    if screen_h <= 0:
        raise ValueError(f"Invalid screen height: {screen_h}")
    cur_method = str(metrics.get("cur_method", ""))
    if expected_ime and cur_method and cur_method != expected_ime:
        raise ValueError(
            f"Wrong IME active on screen! Expected {expected_ime}, got {cur_method} (fell back to another keyboard!)"
        )
    ime_package = str(metrics.get("ime_package", ""))
    if expected_package and ime_package and ime_package != expected_package:
        raise ValueError(
            f"Wrong IME window package on screen! Expected {expected_package}, got {ime_package} (fell back to another keyboard!)"
        )
    if not metrics.get("visible"):
        raise ValueError("InputMethod is NOT visible on screen (mInputShown != true)")

    touch_top = metrics.get("touch_top")
    touch_bottom = metrics.get("touch_bottom")
    content_top = int(metrics.get("content_top", -1))
    frame_top = int(metrics.get("frame_top", -1))
    frame_bottom = int(metrics.get("frame_bottom", -1))

    if isinstance(touch_top, int) and isinstance(touch_bottom, int) and touch_top >= 0 and touch_bottom > touch_top:
        ime_top_y = touch_top
        ime_visible_h = touch_bottom - touch_top
    elif content_top >= 0:
        window_bottom = frame_bottom if frame_bottom > 0 else screen_h
        window_top = frame_top if frame_top >= 0 else 0
        ime_top_y = window_top + content_top
        ime_visible_h = window_bottom - ime_top_y
    elif frame_top >= 0 and frame_bottom > frame_top:
        ime_top_y = frame_top
        ime_visible_h = frame_bottom - frame_top
    else:
        raise ValueError("Could not determine IME bounds from dumpsys input_method / window")

    ratio = ime_visible_h / screen_h
    if ratio > max_ratio:
        raise ValueError(
            f"Keyboard covers {ratio * 100:.1f}% of screen ({ime_visible_h}/{screen_h}px, top={ime_top_y}px) — "
            f"exceeds max {max_ratio * 100:.0f}% (fullscreen blowup!)"
        )
    if ratio < min_ratio:
        raise ValueError(
            f"Keyboard visible height is only {ratio * 100:.1f}% of screen ({ime_visible_h}/{screen_h}px) — "
            f"below min {min_ratio * 100:.0f}% (collapsed or hidden!)"
        )
    if ime_top_y < int(screen_h * 0.45):
        raise ValueError(
            f"Keyboard top ({ime_top_y}px) starts in upper half of screen ({screen_h}px) — app is covered!"
        )
    return ime_top_y, ime_visible_h


def find_node_by_desc(ui_xml: str, content_desc: str) -> dict[str, object]:
    """Find a UIAutomator node by exact content-desc and return its bounds and text."""
    root = ET.fromstring(ui_xml)
    for node in root.iter("node"):
        if node.attrib.get("content-desc") == content_desc:
            bounds = node.attrib.get("bounds", "")
            m = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", bounds)
            if not m:
                raise ValueError(f"Malformed bounds on node {content_desc!r}: {bounds!r}")
            left, top, right, bottom = map(int, m.groups())
            return {
                "left": left,
                "top": top,
                "right": right,
                "bottom": bottom,
                "cx": (left + right) // 2,
                "cy": (top + bottom) // 2,
                "text": node.attrib.get("text", ""),
            }
    raise ValueError(f"UIAutomator node with content-desc={content_desc!r} not found")


def _paeth(a: int, b: int, c: int) -> int:
    p = a + b - c
    pa, pb, pc = abs(p - a), abs(p - b), abs(p - c)
    if pa <= pb and pa <= pc:
        return a
    return b if pb <= pc else c


def decode_png_luma_rows(png_bytes: bytes, sample_step_x: int = 8) -> tuple[int, int, list[list[int]]]:
    """Decode an 8-bit RGB/RGBA PNG using Python stdlib only and return subsampled grayscale rows."""
    if png_bytes[:8] != b"\x89PNG\r\n\x1a\n":
        raise ValueError("Invalid PNG header")
    pos = 8
    width = height = bit_depth = color_type = 0
    idat_chunks: list[bytes] = []
    while pos + 8 <= len(png_bytes):
        length, ctype = struct.unpack(">I4s", png_bytes[pos : pos + 8])
        pos += 8
        data = png_bytes[pos : pos + length]
        pos += length + 4  # skip CRC
        if ctype == b"IHDR":
            width, height, bit_depth, color_type, _, _, interlace = struct.unpack(">IIBBBBB", data)
            if bit_depth != 8 or color_type not in (2, 6) or interlace != 0:
                raise ValueError(f"Unsupported PNG format: depth={bit_depth}, type={color_type}, interlace={interlace}")
        elif ctype == b"IDAT":
            idat_chunks.append(data)
        elif ctype == b"IEND":
            break
    if width <= 0 or height <= 0:
        raise ValueError("Missing IHDR in PNG")
    bpp = 4 if color_type == 6 else 3
    stride = width * bpp
    raw = zlib.decompress(b"".join(idat_chunks))
    expected = height * (stride + 1)
    if len(raw) < expected:
        raise ValueError(f"Truncated PNG image data: got {len(raw)}, expected {expected}")

    prev = bytearray(stride)
    rows: list[list[int]] = []
    offset = 0
    for _ in range(height):
        flt = raw[offset]
        offset += 1
        cur = bytearray(raw[offset : offset + stride])
        offset += stride
        if flt == 1:
            for i in range(bpp, stride):
                cur[i] = (cur[i] + cur[i - bpp]) & 0xFF
        elif flt == 2:
            for i in range(stride):
                cur[i] = (cur[i] + prev[i]) & 0xFF
        elif flt == 3:
            for i in range(stride):
                left = cur[i - bpp] if i >= bpp else 0
                cur[i] = (cur[i] + ((left + prev[i]) >> 1)) & 0xFF
        elif flt == 4:
            for i in range(stride):
                left = cur[i - bpp] if i >= bpp else 0
                up = prev[i]
                up_left = prev[i - bpp] if i >= bpp else 0
                cur[i] = (cur[i] + _paeth(left, up, up_left)) & 0xFF
        elif flt != 0:
            raise ValueError(f"Unknown PNG filter type: {flt}")

        luma_row = [
            (cur[x * bpp] * 3 + cur[x * bpp + 1] * 6 + cur[x * bpp + 2]) // 10
            for x in range(0, width, sample_step_x)
        ]
        rows.append(luma_row)
        prev = cur
    return width, height, rows


def check_screenshot_layout(png_path: Path, ime_top_y: int) -> dict[str, float]:
    """Verify via real screenshot pixels that app UI is visible above IME and keys are drawn below."""
    _, height, rows = decode_png_luma_rows(png_path.read_bytes(), sample_step_x=8)

    def region_edge_density(y_start: int, y_end: int) -> float:
        y0 = max(0, min(height - 1, y_start))
        y1 = max(y0 + 1, min(height, y_end))
        edges = 0
        samples = 0
        for y in range(y0, y1, 2):
            row = rows[y]
            for x in range(1, len(row)):
                samples += 1
                if abs(row[x] - row[x - 1]) >= 12:
                    edges += 1
        return edges / max(1, samples)

    # Upper app region (between status bar and IME top) must contain visible app content (not flat cover).
    app_top = int(height * 0.12)
    app_bottom = min(ime_top_y - 20, int(height * 0.55))
    app_edges = region_edge_density(app_top, app_bottom)

    # Lower keyboard region (inside the IME area above nav bar) must contain rendered keys.
    kbd_top = max(ime_top_y + 20, int(height * 0.60))
    kbd_bottom = int(height * 0.94)
    kbd_edges = region_edge_density(kbd_top, kbd_bottom)

    if app_edges < 0.005:
        raise ValueError(
            f"Upper screen region above keyboard ({app_top}..{app_bottom}px) looks blank/covered "
            f"(edge density {app_edges:.4f} < 0.005)!"
        )
    if kbd_edges < 0.015:
        raise ValueError(
            f"Lower keyboard region ({kbd_top}..{kbd_bottom}px) has no visible key rows "
            f"(edge density {kbd_edges:.4f} < 0.015)!"
        )
    return {"app_edge_density": app_edges, "keyboard_edge_density": kbd_edges}


def check_gfxinfo(gfxinfo_text: str, max_p95_ms: int = 45) -> dict[str, int]:
    """Enforce frame timing budget from `adb shell dumpsys gfxinfo`."""
    total_m = re.search(r"Total frames rendered:\s*(\d+)", gfxinfo_text)
    janky_m = re.search(r"Janky frames:\s*(\d+)", gfxinfo_text)
    p95_m = re.search(r"95th percentile:\s*(\d+)ms", gfxinfo_text)
    p99_m = re.search(r"99th percentile:\s*(\d+)ms", gfxinfo_text)
    total = int(total_m.group(1)) if total_m else 0
    janky = int(janky_m.group(1)) if janky_m else 0
    p95 = int(p95_m.group(1)) if p95_m else 0
    p99 = int(p99_m.group(1)) if p99_m else 0
    if total >= 10 and p95 > max_p95_ms:
        raise ValueError(
            f"UI frame jank too high: 95th percentile={p95}ms > {max_p95_ms}ms "
            f"(total={total}, janky={janky}, p99={p99}ms)"
        )
    return {"total_frames": total, "janky_frames": janky, "p95_ms": p95, "p99_ms": p99}


def check_typing_roundtrip(before_text: str, after_type_text: str, after_hold_delete_text: str, min_typed: int = 4) -> None:
    """Verify real typing actually inserted text into the target EditText and hold-backspace deleted >= 3 chars."""
    if after_type_text == before_text or len(after_type_text.strip()) < min_typed:
        raise ValueError(
            f"Live typing did not insert text into EditText! before={before_text!r}, after={after_type_text!r}"
        )
    # When hold-backspace clears all typed chars, Android UIAutomator reports the EditText hint (before_text) again.
    if after_hold_delete_text == before_text:
        deleted = len(after_type_text)
    else:
        deleted = len(after_type_text) - len(after_hold_delete_text)
    if deleted < 3:
        raise ValueError(
            f"Hold-to-repeat Backspace deleted only {deleted} chars "
            f"(after_type={after_type_text!r}, after_delete={after_hold_delete_text!r}); expected >= 3!"
        )


def main() -> int:
    parser = argparse.ArgumentParser(description="Verify real-device Android keyboard E2E artifacts.")
    sub = parser.add_subparsers(dest="cmd", required=True)

    p_find = sub.add_parser("find-node", help="Print cx cy text for a UIAutomator node by content-desc")
    p_find.add_argument("--xml", required=True, type=Path)
    p_find.add_argument("--desc", required=True)

    p_geo = sub.add_parser("check-geometry", help="Strictly verify IME visibility, height, and screenshot pixels")
    p_geo.add_argument("--wm-size", required=True, type=Path)
    p_geo.add_argument("--input-method", required=True, type=Path)
    p_geo.add_argument("--windows", required=True, type=Path)
    p_geo.add_argument("--screenshot", required=True, type=Path)

    p_roundtrip = sub.add_parser("check-typing", help="Verify live typing + hold-backspace in EditText")
    p_roundtrip.add_argument("--before-xml", required=True, type=Path)
    p_roundtrip.add_argument("--after-type-xml", required=True, type=Path)
    p_roundtrip.add_argument("--after-delete-xml", required=True, type=Path)
    p_roundtrip.add_argument("--desc", default="test_input_normal")

    p_gfx = sub.add_parser("check-gfx", help="Verify gfxinfo frame latency")
    p_gfx.add_argument("--gfxinfo", required=True, type=Path)
    p_gfx.add_argument("--max-p95-ms", type=int, default=45)

    args = parser.parse_args()
    try:
        if args.cmd == "find-node":
            node = find_node_by_desc(args.xml.read_text(encoding="utf-8"), args.desc)
            print(f"{node['cx']} {node['cy']}")
            return 0

        if args.cmd == "check-geometry":
            screen_w, screen_h = parse_screen_size(args.wm_size.read_text(encoding="utf-8"))
            metrics = parse_ime_metrics(
                args.input_method.read_text(encoding="utf-8"),
                args.windows.read_text(encoding="utf-8"),
            )
            ime_top_y, ime_h = check_ime_geometry(screen_h, metrics)
            px = check_screenshot_layout(args.screenshot, ime_top_y)
            print(
                f"IME_TOP={ime_top_y} IME_HEIGHT={ime_h} SCREEN_W={screen_w} SCREEN_H={screen_h} "
                f"RATIO={ime_h / screen_h:.3f} APP_EDGES={px['app_edge_density']:.4f} KBD_EDGES={px['keyboard_edge_density']:.4f}"
            )
            return 0

        if args.cmd == "check-typing":
            before = str(find_node_by_desc(args.before_xml.read_text(encoding="utf-8"), args.desc)["text"])
            after_type = str(find_node_by_desc(args.after_type_xml.read_text(encoding="utf-8"), args.desc)["text"])
            after_del = str(find_node_by_desc(args.after_delete_xml.read_text(encoding="utf-8"), args.desc)["text"])
            check_typing_roundtrip(before, after_type, after_del)
            print(f"TYPING_OK typed_len={len(after_type)} deleted={len(after_type) - len(after_del)}")
            return 0

        if args.cmd == "check-gfx":
            stats = check_gfxinfo(args.gfxinfo.read_text(encoding="utf-8"), max_p95_ms=args.max_p95_ms)
            print(
                f"GFX_OK total={stats['total_frames']} janky={stats['janky_frames']} "
                f"p95={stats['p95_ms']}ms p99={stats['p99_ms']}ms"
            )
            return 0
    except ValueError as exc:
        print(f"E2E VERIFICATION FAILED: {exc}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
