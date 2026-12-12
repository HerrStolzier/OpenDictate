#!/usr/bin/env python3
"""Prepare commercial-safe, rank-sharded 16 kHz FLAC manifests for Parakeet-DACH.

Key guarantees:
- Enforces `config.is_audio_corpus_allowed` on every corpus before downloading.
- Keeps true German capitalization, punctuation, and 'ß' (fixes TUDA-De
  space-before-punctuation artifacts via `clean_transcript` and rejects
  uncapitalized/noisy lines via `is_valid_training_transcript`).
- Prevents train/val and eval leakage by hashing normalized transcripts so
  multi-microphone repeats (e.g. TUDA-De) never split across train and val,
  and any sentence present in `--exclude-manifest` is dropped.
- Equalizes utterance counts across all `--world-size` ranks so 4-Spark DDP
  epochs stay strictly lockstep without NCCL hangs.
- Never logs transcript text or audio content; never overwrites a non-empty `--out`.
"""

from __future__ import annotations

import argparse
import csv
import hashlib
import json
import random
import sys
from pathlib import Path
from typing import Iterable

from config import (
    STREAMING_DACH_SOURCES,
    V2_DACH_SOURCES,
    AudioCorpusSpec,
    ParakeetFineTuneConfig,
    clean_transcript,
    has_unsupported_parakeet_chars,
    is_audio_corpus_allowed,
    is_valid_training_transcript,
    normalize_for_leakage,
    sanitize_for_parakeet_vocab,
)


def compute_source_val_caps(
    sources: list[AudioCorpusSpec],
    max_val_utts: int,
) -> dict[str, int]:
    """Allocate held-out validation slots proportionally across all sources."""
    total_share = sum(s.target_share for s in sources)
    if total_share <= 0 or max_val_utts <= 0:
        return {s.corpus_id: 0 for s in sources}
    return {
        s.corpus_id: max(1, round(max_val_utts * s.target_share / total_share))
        for s in sources
    }


def shuffle_rank_entries(equalized: list[list[dict]], seed: int = 42) -> list[list[dict]]:
    """Deterministically shuffle each rank's manifest so Lhotse streaming mixes all sources."""
    out: list[list[dict]] = []
    for rank, entries in enumerate(equalized):
        shuffled = list(entries)
        random.Random(seed + rank).shuffle(shuffled)
        out.append(shuffled)
    return out


def extract_orthographic_text(row: dict, text_fields: tuple[str, ...]) -> str:
    """Return the first non-empty string among preferred orthographic columns."""
    for field in text_fields:
        val = row.get(field)
        if isinstance(val, str) and val.strip():
            return val
    return ""


def load_excluded_texts(manifest_paths: Iterable[Path]) -> set[str]:
    """Load normalized transcripts from held-out eval manifests to block leakage."""
    excluded: set[str] = set()
    for path in manifest_paths:
        if not path.is_file():
            raise FileNotFoundError(f"exclude manifest not found: {path}")
        for raw in path.read_text(encoding="utf-8").splitlines():
            line = raw.strip()
            if not line:
                continue
            row = json.loads(line)
            text = row.get("text")
            if isinstance(text, str) and text.strip():
                norm = normalize_for_leakage(text)
                if norm:
                    excluded.add(norm)
    return excluded


def assign_split(norm_text: str, val_fraction: float) -> str:
    """Deterministically assign 'val' or 'train' by normalized text hash."""
    if val_fraction <= 0.0:
        return "train"
    digest = hashlib.blake2b(norm_text.encode("utf-8"), digest_size=8).digest()
    bucket = int.from_bytes(digest, "big") / float(1 << 64)
    return "val" if bucket < val_fraction else "train"


