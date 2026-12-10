"""Offline stdlib-only unit tests for training/dach-typing-lm."""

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
TRAIN_DIR = ROOT / "training/dach-typing-lm"


def load_module(name: str, filename: str):
    spec = importlib.util.spec_from_file_location(name, TRAIN_DIR / filename)
    mod = importlib.util.module_from_spec(spec)
    sys.modules[name] = mod
    spec.loader.exec_module(mod)
    return mod


CONFIG = load_module("dach_lm_config", "config.py")
EVAL = load_module("dach_lm_eval", "eval_dach.py")


class DachTypingLMTests(unittest.TestCase):
    def test_model_config_parameter_count_targets_38m_envelope(self) -> None:
        cfg = CONFIG.ModelConfig()
        params = cfg.parameter_count()
        self.assertGreater(params, 35_000_000)
        self.assertLess(params, 42_000_000)
        self.assertEqual(params, 37_887_488)
        self.assertEqual(cfg.head_dim, 64)
        self.assertEqual(cfg.kv_dim, 128)

    def test_wsd_schedule_warmup_stable_and_1_sqrt_cooldown(self) -> None:
        wsd = CONFIG.WSDConfig(max_lr=1e-3, min_lr=1e-4, total_steps=100, warmup_steps=10, cooldown_steps=20)
        self.assertAlmostEqual(wsd.lr_at(0), 1e-4)
        self.assertAlmostEqual(wsd.lr_at(9), 1e-3)
        self.assertAlmostEqual(wsd.lr_at(10), 1e-3)
        self.assertAlmostEqual(wsd.lr_at(79), 1e-3)
        self.assertFalse(wsd.is_cooldown(79))
        self.assertTrue(wsd.is_cooldown(80))
        self.assertAlmostEqual(wsd.lr_at(80), 1e-3)
        # Strictly decreasing across cooldown towards min_lr.
        prev = wsd.lr_at(80)
        for step in range(81, 100):
            cur = wsd.lr_at(step)
            self.assertLess(cur, prev)
            self.assertGreaterEqual(cur, wsd.min_lr)
            prev = cur
        self.assertAlmostEqual(wsd.lr_at(100), wsd.min_lr)

    def test_license_firewall_allows_permissive_and_blocks_sa_nc_copyleft(self) -> None:
        for ok in (
            "ODC-By-1.0",
            "CC0-1.0",
            "CC-PDM-1.0",
            "CC-BY-4.0",
            "cc_by_2.5",
            "Apache-2.0",
            "MIT",
            "https://spdx.org/licenses/CC-PDM-1.0",
            "http://spdx.org/licenses/CC-BY-4.0.html",
            ["https://spdx.org/licenses/CC-PDM-1.0"],
            ["https://spdx.org/licenses/CC0-1.0", "https://spdx.org/licenses/CC-BY-4.0"],
        ):
            allowed, _ = CONFIG.is_license_allowed(ok)
            self.assertTrue(allowed, f"expected {ok!r} to be allowed")
        for blocked in (
            None,
            "",
            [],
            "CC-BY-SA-4.0",
            "https://spdx.org/licenses/CC-BY-SA-4.0",
            ["https://spdx.org/licenses/CC-BY-4.0", "https://spdx.org/licenses/CC-BY-SA-4.0"],
            "cc-by-sa-3.0",
            "CC-BY-NC-4.0",
            "CC-BY-NC-SA-4.0",
            "CC-BY-ND-4.0",
            "GPL-3.0",
            "LGPL-2.1",
            "All Rights Reserved",
            "unknown",
            "custom-unclear-license",
        ):
            allowed, _ = CONFIG.is_license_allowed(blocked)
            self.assertFalse(allowed, f"expected {blocked!r} to be blocked")
        for hyphen_blocked in ("cc-by-share-alike", "cc-by-non-commercial", "All Rights Reserved"):
            allowed, reason = CONFIG.is_license_allowed(hyphen_blocked)
            self.assertFalse(allowed)
            self.assertIn("blocked license marker", reason)

    def test_uint16_shard_round_trip_and_no_overwrite(self) -> None:
        from array import array

        with tempfile.TemporaryDirectory() as tmp:
            shard = Path(tmp) / "stable_rank0_00000.bin"
            tokens = [0, 1, 42, 1024, 32_767]
            written = CONFIG.write_uint16_shard(shard, tokens, vocab_size=32_768)
            self.assertEqual(written, len(tokens))
            vocab, loaded = CONFIG.read_uint16_shard(shard)
            self.assertEqual(vocab, 32_768)
            self.assertEqual(loaded, tokens)

            arr_shard = Path(tmp) / "stable_rank1_00001.bin"
            written_arr = CONFIG.write_uint16_shard(arr_shard, array("H", tokens), vocab_size=32_768)
            self.assertEqual(written_arr, len(tokens))
            _, loaded_arr = CONFIG.read_uint16_shard(arr_shard)
            self.assertEqual(loaded_arr, tokens)

            with self.assertRaises(FileExistsError):
                CONFIG.write_uint16_shard(shard, tokens, vocab_size=32_768)
            with self.assertRaises(ValueError):
                CONFIG.write_uint16_shard(Path(tmp) / "bad.bin", [32_768], vocab_size=32_768)
            with self.assertRaises(ValueError):
                CONFIG.write_uint16_shard(Path(tmp) / "bad2.bin", array("H", [32_768]), vocab_size=32_768)

    def test_shard_rank_owner_distributes_evenly(self) -> None:
        owners = [CONFIG.shard_rank_owner(i, 4) for i in range(8)]
        self.assertEqual(owners, [0, 1, 2, 3, 0, 1, 2, 3])

    def test_thermal_guard_hysteresis_and_abort(self) -> None:
        guard = CONFIG.ThermalGuard(pause_temp_c=80, resume_temp_c=72, max_consecutive_pauses=3)
        self.assertEqual(guard.evaluate(75), "continue")
        self.assertEqual(guard.evaluate(80), "cooldown")
        self.assertEqual(guard.evaluate(76), "cooldown")  # still above resume hysteresis
        self.assertEqual(guard.evaluate(72), "continue")  # resumed cleanly
        self.assertEqual(guard.evaluate(81), "cooldown")
        self.assertEqual(guard.evaluate(82), "cooldown")
        self.assertEqual(guard.evaluate(83), "abort")

    def test_dach_eval_suite_schema_categories_and_traps(self) -> None:
        suite = EVAL.load_suite(TRAIN_DIR / "eval_suite_dach.json")
        categories = {c["category"] for c in suite["cases"]}
        expected_categories = {
            "das_dass",
            "seid_seit",
            "homophones",
            "gross_klein",
            "retroactive_t_minus_1",
            "qwertz_slips_umlauts",
            "dach_colloquial_denglisch",
        }
        self.assertEqual(categories, expected_categories)
        self.assertGreaterEqual(len(suite["cases"]), 60)

        trap_res = EVAL.evaluate_traps(suite["traps"])
        self.assertEqual(trap_res["failures"], [], f"Trap policy failures: {trap_res['failures']}")
        self.assertEqual(trap_res["passed"], trap_res["total"])

    def test_eval_cli_check_suite_only_and_no_overwrite(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp) / "report.json"
            proc = subprocess.run(
                [sys.executable, str(TRAIN_DIR / "eval_dach.py"), "--check-suite-only", "--output", str(out)],
                capture_output=True,
                text=True,
            )
            self.assertEqual(proc.returncode, 0, proc.stderr)
            report = json.loads(out.read_text(encoding="utf-8"))
            self.assertEqual(report["traps"]["failures"], [])
            # Must never overwrite an existing --output file.
            proc2 = subprocess.run(
                [sys.executable, str(TRAIN_DIR / "eval_dach.py"), "--check-suite-only", "--output", str(out)],
                capture_output=True,
                text=True,
            )
            self.assertEqual(proc2.returncode, 2)

    def test_all_training_python_files_compile_and_dry_run_launcher(self) -> None:
        py_files = sorted(TRAIN_DIR.glob("*.py"))
        self.assertGreaterEqual(len(py_files), 5)
        with tempfile.TemporaryDirectory() as tmp:
            for idx, path in enumerate(py_files):
                py_compile.compile(str(path), cfile=str(Path(tmp) / f"t{idx}.pyc"), doraise=True)

        proc = subprocess.run(
            ["bash", str(TRAIN_DIR / "spark-ring/run_ring.sh"), "--smoke-test", "--dry-run"],
            capture_output=True,
            text=True,
        )
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertIn("GLOO_SOCKET_IFNAME='enP7s7'", proc.stdout)
        self.assertIn("NCCL_SOCKET_IFNAME='enP7s7'", proc.stdout)
        self.assertIn("NCCL_ALGO=Ring", proc.stdout)
        self.assertIn("NCCL_IB_SUBNET_AWARE_ROUTING=1", proc.stdout)
        self.assertIn("--node_rank=3", proc.stdout)

        model_src = (TRAIN_DIR / "model.py").read_text(encoding="utf-8")
        self.assertIn("logits.reshape(-1, self.cfg.vocab_size), targets.reshape(-1)", model_src)
        ddp_src = (TRAIN_DIR / "train_ddp.py").read_text(encoding="utf-8")
        self.assertIn("logits = model(x)", ddp_src)
        self.assertIn("logits.reshape(-1, cfg.vocab_size), y.reshape(-1)", ddp_src)
        self.assertNotIn("model.module.loss", ddp_src)

        prep_src = (TRAIN_DIR / "prepare_data.py").read_text(encoding="utf-8")
        self.assertIn('hf_dataset="HPLT/HPLT2.0_cleaned"', prep_src)
        self.assertIn("min(args.tokens_per_shard, 2_000_000)", prep_src)

        full_env = dict(**subprocess.os.environ, SPARK_TOTAL_STEPS="10500", SPARK_WARMUP_STEPS="500", SPARK_COOLDOWN_STEPS="1500")
        proc_full = subprocess.run(
            ["bash", str(TRAIN_DIR / "spark-ring/run_ring.sh"), "--full", "--dry-run"],
            capture_output=True,
            text=True,
            env=full_env,
        )
        self.assertEqual(proc_full.returncode, 0, proc_full.stderr)
        self.assertIn("--total-steps 10500 --warmup-steps 500 --cooldown-steps 1500", proc_full.stdout)


if __name__ == "__main__":
    unittest.main()
