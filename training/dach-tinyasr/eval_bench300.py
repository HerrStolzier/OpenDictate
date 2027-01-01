#!/usr/bin/env python3
"""Evaluate TinyASR (.tzf / .tzf.gz) or external JSONL predictions on the frozen 300-clip DACH v2 benchmark.

Computes normalized German/DACH Word Error Rate (WER), literal WER, `<unk>` leak count,
and trailing ghost-word rate across all 7 categories:
- hochdeutsch_alltag (60)
- oesterreich (60)
- schweizerdeutsch (60)
- raum_mikrofon (60)
- leise_sprache (20)
- denglisch_namen (20)
- satzende_stille (20)

Never overwrites an existing `--out-report` path.
"""

from __future__ import annotations

import argparse
import collections
import gzip
import json
import re
import subprocess
import sys
import tempfile
from pathlib import Path

GERMAN_NUM_WORDS = {
    "null": "0",
    "eins": "1",
    "ein": "1",
    "eine": "1",
    "zwei": "2",
    "drei": "3",
    "vier": "4",
    "fünf": "5",
    "sechs": "6",
    "sieben": "7",
    "acht": "8",
    "neun": "9",
    "zehn": "10",
    "elf": "11",
    "zwölf": "12",
    "zwanzig": "20",
    "dreißig": "30",
    "dreissig": "30",
    "vierzig": "40",
    "fünfzig": "50",
    "sechzig": "60",
    "siebzig": "70",
    "achtzig": "80",
    "neunzig": "90",
    "hundert": "100",
    "einhundert": "100",
    "tausend": "1000",
    "eintausend": "1000",
}


def normalize_words(text: str, swiss_ss: bool = False) -> list[str]:
    t = text.lower().strip()
    if swiss_ss:
        t = t.replace("ß", "ss")
    t = re.sub(r"[-–—/]", " ", t)
    t = re.sub(r"[^\w\säöüß]", "", t, flags=re.UNICODE)
    words = [GERMAN_NUM_WORDS.get(w, w) for w in t.split() if w]
    return words


def edit_distance(a: list[str], b: list[str]) -> int:
    m, n = len(a), len(b)
    dp = list(range(n + 1))
    for i in range(1, m + 1):
        prev = dp[0]
        dp[0] = i
        for j in range(1, n + 1):
            cur = dp[j]
            if a[i - 1] == b[j - 1]:
                dp[j] = prev
            else:
                dp[j] = 1 + min(prev, dp[j], dp[j - 1])
            prev = cur
    return dp[n]


def extract_text_from_tinyasr_events(events: list) -> str:
    parts: list[str] = []
    for ev in events:
        items = [ev] if isinstance(ev, dict) else (ev if isinstance(ev, list) else [])
        for sub in items:
            if not isinstance(sub, dict):
                continue
            ev_type = sub.get("type")
            if ev_type == "commit" and isinstance(sub.get("words"), list):
                words = [str(w.get("text", "")).strip() for w in sub["words"] if isinstance(w, dict) and w.get("text")]
                if words:
                    parts.append(" ".join(words))
            elif ev_type in ("final", "segment", None):
                txt = (sub.get("text") or "").strip()
                if txt:
                    parts.append(txt)
    return " ".join(p for p in parts if p).strip()


def run_tinyasr_bench(
    runner_bin: Path,
    model_path: Path,
    vad_path: Path,
    bench_dir: Path,
    mode: str = "file",
) -> tuple[dict[str, str], dict]:
    manifest_path = bench_dir / "bench300_manifest.jsonl"
    rows = [json.loads(line) for line in manifest_path.read_text(encoding="utf-8").splitlines() if line.strip()]

    with tempfile.TemporaryDirectory() as td:
        td_path = Path(td)
        if model_path.name.endswith(".gz"):
            raw_tzf = td_path / "model.tzf"
            with gzip.open(model_path, "rb") as f_in:
                raw_tzf.write_bytes(f_in.read())
        else:
            raw_tzf = model_path

        jobs_tsv = td_path / "jobs.tsv"
        with jobs_tsv.open("w", encoding="utf-8") as fh:
            for r in rows:
                pcm_abs = (bench_dir / r["pcm"]).resolve()
                fh.write(f"{r['id']}\tde\t{mode}\t{pcm_abs}\n")

        proc = subprocess.run(
            [str(runner_bin), str(raw_tzf), str(vad_path), str(jobs_tsv)],
            capture_output=True,
            text=True,
            check=True,
        )
        parsed = json.loads(proc.stdout)

    hyps: dict[str, str] = {}
    total_infer_ms = 0.0
    for item in parsed.get("results", []):
        hyps[item["job_id"]] = extract_text_from_tinyasr_events(item.get("events", []))
        total_infer_ms += float(item.get("infer_ms", 0.0))

    perf = {
        "load_ms": parsed.get("load_ms"),
        "peak_rss_mb": round(float(parsed.get("final_peak_rss_kb", 0)) / 1024.0, 2),
        "total_infer_sec": round(total_infer_ms / 1000.0, 2),
    }
    return hyps, perf


