"""Offline stdlib-only unit tests for DE-38M v2 contrastive refinement and Parakeet-DACH prep."""

from __future__ import annotations

import importlib.util
import json
import py_compile
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
LM_DIR = ROOT / "training/dach-typing-lm"
ASR_DIR = ROOT / "training/dach-parakeet"


def load_module(name: str, path: Path):
    spec = importlib.util.spec_from_file_location(name, path)
    mod = importlib.util.module_from_spec(spec)
    sys.modules[name] = mod
    spec.loader.exec_module(mod)
    return mod


# Ensure local imports inside training/dach-typing-lm and training/dach-parakeet resolve cleanly.
sys.path.insert(0, str(LM_DIR))
sys.modules.pop("config", None)
PAIRS = load_module("dach_contrastive_pairs", LM_DIR / "contrastive_pairs.py")
FINETUNE = load_module("dach_finetune_contrastive", LM_DIR / "finetune_contrastive.py")
sys.path.pop(0)
sys.modules.pop("config", None)

sys.path.insert(0, str(ASR_DIR))
ASR_CFG = load_module("dach_parakeet_config", ASR_DIR / "config.py")
ASR_BENCH = load_module("dach_parakeet_bench", ASR_DIR / "benchmark_parakeet.py")
ASR_EXPORT = load_module("dach_parakeet_export", ASR_DIR / "export_parakeet.py")
sys.path.pop(0)
sys.modules.pop("config", None)


class ContrastiveRefinementTests(unittest.TestCase):
    def test_builtin_pairs_cover_all_seven_categories_with_zero_eval_leakage(self) -> None:
        suite_path = LM_DIR / "eval_suite_dach.json"
        eval_clauses = PAIRS.load_eval_clauses(suite_path)
        self.assertGreaterEqual(len(eval_clauses), 100)

        kept, dropped = FINETUNE.assemble_training_pairs(suite_path)
        self.assertGreaterEqual(len(kept), 120)
        self.assertEqual(dropped, 0)

        categories = {p.category for p in kept}
        self.assertEqual(
            categories,
            {
                "das_dass",
                "seid_seit",
                "homophones",
                "gross_klein",
                "retroactive_t_minus_1",
                "qwertz_slips_umlauts",
                "dach_colloquial_denglisch",
            },
        )
        for pair in kept:
            self.assertNotIn(PAIRS.normalize_clause(pair.good), eval_clauses)
            self.assertNotIn(PAIRS.normalize_clause(pair.bad), eval_clauses)
            self.assertNotEqual(pair.good, pair.bad)

    def test_anti_leakage_filter_drops_eval_collisions_duplicates_and_identicals(self) -> None:
        eval_clauses = {PAIRS.normalize_clause("Ich glaube, dass es heute regnet.")}
        candidates = [
            PAIRS.ContrastivePair("c1", "das_dass", "Ich glaube, dass es heute regnet.", "Ich glaube, das es heute regnet."),
            PAIRS.ContrastivePair("c2", "das_dass", "Wir wissen, dass er kommt.", "Wir wissen, das er kommt."),
            PAIRS.ContrastivePair("c3", "das_dass", "Wir wissen,  dass er kommt.", "Wir wissen, das er kommt."),
            PAIRS.ContrastivePair("c4", "homophones", "Gleicher Satz.", "Gleicher Satz."),
            PAIRS.ContrastivePair("c5", "homophones", "", "Fehlt."),
        ]
        kept, dropped = PAIRS.filter_against_eval_suite(candidates, eval_clauses)
        self.assertEqual(len(kept), 1)
        self.assertEqual(kept[0].pair_id, "c2")
        self.assertEqual(dropped, 4)

    def test_harvest_pairs_and_cli_export_never_overwrites(self) -> None:
        lines = [
            "zu kurz",
            "Ich bin mir sicher, dass wir das heute Nachmittag direkt testen können.",
            "Seit drei Monaten läuft die App komplett lokal auf dem Rechner.",
            "Das ist jetzt der neue Standard im ganzen Projekt.",
        ]
        harvested = PAIRS.harvest_pairs_from_lines(lines, max_pairs=10)
        self.assertEqual(len(harvested), 3)
        self.assertEqual(harvested[0].category, "das_dass")
        self.assertIn(" das ", harvested[0].bad)
        self.assertEqual(harvested[1].category, "seid_seit")
        self.assertIn("Seid ", harvested[1].bad)
        self.assertEqual(harvested[2].category, "homophones")
        self.assertIn("Standart", harvested[2].bad)

        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp) / "pairs.jsonl"
            txt = Path(tmp) / "corpus.txt"
            txt.write_text("\n".join(lines) + "\n", encoding="utf-8")

            proc = subprocess.run(
                [
                    sys.executable,
                    str(LM_DIR / "finetune_contrastive.py"),
                    "--harvest-txt",
                    str(txt),
                    "--export-pairs",
                    str(out),
                ],
                capture_output=True,
                text=True,
            )
            self.assertEqual(proc.returncode, 0, proc.stderr)
            payload = json.loads(proc.stdout)
            self.assertGreaterEqual(payload["exported_pairs"], 123)

            # Must refuse to overwrite an existing file.
            proc2 = subprocess.run(
                [
                    sys.executable,
                    str(LM_DIR / "finetune_contrastive.py"),
                    "--export-pairs",
                    str(out),
                ],
                capture_output=True,
                text=True,
            )
            self.assertEqual(proc2.returncode, 2)

            dry = subprocess.run(
                [sys.executable, str(LM_DIR / "finetune_contrastive.py"), "--dry-run"],
                capture_output=True,
                text=True,
            )
            self.assertEqual(dry.returncode, 0, dry.stderr)
            self.assertGreaterEqual(json.loads(dry.stdout)["pairs_kept"], 120)

    def test_resolve_boundary_tokens_falls_back_to_endoftext(self) -> None:
        class _FakeTok:
            def __init__(self, mapping: dict[str, int]) -> None:
                self._m = mapping

            def token_to_id(self, tok: str) -> int | None:
                return self._m.get(tok)

        self.assertEqual(FINETUNE.resolve_boundary_tokens(_FakeTok({"<|endoftext|>": 0, "<|pad|>": 1})), (0, 0))
        self.assertEqual(FINETUNE.resolve_boundary_tokens(_FakeTok({"<|bos|>": 2, "<|endoftext|>": 0})), (2, 0))
        with self.assertRaises(ValueError):
            FINETUNE.resolve_boundary_tokens(_FakeTok({"<|pad|>": 1}))

    def test_pull_and_eval_dry_run_helper(self) -> None:
        proc = subprocess.run(
            ["bash", str(LM_DIR / "spark-ring/pull_and_eval.sh"), "--dry-run", "--out-dir", "/tmp/test-de38m"],
            capture_output=True,
            text=True,
        )
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertIn("final.pt", proc.stdout)
        self.assertIn("tokenizer.json", proc.stdout)
        self.assertIn("LICENSES.md", proc.stdout)


