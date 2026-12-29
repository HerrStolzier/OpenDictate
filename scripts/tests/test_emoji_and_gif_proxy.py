"""Contract tests for the shared German/DACH CLDR emoji catalog and zero-log Cloudflare GIF proxy."""

from __future__ import annotations

import gzip
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]


class EmojiAndGifProxyContractTests(unittest.TestCase):
    def test_shared_cldr_german_emoji_catalog_structure_and_coverage(self) -> None:
        gz_path = ROOT / "ios/Keyboard/emoji-cldr-de.tsv.gz"
        self.assertTrue(gz_path.is_file(), "Expected ios/Keyboard/emoji-cldr-de.tsv.gz")
        self.assertLess(gz_path.stat().st_size, 200_000, "Compressed CLDR catalog should stay compact (<200 KB)")

        rows = []
        with gzip.open(gz_path, "rt", encoding="utf-8") as fh:
            for line in fh:
                if line.startswith("#") or not line.strip():
                    continue
                parts = line.rstrip("\n").split("\t")
                self.assertGreaterEqual(len(parts), 4)
                cat = int(parts[0])
                self.assertIn(cat, range(8))
                rows.append(parts)

        self.assertGreaterEqual(len(rows), 1_800)
        with_variants = sum(1 for r in rows if len(r) >= 5 and r[4])
        self.assertGreaterEqual(with_variants, 250)

    def test_gif_proxy_worker_disables_observability_logs_and_proxies_media(self) -> None:
        toml = (ROOT / "gif-proxy/wrangler.toml").read_text(encoding="utf-8")
        self.assertIn("[observability]", toml)
        self.assertIn("enabled = false", toml)
        self.assertIn("gifs.opendictate.app", toml)

        worker = (ROOT / "gif-proxy/worker.js").read_text(encoding="utf-8")
        self.assertNotIn("console.", worker, "Zero-log GIF proxy must never log requests or queries")
        self.assertIn("/v1/media", worker, "GIF proxy must proxy thumbnail/GIF bytes to prevent client IP leaks")
        self.assertIn("ALLOWED_MEDIA_HOST_SUFFIXES", worker, "Media proxy must enforce strict SSRF host allowlist")


if __name__ == "__main__":
    unittest.main()
