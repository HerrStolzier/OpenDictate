"""Offline unit tests for scripts/verify-android-e2e.py strict E2E guards."""

from __future__ import annotations

import importlib.util
import struct
import tempfile
import unittest
import zlib
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
SPEC = importlib.util.spec_from_file_location("verify_android_e2e", ROOT / "scripts/verify-android-e2e.py")
MOD = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(MOD)


def _make_png(width: int, height: int, row_fn) -> bytes:
    """Build a minimal valid 8-bit RGB PNG in memory for pixel-layout unit tests."""
    raw = bytearray()
    for y in range(height):
        raw.append(0)  # filter=None
        for x in range(width):
            r, g, b = row_fn(x, y)
            raw.extend((r, g, b))

    def chunk(ctype: bytes, data: bytes) -> bytes:
        crc = zlib.crc32(ctype + data) & 0xFFFFFFFF
        return struct.pack(">I4s", len(data), ctype) + data + struct.pack(">I", crc)

    ihdr = struct.pack(">IIBBBBB", width, height, 8, 2, 0, 0, 0)
    return b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", ihdr) + chunk(b"IDAT", zlib.compress(bytes(raw))) + chunk(b"IEND", b"")


class VerifyAndroidE2ETests(unittest.TestCase):
    def test_parse_screen_size_prefers_override(self) -> None:
        self.assertEqual(MOD.parse_screen_size("Physical size: 1344x2992\n"), (1344, 2992))
        self.assertEqual(
            MOD.parse_screen_size("Physical size: 1344x2992\nOverride size: 1080x2400\n"),
            (1080, 2400),
        )
        with self.assertRaises(ValueError):
            MOD.parse_screen_size("invalid output")

    def test_check_ime_geometry_rejects_fullscreen_blowup_and_hidden_ime(self) -> None:
        # Healthy keyboard: 960 px tall on 2992 px screen (32.1%, top at 2032 px).
        ok_metrics = MOD.parse_ime_metrics(
            "mInputShown=true\nmLastComputedInsets: contentTopInsets=2032\n",
            "Window{abc u0 InputMethod}\n  mViewVisibility=0x0\n  mFrame=[0,0][1344,2992]\n",
        )
        top, height = MOD.check_ime_geometry(2992, ok_metrics)
        self.assertEqual((top, height), (2032, 960))

        # Android 15-17 dumpsys window fallback when dumpsys input_method omits contentTopInsets:
        win_fallback = MOD.parse_ime_metrics(
            "mInputShown=true\n",
            "Window{abc u0 InputMethod}\n  mViewVisibility=0x0\n  mFrame=[0,0][1344,2992]\n  mGivenContentInsets=[0,2050][0,0]\n",
        )
        self.assertEqual(MOD.check_ime_geometry(2992, win_fallback), (2050, 942))

        # Exact touchableRegion bounds from real Pixel dumpsys input_method:
        pixel_real = MOD.parse_ime_metrics(
            "mCurMethodId=app.opendictate.android/.ime.OpenDictateImeService\n"
            "mInputShown=true\n"
            "contentTopInsets=1337 visibleTopInsets=1337 touchableRegion=SkRegion((0,1337,1080,2243))\n",
            "",
        )
        self.assertEqual(MOD.check_ime_geometry(2404, pixel_real), (1337, 906))

        # Real Pixel 11 Pro XL Android 15-17 dump: contentTopInsets=0 is relative to wrap_content window frame=[0,1652][1080,2404]!
        pixel_android17 = MOD.parse_ime_metrics(
            "      mInputShown=true\n"
            "  mFullscreenMode=false\n"
            "    contentTopInsets=0 visibleTopInsets=0 touchableInsets=2 touchableRegion=SkRegion()\n",
            "  Window #7 Window{a9e27a4 u0 InputMethod}:\n"
            "    mOwnerUid=10431 showForAllUsers=false package=app.opendictate.android appop=NONE\n"
            "    mViewVisibility=0x0 mHaveFrame=true mObscured=false\n"
            "    touchable region=SkRegion((0,1652,1080,2404))\n"
            "    Frames: parent=[0,161][1080,2404] display=[0,161][1080,2404] frame=[0,1652][1080,2404] last=[0,1652][1080,2404]\n"
            "    isVisible=true\n"
            "  Window #8 Window{deadbeef u0 MainActivity}:\n"
            "    package=com.other.app\n"
            "    frame=[0,0][1080,2404]\n",
        )
        self.assertEqual(MOD.check_ime_geometry(2404, pixel_android17), (1652, 752))

        # Same Android 15-17 frame=[0,1652][1080,2404] even when touchable region is absent:
        pixel_frame_only = MOD.parse_ime_metrics(
            "mInputShown=true\ncontentTopInsets=0\n",
            "  Window #7 Window{a9e27a4 u0 InputMethod}:\n"
            "    package=app.opendictate.android\n"
            "    Frames: frame=[0,1652][1080,2404]\n"
            "  Window #8 Window{deadbeef u0 MainActivity}:\n"
            "    frame=[0,0][1080,2404]\n",
        )
        self.assertEqual(MOD.check_ime_geometry(2404, pixel_frame_only), (1652, 752))

        # Gboard fallback in Window dump MUST be rejected even when mCurMethodId is absent!
        gboard_window = MOD.parse_ime_metrics(
            "mInputShown=true\ncontentTopInsets=0\n",
            "  Window #7 Window{a9e27a4 u0 InputMethod}:\n"
            "    package=com.google.android.inputmethod.latin\n"
            "    touchable region=SkRegion((0,1652,1080,2404))\n"
            "    Frames: frame=[0,1652][1080,2404]\n",
        )
        with self.assertRaisesRegex(ValueError, "Wrong IME window package"):
            MOD.check_ime_geometry(2404, gboard_window)

        # Gboard fallback MUST be rejected loudly so we never accidentally test the wrong keyboard!
        gboard_fallback = MOD.parse_ime_metrics(
            "curMethodId=com.google.android.inputmethod.latin/com.android.inputmethod.latin.LatinIME\n"
            "mInputShown=true\n"
            "touchableRegion=SkRegion((0,1337,1080,2243))\n",
            "",
        )
        with self.assertRaisesRegex(ValueError, "Wrong IME active"):
            MOD.check_ime_geometry(2404, gboard_fallback)

        # Fullscreen blowup via touchableRegion starting at y=0:
        touch_blowup = MOD.parse_ime_metrics(
            "mCurMethodId=app.opendictate.android/.ime.OpenDictateImeService\n"
            "mInputShown=true\n"
            "touchableRegion=SkRegion((0,0,1080,2243))\n",
            "",
        )
        with self.assertRaisesRegex(ValueError, "fullscreen blowup"):
            MOD.check_ime_geometry(2404, touch_blowup)

        # Degenerate zero-height touchableRegion falls back cleanly to contentTopInsets:
        empty_touch = MOD.parse_ime_metrics(
            "mCurId=app.opendictate.android/.ime.OpenDictateImeService\n"
            "mInputShown=true\n"
            "contentTopInsets=1500 touchableRegion=SkRegion((0,1500,1080,1500))\n",
            "",
        )
        self.assertEqual(MOD.check_ime_geometry(2404, empty_touch), (1500, 904))

        # Fullscreen blowup (exactly what happened when KeyPopupOverlayView used MATCH_PARENT!):
        blowup = MOD.parse_ime_metrics(
            "mInputShown=true\nmLastComputedInsets: contentTopInsets=0\n",
            "Window{abc u0 InputMethod}\n  mViewVisibility=0x0\n  mFrame=[0,0][1344,2992]\n",
        )
        with self.assertRaisesRegex(ValueError, "fullscreen blowup"):
            MOD.check_ime_geometry(2992, blowup)

        # Fullscreen blowup via contentTopInsets=0 alone (without window frame fallback):
        content_zero = MOD.parse_ime_metrics("mInputShown=true\ncontentTopInsets=0\n", "")
        with self.assertRaisesRegex(ValueError, "fullscreen blowup"):
            MOD.check_ime_geometry(2992, content_zero)

        # Hidden IME must also fail loudly!
        hidden = MOD.parse_ime_metrics("mInputShown=false\n", "")
        with self.assertRaisesRegex(ValueError, "NOT visible"):
            MOD.check_ime_geometry(2992, hidden)

        # Collapsed IME (< 16% height) must fail.
        collapsed = MOD.parse_ime_metrics(
            "mInputShown=true\nmLastComputedInsets: contentTopInsets=2800\n",
            "Window{abc u0 InputMethod}\n  mViewVisibility=0x0\n  mFrame=[0,0][1344,2992]\n",
        )
        with self.assertRaisesRegex(ValueError, "collapsed"):
            MOD.check_ime_geometry(2992, collapsed)

    def test_find_node_and_typing_roundtrip_guards(self) -> None:
        before_xml = (
            '<hierarchy><node content-desc="test_input_normal" '
            'text="" bounds="[40,1200][1040,1400]" /></hierarchy>'
        )
        after_type_xml = (
            '<hierarchy><node content-desc="test_input_normal" '
            'text="HalloWelt" bounds="[40,1200][1040,1400]" /></hierarchy>'
        )
        after_delete_xml = (
            '<hierarchy><node content-desc="test_input_normal" '
            'text="Hal" bounds="[40,1200][1040,1400]" /></hierarchy>'
        )
        node = MOD.find_node_by_desc(before_xml, "test_input_normal")
        self.assertEqual((node["cx"], node["cy"]), (540, 1300))

        MOD.check_typing_roundtrip("", "HalloWelt", "Hal")
        # Full deletion back to EditText hint text must also pass.
        MOD.check_typing_roundtrip("Hier tippen …", "HalloWelt", "Hier tippen …")

        # Must fail if typing inserted nothing (stayed at hint).
        with self.assertRaisesRegex(ValueError, "did not insert text"):
            MOD.check_typing_roundtrip("Hier tippen …", "Hier tippen …", "Hier tippen …")

        # Must fail if hold-to-repeat Backspace only deleted 1 char.
        with self.assertRaisesRegex(ValueError, "Hold-to-repeat Backspace"):
            MOD.check_typing_roundtrip("", "HalloWelt", "HalloWel")

    def test_screenshot_layout_rejects_blank_upper_screen_and_accepts_app_plus_keyboard(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            ok_png = Path(tmp) / "ok.png"
            ok_png.write_bytes(
                _make_png(
                    64,
                    200,
                    lambda x, y: (240, 240, 240) if ((x // 8) % 2 == 0) else (40, 40, 40),
                )
            )
            stats = MOD.check_screenshot_layout(ok_png, ime_top_y=130)
            self.assertGreater(stats["app_edge_density"], 0.01)
            self.assertGreater(stats["keyboard_edge_density"], 0.02)

            # Covered upper screen (solid grey app region) MUST FAIL!
            covered_png = Path(tmp) / "covered.png"
            covered_png.write_bytes(
                _make_png(
                    64,
                    200,
                    lambda x, y: (30, 30, 30) if y < 125 else ((230, 230, 230) if (x // 8) % 2 == 0 else (40, 40, 40)),
                )
            )
            with self.assertRaisesRegex(ValueError, "blank/covered"):
                MOD.check_screenshot_layout(covered_png, ime_top_y=130)

    def test_gfxinfo_rejects_high_frame_latency(self) -> None:
        good = "Total frames rendered: 40\nJanky frames: 1 (2.50%)\n95th percentile: 12ms\n99th percentile: 18ms\n"
        stats = MOD.check_gfxinfo(good, max_p95_ms=45)
        self.assertEqual(stats["p95_ms"], 12)

        laggy = "Total frames rendered: 40\nJanky frames: 20 (50.00%)\n95th percentile: 120ms\n99th percentile: 310ms\n"
        with self.assertRaisesRegex(ValueError, "UI frame jank too high"):
            MOD.check_gfxinfo(laggy, max_p95_ms=45)

    def test_png_decoder_handles_filters_and_rejects_bad_header(self) -> None:
        with self.assertRaisesRegex(ValueError, "Invalid PNG"):
            MOD.decode_png_luma_rows(b"not a png")
        with self.assertRaisesRegex(ValueError, "Missing IHDR"):
            MOD.decode_png_luma_rows(b"\x89PNG\r\n\x1a\n\x00\x00\x00")
        self.assertEqual(MOD._paeth(10, 20, 15), 15)
        self.assertEqual(MOD._paeth(100, 10, 90), 10)
        self.assertEqual(MOD._paeth(10, 100, 10), 100)

        # Build a 2x1 RGB PNG using filter=4 (Paeth) so i < bpp uses left=0 cleanly.
        ihdr = struct.pack(">IIBBBBB", 2, 1, 8, 2, 0, 0, 0)
        raw = bytes([4, 10, 20, 30, 5, 5, 5])  # pixel0=(10,20,30), pixel1=(15,25,35)
        def chunk(ctype: bytes, data: bytes) -> bytes:
            crc = zlib.crc32(ctype + data) & 0xFFFFFFFF
            return struct.pack(">I4s", len(data), ctype) + data + struct.pack(">I", crc)
        paeth_png = b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", ihdr) + chunk(b"IDAT", zlib.compress(raw)) + chunk(b"IEND", b"")
        w, h, rows = MOD.decode_png_luma_rows(paeth_png, sample_step_x=1)
        self.assertEqual((w, h), (2, 1))
        self.assertEqual(rows[0][0], (10 * 3 + 20 * 6 + 30) // 10)
        self.assertEqual(rows[0][1], (15 * 3 + 25 * 6 + 35) // 10)

    def test_cli_subcommands_exit_zero_on_valid_and_one_on_invalid(self) -> None:
        import subprocess
        import sys

        with tempfile.TemporaryDirectory() as tmp_s:
            tmp = Path(tmp_s)
            wm = tmp / "wm.txt"
            im = tmp / "im.txt"
            win = tmp / "win.txt"
            png = tmp / "shot.png"
            b_xml = tmp / "b.xml"
            t_xml = tmp / "t.xml"
            d_xml = tmp / "d.xml"
            gfx = tmp / "gfx.txt"

            wm.write_text("Physical size: 1080x2400\n", encoding="utf-8")
            im.write_text("mInputShown=true\nmLastComputedInsets: contentTopInsets=1620\n", encoding="utf-8")
            win.write_text("Window{1 u0 InputMethod}\n mViewVisibility=0x0\n mFrame=[0,0][1080,2400]\n", encoding="utf-8")
            png.write_bytes(_make_png(64, 240, lambda x, y: (230, 230, 230) if (x // 8) % 2 == 0 else (30, 30, 30)))
            b_xml.write_text('<h><node content-desc="test_input_normal" text="" bounds="[0,100][200,200]"/></h>', encoding="utf-8")
            t_xml.write_text('<h><node content-desc="test_input_normal" text="HalloWelt" bounds="[0,100][200,200]"/></h>', encoding="utf-8")
            d_xml.write_text('<h><node content-desc="test_input_normal" text="Hal" bounds="[0,100][200,200]"/></h>', encoding="utf-8")
            gfx.write_text("Total frames rendered: 20\nJanky frames: 0\n95th percentile: 10ms\n99th percentile: 14ms\n", encoding="utf-8")

            script = str(ROOT / "scripts/verify-android-e2e.py")
            r_find = subprocess.run([sys.executable, script, "find-node", "--xml", str(b_xml), "--desc", "test_input_normal"], capture_output=True, text=True)
            self.assertEqual(r_find.returncode, 0)
            self.assertEqual(r_find.stdout.strip(), "100 150")

            r_geo = subprocess.run(
                [sys.executable, script, "check-geometry", "--wm-size", str(wm), "--input-method", str(im), "--windows", str(win), "--screenshot", str(png)],
                capture_output=True, text=True,
            )
            self.assertEqual(r_geo.returncode, 0, r_geo.stderr)
            self.assertIn("IME_TOP=1620", r_geo.stdout)

            r_type = subprocess.run(
                [sys.executable, script, "check-typing", "--before-xml", str(b_xml), "--after-type-xml", str(t_xml), "--after-delete-xml", str(d_xml)],
                capture_output=True, text=True,
            )
            self.assertEqual(r_type.returncode, 0, r_type.stderr)

            r_gfx = subprocess.run([sys.executable, script, "check-gfx", "--gfxinfo", str(gfx)], capture_output=True, text=True)
            self.assertEqual(r_gfx.returncode, 0, r_gfx.stderr)

            # Invalid fullscreen blowup must return exit code 1.
            im.write_text("mInputShown=true\nmLastComputedInsets: contentTopInsets=0\n", encoding="utf-8")
            r_bad = subprocess.run(
                [sys.executable, script, "check-geometry", "--wm-size", str(wm), "--input-method", str(im), "--windows", str(win), "--screenshot", str(png)],
                capture_output=True, text=True,
            )
            self.assertEqual(r_bad.returncode, 1)

    def test_typing_lm_onnx_export_declares_dynamic_batch_axis(self) -> None:
        import ast

        src = (ROOT / "training" / "dach-typing-lm" / "export_models.py").read_text(encoding="utf-8")
        tree = ast.parse(src)
        axes = None
        for node in tree.body:
            if isinstance(node, ast.AnnAssign) and isinstance(node.target, ast.Name) and node.target.id == "ONNX_DYNAMIC_AXES":
                axes = ast.literal_eval(node.value)
        self.assertEqual(axes, {"input_ids": {0: "batch"}, "logits": {0: "batch"}})


if __name__ == "__main__":
    unittest.main()