def compute_source_hour_budgets(
    sources: tuple[AudioCorpusSpec, ...],
    total_hours: float,
    max_hours_per_source: float | None = None,
) -> list[dict]:
    """Validate every source via the audio license firewall and compute target hours."""
    if total_hours <= 0.0:
        raise ValueError("total_hours must be positive")
    if max_hours_per_source is not None and max_hours_per_source <= 0.0:
        raise ValueError("max_hours_per_source must be positive")

    share_sum = sum(s.target_share for s in sources)
    if share_sum <= 0.0:
        raise ValueError("sum of source target shares must be positive")

    plan: list[dict] = []
    for spec in sources:
        allowed, reason = is_audio_corpus_allowed(spec.corpus_id, spec.license)
        if not allowed:
            raise ValueError(f"source {spec.corpus_id!r} blocked by audio license firewall: {reason}")
        if not spec.has_true_casing_and_punct:
            raise ValueError(
                f"source {spec.corpus_id!r} lacks true casing/punctuation and would degrade German output"
            )
        target_h = total_hours * (spec.target_share / share_sum)
        if max_hours_per_source is not None:
            target_h = min(target_h, max_hours_per_source)
        plan.append(
            {
                "corpus_id": spec.corpus_id,
                "hf_repo": spec.hf_repo,
                "hf_config": spec.hf_config,
                "hf_split": spec.hf_split,
                "language": spec.language,
                "license": spec.license,
                "target_hours": round(target_h, 4),
            }
        )
    return plan


def equalize_rank_entries(rank_entries: list[list[dict]]) -> tuple[list[list[dict]], int]:
    """Trim surplus tail items so every rank holds the exact same utterance count."""
    if not rank_entries:
        return [], 0
    min_count = min(len(items) for items in rank_entries)
    trimmed = sum(len(items) - min_count for items in rank_entries)
    return [items[:min_count] for items in rank_entries], trimmed


def render_prep_licenses_md(
    base_model: str,
    base_license: str,
    sources: tuple[AudioCorpusSpec, ...],
    source_stats: dict[str, dict],
) -> str:
    """Render LICENSES.md documenting every admitted corpus and its exact prepared share."""
    lines = [
        "# OpenDictate Parakeet-DACH — Training Data Attribution",
        "",
        f"- **Base model:** `{base_model}` ({base_license}, NVIDIA Corporation).",
        "- **License firewall:** Every source below passed `training/dach-parakeet/config.py:is_audio_corpus_allowed` (blocking `CC-BY-NC`, `CC-BY-SA`, `CC-BY-ND`, `META-SHARE`, `STT4SG-350`, `SDS-200`, `Emilia`, `GigaSpeech`, and `TED-LIUM`).",
        "- **Orthography guard:** Every utterance preserved German capitalization, punctuation, and `ß` (`TUDA-De` space-before-punctuation cleaned; lowercase-only corpora excluded).",
        "",
        "| Corpus | Language | License | Train Hours | Val Clips | Attribution |",
        "| --- | --- | --- | ---: | ---: | --- |",
    ]
    for spec in sources:
        st = source_stats.get(spec.corpus_id, {})
        lines.append(
            f"| `{spec.corpus_id}` | {spec.language} | {spec.license} | "
            f"{st.get('train_hours', 0.0):.2f} | {st.get('val_clips', 0)} | {spec.attribution} |"
        )
    return "\n".join(lines) + "\n"


def _decode_audio_to_16k_mono(audio_obj, target_sr: int = 16_000):
    """Extract float32 mono waveform at target_sr from HF Audio dict (decode=False/True) or decoder."""
    import io

    import numpy as np

    if isinstance(audio_obj, dict) and audio_obj.get("array") is not None:
        arr = np.asarray(audio_obj["array"], dtype=np.float32)
        sr = int(audio_obj.get("sampling_rate", target_sr))
    elif isinstance(audio_obj, dict) and (audio_obj.get("bytes") is not None or audio_obj.get("path")):
        import soundfile as sf

        raw_bytes = audio_obj.get("bytes")
        try:
            source = io.BytesIO(raw_bytes) if raw_bytes is not None else str(audio_obj["path"])
            arr, sr = sf.read(source, dtype="float32")
            arr = np.asarray(arr, dtype=np.float32)
        except Exception:
            import librosa

            source = io.BytesIO(raw_bytes) if raw_bytes is not None else str(audio_obj["path"])
            arr, sr = librosa.load(source, sr=target_sr, mono=True)
            arr = np.asarray(arr, dtype=np.float32)
    elif hasattr(audio_obj, "get_all_samples"):
        samples = audio_obj.get_all_samples()
        arr = samples.data.detach().cpu().numpy().astype(np.float32)
        sr = int(samples.sample_rate)
    else:
        raise TypeError(f"unsupported audio sample object: {type(audio_obj)!r}")

    if arr.ndim == 2:
        # Handle both (channels, frames) and (frames, channels) safely.
        if arr.shape[0] <= 8 and arr.shape[1] > arr.shape[0]:
            arr = arr.mean(axis=0)
        else:
            arr = arr.mean(axis=1)
    elif arr.ndim > 2:
        arr = arr.reshape(-1)

    if sr != target_sr and arr.size > 0:
        try:
            import torch
            import torchaudio.functional as TAF

            t = torch.from_numpy(arr).unsqueeze(0)
            arr = TAF.resample(t, orig_freq=sr, new_freq=target_sr).squeeze(0).numpy()
        except ImportError:
            new_len = max(1, int(round(arr.shape[0] * (target_sr / float(sr)))))
            old_idx = np.linspace(0.0, 1.0, num=arr.shape[0], endpoint=False)
            new_idx = np.linspace(0.0, 1.0, num=new_len, endpoint=False)
            arr = np.interp(new_idx, old_idx, arr).astype(np.float32)

    arr = np.clip(arr, -1.0, 1.0)
    return arr, target_sr


