#!/usr/bin/env python3
"""Contrastive minimal-pair refinement for OpenDictate-DE-38M (v1 -> v2).

Trains on leak-free (good_clause, bad_clause) pairs using an anchored margin
objective:
    L = ce_weight * NLL(good) + margin_weight * softplus(margin_target - (LL(good) - LL(bad)))

The NLL anchor preserves fluent general German probabilities while the smooth
margin term sharpens discrimination on das/dass, seid/seit, homophones,
capitalization, umlauts, and t-1 context fixes.
"""

from __future__ import annotations

import argparse
import json
import math
import random
import subprocess
import sys
import time
from pathlib import Path
from typing import TYPE_CHECKING

if TYPE_CHECKING:
    import torch

from config import ModelConfig, ThermalGuard
from contrastive_pairs import (
    ContrastivePair,
    build_builtin_pairs,
    export_pairs_jsonl,
    filter_against_eval_suite,
    harvest_pairs_from_lines,
    load_eval_clauses,
)


def query_gpu_temp_c() -> int:
    try:
        out = subprocess.check_output(
            ["nvidia-smi", "--query-gpu=temperature.gpu", "--format=csv,noheader,nounits"],
            text=True,
            timeout=5,
        )
        temps = [int(line.strip()) for line in out.splitlines() if line.strip()]
        return max(temps) if temps else 0
    except (OSError, ValueError, subprocess.SubprocessError):
        return 0


def load_extra_pairs_jsonl(path: Path) -> list[ContrastivePair]:
    pairs: list[ContrastivePair] = []
    for line_no, raw in enumerate(path.read_text(encoding="utf-8").splitlines(), start=1):
        line = raw.strip()
        if not line:
            continue
        row = json.loads(line)
        pairs.append(
            ContrastivePair(
                pair_id=str(row.get("pair_id", f"extra_{line_no:06d}")),
                category=str(row.get("category", "custom")),
                good=str(row["good"]),
                bad=str(row["bad"]),
            )
        )
    return pairs


def assemble_training_pairs(
    eval_suite_path: Path,
    extra_jsonl: Path | None = None,
    harvest_txt: Path | None = None,
    max_harvest: int = 20_000,
) -> tuple[list[ContrastivePair], int]:
    """Combine built-in, harvested, and optional custom pairs while blocking eval leakage."""
    raw_pairs: list[ContrastivePair] = list(build_builtin_pairs())
    if harvest_txt is not None:
        lines = harvest_txt.read_text(encoding="utf-8").splitlines()
        raw_pairs.extend(harvest_pairs_from_lines(lines, max_pairs=max_harvest))
    if extra_jsonl is not None:
        raw_pairs.extend(load_extra_pairs_jsonl(extra_jsonl))
    eval_clauses = load_eval_clauses(eval_suite_path)
    return filter_against_eval_suite(raw_pairs, eval_clauses)


def resolve_boundary_tokens(tokenizer) -> tuple[int, int]:
    """Return (bos_id, eos_id), falling back to <|endoftext|> when <|bos|> is absent."""
    eos_id = tokenizer.token_to_id("<|endoftext|>")
    if eos_id is None:
        raise ValueError("tokenizer must define <|endoftext|>")
    bos_id = tokenizer.token_to_id("<|bos|>")
    if bos_id is None:
        # prepare_data.py uses <|endoftext|> as the document boundary token (no separate <|bos|>).
        bos_id = eos_id
    return int(bos_id), int(eos_id)


def _clause_log_likelihood(model, token_ids: list[int], device) -> tuple["torch.Tensor", "torch.Tensor"]:
    """Return (sum_log_prob, mean_nll) for a single clause sequence."""
    import torch
    import torch.nn.functional as F

    ids = torch.tensor([token_ids], dtype=torch.long, device=device)
    logits = model(ids[:, :-1])
    targets = ids[:, 1:]
    log_probs = F.log_softmax(logits.float(), dim=-1)
    token_ll = log_probs.gather(-1, targets.unsqueeze(-1)).squeeze(-1)
    return token_ll.sum(), -token_ll.mean()


