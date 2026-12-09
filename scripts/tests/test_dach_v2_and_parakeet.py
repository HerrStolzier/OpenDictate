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
ASR_PREP = load_module("dach_parakeet_prep", ASR_DIR / "prepare_audio_data.py")
ASR_TRAIN = load_module("dach_parakeet_train", ASR_DIR / "train_parakeet_ddp.py")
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

    def test_rmsnorm_forward_skips_redundant_casts_and_computes_exact_norm(self) -> None:
        import math
        import types
        from unittest import mock

        class _FakeTensor:
            def __init__(self, vals: list[float], dtype: str = "float32", calls: list[str] | None = None) -> None:
                self.vals = [float(v) for v in vals]
                self.dtype = dtype
                self.calls = calls if calls is not None else []

            def float(self) -> "_FakeTensor":
                self.calls.append("float")
                return _FakeTensor(self.vals, dtype="float32", calls=self.calls)

            def pow(self, exp: int) -> "_FakeTensor":
                return _FakeTensor([v**exp for v in self.vals], dtype=self.dtype, calls=self.calls)

            def mean(self, dim: int, keepdim: bool) -> "_FakeTensor":
                if dim != -1 or not keepdim:
                    raise AssertionError(f"unexpected mean args: dim={dim}, keepdim={keepdim}")
                m = sum(self.vals) / len(self.vals)
                return _FakeTensor([m] * len(self.vals), dtype=self.dtype, calls=self.calls)

            def __add__(self, eps: float) -> "_FakeTensor":
                return _FakeTensor([v + eps for v in self.vals], dtype=self.dtype, calls=self.calls)

            def __mul__(self, other: "_FakeTensor") -> "_FakeTensor":
                return _FakeTensor([a * b for a, b in zip(self.vals, other.vals)], dtype=self.dtype, calls=self.calls)

            def type_as(self, other: "_FakeTensor") -> "_FakeTensor":
                self.calls.append("type_as")
                return _FakeTensor(self.vals, dtype=other.dtype, calls=self.calls)

        fake_nn = types.ModuleType("torch.nn")
        fake_nn.Module = object
        fake_nn.Parameter = lambda t: t
        fake_torch = types.ModuleType("torch")
        fake_torch.Tensor = _FakeTensor
        fake_torch.float32 = "float32"
        fake_torch.float16 = "float16"
        fake_torch.nn = fake_nn
        fake_torch.ones = lambda dim: _FakeTensor([1.0] * dim, dtype="float32")
        fake_torch.rsqrt = lambda t: _FakeTensor([1.0 / math.sqrt(v) for v in t.vals], dtype=t.dtype, calls=t.calls)
        fake_f = types.ModuleType("torch.nn.functional")
        fake_nn.functional = fake_f
        fake_cfg = types.ModuleType("config")
        fake_cfg.ModelConfig = object

        with mock.patch.dict(
            sys.modules,
            {"torch": fake_torch, "torch.nn": fake_nn, "torch.nn.functional": fake_f, "config": fake_cfg},
        ):
            mod = load_module("dach_typing_model_test", LM_DIR / "model.py")
            norm = mod.RMSNorm(2, eps=1.0)
            # float32 input: no redundant .float() or .type_as() casts
            x32 = _FakeTensor([3.0, 4.0], dtype="float32")
            out32 = norm.forward(x32)
            self.assertIsNotNone(out32)
            self.assertEqual(x32.calls, [])
            expected_scale = 1.0 / math.sqrt((9.0 + 16.0) / 2.0 + 1.0)
            self.assertAlmostEqual(out32.vals[0], 3.0 * expected_scale, places=6)
            self.assertAlmostEqual(out32.vals[1], 4.0 * expected_scale, places=6)
            # float16 input: casts up to float32 and back to float16
            x16 = _FakeTensor([3.0, 4.0], dtype="float16")
            out16 = norm.forward(x16)
            self.assertEqual(x16.calls, ["float", "type_as"])
            self.assertEqual(out16.dtype, "float16")
            self.assertAlmostEqual(out16.vals[0], 3.0 * expected_scale, places=6)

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

    def test_clean_transcript_and_orthography_guard(self) -> None:
        # Fixes TUDA-De space-before-punctuation while preserving ß, umlauts, decimals, and times.
        self.assertEqual(
            ASR_CFG.clean_transcript("Die Kinder spielen auf der Straße .", "uhhlt/Tuda-De"),
            "Die Kinder spielen auf der Straße.",
        )
        self.assertEqual(
            ASR_CFG.clean_transcript("Hallo , wie geht es dir ? Um 15:30 sind es 3.5 Grad !"),
            "Hallo, wie geht es dir? Um 15:30 sind es 3.5 Grad!",
        )
        self.assertEqual(
            ASR_CFG.clean_transcript("Das ( große ) Haus\u00a0; wirklich : gut ."),
            "Das (große) Haus; wirklich: gut.",
        )
        # NFD umlaut normalizes to NFC.
        self.assertEqual(ASR_CFG.clean_transcript("Mu\u0308nchen ."), "München.")

        self.assertTrue(ASR_CFG.is_valid_training_transcript("Das ist größer als gedacht."))
        self.assertTrue(ASR_CFG.is_valid_training_transcript("ja genau"))
        self.assertFalse(ASR_CFG.is_valid_training_transcript(""))
        self.assertFalse(ASR_CFG.is_valid_training_transcript("a"))
        self.assertFalse(ASR_CFG.is_valid_training_transcript("A" * 281))
        self.assertFalse(ASR_CFG.is_valid_training_transcript("Das war <unk> heute."))
        self.assertFalse(ASR_CFG.is_valid_training_transcript("Hallo [noise] Welt."))
        self.assertFalse(ASR_CFG.is_valid_training_transcript("Das war (unverständlich) gesagt."))
        self.assertFalse(ASR_CFG.is_valid_training_transcript("12345 67890"))
        # Rejects >= 6-word all-lowercase transcripts so MLS-style text never ruins German casing.
        self.assertFalse(
            ASR_CFG.is_valid_training_transcript(
                "das ist ein langer satz ganz ohne großschreibung"
            )
        )
        self.assertTrue(
            ASR_CFG.is_valid_training_transcript(
                "das ist ein langer satz ganz ohne großschreibung",
                require_casing=False,
            )
        )

    def test_streaming_dach_sources_firewall_and_prepare_helpers(self) -> None:
        sources = ASR_CFG.STREAMING_DACH_SOURCES
        self.assertAlmostEqual(sum(s.target_share for s in sources), 1.0)
        for spec in sources:
            allowed, _ = ASR_CFG.is_audio_corpus_allowed(spec.corpus_id, spec.license)
            self.assertTrue(allowed, f"streaming source {spec.corpus_id} must pass firewall")
            self.assertTrue(spec.has_true_casing_and_punct)
            self.assertIsNotNone(spec.hf_repo)

        swiss_sources = [s for s in sources if s.language == "de-CH"]
        self.assertEqual([s.hf_repo for s in swiss_sources], ["i4ds/spc_r_segmented"])
        swiss_share = sum(s.target_share for s in swiss_sources)
        self.assertLessEqual(swiss_share, 0.12)
        en_share = sum(s.target_share for s in sources if s.language == "en")
        self.assertGreaterEqual(en_share, 0.10)

        # Preferred orthographic text column extraction ignores lowercase normalized_text.
        self.assertEqual(
            ASR_PREP.extract_orthographic_text(
                {"raw_text": "Guten Tag.", "normalized_text": "guten tag"},
                ("raw_text",),
            ),
            "Guten Tag.",
        )
        self.assertEqual(
            ASR_PREP.extract_orthographic_text(
                {"raw_text": "   ", "normalized_text": "guten tag"},
                ("raw_text",),
            ),
            "",
        )

        # Rank parity trims surplus tail entries so DDP ranks never drift.
        eq, trimmed = ASR_PREP.equalize_rank_entries(
            [[{"id": 1}, {"id": 2}, {"id": 3}], [{"id": 4}, {"id": 5}], [{"id": 6}, {"id": 7}]]
        )
        self.assertEqual([len(x) for x in eq], [2, 2, 2])
        self.assertEqual(trimmed, 1)

        # Determinism of hash-based split keeps multi-mic repeats in the same split.
        key = ASR_CFG.normalize_for_leakage("Die Straße ist frei.")
        self.assertEqual(ASR_PREP.assign_split(key, 0.05), ASR_PREP.assign_split(key, 0.05))
        self.assertEqual(ASR_PREP.assign_split(key, 0.0), "train")

        # Anti-leakage loader + firewall rejection on blocked/uncapitalized corpus specs.
        with tempfile.TemporaryDirectory() as tmp:
            excl = Path(tmp) / "eval.jsonl"
            excl.write_text(
                json.dumps({"audio_filepath": "/a.wav", "text": "Hallo aus Zürich!"}) + "\n",
                encoding="utf-8",
            )
            blocked_set = ASR_PREP.load_excluded_texts([excl])
            self.assertIn(ASR_CFG.normalize_for_leakage("Hallo aus Zürich."), blocked_set)

            bad_spec = ASR_CFG.AudioCorpusSpec(
                corpus_id="swissnlp/STT4SG-350",
                language="de-CH",
                license="CC-BY-4.0",
                approx_hours=350,
                target_share=1.0,
                attribution="blocked",
            )
            with self.assertRaises(ValueError):
                ASR_PREP.compute_source_hour_budgets((bad_spec,), total_hours=10.0)

            lower_spec = ASR_CFG.AudioCorpusSpec(
                corpus_id="multilingual-librispeech-de",
                language="de",
                license="CC-BY-4.0",
                approx_hours=100,
                target_share=1.0,
                attribution="lowercase",
                has_true_casing_and_punct=False,
            )
            with self.assertRaises(ValueError):
                ASR_PREP.compute_source_hour_budgets((lower_spec,), total_hours=10.0)

        with self.assertRaises(ValueError):
            ASR_PREP.compute_source_hour_budgets(sources, total_hours=0.0)
        with self.assertRaises(ValueError):
            ASR_PREP.compute_source_hour_budgets(sources, total_hours=10.0, max_hours_per_source=0.0)
        capped = ASR_PREP.compute_source_hour_budgets(sources, total_hours=200.0, max_hours_per_source=10.0)
        self.assertTrue(all(item["target_hours"] <= 10.0 for item in capped))

        # CLI --dry-run runs offline and computes exact hour budgets.
        proc = subprocess.run(
            [
                sys.executable,
                str(ASR_DIR / "prepare_audio_data.py"),
                "--out",
                "/tmp/unused_parakeet_prep",
                "--total-hours",
                "200",
                "--world-size",
                "4",
                "--dry-run",
            ],
            capture_output=True,
            text=True,
        )
        self.assertEqual(proc.returncode, 0, proc.stderr)
        prep_plan = json.loads(proc.stdout)
        self.assertEqual(prep_plan["world_size"], 4)
        self.assertAlmostEqual(sum(s["target_hours"] for s in prep_plan["sources"]), 200.0, places=2)

    def test_train_parakeet_ddp_configs_smoke_data_and_ring_scripts(self) -> None:
        cfg = ASR_CFG.ParakeetFineTuneConfig()
        cfg.validate()
        with self.assertRaises(ValueError):
            ASR_CFG.ParakeetFineTuneConfig(resume_temp_c=85, pause_temp_c=80).validate()
        with self.assertRaises(ValueError):
            ASR_CFG.ParakeetFineTuneConfig(min_duration_s=20.0, max_duration_s=18.0).validate()

        ds_cfg = ASR_TRAIN.build_nemo_dataset_cfg(
            manifest_filepath="/work/data/train_rank0.jsonl",
            sample_rate=16_000,
            batch_size=8,
            shuffle=True,
            drop_last=True,
            num_workers=4,
            min_duration=1.0,
            max_duration=18.0,
        )
        self.assertFalse(ds_cfg["use_lhotse"])
        self.assertFalse(ds_cfg["is_tarred"])
        self.assertEqual(ds_cfg["sample_rate"], 16_000)

        opt_cfg = ASR_TRAIN.build_nemo_optim_cfg(cfg, total_steps=1000)
        self.assertEqual(opt_cfg["name"], "adamw")
        self.assertEqual(opt_cfg["sched"]["name"], "CosineAnnealing")
        self.assertEqual(opt_cfg["sched"]["warmup_steps"], 100)
        self.assertEqual(opt_cfg["sched"]["min_lr"], 1e-6)

        with tempfile.TemporaryDirectory() as tmp:
            train_m, val_m = ASR_TRAIN.generate_synthetic_smoke_dataset(Path(tmp), rank=0, num_train=4, num_val=2)
            self.assertEqual(ASR_TRAIN.count_manifest_lines(train_m), 4)
            self.assertEqual(ASR_TRAIN.count_manifest_lines(val_m), 2)
            first = json.loads(train_m.read_text(encoding="utf-8").splitlines()[0])
            self.assertTrue(Path(first["audio_filepath"]).is_file())
            self.assertEqual(first["duration"], 1.5)

        proc = subprocess.run(
            [
                sys.executable,
                str(ASR_DIR / "train_parakeet_ddp.py"),
                "--out-dir",
                "/tmp/unused_parakeet_out",
                "--smoke-test",
                "--dry-run",
            ],
            capture_output=True,
            text=True,
        )
        self.assertEqual(proc.returncode, 0, proc.stderr)
        train_plan = json.loads(proc.stdout)
        self.assertEqual(train_plan["base_model"], "nvidia/parakeet-tdt-0.6b-v3")
        self.assertFalse(train_plan["use_cuda_graph_decoder"])
        self.assertEqual(train_plan["pause_temp_c"], 80)

        ring_dir = ASR_DIR / "spark-ring"
        for script in ("sync_to_sparks.sh", "run_ring.sh", "pull_and_export.sh"):
            syntax = subprocess.run(["bash", "-n", str(ring_dir / script)], capture_output=True, text=True)
            self.assertEqual(syntax.returncode, 0, f"bash -n failed for {script}: {syntax.stderr}")

        sync_dry = subprocess.run(
            ["bash", str(ring_dir / "sync_to_sparks.sh"), "--dry-run", "--data-dir", "/tmp/prep"],
            capture_output=True,
            text=True,
        )
        self.assertEqual(sync_dry.returncode, 0, sync_dry.stderr)
        self.assertIn("opendictate-parakeet-dach", sync_dry.stdout)

        run_dry = subprocess.run(
            ["bash", str(ring_dir / "run_ring.sh"), "--full", "--dry-run"],
            capture_output=True,
            text=True,
        )
        self.assertEqual(run_dry.returncode, 0, run_dry.stderr)
        self.assertIn("GLOO_SOCKET_IFNAME='enP7s7'", run_dry.stdout)
        self.assertIn("NCCL_SOCKET_IFNAME='enP7s7'", run_dry.stdout)
        self.assertIn("NCCL_ALGO=Ring", run_dry.stdout)
        self.assertIn("NODE_RANK=3", run_dry.stdout)
        self.assertIn("--without-pip", run_dry.stdout)
        self.assertIn("train_parakeet_ddp.py", run_dry.stdout)

        pull_dry = subprocess.run(
            ["bash", str(ring_dir / "pull_and_export.sh"), "--dry-run", "--out-dir", "/tmp/test-parakeet"],
            capture_output=True,
            text=True,
        )
        self.assertEqual(pull_dry.returncode, 0, pull_dry.stderr)
        self.assertIn("best.nemo", pull_dry.stdout)
        self.assertIn("train_summary.json", pull_dry.stdout)
        self.assertIn("LICENSES.md", pull_dry.stdout)

    def test_v2_parakeet_charset_sanitizer_v2_sources_and_lhotse_turbo(self) -> None:
        # Quotes, parentheses, dashes, semicolons, and curly apostrophes normalize cleanly to 0-<unk>.
        raw = "Das Wort „Zivilisation“ (lateinisch ‚civilis‘) — groß; Rock & Roll…"
        sanitized = ASR_CFG.sanitize_for_parakeet_vocab(raw, language="de")
        self.assertEqual(sanitized, "Das Wort Zivilisation lateinisch civilis - groß, Rock und Roll...")
        self.assertFalse(ASR_CFG.has_unsupported_parakeet_chars(sanitized))
        self.assertIn("ß", sanitized)
        self.assertTrue(ASR_CFG.has_unsupported_parakeet_chars("Hallo ⁇ Welt"))
        self.assertTrue(ASR_CFG.has_unsupported_parakeet_chars("A + B = C"))

        # v2 source catalog: commercial-safe, true casing/punct only (NO MLS-DE!), includes Common Voice 22 DE.
        v2 = ASR_CFG.V2_DACH_SOURCES
        self.assertAlmostEqual(sum(s.target_share for s in v2), 1.0)
        ids = [s.corpus_id for s in v2]
        self.assertIn("common-voice-22-de", ids)
        self.assertNotIn("multilingual-librispeech-de", ids)
        for spec in v2:
            allowed, _ = ASR_CFG.is_audio_corpus_allowed(spec.corpus_id, spec.license)
            self.assertTrue(allowed, f"v2 source {spec.corpus_id} must pass firewall")
            self.assertTrue(spec.has_true_casing_and_punct)

        # Lhotse dynamic bucketing config & persistent CUDA_CACHE_PATH in run_ring.sh.
        lhotse_cfg = ASR_TRAIN.build_nemo_dataset_cfg(
            manifest_filepath="/work/data/train_rank0.jsonl",
            sample_rate=16_000,
            batch_size=8,
            shuffle=True,
            drop_last=True,
            num_workers=4,
            min_duration=1.0,
            max_duration=18.0,
            use_lhotse=True,
            batch_duration=180.0,
        )
        self.assertTrue(lhotse_cfg["use_lhotse"])
        self.assertEqual(lhotse_cfg["batch_duration"], 180.0)
        self.assertTrue(lhotse_cfg["use_bucketing"])

        run_dry = subprocess.run(
            ["bash", str(ASR_DIR / "spark-ring/run_ring.sh"), "--full", "--dry-run"],
            capture_output=True,
            text=True,
        )
        self.assertEqual(run_dry.returncode, 0, run_dry.stderr)
        self.assertIn("CUDA_CACHE_PATH=/work/.cuda-cache", run_dry.stdout)
        self.assertIn("--use-lhotse --batch-duration 180", run_dry.stdout)

        # Stratified val caps allocate slots to every v2 source (never 100% first source).
        val_caps = ASR_PREP.compute_source_val_caps(v2, max_val_utts=600)
        self.assertEqual(set(val_caps.keys()), set(ids))
        for cid, cap in val_caps.items():
            self.assertGreater(cap, 0, f"source {cid} must get held-out val slots")
            self.assertLess(cap, 600, f"source {cid} must not consume all val slots")

        # Global deterministic rank shuffle breaks sequential per-source blocks.
        blocked = [[{"source": "a", "i": i} for i in range(50)] + [{"source": "b", "i": i} for i in range(50)]]
        shuffled = ASR_PREP.shuffle_rank_entries(blocked, seed=42)
        self.assertEqual(len(shuffled[0]), 100)
        first_20_sources = {item["source"] for item in shuffled[0][:20]}
        self.assertEqual(first_20_sources, {"a", "b"})
        self.assertEqual(shuffled, ASR_PREP.shuffle_rank_entries(blocked, seed=42))


if __name__ == "__main__":
    unittest.main()
