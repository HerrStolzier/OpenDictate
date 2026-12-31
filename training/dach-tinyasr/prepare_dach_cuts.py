#!/usr/bin/env python3
"""Prepare license-verified Lhotse CutSets + `de`/`en` SentencePiece tokenizers for TinyASR-DACH.

Reads OpenDictate's prepared 16-kHz FLAC manifests (`train_rank0..3.jsonl` + `val.jsonl`)
and optional word-exact restored `MLS-DE` (`CC-BY-4.0`) manifests, enforces the audio
license firewall (`config.assert_corpus_allowed`), writes Lhotse JSONL.GZ cut manifests
(`train_de.jsonl.gz`, `train_en.jsonl.gz`, `valid.jsonl.gz`, `mix.json`), and optionally
trains dedicated `1024 + 1024` `de` + `en` SentencePiece BPE models.
"""

from __future__ import annotations

import argparse
import gzip
import json
import os
from collections import Counter
from pathlib import Path

from config import (
    ZapformerDachConfig,
    assert_corpus_allowed,
    is_word_exact_restoration,
    sanitize_for_tinyasr_vocab,
)


def make_lhotse_supervision_cut(
    cut_id: str,
    audio_path: str,
    duration: float,
    text: str,
    lang: str,
    source: str,
) -> dict:
    samples = max(1, int(round(duration * 16000)))
    return {
        "id": cut_id,
        "start": 0.0,
        "duration": round(duration, 4),
        "channel": 0,
        "supervisions": [
            {
                "id": cut_id,
                "recording_id": cut_id,
                "start": 0.0,
                "duration": round(duration, 4),
                "channel": 0,
                "text": text,
                "language": lang,
                "custom": {"source": source},
            }
        ],
        "recording": {
            "id": cut_id,
            "sources": [{"type": "file", "channels": [0], "source": audio_path}],
            "sampling_rate": 16000,
            "num_samples": samples,
            "duration": round(duration, 4),
            "channel_ids": [0],
        },
        "type": "MonoCut",
    }


def convert_manifests(
    train_manifests: list[Path],
    val_manifest: Path,
    out_dir: Path,
    audio_root_remap: tuple[str, str] | None = None,
    remaps: list[tuple[str, str]] | None = None,
    verify_files_exist: bool = False,
    mls_restored_manifest: Path | None = None,
    de_weight: float = 0.86,
    en_weight: float = 0.14,
) -> dict:
    if out_dir.exists() and any(out_dir.iterdir()):
        raise FileExistsError(f"Refusing to overwrite non-empty output directory: {out_dir}")
    out_dir.mkdir(parents=True, exist_ok=True)

    cfg = ZapformerDachConfig()
    (out_dir / "zapformer_dach_c6.json").write_text(cfg.to_recipe_json(), encoding="utf-8")

    counts = Counter()
    hours = Counter()
    text_by_lang: dict[str, list[str]] = {"de": [], "en": []}

    all_remaps: list[tuple[str, str]] = list(remaps or [])
    if audio_root_remap:
        all_remaps.append(audio_root_remap)

    def remap_path(p: str) -> str:
        for old_p, new_p in all_remaps:
            if p.startswith(old_p):
                p = new_p + p[len(old_p) :]
        return p

    train_de_gz = out_dir / "train_de.jsonl.gz"
    train_en_gz = out_dir / "train_en.jsonl.gz"
    valid_gz = out_dir / "valid.jsonl.gz"

    with gzip.open(train_de_gz, "wt", encoding="utf-8") as f_de, gzip.open(
        train_en_gz, "wt", encoding="utf-8"
    ) as f_en:
        idx = 0
        for mf in train_manifests:
            with mf.open("r", encoding="utf-8") as fh:
                for line in fh:
                    if not line.strip():
                        continue
                    row = json.loads(line)
                    src = row.get("source") or row.get("corpus_id") or "common-voice-22-de"
                    lic = row.get("license") or "CC-BY-4.0"
                    assert_corpus_allowed(src, lic)
                    raw_lang = (row.get("language") or row.get("lang") or "de").lower()
                    lang = "en" if raw_lang.startswith("en") else "de"
                    dur = float(row.get("duration", 0.0))
                    if dur < 0.4 or dur > cfg.max_duration_sec:
                        counts["dropped_duration"] += 1
                        continue
                    clean = sanitize_for_tinyasr_vocab(row.get("text", ""), language=lang)
                    if len(clean) < 2:
                        counts["dropped_empty"] += 1
                        continue
                    apath = remap_path(row["audio_filepath"])
                    if verify_files_exist and not os.path.isfile(apath):
                        counts["dropped_missing_file"] += 1
                        continue
                    cut = make_lhotse_supervision_cut(
                        cut_id=f"tr_{idx:07d}",
                        audio_path=apath,
                        duration=dur,
                        text=clean,
                        lang=lang,
                        source=src,
                    )
                    idx += 1
                    target_fh = f_en if lang == "en" else f_de
                    target_fh.write(json.dumps(cut, ensure_ascii=False) + "\n")
                    counts[f"train_{lang}"] += 1
                    hours[f"train_{lang}"] += dur / 3600.0
                    text_by_lang[lang].append(clean)

        if mls_restored_manifest and mls_restored_manifest.is_file():
            with mls_restored_manifest.open("r", encoding="utf-8") as fh:
                for line in fh:
                    if not line.strip():
                        continue
                    row = json.loads(line)
                    assert_corpus_allowed("facebook/multilingual_librispeech", row.get("license", "CC-BY-4.0"))
                    raw_ref = row.get("raw_mls_text", "")
                    restored = row.get("restored_text", "")
                    dur = float(row.get("duration", 0.0))
                    if dur < 0.4 or dur > cfg.max_duration_sec:
                        counts["mls_dropped_duration"] += 1
                        continue
                    if not is_word_exact_restoration(raw_ref, restored):
                        counts["mls_dropped_mismatch"] += 1
                        continue
                    clean = sanitize_for_tinyasr_vocab(restored, language="de")
                    apath = remap_path(row["audio_filepath"])
                    if verify_files_exist and not os.path.isfile(apath):
                        counts["dropped_missing_file"] += 1
                        continue
                    cut = make_lhotse_supervision_cut(
                        cut_id=f"mls_{idx:07d}",
                        audio_path=apath,
                        duration=dur,
                        text=clean,
                        lang="de",
                        source="mls-de-restored-cc-by-4.0",
                    )
                    idx += 1
                    f_de.write(json.dumps(cut, ensure_ascii=False) + "\n")
                    counts["train_de"] += 1
                    counts["mls_accepted"] += 1
                    hours["train_de"] += dur / 3600.0
                    text_by_lang["de"].append(clean)

    with gzip.open(valid_gz, "wt", encoding="utf-8") as f_val, val_manifest.open(
        "r", encoding="utf-8"
    ) as fh:
        v_idx = 0
        for line in fh:
            if not line.strip():
                continue
            row = json.loads(line)
            src = row.get("source") or row.get("corpus_id") or "common-voice-22-de"
            lic = row.get("license") or "CC-BY-4.0"
            assert_corpus_allowed(src, lic)
            raw_lang = (row.get("language") or row.get("lang") or "de").lower()
            lang = "en" if raw_lang.startswith("en") else "de"
            dur = float(row.get("duration", 0.0))
            clean = sanitize_for_tinyasr_vocab(row.get("text", ""), language=lang)
            if dur < 0.4 or dur > cfg.max_duration_sec or len(clean) < 2:
                continue
            v_apath = remap_path(row["audio_filepath"])
            if verify_files_exist and not os.path.isfile(v_apath):
                counts["val_dropped_missing_file"] += 1
                continue
            cut = make_lhotse_supervision_cut(
                cut_id=f"val_{v_idx:05d}",
                audio_path=v_apath,
                duration=dur,
                text=clean,
                lang=lang,
                source=src,
            )
            v_idx += 1
            f_val.write(json.dumps(cut, ensure_ascii=False) + "\n")
            counts["valid"] += 1

    (out_dir / "text_de.txt").write_text("\n".join(text_by_lang["de"]) + "\n", encoding="utf-8")
    (out_dir / "text_en.txt").write_text("\n".join(text_by_lang["en"]) + "\n", encoding="utf-8")

    mix = [
        {"cuts": str(train_de_gz.resolve()), "weight": de_weight, "lang": "de"},
        {"cuts": str(train_en_gz.resolve()), "weight": en_weight, "lang": "en"},
    ]
    # Also write dict-form mapping if upstream expects {path: weight}
    (out_dir / "mix_list.json").write_text(json.dumps(mix, indent=2), encoding="utf-8")
    (out_dir / "mix.json").write_text(
        json.dumps({str(train_de_gz.resolve()): de_weight, str(train_en_gz.resolve()): en_weight}, indent=2),
        encoding="utf-8",
    )

    summary = {
        "counts": dict(counts),
        "hours": {k: round(v, 3) for k, v in hours.items()},
        "mix": {str(train_de_gz): de_weight, str(train_en_gz): en_weight},
    }
    (out_dir / "summary.json").write_text(json.dumps(summary, indent=2), encoding="utf-8")
    return summary