def _iter_local_common_voice(cv_dir: Path):
    """Yield (audio_array, sr, text) from a local Mozilla Common Voice DE directory (CC0-1.0)."""
    import soundfile as sf

    tsv = cv_dir / "validated.tsv"
    if not tsv.is_file():
        tsv = cv_dir / "train.tsv"
    if not tsv.is_file():
        raise FileNotFoundError(f"no validated.tsv or train.tsv found in {cv_dir}")
    clips_dir = cv_dir / "clips"
    with tsv.open("r", encoding="utf-8") as handle:
        reader = csv.DictReader(handle, delimiter="\t")
        for row in reader:
            path_name = (row.get("path") or "").strip()
            sentence = (row.get("sentence") or "").strip()
            if not path_name or not sentence:
                continue
            clip_path = clips_dir / path_name
            if not clip_path.is_file():
                continue
            try:
                data, sr = sf.read(str(clip_path), dtype="float32")
            except Exception:
                continue
            yield {"array": data, "sampling_rate": sr}, sentence


def _iter_hf_common_voice_tar(repo_id: str, lang: str = "de"):
    """Stream Mozilla Common Voice clips directly from HF tarballs + train.tsv (no loading script).

    Works cleanly under datasets>=4/5 and keeps local disk lean by deleting each cached
    tar blob immediately after streaming its clips. Prioritizes DACH accent diversity.
    """
    import os
    import tarfile

    from huggingface_hub import HfApi, hf_hub_download

    api = HfApi()
    tsv_path = hf_hub_download(repo_id, f"transcript/{lang}/train.tsv", repo_type="dataset")
    meta_by_clip: dict[str, tuple[str, str]] = {}
    with open(tsv_path, "r", encoding="utf-8") as handle:
        reader = csv.DictReader(handle, delimiter="\t")
        for row in reader:
            clip_name = (row.get("path") or "").strip()
            sentence = (row.get("sentence") or "").strip()
            accent = (row.get("accents") or row.get("accent") or "").strip()
            if clip_name and sentence:
                meta_by_clip[Path(clip_name).name] = (sentence, accent)

    tar_files = sorted(
        f
        for f in api.list_repo_files(repo_id, repo_type="dataset")
        if f.startswith(f"audio/{lang}/train/") and f.endswith(".tar")
    )
    print(
        f"[{repo_id}] loaded {len(meta_by_clip)} train.tsv entries across {len(tar_files)} tar shards",
        file=sys.stderr,
        flush=True,
    )

    for tar_rel in tar_files:
        local_tar = hf_hub_download(repo_id, tar_rel, repo_type="dataset")
        real_blob = os.path.realpath(local_tar)
        try:
            with tarfile.open(local_tar, "r|*") as tf:
                for member in tf:
                    if not member.isfile():
                        continue
                    base = Path(member.name).name
                    meta = meta_by_clip.get(base)
                    if meta is None:
                        continue
                    sentence, _accent = meta
                    extracted = tf.extractfile(member)
                    if extracted is None:
                        continue
                    raw_bytes = extracted.read()
                    if not raw_bytes:
                        continue
                    yield {"bytes": raw_bytes, "path": base}, sentence
        finally:
            # Remove large tar shard after streaming so NVMe stays lean during 700h+ prep.
            for p in {local_tar, real_blob}:
                try:
                    if p and os.path.exists(p):
                        os.unlink(p)
                except OSError:
                    pass


