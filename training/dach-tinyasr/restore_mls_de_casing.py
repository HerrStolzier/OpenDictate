#!/usr/bin/env python3
"""Restore true German capitalization, 'ß', and punctuation on MLS-DE (CC-BY-4.0).

Multilingual LibriSpeech German (`facebook/multilingual_librispeech`, `CC-BY-4.0`) provides
~1,966 hours of clean 16-kHz speech, but its reference transcripts are lowercase without
punctuation. This tool runs `OpenDictate-Parakeet-DACH-v2.1-clean` over MLS-DE clips and
retains ONLY clips that pass `config.is_word_exact_restoration(raw_mls_text, restored_text)`
(100% word-for-word lexical agreement, differing solely in casing, 'ss' -> 'ß', and punctuation).
"""

from __future__ import annotations

import argparse
import json
from pathlib import Path

from config import assert_corpus_allowed, is_word_exact_restoration, sanitize_for_tinyasr_vocab

MLS_CORPUS_ID = "facebook/multilingual_librispeech"
MLS_LICENSE = "CC-BY-4.0"


def filter_and_format_restored_pairs(
    candidates: list[dict],
    out_manifest: Path,
) -> dict:
    """Filter pre-transcribed `{audio_filepath, duration, raw_mls_text, restored_text}` records."""
    assert_corpus_allowed(MLS_CORPUS_ID, MLS_LICENSE)
    if out_manifest.exists():
        raise FileExistsError(f"Refusing to overwrite existing manifest: {out_manifest}")
    out_manifest.parent.mkdir(parents=True, exist_ok=True)

    accepted = 0
    rejected = 0
    accepted_hours = 0.0

    with out_manifest.open("w", encoding="utf-8") as fh:
        for row in candidates:
            raw_ref = row.get("raw_mls_text", "")
            restored = row.get("restored_text", "")
            dur = float(row.get("duration", 0.0))
            if dur < 0.5 or dur > 30.0 or not is_word_exact_restoration(raw_ref, restored):
                rejected += 1
                continue
            clean = sanitize_for_tinyasr_vocab(restored, language="de")
            out_row = {
                "audio_filepath": row["audio_filepath"],
                "duration": round(dur, 4),
                "raw_mls_text": raw_ref,
                "restored_text": clean,
                "language": "de",
                "source": MLS_CORPUS_ID,
                "license": MLS_LICENSE,
            }
            fh.write(json.dumps(out_row, ensure_ascii=False) + "\n")
            accepted += 1
            accepted_hours += dur / 3600.0

    return {
        "accepted": accepted,
        "rejected": rejected,
        "accept_rate": round(accepted / max(1, accepted + rejected), 4),
        "accepted_hours": round(accepted_hours, 3),
        "out_manifest": str(out_manifest),
    }


def stream_and_restore_mls_de(
    nemo_checkpoint: Path,
    out_dir: Path,
    target_hours: float = 1000.0,
    batch_size: int = 32,
) -> dict:
    """Stream MLS-DE (`CC-BY-4.0`) from Hugging Face, transcribe in batches with Parakeet-DACH,
    and save 16-kHz FLACs + `mls_de_restored.jsonl` for exact word-matched clips.
    """
    assert_corpus_allowed(MLS_CORPUS_ID, MLS_LICENSE)
    if out_dir.exists() and any(out_dir.iterdir()):
        raise FileExistsError(f"Refusing to overwrite non-empty directory: {out_dir}")

    import nemo.collections.asr as nemo_asr
    import soundfile as sf
    from datasets import Audio, load_dataset

    audio_dir = out_dir / "audio"
    audio_dir.mkdir(parents=True, exist_ok=True)
    manifest_path = out_dir / "mls_de_restored.jsonl"

    asr_model = nemo_asr.models.ASRModel.restore_from(restore_path=str(nemo_checkpoint))
    asr_model.eval()
    asr_model.cuda()

    ds = load_dataset(MLS_CORPUS_ID, "german", split="train", streaming=True)
    ds = ds.cast_column("audio", Audio(sampling_rate=16000))

    accepted = 0
    rejected = 0
    accepted_hours = 0.0
    buf_paths: list[Path] = []
    buf_meta: list[tuple[str, float]] = []

    def flush_batch(fh) -> None:
        nonlocal accepted, rejected, accepted_hours
        if not buf_paths:
            return
        hyps = asr_model.transcribe([str(p) for p in buf_paths], batch_size=len(buf_paths), verbose=False)
        if isinstance(hyps, tuple):
            hyps = hyps[0]
        for flac_p, (raw_txt, dur), hyp_obj in zip(buf_paths, buf_meta, hyps):
            hyp_txt = hyp_obj.text if hasattr(hyp_obj, "text") else str(hyp_obj)
            if is_word_exact_restoration(raw_txt, hyp_txt):
                clean = sanitize_for_tinyasr_vocab(hyp_txt, language="de")
                fh.write(
                    json.dumps(
                        {
                            "audio_filepath": str(flac_p.resolve()),
                            "duration": round(dur, 4),
                            "raw_mls_text": raw_txt,
                            "restored_text": clean,
                            "language": "de",
                            "source": MLS_CORPUS_ID,
                            "license": MLS_LICENSE,
                        },
                        ensure_ascii=False,
                    )
                    + "\n"
                )
                accepted += 1
                accepted_hours += dur / 3600.0
            else:
                rejected += 1
                flac_p.unlink(missing_ok=True)
        buf_paths.clear()
        buf_meta.clear()

    with manifest_path.open("w", encoding="utf-8") as fh:
        for idx, item in enumerate(ds):
            if accepted_hours >= target_hours:
                break
            arr = item["audio"]["array"]
            sr = item["audio"]["sampling_rate"]
            dur = float(len(arr)) / float(sr)
            raw_txt = (item.get("transcript") or item.get("text") or "").strip()
            if dur < 1.0 or dur > 28.0 or len(raw_txt) < 6:
                continue
            tmp_flac = audio_dir / f"mls_de_{idx:08d}.flac"
            sf.write(str(tmp_flac), arr, 16000, format="FLAC", subtype="PCM_16")
            buf_paths.append(tmp_flac)
            buf_meta.append((raw_txt, dur))
            if len(buf_paths) >= batch_size:
                flush_batch(fh)
        flush_batch(fh)

    summary = {
        "accepted": accepted,
        "rejected": rejected,
        "accept_rate": round(accepted / max(1, accepted + rejected), 4),
        "accepted_hours": round(accepted_hours, 3),
        "manifest": str(manifest_path),
    }
    (out_dir / "mls_summary.json").write_text(json.dumps(summary, indent=2), encoding="utf-8")
    return summary


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--nemo-checkpoint", type=Path, required=True)
    ap.add_argument("--out-dir", type=Path, required=True)
    ap.add_argument("--target-hours", type=float, default=1000.0)
    ap.add_argument("--batch-size", type=int, default=32)
    args = ap.parse_args()
    res = stream_and_restore_mls_de(
        nemo_checkpoint=args.nemo_checkpoint,
        out_dir=args.out_dir,
        target_hours=args.target_hours,
        batch_size=args.batch_size,
    )
    print(json.dumps(res, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
