#!/usr/bin/env python3
"""Benchmark Parakeet ASR models on a DACH audio manifest (Step P0 & post-FT).

Measures:
- Exact Word Error Rate (WER) and Character Error Rate (CER), both verbatim
  (preserving German capitalization & punctuation) and normalized
- Keyword / Denglisch term hit rate (optional per-utterance keywords list)
- Real-Time Factor (RTF) when audio durations are available

Supports:
- --check-manifest-only for 100% offline schema & path verification
- --backend nemo (PyTorch/NeMo .nemo checkpoint or Hugging Face model ID)
- --backend onnx-asr (local exported 4-file ONNX directory or model name)

Never overwrites --output (uses exclusive 'x' file creation).
"""

from __future__ import annotations

import argparse
import json
import re
import sys
import time
from pathlib import Path
from typing import Callable

PUNCT_RE = re.compile(r"[^\w\säöüÄÖÜß-]", re.UNICODE)
SPACE_RE = re.compile(r"\s+")


def normalize_for_wer(text: str) -> str:
    cleaned = PUNCT_RE.sub(" ", text.casefold())
    return SPACE_RE.sub(" ", cleaned).strip()


def edit_distance(ref: list[str], hyp: list[str]) -> int:
    """Standard Levenshtein distance between two token or character sequences."""
    if not ref:
        return len(hyp)
    if not hyp:
        return len(ref)
    prev = list(range(len(hyp) + 1))
    for i, r_tok in enumerate(ref, start=1):
        curr = [i] + [0] * len(hyp)
        for j, h_tok in enumerate(hyp, start=1):
            cost = 0 if r_tok == h_tok else 1
            curr[j] = min(prev[j] + 1, curr[j - 1] + 1, prev[j - 1] + cost)
        prev = curr
    return prev[-1]


def score_utterance(reference: str, hypothesis: str, keywords: list[str] | None = None) -> dict:
    """Return exact verbatim and normalized edit counts plus optional keyword hits."""
    ref_raw_words = reference.strip().split()
    hyp_raw_words = hypothesis.strip().split()
    ref_norm_words = normalize_for_wer(reference).split()
    hyp_norm_words = normalize_for_wer(hypothesis).split()

    ref_chars = list(reference.strip())
    hyp_chars = list(hypothesis.strip())

    kw_total = 0
    kw_hits = 0
    if keywords:
        hyp_lower = hypothesis.casefold()
        for kw in keywords:
            token = kw.strip()
            if not token:
                continue
            kw_total += 1
            if token.casefold() in hyp_lower:
                kw_hits += 1

    return {
        "verbatim_word_edits": edit_distance(ref_raw_words, hyp_raw_words),
        "verbatim_words": len(ref_raw_words),
        "norm_word_edits": edit_distance(ref_norm_words, hyp_norm_words),
        "norm_words": len(ref_norm_words),
        "char_edits": edit_distance(ref_chars, hyp_chars),
        "chars": len(ref_chars),
        "keyword_hits": kw_hits,
        "keyword_total": kw_total,
    }


def load_manifest(path: Path) -> list[dict]:
    """Load and validate a JSONL ASR evaluation manifest."""
    entries: list[dict] = []
    seen: set[str] = set()
    for idx, raw in enumerate(path.read_text(encoding="utf-8").splitlines(), start=1):
        line = raw.strip()
        if not line:
            continue
        row = json.loads(line)
        audio = row.get("audio_filepath")
        text = row.get("text")
        if not isinstance(audio, str) or not audio.strip():
            raise ValueError(f"line {idx}: missing non-empty 'audio_filepath'")
        if not isinstance(text, str) or not text.strip():
            raise ValueError(f"line {idx}: missing non-empty 'text'")
        uid = str(row.get("id", f"utt_{idx:05d}"))
        if uid in seen:
            raise ValueError(f"line {idx}: duplicate utterance id {uid!r}")
        seen.add(uid)
        duration = float(row.get("duration", 0.0))
        if duration < 0.0:
            raise ValueError(f"line {idx}: negative duration {duration}")
        keywords = row.get("keywords", [])
        if not isinstance(keywords, list) or not all(isinstance(k, str) for k in keywords):
            raise ValueError(f"line {idx}: 'keywords' must be a list of strings")
        entries.append(
            {
                "id": uid,
                "audio_filepath": audio,
                "text": text,
                "duration": duration,
                "keywords": keywords,
                "tag": str(row.get("tag", "default")),
            }
        )
    if not entries:
        raise ValueError("manifest contains no utterances")
    return entries