def score_predictions(bench_dir: Path, hyps: dict[str, str], label: str, perf: dict | None = None) -> dict:
    manifest_path = bench_dir / "bench300_manifest.jsonl"
    rows = [json.loads(line) for line in manifest_path.read_text(encoding="utf-8").splitlines() if line.strip()]

    cat_edits: dict[str, int] = collections.Counter()
    cat_words: dict[str, int] = collections.Counter()
    cat_counts: dict[str, int] = collections.Counter()
    unk_leaks = 0
    tail_ghost_clips = 0
    total_audio_sec = 0.0
    per_clip = []

    for r in rows:
        cid = r["id"]
        cat = r["category"]
        ref = r["text"]
        hyp = hyps.get(cid, "")
        total_audio_sec += float(r.get("duration", 0.0))
        if "<unk>" in hyp or "⁇" in hyp or "\ufffd" in hyp:
            unk_leaks += 1

        swiss = cat == "schweizerdeutsch" or ("spc" in r.get("source", "").lower())
        rw = normalize_words(ref, swiss_ss=swiss)
        hw = normalize_words(hyp, swiss_ss=swiss)
        ed = edit_distance(rw, hw)
        n_ref = max(1, len(rw))

        cat_edits[cat] += ed
        cat_words[cat] += n_ref
        cat_counts[cat] += 1

        if cat == "satzende_stille" and len(hw) >= len(rw) + 2:
            tail_ghost_clips += 1

        per_clip.append(
            {
                "id": cid,
                "category": cat,
                "ref": ref,
                "hyp": hyp,
                "wer": round(ed / n_ref, 4),
            }
        )

    categories_wer = {
        cat: round(100.0 * cat_edits[cat] / max(1, cat_words[cat]), 2)
        for cat in sorted(cat_counts.keys())
    }
    overall_wer = round(100.0 * sum(cat_edits.values()) / max(1, sum(cat_words.values())), 2)
    core_240_cats = ("hochdeutsch_alltag", "oesterreich", "schweizerdeutsch", "raum_mikrofon")
    core_240_wer = round(
        100.0
        * sum(cat_edits[c] for c in core_240_cats)
        / max(1, sum(cat_words[c] for c in core_240_cats)),
        2,
    )

    out = {
        "label": label,
        "num_clips": len(rows),
        "total_audio_sec": round(total_audio_sec, 1),
        "overall_300_wer_pct": overall_wer,
        "core_240_dach_wer_pct": core_240_wer,
        "categories_wer_pct": categories_wer,
        "unk_leaks": unk_leaks,
        "tail_ghost_clips_out_of_20": tail_ghost_clips,
    }
    if perf:
        if perf.get("total_infer_sec", 0) > 0:
            perf = dict(perf)
            perf["rtfx"] = round(total_audio_sec / perf["total_infer_sec"], 1)
        out["performance"] = perf
    out["clips"] = per_clip
    return out


def main(argv: list[str] | None = None) -> int:
    p = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    p.add_argument("--bench-dir", type=Path, required=True)
    p.add_argument("--label", required=True)
    p.add_argument("--out-report", type=Path, required=True)
    p.add_argument("--model", type=Path, help="TinyASR .tzf or .tzf.gz model file")
    p.add_argument(
        "--runner-bin",
        type=Path,
        default=Path.home() / "opendictate-models/tinyasr-dach-phase0-bench/bench_tinyasr_30",
    )
    p.add_argument(
        "--vad",
        type=Path,
        default=Path.home() / "opendictate-models/tinyasr-dach-phase0-bench/models/silero_vad.onnx",
    )
    p.add_argument("--mode", choices=("file", "stream"), default="file")
    p.add_argument("--hyps-jsonl", type=Path, help="Optional JSONL {id, hyp} from external teacher model")
    args = p.parse_args(argv)

    if args.out_report.exists():
        raise FileExistsError(f"Refusing to overwrite existing benchmark report: {args.out_report}")

    if args.hyps_jsonl:
        hyps = {}
        for line in args.hyps_jsonl.read_text(encoding="utf-8").splitlines():
            if line.strip():
                r = json.loads(line)
                hyps[r["id"]] = r["hyp"]
        perf = None
    elif args.model:
        hyps, perf = run_tinyasr_bench(args.runner_bin, args.model, args.vad, args.bench_dir, mode=args.mode)
    else:
        p.error("Provide either --model or --hyps-jsonl")

    report = score_predictions(args.bench_dir, hyps, label=args.label, perf=perf)
    args.out_report.parent.mkdir(parents=True, exist_ok=True)
    with args.out_report.open("x", encoding="utf-8") as fh:
        json.dump(report, fh, indent=2, ensure_ascii=False)
        fh.write("\n")

    summary = {k: v for k, v in report.items() if k != "clips"}
    print(json.dumps(summary, indent=2, ensure_ascii=False))
    return 0


if __name__ == "__main__":
    sys.exit(main())
