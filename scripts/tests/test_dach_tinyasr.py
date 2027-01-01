"""Offline unit tests for OpenDictate TinyASR-DACH config, license firewall, and Blackwell k2 shim."""

from __future__ import annotations

import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

try:
    import torch

    HAS_TORCH = True
except ModuleNotFoundError:
    torch = None  # type: ignore[assignment]
    HAS_TORCH = False

_HERE = Path(__file__).resolve().parent
REPO_ROOT = _HERE.parents[1]
TINYASR_DIR = (
    REPO_ROOT / "training" / "dach-tinyasr"
    if (REPO_ROOT / "training" / "dach-tinyasr").is_dir()
    else _HERE
)
sys.path.insert(0, str(TINYASR_DIR))

import config as tiny_cfg  # noqa: E402
import prepare_dach_cuts as prep_cuts  # noqa: E402
import restore_mls_de_casing as restore_mls  # noqa: E402

if HAS_TORCH:
    import k2_blackwell_compat as k2_shim  # noqa: E402
else:
    k2_shim = None  # type: ignore[assignment]


class TinyAsrDachConfigAndFirewallTests(unittest.TestCase):
    def test_license_firewall_allows_permissive_and_blocks_nc_or_copyleft(self) -> None:
        self.assertTrue(tiny_cfg.is_audio_corpus_allowed("common-voice-22-de", "CC0-1.0"))
        self.assertTrue(tiny_cfg.is_audio_corpus_allowed("facebook/multilingual_librispeech", "CC-BY-4.0"))
        self.assertTrue(tiny_cfg.is_audio_corpus_allowed("i4ds/spc_r_segmented", "MIT"))
        self.assertTrue(tiny_cfg.is_audio_corpus_allowed("TelegramMessenger/TinyASR", "Apache-2.0"))

        self.assertFalse(tiny_cfg.is_audio_corpus_allowed("fhnw/stt4sg-350", "CC-BY-4.0"))
        self.assertFalse(tiny_cfg.is_audio_corpus_allowed("amphion/Emilia-Dataset", "CC-BY-4.0"))
        self.assertFalse(tiny_cfg.is_audio_corpus_allowed("some/corpus", "CC-BY-NC-4.0"))
        self.assertFalse(tiny_cfg.is_audio_corpus_allowed("some/corpus", "CC-BY-SA-4.0"))
        self.assertFalse(tiny_cfg.is_audio_corpus_allowed("some/corpus", "GPL-3.0"))

    def test_sanitize_preserves_german_casing_sz_digits_and_punctuation(self) -> None:
        cleaned = tiny_cfg.sanitize_for_tinyasr_vocab(
            "  „Das trifft sich gut!“ — ich nehme um 18 Uhr die Straße … [noise] ",
            language="de",
        )
        self.assertEqual(cleaned, "Das trifft sich gut! - ich nehme um 18 Uhr die Straße.")

    def test_word_exact_mls_restoration_guard(self) -> None:
        raw_mls = "das stimmt allerdings nicht obwohl es auf der rueckseite nicht steht"
        raw_mls_uml = "das stimmt allerdings nicht obwohl es auf der rückseite groesser heisst"
        good_restored = "Das stimmt allerdings nicht, obwohl es auf der Rückseite größer heißt."
        hallucinated = "Das stimmt allerdings gar nicht, obwohl es auf der Rückseite größer heißt."
        lowercase_only = "das stimmt allerdings nicht obwohl es auf der rückseite größer heißt"

        self.assertFalse(tiny_cfg.is_word_exact_restoration(raw_mls, good_restored))
        self.assertTrue(tiny_cfg.is_word_exact_restoration(raw_mls_uml.replace("groesser", "größer"), good_restored))
        self.assertFalse(tiny_cfg.is_word_exact_restoration(raw_mls_uml.replace("groesser", "größer"), hallucinated))
        self.assertFalse(tiny_cfg.is_word_exact_restoration(raw_mls_uml.replace("groesser", "größer"), lowercase_only))

    def test_recipe_json_targets_zapformer_v10_dach_en(self) -> None:
        cfg = tiny_cfg.ZapformerDachConfig()
        parsed = json.loads(cfg.to_recipe_json())
        self.assertEqual(parsed["recipe"], "zapformer_v10")
        self.assertEqual(parsed["tokenizer_size"], 1024)
        self.assertEqual(parsed["args"]["tdt-durations"], "0,1,2,3,4")
        self.assertEqual(parsed["args"]["use-zapformer"], 1)

    def test_tzf5_exporter_scheme_parser_and_no_overwrite_guard(self) -> None:
        import export_tzf5_frde as tzf5_exp

        scheme = tzf5_exp._parse_scheme("all=4g64,join=8,dec=8,embed=8")
        self.assertEqual(scheme["all"], (4, 64))
        self.assertEqual(scheme["join"], (8, 0))
        self.assertEqual(tzf5_exp._part_kind("encoder_embed.conv.0.weight"), "embed")
        self.assertEqual(tzf5_exp._part_kind("decoder.lstm.weight_ih"), "dec")
        self.assertEqual(tzf5_exp._part_kind("joiner.output_linear.weight"), "join")
        self.assertEqual(tzf5_exp._part_kind("encoder.encoders.0.layers.0.linear.weight"), "enc")
        if HAS_TORCH:
            zeros = torch.zeros((2, 64), dtype=torch.float32)
            codes, scales, g_used, stype = tzf5_exp._quantize(zeros, 4, 64)
            self.assertEqual((g_used, stype), (64, 1))
            self.assertEqual(int(codes.abs().sum().item()), 0)
            self.assertFalse(torch.isnan(scales).any())
        with tempfile.TemporaryDirectory() as td:
            existing = Path(td) / "out.tzf"
            existing.write_bytes(b"TZF5")
            with self.assertRaises(FileExistsError):
                tzf5_exp.export_tzf5(existing, Path(td), existing)
        wiseft_script = TINYASR_DIR / "spark-ring" / "run_4spark_frde_wiseft.sh"
        self.assertTrue(wiseft_script.is_file())
        self.assertIn("Refusing to overwrite non-empty export directory", wiseft_script.read_text(encoding="utf-8"))

    def test_teacher_jury_v2_consensus_and_word_exact_lock(self) -> None:
        import teacher_jury_v2 as jury

        # 1. Word-exact lock on lowercase MLS-DE allows casing + punctuation only
        accepted, reason = jury.select_consensus_transcript(
            t_cohere="Wir fahren heute nach München.",
            t_qwen="Wir fahren morgen auf der Straße nach München.",
            t_parakeet="Wir fahren morgen auf der Straße nach München.",
            raw_human_text="wir fahren morgen auf der strasse nach münchen",
        )
        self.assertEqual(accepted, "Wir fahren morgen auf der Straße nach München.")
        self.assertTrue(reason.startswith("word_exact_"))

        # 2. Free conversational 2-of-3 consensus drops single-teacher hallucination
        accepted2, reason2 = jury.select_consensus_transcript(
            t_cohere="Das neue Update läuft lokal auf dem Smartphone.",
            t_qwen="Das neue Update läuft lokal auf dem Smartphone.",
            t_parakeet="Das neue Abteil läuft lokal auf dem Smartfon. Das ist gut.",
        )
        self.assertEqual(accepted2, "Das neue Update läuft lokal auf dem Smartphone.")
        self.assertIn("consensus_cohere2_qwen3", reason2)

        # 3. 3-way disagreement is rejected
        rejected, reason3 = jury.select_consensus_transcript(
            t_cohere="Im Sommer regnet es selten.",
            t_qwen="Am Sonntag schneit es stark.",
            t_parakeet="Ein Schiff fährt über das Meer.",
        )
        self.assertIsNone(rejected)
        self.assertIn("disagreement_wer_", reason3)

        # 4. Repetition loop guard
        self.assertTrue(jury.has_repetition_hallucination("Das ist ja ja ja wirklich gut."))
        self.assertFalse(jury.has_repetition_hallucination("Das ist wirklich sehr gut gelungen."))

    def test_stage_tinyasr_release_dual_bundle_and_no_overwrite(self) -> None:
        import importlib.util

        stage_path = REPO_ROOT / "scripts" / "stage_tinyasr_dach_release.py"
        spec = importlib.util.spec_from_file_location("stage_tinyasr_dach_release", stage_path)
        assert spec and spec.loader
        stage_mod = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(stage_mod)

        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            pro_dir = root / "pro"
            bi_dir = root / "bi"
            pro_dir.mkdir()
            bi_dir.mkdir()
            (pro_dir / "opendictate-tinyasr-dach-allrounder-31mb.tzf.gz").write_bytes(b"gz-allrounder")
            (pro_dir / "opendictate-tinyasr-dach-schweiz-max-31mb.tzf.gz").write_bytes(b"gz-swiss")
            (pro_dir / "final_30clip_wiseft_comparison_report.json").write_text("{}", encoding="utf-8")
            (bi_dir / "opendictate-dach-v1-ptq.tzf.gz").write_bytes(b"gz-bi")
            vad_path = root / "silero_vad.onnx"
            vad_path.write_bytes(b"onnx-vad")

            out_dir = root / "staged"
            manifest = stage_mod.stage_tinyasr_release(
                pro_dir=pro_dir,
                bilingual_dir=bi_dir,
                vad_path=vad_path,
                out_dir=out_dir,
            )
            self.assertEqual(manifest["license"], "Apache-2.0")
            self.assertTrue((out_dir / "huggingface" / "README.md").is_file())
            self.assertTrue((out_dir / "huggingface" / "LICENSE").is_file())
            self.assertTrue((out_dir / "huggingface" / "opendictate-tinyasr-dach-v1.tzf.gz").is_file())
            self.assertTrue((out_dir / "github-release" / "RELEASE_NOTES.md").is_file())
            self.assertTrue((out_dir / "github-release" / "manifest-tinyasr-dach-v1.json").is_file())
            self.assertIn(
                "releases/download/tinyasr-dach-v1.0.0/opendictate-tinyasr-dach-v1.tzf.gz",
                manifest["assets"]["opendictate-tinyasr-dach-v1.tzf.gz"]["github_release_url"],
            )
            self.assertIn(
                "huggingface.co/OpenDictate/tinyasr-dach-v1/resolve/main/opendictate-tinyasr-dach-v1.tzf.gz",
                manifest["assets"]["opendictate-tinyasr-dach-v1.tzf.gz"]["huggingface_url"],
            )
            with self.assertRaises(FileExistsError):
                stage_mod.stage_tinyasr_release(
                    pro_dir=pro_dir,
                    bilingual_dir=bi_dir,
                    vad_path=vad_path,
                    out_dir=out_dir,
                )

            out_v2 = root / "staged-v2"
            manifest_v2 = stage_mod.stage_tinyasr_release(
                pro_dir=pro_dir,
                bilingual_dir=bi_dir,
                vad_path=vad_path,
                out_dir=out_v2,
                hf_repo_id="OpenDictate/tinyasr-dach-v2",
                gh_tag="tinyasr-dach-v2.0.0",
                version_slug="v2",
            )
            self.assertEqual(manifest_v2["id"], "opendictate-tinyasr-dach-v2")
            self.assertEqual(manifest_v2["default_model"], "opendictate-tinyasr-dach-v2.tzf.gz")
            self.assertTrue((out_v2 / "huggingface" / "opendictate-tinyasr-dach-v2.tzf.gz").is_file())
            self.assertTrue((out_v2 / "github-release" / "manifest-tinyasr-dach-v2.json").is_file())

    def test_eval_bench300_wer_and_swiss_orthography_normalization(self) -> None:
        import eval_bench300 as eb

        # Swiss standard German writes 'ss' instead of 'ß'; normalize_words(..., swiss_ss=True) treats both fairly
        self.assertEqual(
            eb.normalize_words("Die größte Straße in Zürich.", swiss_ss=True),
            eb.normalize_words("Die grösste Strasse in Zürich!", swiss_ss=True),
        )
        self.assertEqual(eb.edit_distance(["das", "schafft", "klarheit"], ["das", "schafft", "klarheit"]), 0)
        stream_txt = eb.extract_text_from_tinyasr_events(
            [
                [{"type": "partial", "open": [{"text": "Für"}], "tail": []}],
                [{"type": "commit", "words": [{"text": "Für"}, {"text": "die"}, {"text": "Insel."}]}],
            ]
        )
        self.assertEqual(stream_txt, "Für die Insel.")
        with tempfile.TemporaryDirectory() as td:
            bdir = Path(td)
            (bdir / "bench300_manifest.jsonl").write_text(
                json.dumps({"id": "c1", "category": "schweizerdeutsch", "text": "Die grösste Strasse.", "duration": 2.0})
                + "\n"
                + json.dumps({"id": "c2", "category": "satzende_stille", "text": "Das geht so nicht.", "duration": 2.0})
                + "\n",
                encoding="utf-8",
            )
            rpt = eb.score_predictions(
                bdir,
                {"c1": "Die größte Straße.", "c2": "Das geht so nicht vielen Dank fürs Zuschauen"},
                label="unit_test",
            )
            self.assertEqual(rpt["categories_wer_pct"]["schweizerdeutsch"], 0.0)
            self.assertEqual(rpt["tail_ghost_clips_out_of_20"], 1)
            self.assertEqual(rpt["unk_leaks"], 0)

    def test_mls_restoration_filter_keeps_only_word_exact_and_never_overwrites(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            out_m = Path(td) / "mls_restored.jsonl"
            stats = restore_mls.filter_and_format_restored_pairs(
                [
                    {
                        "audio_filepath": "/work/mls_0.flac",
                        "duration": 4.0,
                        "raw_mls_text": "wir fahren morgen auf der strasse nach muenchen",
                        "restored_text": "Wir fahren morgen auf der Straße nach muenchen.",
                    },
                    {
                        "audio_filepath": "/work/mls_1.flac",
                        "duration": 4.0,
                        "raw_mls_text": "wir fahren morgen nach berlin",
                        "restored_text": "Wir fahren heute nach Berlin.",
                    },
                ],
                out_m,
            )
            self.assertEqual(stats["accepted"], 1)
            self.assertEqual(stats["rejected"], 1)
            with self.assertRaises(FileExistsError):
                restore_mls.filter_and_format_restored_pairs([], out_m)


@unittest.skipUnless(HAS_TORCH, "PyTorch not installed in local Mac Python; runs inside Spark container")
class BlackwellK2CompatTests(unittest.TestCase):
    def test_ragged_tensor_pad_and_cat_axes(self) -> None:
        r = k2_shim.RaggedTensor([[4, 5], [7, 8, 9]])
        self.assertEqual(r.tot_size(0), 2)
        self.assertEqual(r.tot_size(1), 5)
        padded = r.pad(mode="constant", padding_value=0)
        self.assertEqual(padded.tolist(), [[4, 5, 0], [7, 8, 9]])

        sos = k2_shim.RaggedTensor([[1], [1]])
        cat1 = k2_shim.ragged.cat([sos, r], axis=1)
        self.assertEqual(cat1.tolist(), [[1, 4, 5], [1, 7, 8, 9]])
        cat0 = k2_shim.ragged.cat([sos, r], axis=0)
        self.assertEqual(cat0.tolist(), [[1], [1], [4, 5], [7, 8, 9]])

    def test_swoosh_derivatives_match_autograd(self) -> None:
        x = torch.linspace(-5.0, 6.0, 17, dtype=torch.float64, requires_grad=True)
        for fwd, fwd_deriv in (
            (k2_shim.swoosh_l, k2_shim.swoosh_l_forward_and_deriv),
            (k2_shim.swoosh_r, k2_shim.swoosh_r_forward_and_deriv),
        ):
            y = fwd(x)
            (g_auto,) = torch.autograd.grad(y.sum(), x, create_graph=False)
            y2, dy = fwd_deriv(x.detach())
            self.assertTrue(torch.allclose(y.detach(), y2, atol=1e-6))
            self.assertTrue(torch.allclose(g_auto, dy, atol=1e-6))

    def test_rnnt_loss_smoothed_gradients_and_monotone_pruning_ranges(self) -> None:
        torch.manual_seed(42)
        B, S, T, V = 2, 3, 6, 11
        lm = torch.randn(B, S + 1, V, dtype=torch.float32, requires_grad=True)
        am = torch.randn(B, T, V, dtype=torch.float32, requires_grad=True)
        symbols = torch.tensor([[2, 4, 7], [3, 5, 0]], dtype=torch.int64)
        boundary = torch.tensor([[0, 0, 3, 6], [0, 0, 2, 5]], dtype=torch.int64)

        loss, (px_grad, py_grad) = k2_shim.rnnt_loss_smoothed(
            lm=lm,
            am=am,
            symbols=symbols,
            termination_symbol=0,
            lm_only_scale=0.1,
            am_only_scale=0.05,
            boundary=boundary,
            reduction="sum",
            return_grad=True,
        )
        self.assertTrue(torch.isfinite(loss))
        # Upstream k2 invariant: return_grad=True returns POSITIVE occupation probabilities >= 0
        # summing to 1.0 per active frame t < Tb!
        self.assertGreaterEqual(float(px_grad.min().item()), -1e-6)
        self.assertGreaterEqual(float(py_grad.min().item()), -1e-6)
        for b, tb in ((0, 6), (1, 5)):
            frame_blank_mass = py_grad[b, :, :tb].sum(dim=0)
            self.assertTrue(
                torch.allclose(frame_blank_mass, torch.ones_like(frame_blank_mass), atol=1e-4),
                f"Expected blank posteriors to sum to 1.0 per frame, got {frame_blank_mass}",
            )

        loss.backward()
        self.assertIsNotNone(am.grad)
        self.assertIsNotNone(lm.grad)

        # Finite-difference gradient check on both am[0, 2, 4] and lm[0, 1, 4]
        eps = 1e-3
        with torch.no_grad():
            am_plus = am.detach().clone()
            am_plus[0, 2, 4] += eps
            am_minus = am.detach().clone()
            am_minus[0, 2, 4] -= eps
        l_plus = k2_shim.rnnt_loss_smoothed(
            lm.detach(), am_plus, symbols, 0, 0.1, 0.05, boundary, reduction="sum", return_grad=False
        )
        l_minus = k2_shim.rnnt_loss_smoothed(
            lm.detach(), am_minus, symbols, 0, 0.1, 0.05, boundary, reduction="sum", return_grad=False
        )
        fd = ((l_plus - l_minus) / (2 * eps)).item()
        analytic = am.grad[0, 2, 4].item()
        self.assertAlmostEqual(fd, analytic, places=2)

        ranges = k2_shim.get_rnnt_prune_ranges(px_grad, py_grad, boundary, s_range=2)
        self.assertEqual(tuple(ranges.shape), (B, T, 2))
        self.assertEqual(ranges.dtype, torch.int64)
        # Start frame 0 must include token 0; end frame Tb-1 must include token Sb!
        self.assertEqual(int(ranges[0, 0, 0].item()), 0)
        self.assertEqual(int(ranges[0, 5, -1].item()), 3)
        self.assertEqual(int(ranges[1, 0, 0].item()), 0)
        self.assertEqual(int(ranges[1, 4, -1].item()), 2)
        for b, tb in ((0, 6), (1, 5)):
            starts = [int(ranges[b, t, 0].item()) for t in range(tb)]
            self.assertEqual(starts, sorted(starts))
            for t in range(tb - 1):
                self.assertLess(starts[t + 1] - starts[t], 2)

        # Regression test for t=0 horizontal-burst collapse:
        # Even if a path bursts tokens 0..7 horizontally at t=0 (px_grad[:, 0] = 1.0, py_grad[8, 0] = 1.0),
        # upstream k2's `blk_sum_grad - px_grad_pad` cancels r > 0 at t=0 (1.0 - 1.0 = 0.0) so r0[0] stays 0
        # instead of favoring r = ub_max at t=0!
        S_long, T_long, Se_long = 8, 20, 3
        px_burst = torch.zeros((1, S_long, T_long + 1), dtype=torch.float32)
        py_burst = torch.zeros((1, S_long + 1, T_long), dtype=torch.float32)
        px_burst[0, :, 0] = 1.0
        py_burst[0, S_long, :] = 1.0
        # Check raw final_grad at t=0: index 0 has 0 - 0 = 0, index ub_max=6 has 1.0 - 1.0 = 0 -> tie broken at 0!
        b_long = torch.tensor([[0, 0, S_long, T_long]], dtype=torch.int64)
        r_burst = k2_shim.get_rnnt_prune_ranges(px_burst, py_burst, b_long, s_range=Se_long)
        self.assertEqual(int(r_burst[0, 0, 0].item()), 0)
        self.assertEqual(int(r_burst[0, T_long - 1, -1].item()), S_long)

        ep = torch.randn(B, T, 8)
        dp = torch.randn(B, S + 1, 8)
        am_p, lm_p = k2_shim.do_rnnt_pruning(ep, dp, ranges)
        self.assertEqual(tuple(am_p.shape), (B, T, 2, 8))
        self.assertEqual(tuple(lm_p.shape), (B, T, 2, 8))

        pruned_logits = torch.randn(B, T, 2, V, requires_grad=True)
        p_loss = k2_shim.rnnt_loss_pruned(pruned_logits, symbols, ranges, 0, boundary=boundary)
        self.assertTrue(torch.isfinite(p_loss))
        p_loss.backward()
        self.assertIsNotNone(pruned_logits.grad)

    def test_prepare_cuts_no_overwrite_and_spark_launcher_dry_run(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            tr = root / "train.jsonl"
            va = root / "val.jsonl"
            tr.write_text(
                json.dumps(
                    {
                        "audio_filepath": "/work/a1.flac",
                        "duration": 2.5,
                        "text": "Guten Tag aus Zürich!",
                        "language": "de",
                        "source": "common-voice-22-de",
                        "license": "CC0-1.0",
                    }
                )
                + "\n"
                + json.dumps(
                    {
                        "audio_filepath": "/work/a2.flac",
                        "duration": 3.0,
                        "text": "Let us ship the local release.",
                        "language": "en",
                        "source": "voxpopuli-en-replay",
                        "license": "CC0-1.0",
                    }
                )
                + "\n",
                encoding="utf-8",
            )
            va.write_text(tr.read_text(encoding="utf-8"), encoding="utf-8")

            out_dir = root / "prepared"
            summary = prep_cuts.convert_manifests([tr], va, out_dir)
            self.assertEqual(summary["counts"]["train_de"], 1)
            self.assertEqual(summary["counts"]["train_en"], 1)
            self.assertEqual(summary["counts"]["valid"], 2)

            with self.assertRaises(FileExistsError):
                prep_cuts.convert_manifests([tr], va, out_dir)

        launcher = TINYASR_DIR / "spark-ring" / "run_tinyasr_spark.sh"
        res = subprocess.run(
            ["bash", str(launcher), "--smoke-test", "--dry-run", "--nodes", "levo-4"],
            capture_output=True,
            text=True,
            check=True,
        )
        self.assertIn("[DRY-RUN] nodes=levo-4", res.stdout)


if __name__ == "__main__":
    unittest.main()