def run_contrastive_training(
    *,
    checkpoint_path: Path,
    tokenizer_path: Path,
    out_path: Path,
    pairs: list[ContrastivePair],
    epochs: int,
    lr: float,
    min_lr: float,
    margin_target: float,
    ce_weight: float,
    margin_weight: float,
    batch_pairs: int,
    pause_temp_c: int,
    seed: int,
) -> dict:
    import torch
    import torch.nn.functional as F
    from tokenizers import Tokenizer

    from model import OpenDictateTypingLM

    if out_path.exists():
        raise FileExistsError(f"refusing to overwrite existing checkpoint: {out_path}")

    device = torch.device("cuda" if torch.cuda.is_available() else "cpu")
    ckpt = torch.load(checkpoint_path, map_location="cpu", weights_only=True)
    raw_cfg = dict(ckpt["model_config"])
    raw_cfg.pop("parameter_count", None)
    cfg = ModelConfig(**raw_cfg)
    model = OpenDictateTypingLM(cfg).to(device)
    model.load_state_dict(ckpt["model_state_dict"])
    model.train()

    tok = Tokenizer.from_file(str(tokenizer_path))
    bos_id, eos_id = resolve_boundary_tokens(tok)

    encoded_pairs: list[tuple[list[int], list[int]]] = []
    for pair in pairs:
        good_ids = [bos_id] + tok.encode(pair.good).ids[: cfg.max_seq_len - 2] + [eos_id]
        bad_ids = [bos_id] + tok.encode(pair.bad).ids[: cfg.max_seq_len - 2] + [eos_id]
        if len(good_ids) >= 3 and len(bad_ids) >= 3:
            encoded_pairs.append((good_ids, bad_ids))
    if not encoded_pairs:
        raise ValueError("no encodable contrastive pairs available")

    optimizer = torch.optim.AdamW(model.parameters(), lr=lr, betas=(0.9, 0.95), weight_decay=0.05)
    total_steps = max(1, epochs * math.ceil(len(encoded_pairs) / max(1, batch_pairs)))
    rng = random.Random(seed)
    guard = ThermalGuard(pause_temp_c=pause_temp_c)

    step = 0
    last_metrics: dict[str, float | int] = {}
    for epoch in range(1, epochs + 1):
        rng.shuffle(encoded_pairs)
        for start in range(0, len(encoded_pairs), batch_pairs):
            if step > 0 and step % 25 == 0:
                while True:
                    temp = query_gpu_temp_c()
                    action = guard.evaluate(temp)
                    if action == "continue":
                        break
                    print(f"[thermal-guard] step={step} gpu_temp_c={temp} action={action}", flush=True)
                    if action == "abort":
                        raise RuntimeError(f"aborted contrastive training at gpu_temp_c={temp}")
                    time.sleep(30)

            frac = step / max(1, total_steps - 1)
            cur_lr = min_lr + 0.5 * (lr - min_lr) * (1.0 + math.cos(math.pi * frac))
            for group in optimizer.param_groups:
                group["lr"] = cur_lr

            batch = encoded_pairs[start : start + batch_pairs]
            optimizer.zero_grad(set_to_none=True)
            loss_val = 0.0
            margin_sum = 0.0
            hits = 0

            for good_ids, bad_ids in batch:
                with torch.amp.autocast(device.type, dtype=torch.bfloat16, enabled=(device.type == "cuda")):
                    good_ll, good_nll = _clause_log_likelihood(model, good_ids, device)
                    bad_ll, _ = _clause_log_likelihood(model, bad_ids, device)
                    delta = good_ll - bad_ll
                    contrast_loss = F.softplus(margin_target - delta)
                    pair_loss = (ce_weight * good_nll + margin_weight * contrast_loss) / len(batch)
                pair_loss.backward()
                loss_val += float(pair_loss.detach().item())
                delta_f = float(delta.detach().item())
                margin_sum += delta_f
                if delta_f > 0.0:
                    hits += 1

            torch.nn.utils.clip_grad_norm_(model.parameters(), 1.0)
            optimizer.step()
            step += 1
            last_metrics = {
                "epoch": epoch,
                "step": step,
                "lr": round(cur_lr, 8),
                "loss": round(loss_val, 4),
                "mean_margin_nats": round(margin_sum / len(batch), 4),
                "pair_accuracy": round(hits / len(batch), 4),
            }
            if step % 10 == 0 or step == total_steps:
                print(json.dumps(last_metrics), flush=True)

    out_path.parent.mkdir(parents=True, exist_ok=True)
    tmp = out_path.with_suffix(".pt.tmp")
    torch.save(
        {
            "step": int(ckpt.get("step", 0)) + step,
            "parent_checkpoint": str(checkpoint_path.name),
            "model_config": cfg.to_dict(),
            "contrastive_metrics": last_metrics,
            "model_state_dict": model.state_dict(),
        },
        tmp,
    )
    tmp.replace(out_path)
    return last_metrics