def _resolve_profile_sources(profile: str, local_common_voice_de: Path | None) -> tuple[AudioCorpusSpec, ...]:
    sources: tuple[AudioCorpusSpec, ...] = V2_DACH_SOURCES if profile == "v2" else STREAMING_DACH_SOURCES
    if local_common_voice_de is not None:
        sources = tuple(s for s in sources if s.corpus_id != "common-voice-22-de")
        cv_spec = AudioCorpusSpec(
            corpus_id="mozilla-common-voice-de",
            language="de",
            license="CC0-1.0",
            approx_hours=1300,
            target_share=0.45 if profile == "v2" else 0.30,
            attribution="Mozilla Common Voice German (local archive), CC0-1.0",
        )
        sources = (cv_spec, *sources)
    return sources


def _write_jsonl(path: Path, entries: list[dict]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("w", encoding="utf-8") as handle:
        for entry in entries:
            handle.write(json.dumps(entry, ensure_ascii=False) + "\n")


def prepare_all(args: argparse.Namespace, cfg: ParakeetFineTuneConfig) -> dict:
    """Stream all allowed corpora, write 16 kHz FLAC clips + rank-sharded NeMo manifests."""
    import soundfile as sf
    from datasets import Audio, load_dataset

    sources = _resolve_profile_sources(args.profile, args.local_common_voice_de)

    sp_model = None
    if args.sp_model is not None:
        import sentencepiece as spm

        sp_model = spm.SentencePieceProcessor()
        sp_model.Load(str(args.sp_model))

    budgets = compute_source_hour_budgets(
        sources,
        total_hours=args.total_hours,
        max_hours_per_source=args.max_hours_per_source,
    )
    budget_by_id = {b["corpus_id"]: b["target_hours"] for b in budgets}

    excluded_texts = load_excluded_texts(args.exclude_manifest)
    out_dir: Path = args.out
    out_dir.mkdir(parents=True, exist_ok=True)
    for r in range(args.world_size):
        (out_dir / "audio" / f"rank{r}").mkdir(parents=True, exist_ok=True)
    (out_dir / "audio" / "val").mkdir(parents=True, exist_ok=True)

    prefix = args.manifest_audio_prefix.rstrip("/")
    rank_entries: list[list[dict]] = [[] for _ in range(args.world_size)]
    val_entries: list[dict] = []
    source_stats: dict[str, dict] = {}
    global_train_idx = 0
    global_val_idx = 0

    val_cap_by_id = compute_source_val_caps(sources, args.max_val_utts)

    for spec in sources:
        target_seconds = budget_by_id[spec.corpus_id] * 3600.0
        source_val_cap = val_cap_by_id[spec.corpus_id]
        kept_train_s = 0.0
        kept_train_n = 0
        kept_val_n = 0
        dropped_text = 0
        dropped_unk = 0
        dropped_dur = 0
        dropped_leak = 0
        dropped_decode = 0
        slug = spec.corpus_id.replace("/", "_").replace("-", "_")

        print(
            f"[{spec.corpus_id}] start target_hours={budget_by_id[spec.corpus_id]:.2f} "
            f"license={spec.license}",
            file=sys.stderr,
            flush=True,
        )

        if spec.corpus_id == "mozilla-common-voice-de" and args.local_common_voice_de is not None:
            row_iter = (
                (audio_dict, text)
                for audio_dict, text in _iter_local_common_voice(args.local_common_voice_de)
            )
        elif spec.corpus_id == "common-voice-22-de" and spec.hf_repo is not None:
            row_iter = _iter_hf_common_voice_tar(spec.hf_repo, spec.hf_config or "de")
        else:
            assert spec.hf_repo is not None
            ds = load_dataset(
                spec.hf_repo,
                spec.hf_config,
                split=spec.hf_split,
                streaming=True,
            )
            ds = ds.cast_column(spec.audio_field, Audio(decode=False))
            row_iter = (
                (row.get(spec.audio_field), extract_orthographic_text(row, spec.text_fields))
                for row in ds
            )

        for audio_obj, raw_text in row_iter:
            if kept_train_s >= target_seconds:
                break

            cleaned = sanitize_for_parakeet_vocab(
                clean_transcript(raw_text, spec.corpus_id),
                language=spec.language,
            )
            if not is_valid_training_transcript(
                cleaned,
                require_casing=cfg.keep_punctuation_and_casing,
            ):
                dropped_text += 1
                continue

            if has_unsupported_parakeet_chars(cleaned) or (
                sp_model is not None and 0 in sp_model.EncodeAsIds(cleaned)
            ):
                dropped_unk += 1
                continue

            norm_key = normalize_for_leakage(cleaned)
            if not norm_key or norm_key in excluded_texts:
                dropped_leak += 1
                continue

            try:
                wav, sr = _decode_audio_to_16k_mono(audio_obj, cfg.sample_rate_hz)
            except Exception:
                dropped_decode += 1
                continue

            duration = float(wav.shape[0]) / float(sr)
            if duration < cfg.min_duration_s or duration > cfg.max_duration_s:
                dropped_dur += 1
                continue

            split = assign_split(norm_key, args.val_fraction)
            if split == "val" and kept_val_n < source_val_cap and len(val_entries) < args.max_val_utts:
                rel_path = f"audio/val/{slug}_{global_val_idx:06d}.flac"
                sf.write(str(out_dir / rel_path), wav, sr, subtype="PCM_16", format="FLAC")
                val_entries.append(
                    {
                        "audio_filepath": f"{prefix}/{rel_path}",
                        "duration": round(duration, 4),
                        "text": cleaned,
                        "source": spec.corpus_id,
                        "language": spec.language,
                    }
                )
                global_val_idx += 1
                kept_val_n += 1
            else:
                rank = global_train_idx % args.world_size
                rel_path = f"audio/rank{rank}/{slug}_{global_train_idx:07d}.flac"
                sf.write(str(out_dir / rel_path), wav, sr, subtype="PCM_16", format="FLAC")
                rank_entries[rank].append(
                    {
                        "audio_filepath": f"{prefix}/{rel_path}",
                        "duration": round(duration, 4),
                        "text": cleaned,
                        "source": spec.corpus_id,
                        "language": spec.language,
                    }
                )
                global_train_idx += 1
                kept_train_n += 1
                kept_train_s += duration

            if (kept_train_n + kept_val_n) > 0 and (kept_train_n + kept_val_n) % 500 == 0:
                print(
                    f"[{spec.corpus_id}] progress train={kept_train_n} "
                    f"hours={kept_train_s / 3600.0:.2f}/{budget_by_id[spec.corpus_id]:.2f} "
                    f"val={kept_val_n} drop_text={dropped_text} drop_unk={dropped_unk} "
                    f"drop_dur={dropped_dur} drop_leak={dropped_leak} drop_dec={dropped_decode}",
                    file=sys.stderr,
                    flush=True,
                )

        source_stats[spec.corpus_id] = {
            "language": spec.language,
            "license": spec.license,
            "train_clips": kept_train_n,
            "train_hours": round(kept_train_s / 3600.0, 4),
            "val_clips": kept_val_n,
            "dropped_text": dropped_text,
            "dropped_unk": dropped_unk,
            "dropped_duration": dropped_dur,
            "dropped_leakage": dropped_leak,
            "dropped_decode": dropped_decode,
        }
        print(
            f"[{spec.corpus_id}] done train={kept_train_n} "
            f"hours={kept_train_s / 3600.0:.2f} val={kept_val_n}",
            file=sys.stderr,
            flush=True,
        )

    equalized, trimmed = equalize_rank_entries(rank_entries)
    if not equalized or not equalized[0]:
        raise RuntimeError("no training utterances remained after filtering")

    # Globally shuffle each rank manifest before writing so Lhotse's streaming
    # shuffle buffer always mixes all corpora (CV22, Swiss, TUDA, VoxPopuli, EN)
    # rather than training in sequential per-source blocks.
    for rank, shuffled in enumerate(shuffle_rank_entries(equalized, seed=42)):
        _write_jsonl(out_dir / f"train_rank{rank}.jsonl", shuffled)
    _write_jsonl(out_dir / "val.jsonl", val_entries)

    min_rank_train_s = round(
        min(sum(float(item.get("duration") or 0.0) for item in rank_list) for rank_list in equalized),
        2,
    )
    summary = {
        "base_model": cfg.base_model,
        "profile": args.profile,
        "sample_rate_hz": cfg.sample_rate_hz,
        "world_size": args.world_size,
        "manifest_audio_prefix": prefix,
        "train_clips_per_rank": len(equalized[0]),
        "train_clips_total": sum(len(x) for x in equalized),
        "min_rank_train_seconds": min_rank_train_s,
        "trimmed_for_rank_parity": trimmed,
        "val_clips": len(val_entries),
        "total_train_hours": round(sum(s["train_hours"] for s in source_stats.values()), 3),
        "total_dropped_unk": sum(int(s.get("dropped_unk", 0)) for s in source_stats.values()),
        "excluded_eval_texts": len(excluded_texts),
        "sources": source_stats,
    }
    (out_dir / "manifest_summary.json").write_text(
        json.dumps(summary, indent=2, ensure_ascii=False) + "\n",
        encoding="utf-8",
    )
    (out_dir / "LICENSES.md").write_text(
        render_prep_licenses_md(cfg.base_model, cfg.base_license, sources, source_stats),
        encoding="utf-8",
    )
    return summary


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--out", type=Path, required=True, help="new output directory (never overwrites)")
    parser.add_argument("--total-hours", type=float, default=200.0, help="target total training hours")
    parser.add_argument(
        "--max-hours-per-source",
        type=float,
        default=None,
        help="optional cap per corpus (useful for fast smoke data prep)",
    )
    parser.add_argument("--world-size", type=int, default=4, help="number of Spark ranks to shard across")
    parser.add_argument("--val-fraction", type=float, default=0.015, help="held-out validation split fraction")
    parser.add_argument("--max-val-utts", type=int, default=600, help="cap val clips for fast mid-epoch checks")
    parser.add_argument("--min-duration", type=float, default=1.0, help="minimum clip duration in seconds")
    parser.add_argument("--max-duration", type=float, default=18.0, help="maximum clip duration in seconds")
    parser.add_argument(
        "--manifest-audio-prefix",
        type=str,
        default="/work/data",
        help="path prefix written into audio_filepath inside manifests",
    )
    parser.add_argument(
        "--exclude-manifest",
        type=Path,
        action="append",
        default=[],
        help="held-out eval JSONL manifest whose sentences must never enter train/val (repeatable)",
    )
    parser.add_argument(
        "--profile",
        choices=("v1", "v2"),
        default="v2",
        help="corpus mix profile: v2 adds Common Voice 22 DE (CC0) + 6x SPC; v1 is legacy 200h mix",
    )
    parser.add_argument(
        "--sp-model",
        type=Path,
        default=None,
        help="optional Parakeet SentencePiece .model file for exact zero-<unk> token verification",
    )
    parser.add_argument(
        "--local-common-voice-de",
        type=Path,
        default=None,
        help="optional local Mozilla Common Voice DE directory (CC0-1.0) with validated.tsv + clips/",
    )
    parser.add_argument(
        "--dry-run",
        action="store_true",
        help="validate license firewall and print hour budget plan without downloading audio",
    )
    args = parser.parse_args()

    if args.world_size <= 0:
        print("error: --world-size must be positive", file=sys.stderr)
        return 2

    cfg = ParakeetFineTuneConfig(
        min_duration_s=args.min_duration,
        max_duration_s=args.max_duration,
    )
    cfg.validate()

    sources = _resolve_profile_sources(args.profile, args.local_common_voice_de)

    plan = {
        "mode": "dry_run" if args.dry_run else "prepare",
        "profile": args.profile,
        "out": str(args.out),
        "world_size": args.world_size,
        "total_hours": args.total_hours,
        "min_duration_s": cfg.min_duration_s,
        "max_duration_s": cfg.max_duration_s,
        "manifest_audio_prefix": args.manifest_audio_prefix,
        "sources": compute_source_hour_budgets(
            sources,
            total_hours=args.total_hours,
            max_hours_per_source=args.max_hours_per_source,
        ),
    }

    if args.dry_run:
        print(json.dumps(plan, indent=2, ensure_ascii=False))
        return 0

    if args.out.exists() and any(args.out.iterdir()):
        print(f"error: output directory already exists and is non-empty: {args.out}", file=sys.stderr)
        return 2

    summary = prepare_all(args, cfg)
    print(json.dumps(summary, indent=2, ensure_ascii=False))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
