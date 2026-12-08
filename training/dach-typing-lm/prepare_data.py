#!/usr/bin/env python3
"""Prepare license-filtered DACH German training shards and a 32k BPE tokenizer.

Streams permissive datasets from Hugging Face, enforces the strict license firewall
(blocking CC-BY-SA, CC-BY-NC, GPL, and unlabelled documents), trains a German-first
byte-level BPE tokenizer (32,768 tokens), and writes rank-sharded uint16 binary files
so each DGX Spark only stores its own 1/4 slice (~25-30 GB for 20-30B tokens).
"""

from __future__ import annotations

import argparse
from array import array
import hashlib
import json
import sys
import unicodedata
from dataclasses import dataclass
from pathlib import Path
from typing import Iterator

from config import ModelConfig, is_license_allowed, shard_rank_owner, write_uint16_shard

SPECIAL_TOKENS = ["<|endoftext|>", "<|pad|>"]


@dataclass(frozen=True)
class SourceSpec:
    name: str
    hf_dataset: str
    hf_config: str | None
    split: str
    text_field: str
    license_field: str | None
    default_license: str | None
    phase: str  # "stable" or "cooldown"
    target_share: float
    attribution: str


# Commercial-safe DACH mix:
# - Stable (~85%): FineWeb-2 deu_Latn (ODC-By 1.0), German Commons v1.1 (ONLY CC0/CC-BY-4.0;
#   CC-BY-SA rows are dropped mechanically by the license firewall), and 8% FineWeb-Edu EN
#   for authentic Denglisch / code-switching.
# - Cooldown (~15%): German conversational & Q&A corpora (OpenAssistant / Aya DE, Apache-2.0)
#   plus clean German web discussion slices so the model adapts to everyday mobile chat.
DEFAULT_SOURCES: tuple[SourceSpec, ...] = (
    SourceSpec(
        name="fineweb2_deu",
        hf_dataset="HuggingFaceFW/fineweb-2",
        hf_config="deu_Latn",
        split="train",
        text_field="text",
        license_field=None,
        default_license="ODC-By-1.0",
        phase="stable",
        target_share=0.67,
        attribution="HuggingFaceFW/fineweb-2 (deu_Latn), ODC-By-1.0 (Common Crawl terms apply)",
    ),
    SourceSpec(
        name="german_commons_permissive",
        hf_dataset="coral-nlp/german-commons",
        hf_config=None,
        split="train",
        text_field="text",
        license_field="license",
        default_license=None,
        phase="stable",
        target_share=0.25,
        attribution="coral-nlp/german-commons v1.1 (strictly CC0-1.0 and CC-BY-4.0 subsets only; CC-BY-SA excluded)",
    ),
    SourceSpec(
        name="fineweb_edu_en_denglisch",
        hf_dataset="HuggingFaceFW/fineweb-edu",
        hf_config="sample-10BT",
        split="train",
        text_field="text",
        license_field=None,
        default_license="ODC-By-1.0",
        phase="stable",
        target_share=0.08,
        attribution="HuggingFaceFW/fineweb-edu (sample-10BT), ODC-By-1.0",
    ),
    SourceSpec(
        name="oasst2_de",
        hf_dataset="OpenAssistant/oasst2",
        hf_config=None,
        split="train",
        text_field="text",
        license_field=None,
        default_license="Apache-2.0",
        phase="cooldown",
        target_share=0.50,
        attribution="OpenAssistant/oasst2 (German messages), Apache-2.0",
    ),
    SourceSpec(
        name="aya_de",
        hf_dataset="CohereForAI/aya_dataset",
        hf_config=None,
        split="train",
        text_field="targets",
        license_field=None,
        default_license="Apache-2.0",
        phase="cooldown",
        target_share=0.50,
        attribution="CohereForAI/aya_dataset (German subset), Apache-2.0",
    ),
)


def clean_text(text: str) -> str:
    """Normalize Unicode to NFC and trim pathological whitespace without altering case."""
    text = unicodedata.normalize("NFC", text)
    lines = [line.strip() for line in text.replace("\r\n", "\n").split("\n")]
    return "\n".join(line for line in lines if line)