def main() -> int:
    default_suite = Path(__file__).resolve().parent / "eval_suite_dach.json"
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--eval-suite", type=Path, default=default_suite, help="held-out eval suite excluded from training")
    parser.add_argument("--extra-pairs", type=Path, help="optional extra JSONL contrastive pairs")
    parser.add_argument("--harvest-txt", type=Path, help="optional clean German text file to harvest extra pairs from")
    parser.add_argument("--max-harvest", type=int, default=20_000)
    parser.add_argument("--export-pairs", type=Path, help="write filtered training pairs to a new JSONL file and exit")
    parser.add_argument("--dry-run", action="store_true", help="verify pair assembly and anti-leakage without PyTorch")
    parser.add_argument("--checkpoint", type=Path, help="input v1 checkpoint (e.g. final.pt)")
    parser.add_argument("--tokenizer", type=Path, help="tokenizer.json matching the checkpoint")
    parser.add_argument("--out", type=Path, help="new output checkpoint path (never overwrites)")
    parser.add_argument("--epochs", type=int, default=3)
    parser.add_argument("--batch-pairs", type=int, default=16)
    parser.add_argument("--lr", type=float, default=5e-5)
    parser.add_argument("--min-lr", type=float, default=5e-6)
    parser.add_argument("--margin-target", type=float, default=2.0)
    parser.add_argument("--ce-weight", type=float, default=0.5)
    parser.add_argument("--margin-weight", type=float, default=1.0)
    parser.add_argument("--pause-temp-c", type=int, default=80)
    parser.add_argument("--seed", type=int, default=2026)
    args = parser.parse_args()

    pairs, dropped = assemble_training_pairs(
        args.eval_suite,
        extra_jsonl=args.extra_pairs,
        harvest_txt=args.harvest_txt,
        max_harvest=args.max_harvest,
    )
    summary = {"pairs_kept": len(pairs), "pairs_dropped_leak_or_dup": dropped}

    if args.export_pairs is not None:
        if args.export_pairs.exists():
            print(f"error: refusing to overwrite {args.export_pairs}", file=sys.stderr)
            return 2
        written = export_pairs_jsonl(pairs, args.export_pairs)
        summary["exported_pairs"] = written
        summary["export_path"] = str(args.export_pairs)
        print(json.dumps(summary))
        return 0

    if args.dry_run:
        print(json.dumps(summary))
        return 0

    if not (args.checkpoint and args.tokenizer and args.out):
        print("error: --checkpoint, --tokenizer, and --out are required unless --dry-run or --export-pairs is set", file=sys.stderr)
        return 2
    if args.out.exists():
        print(f"error: refusing to overwrite {args.out}", file=sys.stderr)
        return 2

    metrics = run_contrastive_training(
        checkpoint_path=args.checkpoint,
        tokenizer_path=args.tokenizer,
        out_path=args.out,
        pairs=pairs,
        epochs=args.epochs,
        lr=args.lr,
        min_lr=args.min_lr,
        margin_target=args.margin_target,
        ce_weight=args.ce_weight,
        margin_weight=args.margin_weight,
        batch_pairs=args.batch_pairs,
        pause_temp_c=args.pause_temp_c,
        seed=args.seed,
    )
    print(json.dumps({"event": "contrastive_done", **summary, **metrics}))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