def train_sentencepiece_blocks(out_dir: Path, vocab_size: int = 1024) -> None:
    import sentencepiece as spm

    for lang in ("de", "en"):
        txt_path = out_dir / f"text_{lang}.txt"
        tok_sub = out_dir / "tokenizer" / lang
        tok_sub.mkdir(parents=True, exist_ok=True)
        prefix = str(tok_sub / "tokenizer")
        spm.SentencePieceTrainer.train(
            input=str(txt_path),
            model_prefix=prefix,
            vocab_size=vocab_size,
            model_type="bpe",
            character_coverage=1.0,
            normalization_rule_name="identity",
            byte_fallback=False,
            split_digits=True,
            unk_id=0,
            bos_id=-1,
            eos_id=-1,
            pad_id=-1,
            max_sentence_length=4096,
            user_defined_symbols=[",", ".", "?", "!", ":", "…", "—", "-", '"'],
        )


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--train-manifests", nargs="+", type=Path, required=True)
    ap.add_argument("--val-manifest", type=Path, required=True)
    ap.add_argument("--out-dir", type=Path, required=True)
    ap.add_argument("--remap-from", default="")
    ap.add_argument("--remap-to", default="")
    ap.add_argument("--remap", action="append", default=[], help="OLD=NEW prefix remap (repeatable)")
    ap.add_argument("--verify-files-exist", action="store_true")
    ap.add_argument("--mls-restored-manifest", type=Path, default=None)
    ap.add_argument("--train-tokenizers", action="store_true")
    args = ap.parse_args()

    remap = (args.remap_from, args.remap_to) if args.remap_from else None
    remap_pairs = [tuple(x.split("=", 1)) for x in args.remap if "=" in x]
    summary = convert_manifests(
        train_manifests=args.train_manifests,
        val_manifest=args.val_manifest,
        out_dir=args.out_dir,
        audio_root_remap=remap,
        remaps=remap_pairs,  # type: ignore[arg-type]
        verify_files_exist=args.verify_files_exist,
        mls_restored_manifest=args.mls_restored_manifest,
    )
    if args.train_tokenizers:
        train_sentencepiece_blocks(args.out_dir, vocab_size=1024)
    print(json.dumps(summary, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