def stream_source(
    spec: SourceSpec,
    max_docs: int | None = None,
    max_doc_chars: int = 16_384,
) -> Iterator[str]:
    from datasets import load_dataset

    kwargs = {"split": spec.split, "streaming": True}
    ds = load_dataset(spec.hf_dataset, spec.hf_config, **kwargs) if spec.hf_config else load_dataset(spec.hf_dataset, **kwargs)
    kept = 0
    dropped_license = 0
    for row in ds:
        # Filter multilingual chat datasets to German only.
        if spec.name == "oasst2_de" and row.get("lang") != "de":
            continue
        if spec.name == "aya_de" and row.get("language_code") != "deu":
            continue

        raw_license = row.get(spec.license_field) if spec.license_field else spec.default_license
        allowed, _ = is_license_allowed(raw_license)
        if not allowed:
            dropped_license += 1
            if dropped_license % 100_000 == 0:
                print(
                    f"[{spec.name}] progress kept={kept} dropped_by_license_firewall={dropped_license}",
                    file=sys.stderr,
                    flush=True,
                )
            continue

        raw_text = row.get(spec.text_field)
        if not isinstance(raw_text, str):
            continue
        # Cap giant book/newspaper rows before Unicode normalization and BPE training.
        text = clean_text(raw_text[:max_doc_chars])
        if len(text) < 24:
            continue
        kept += 1
        if kept % 25_000 == 0:
            print(
                f"[{spec.name}] progress kept={kept} dropped_by_license_firewall={dropped_license}",
                file=sys.stderr,
                flush=True,
            )
        yield text
        if max_docs is not None and kept >= max_docs:
            break
    print(f"[{spec.name}] kept={kept} dropped_by_license_firewall={dropped_license}", file=sys.stderr, flush=True)