def evaluate_manifest(
    entries: list[dict],
    transcribe_fn: Callable[[str], str],
) -> dict:
    """Run transcribe_fn over all manifest entries and aggregate WER/CER/RTF."""
    totals = {
        "verbatim_word_edits": 0,
        "verbatim_words": 0,
        "norm_word_edits": 0,
        "norm_words": 0,
        "char_edits": 0,
        "chars": 0,
        "keyword_hits": 0,
        "keyword_total": 0,
    }
    total_audio_s = 0.0
    t0 = time.monotonic()
    per_utt = []
    for entry in entries:
        hyp = transcribe_fn(entry["audio_filepath"])
        m = score_utterance(entry["text"], hyp, entry["keywords"])
        for k in totals:
            totals[k] += m[k]
        total_audio_s += entry["duration"]
        per_utt.append({"id": entry["id"], "tag": entry["tag"], "metrics": m})
    elapsed_s = max(time.monotonic() - t0, 1e-6)

    def ratio(num: int, den: int) -> float | None:
        return round(num / den, 4) if den > 0 else None

    return {
        "utterances": len(entries),
        "wer_verbatim": ratio(totals["verbatim_word_edits"], totals["verbatim_words"]),
        "wer_normalized": ratio(totals["norm_word_edits"], totals["norm_words"]),
        "cer_verbatim": ratio(totals["char_edits"], totals["chars"]),
        "keyword_accuracy": ratio(totals["keyword_hits"], totals["keyword_total"]),
        "audio_seconds": round(total_audio_s, 2),
        "wall_seconds": round(elapsed_s, 3),
        "rtf": round(elapsed_s / total_audio_s, 4) if total_audio_s > 0 else None,
        "totals": totals,
        "results": per_utt,
    }


def _make_nemo_transcriber(model_ref: str) -> Callable[[str], str]:
    import nemo.collections.asr as nemo_asr

    model_path = Path(model_ref)
    if model_path.is_file():
        asr_model = nemo_asr.models.ASRModel.restore_from(str(model_path))
    else:
        asr_model = nemo_asr.models.ASRModel.from_pretrained(model_name=model_ref)
    asr_model.eval()

    def run(audio_path: str) -> str:
        out = asr_model.transcribe([audio_path], verbose=False)
        first = out[0]
        return first.text if hasattr(first, "text") else str(first)

    return run


def _make_onnx_asr_transcriber(model_ref: str) -> Callable[[str], str]:
    import onnx_asr

    model_path = Path(model_ref)
    if model_path.is_dir():
        model = onnx_asr.load_model("nemo-parakeet-tdt-0.6b-v3", str(model_path))
    else:
        model = onnx_asr.load_model(model_ref)
    return lambda audio_path: str(model.recognize(audio_path))


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--manifest", type=Path, required=True, help="JSONL eval manifest")
    parser.add_argument("--backend", choices=("nemo", "onnx-asr"), default="nemo")
    parser.add_argument("--model", type=str, help="HF model ID, .nemo checkpoint, or local ONNX directory")
    parser.add_argument("--check-manifest-only", action="store_true", help="validate manifest offline without loading models")
    parser.add_argument("--output", type=Path, required=True, help="new JSON report path (never overwrites)")
    args = parser.parse_args()

    if args.output.exists():
        print(f"error: refusing to overwrite existing report {args.output}", file=sys.stderr)
        return 2

    entries = load_manifest(args.manifest)
    if args.check_manifest_only:
        report = {
            "manifest": str(args.manifest),
            "mode": "check_manifest_only",
            "utterances": len(entries),
            "audio_seconds": round(sum(e["duration"] for e in entries), 2),
        }
    else:
        if not args.model:
            print("error: --model is required unless --check-manifest-only is set", file=sys.stderr)
            return 2
        transcriber = (
            _make_nemo_transcriber(args.model)
            if args.backend == "nemo"
            else _make_onnx_asr_transcriber(args.model)
        )
        report = {
            "manifest": str(args.manifest),
            "backend": args.backend,
            "model": args.model,
            **evaluate_manifest(entries, transcriber),
        }

    args.output.parent.mkdir(parents=True, exist_ok=True)
    with args.output.open("x", encoding="utf-8") as handle:
        json.dump(report, handle, indent=2, ensure_ascii=False)
        handle.write("\n")
    print(json.dumps({k: v for k, v in report.items() if k != "results"}))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