class ParakeetDachPrepTests(unittest.TestCase):
    def test_audio_license_firewall_allows_verified_and_blocks_deceptive_noncommercial(self) -> None:
        for spec in ASR_CFG.DACH_AUDIO_SOURCES:
            allowed, _ = ASR_CFG.is_audio_corpus_allowed(spec.corpus_id, spec.license)
            self.assertTrue(allowed, f"built-in source {spec.corpus_id} must pass firewall")
        self.assertAlmostEqual(sum(s.target_share for s in ASR_CFG.DACH_AUDIO_SOURCES), 1.0)

        for corpus_id, lic in (
            ("mozilla-common-voice-de", "https://spdx.org/licenses/CC0-1.0"),
            ("uhhlt/Tuda-De", "http://spdx.org/licenses/CC-BY-4.0.html"),
            ("swiss-parliaments-corpus", "MIT"),
        ):
            allowed, _ = ASR_CFG.is_audio_corpus_allowed(corpus_id, lic)
            self.assertTrue(allowed, f"expected {(corpus_id, lic)!r} to be allowed")

        # Deceptive or non-commercial corpora must be blocked even when tagged CC-BY-4.0.
        for corpus_id, lic in (
            ("amphion/Emilia-Dataset", "CC-BY-4.0"),
            ("swissnlp/STT4SG-350", "CC-BY-4.0"),
            ("swissnlp/SDS-200", "MIT"),
            ("speechcolab/gigaspeech", "Apache-2.0"),
            ("LIUM/tedlium", "CC-BY-4.0"),
            ("some-german-corpus", "CC-BY-SA-4.0"),
            ("some-german-corpus", "CC-BY-NC-4.0"),
            ("some-german-corpus", "META-SHARE NonCommercial"),
            ("some-german-corpus", ""),
            ("", "CC0-1.0"),
            ("some-german-corpus", "custom-unknown"),
        ):
            allowed, _ = ASR_CFG.is_audio_corpus_allowed(corpus_id, lic)
            self.assertFalse(allowed, f"expected {(corpus_id, lic)!r} to be blocked")

    def test_parakeet_config_validation(self) -> None:
        ASR_CFG.ParakeetFineTuneConfig().validate()
        with self.assertRaises(ValueError):
            ASR_CFG.ParakeetFineTuneConfig(sample_rate_hz=8_000).validate()
        with self.assertRaises(ValueError):
            ASR_CFG.ParakeetFineTuneConfig(max_lr=1e-6, min_lr=1e-4).validate()
        with self.assertRaises(ValueError):
            ASR_CFG.ParakeetFineTuneConfig(epochs=0).validate()
        with self.assertRaises(ValueError):
            ASR_CFG.ParakeetFineTuneConfig(pause_temp_c=95).validate()

    def test_benchmark_wer_cer_keywords_and_no_overwrite_cli(self) -> None:
        self.assertEqual(ASR_BENCH.edit_distance(["a", "b"], ["a", "b"]), 0)
        self.assertEqual(ASR_BENCH.edit_distance(["ich", "bin", "da"], ["ich", "war", "da"]), 1)
        self.assertEqual(ASR_BENCH.edit_distance([], ["x", "y"]), 2)

        m = ASR_BENCH.score_utterance(
            "Ich schicke dir gleich den Pull Request.",
            "ich schicke dir gleich den Pull Request",
            keywords=["Pull Request", "Update"],
        )
        self.assertEqual(m["verbatim_word_edits"], 2)  # 'Ich' vs 'ich', 'Request.' vs 'Request'
        self.assertEqual(m["norm_word_edits"], 0)
        self.assertEqual(m["keyword_hits"], 1)
        self.assertEqual(m["keyword_total"], 2)

        with tempfile.TemporaryDirectory() as tmp:
            manifest = Path(tmp) / "eval.jsonl"
            manifest.write_text(
                json.dumps(
                    {
                        "id": "de_01",
                        "audio_filepath": "/tmp/fake.wav",
                        "text": "Guten Morgen aus München.",
                        "duration": 2.5,
                        "keywords": ["München"],
                    }
                )
                + "\n",
                encoding="utf-8",
            )
            entries = ASR_BENCH.load_manifest(manifest)
            agg = ASR_BENCH.evaluate_manifest(entries, lambda _: "Guten Morgen aus München.")
            self.assertEqual(agg["wer_verbatim"], 0.0)
            self.assertEqual(agg["wer_normalized"], 0.0)
            self.assertEqual(agg["keyword_accuracy"], 1.0)
            self.assertEqual(agg["audio_seconds"], 2.5)

            out = Path(tmp) / "report.json"
            proc = subprocess.run(
                [
                    sys.executable,
                    str(ASR_DIR / "benchmark_parakeet.py"),
                    "--manifest",
                    str(manifest),
                    "--check-manifest-only",
                    "--output",
                    str(out),
                ],
                capture_output=True,
                text=True,
            )
            self.assertEqual(proc.returncode, 0, proc.stderr)
            self.assertEqual(json.loads(out.read_text(encoding="utf-8"))["utterances"], 1)

            # Must refuse to overwrite existing output.
            proc2 = subprocess.run(
                [
                    sys.executable,
                    str(ASR_DIR / "benchmark_parakeet.py"),
                    "--manifest",
                    str(manifest),
                    "--check-manifest-only",
                    "--output",
                    str(out),
                ],
                capture_output=True,
                text=True,
            )
            self.assertEqual(proc2.returncode, 2)

    def test_parakeet_export_dry_run_licenses_and_compile(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            for idx, path in enumerate(sorted(ASR_DIR.glob("*.py"))):
                py_compile.compile(str(path), cfile=str(Path(tmp) / f"a{idx}.pyc"), doraise=True)

        lic_md = ASR_EXPORT.render_licenses_md("nvidia/parakeet-tdt-0.6b-v3", "CC-BY-4.0")
        self.assertIn("nvidia/parakeet-tdt-0.6b-v3", lic_md)
        self.assertIn("swiss-parliaments-corpus", lic_md)
        self.assertIn("STT4SG-350", lic_md)

        proc = subprocess.run(
            [
                sys.executable,
                str(ASR_DIR / "export_parakeet.py"),
                "--nemo",
                "/tmp/model.nemo",
                "--mobius-dir",
                "/tmp/mobius",
                "--out",
                "/tmp/parakeet_out",
                "--dry-run",
            ],
            capture_output=True,
            text=True,
        )
        self.assertEqual(proc.returncode, 0, proc.stderr)
        plan = json.loads(proc.stdout)
        self.assertTrue(plan["onnx"]["per_channel"])
        self.assertEqual(plan["onnx"]["quantization"], "int8_per_channel")
        self.assertIn("encoder-model.int8.onnx", plan["onnx"]["required_files"])
        self.assertIn("convert-parakeet.py", " ".join(plan["coreml_cmd"]))


if __name__ == "__main__":
    unittest.main()
