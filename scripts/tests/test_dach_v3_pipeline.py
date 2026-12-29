"""Offline unit tests for the DACH v3 mmap lexicon compiler, BiDE-48M firewall/corruptor, and benchmark fixture."""

from __future__ import annotations

import gzip
import importlib.util
import io
import json
import random
import struct
import sys
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]


def load_module(name: str, rel_path: str):
    path = ROOT / rel_path
    spec = importlib.util.spec_from_file_location(name, path)
    assert spec is not None and spec.loader is not None
    mod = importlib.util.module_from_spec(spec)
    sys.modules[name] = mod
    spec.loader.exec_module(mod)
    return mod


LEXICON = load_module("build_dach_lexicon_v3", "scripts/build_dach_lexicon_v3.py")
BIDE_CFG = load_module("bide_config", "training/dach-bide-rescorer/config.py")
BIDE_CORR = load_module("bide_corruptor", "training/dach-bide-rescorer/phonetic_corruptor.py")


class DachV3PipelineTests(unittest.TestCase):
    def test_bide_config_param_budget_and_rail_license_firewall(self) -> None:
        cfg = BIDE_CFG.BiDeConfig()
        cfg.validate()
        params = cfg.parameter_count()
        self.assertGreater(params, 40_000_000)
        self.assertLess(params, 55_000_000)

        # Commercial-safe licenses pass:
        for allowed in ("CC0-1.0", "CC-BY-4.0", "ODC-By-1.0", "Apache-2.0", "MIT"):
            ok, reason = BIDE_CFG.is_bide_source_allowed(allowed)
            self.assertTrue(ok, f"Expected {allowed} allowed, got {reason}")

        # Research-only RAIL-M (e.g. ModernGBERT), ShareAlike, NonCommercial, GPL are strictly blocked:
        for blocked in ("RAIL-M", "research-only-rail", "CC-BY-SA-4.0", "CC-BY-NC-4.0", "GPL-3.0", "", None):
            ok, _ = BIDE_CFG.is_bide_source_allowed(blocked)
            self.assertFalse(ok, f"Expected {blocked!r} to be blocked by license firewall")

    def test_phonetic_corruptor_preserves_nonword_layout_and_marks_corruptions(self) -> None:
        rng = random.Random(42)
        sentence = "Passt dir um 18 Uhr Abfahrt, oder nehme ich mir morgen frei?"
        saw_corruption = False
        for _ in range(25):
            corrupted, spans = BIDE_CORR.corrupt_german_sentence(sentence, rng, corruption_prob=0.5)
            self.assertEqual(corrupted, "".join(piece for piece, _ in spans))
            for piece, authentic in spans:
                if not piece[0].isalpha():
                    self.assertTrue(authentic, f"Punctuation/whitespace span {piece!r} must stay authentic")
                elif not authentic:
                    saw_corruption = True
        self.assertTrue(saw_corruption, "Expected phonetic corruptor to generate realistic German ASR corruptions")

    def test_oddict_binary_compiler_produces_valid_64byte_header_and_sorted_table(self) -> None:
        sample_tsv = (
            "# test\n"
            "@WORDS\n"
            "abfahrt\tAbfahrt\t950\t12\n"
            "dir\t\t42000\t0\n"
            "frei\t\t18000\t0\n"
            "mir\t\t51000\t0\n"
            "nehm\t\t900\t1\n"
            "nehme\t\t9500\t0\n"
            "nich\t\t60\t2\n"
            "nicht\t\t120000\t0\n"
            "@SHORTCUTS\n"
            "nich\tnicht\n"
            "@BIGRAMS\n"
            "mir\tfrei\t850\n"
            "nehme\tmir\t1200\n"
            "@TRIGRAMS\n"
            "nehme\tmir\tfrei\t700\n"
        )
        with tempfile.TemporaryDirectory() as tmp_str:
            tmp = Path(tmp_str)
            tsv_gz = tmp / "mini.tsv.gz"
            oddict = tmp / "mini.oddict"
            with tsv_gz.open("wb") as raw_fh:
                with gzip.GzipFile(filename="", mode="wb", fileobj=raw_fh, compresslevel=6, mtime=0) as gz_raw:
                    with io.TextIOWrapper(gz_raw, encoding="utf-8", newline="\n") as gz:
                        gz.write(sample_tsv)

            stats = LEXICON.compile_oddict(tsv_gz, oddict)
            self.assertEqual(stats["words"], 8)
            self.assertEqual(stats["shortcuts"], 1)
            self.assertEqual(stats["bigrams"], 2)
            self.assertEqual(stats["trigram_edges"], 1)

            blob = oddict.read_bytes()
            self.assertGreaterEqual(len(blob), 64)
            self.assertEqual(blob[:4], b"ODDC")
            version, word_count = struct.unpack_from("<II", blob, 4)
            self.assertEqual(version, 1)
            self.assertEqual(word_count, 8)

    def test_tracked_dach_lexicon_v3_and_benchmark_fixture_exist_and_parse(self) -> None:
        tsv_gz = ROOT / "ios/Keyboard/dach-lexicon-v3.tsv.gz"
        self.assertTrue(tsv_gz.is_file(), "Expected tracked ios/Keyboard/dach-lexicon-v3.tsv.gz")
        self.assertGreater(tsv_gz.stat().st_size, 1_500_000)

        bench_path = ROOT / "fixtures/dach/everyday_benchmark_v1.json"
        self.assertTrue(bench_path.is_file(), "Expected fixtures/dach/everyday_benchmark_v1.json")
        bench = json.loads(bench_path.read_text(encoding="utf-8"))
        self.assertGreaterEqual(len(bench.get("standard_never_hijacked_by_slang", [])), 5)
        self.assertGreaterEqual(len(bench.get("dictation_grammar_and_orthography", [])), 6)


if __name__ == "__main__":
    unittest.main()