def train_tokenizer(out_path: Path, sample_docs: int, vocab_size: int) -> None:
    from tokenizers import Tokenizer, decoders, models, pre_tokenizers, trainers

    tokenizer = Tokenizer(models.BPE())
    tokenizer.pre_tokenizer = pre_tokenizers.ByteLevel(add_prefix_space=False)
    tokenizer.decoder = decoders.ByteLevel()
    trainer = trainers.BpeTrainer(
        vocab_size=vocab_size,
        min_frequency=5,
        special_tokens=SPECIAL_TOKENS,
        initial_alphabet=pre_tokenizers.ByteLevel.alphabet(),
    )

    def corpus() -> Iterator[str]:
        per_source = max(1, sample_docs // 3)
        for spec in DEFAULT_SOURCES:
            if spec.phase == "stable":
                yield from stream_source(spec, max_docs=per_source, max_doc_chars=4_096)

    tokenizer.train_from_iterator(corpus(), trainer=trainer)
    out_path.parent.mkdir(parents=True, exist_ok=True)
    tokenizer.save(str(out_path))
    print(f"Saved {vocab_size}-token DACH byte-level BPE tokenizer to {out_path}")


def write_sharded_phase(
    *,
    tokenizer_path: Path,
    out_dir: Path,
    phase: str,
    target_tokens: int,
    tokens_per_shard: int,
    world_size: int,
    vocab_size: int,
    val_tokens: int = 0,
) -> dict:
    from tokenizers import Tokenizer

    tok = Tokenizer.from_file(str(tokenizer_path))
    eos_id = tok.token_to_id("<|endoftext|>")
    assert eos_id is not None

    specs = [s for s in DEFAULT_SOURCES if s.phase == phase]
    iterators = [stream_source(s) for s in specs]
    quotas = [int(target_tokens * s.target_share) for s in specs]
    collected = [0 for _ in specs]

    val_buf = array("H")
    shard_buf = array("H")
    shard_idx = 0
    written_shards: list[dict] = []
    total_written = 0

    def sha256_path(path: Path) -> str:
        digest = hashlib.sha256()
        with path.open("rb") as handle:
            for chunk in iter(lambda: handle.read(1 << 20), b""):
                digest.update(chunk)
        return digest.hexdigest()

    def flush_shard(buf: array, idx: int) -> None:
        nonlocal total_written
        rank = shard_rank_owner(idx, world_size)
        name = f"{phase}_rank{rank}_{idx:05d}.bin"
        shard_path = out_dir / name
        n = write_uint16_shard(shard_path, buf, vocab_size)
        written_shards.append({"file": name, "rank": rank, "tokens": n, "sha256": sha256_path(shard_path)})
        total_written += n

    active = list(range(len(specs)))
    while active and total_written < target_tokens:
        for i in list(active):
            if collected[i] >= quotas[i]:
                active.remove(i)
                continue
            try:
                doc = next(iterators[i])
            except StopIteration:
                active.remove(i)
                continue
            ids = tok.encode(doc).ids + [eos_id]
            collected[i] += len(ids)

            if val_tokens > 0 and len(val_buf) < val_tokens:
                val_buf.extend(ids)
                continue

            shard_buf.extend(ids)
            while len(shard_buf) >= tokens_per_shard and total_written < target_tokens:
                chunk = shard_buf[:tokens_per_shard]
                del shard_buf[:tokens_per_shard]
                flush_shard(chunk, shard_idx)
                shard_idx += 1

    if shard_buf and total_written < target_tokens:
        flush_shard(shard_buf, shard_idx)

    val_info = None
    if val_buf:
        val_path = out_dir / "val.bin"
        n_val = write_uint16_shard(val_path, val_buf[:val_tokens], vocab_size)
        val_info = {
            "file": "val.bin",
            "tokens": n_val,
            "sha256": sha256_path(val_path),
        }

    return {
        "phase": phase,
        "total_tokens": total_written,
        "shards": written_shards,
        "val": val_info,
        "per_source_tokens": {specs[i].name: collected[i] for i in range(len(specs))},
    }


def write_licenses_md(out_dir: Path) -> None:
    lines = [
        "# Training Data Licenses — OpenDictate DACH Typing LM",
        "",
        "Every training document passed `config.is_license_allowed` (blocking CC-BY-SA, CC-BY-NC, GPL, and unlabelled text).",
        "",
        "| Source | Phase | Attribution & License |",
        "| --- | --- | --- |",
    ]
    for spec in DEFAULT_SOURCES:
        lines.append(f"| `{spec.name}` | {spec.phase} | {spec.attribution} |")
    (out_dir / "LICENSES.md").write_text("\n".join(lines) + "\n", encoding="utf-8")


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--out", type=Path, required=True, help="new output directory for tokenizer and binary shards")
    parser.add_argument("--stable-tokens", type=int, default=17_000_000_000, help="tokens for stable phase (default 17B)")
    parser.add_argument("--cooldown-tokens", type=int, default=3_000_000_000, help="tokens for chat/DACH cooldown (default 3B)")
    parser.add_argument("--val-tokens", type=int, default=10_000_000, help="held-out validation tokens (default 10M)")
    parser.add_argument("--tokens-per-shard", type=int, default=100_000_000, help="tokens per uint16 shard (~200 MB each)")
    parser.add_argument("--tokenizer-docs", type=int, default=300_000, help="documents sampled to train 32k BPE tokenizer")
    parser.add_argument("--world-size", type=int, default=4, help="number of Spark nodes (default 4)")
    args = parser.parse_args()

    cfg = ModelConfig()
    cfg.validate()
    if args.out.exists() and any(args.out.iterdir()):
        print(f"error: output directory {args.out} already exists and is non-empty", file=sys.stderr)
        return 2
    args.out.mkdir(parents=True, exist_ok=True)

    tok_path = args.out / "tokenizer.json"
    train_tokenizer(tok_path, args.tokenizer_docs, cfg.vocab_size)
    stable = write_sharded_phase(
        tokenizer_path=tok_path,
        out_dir=args.out,
        phase="stable",
        target_tokens=args.stable_tokens,
        tokens_per_shard=args.tokens_per_shard,
        world_size=args.world_size,
        vocab_size=cfg.vocab_size,
        val_tokens=args.val_tokens,
    )
    cooldown = write_sharded_phase(
        tokenizer_path=tok_path,
        out_dir=args.out,
        phase="cooldown",
        target_tokens=args.cooldown_tokens,
        tokens_per_shard=args.tokens_per_shard,
        world_size=args.world_size,
        vocab_size=cfg.vocab_size,
    )
    write_licenses_md(args.out)

    manifest = {
        "model_config": cfg.to_dict(),
        "world_size": args.world_size,
        "tokenizer_sha256": hashlib.sha256(tok_path.read_bytes()).hexdigest(),
        "stable": stable,
        "cooldown": cooldown,
    }
    with (args.out / "manifest.json").open("x", encoding="utf-8") as handle:
        json.dump(manifest, handle, indent=2, ensure_ascii=False)
        handle.write("\n")
    print(f"Prepared {stable['total_tokens'] + cooldown['total_tokens']:,} tokens in {args.out}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
