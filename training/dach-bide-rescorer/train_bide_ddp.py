#!/usr/bin/env python3
"""4x DGX Spark DDP training for OpenDictate-BiDE-48M (P-ELECTRA German ASR & Grammar Rescorer).

Consumes the already-prepared license-firewalled DACH shards on `levo-1..4`
(`~/opendictate-typing-lm/prepared/`), decodes clean German sentences on the fly, injects
realistic spoken German ASR/case/capitalization confusions via `phonetic_corruptor.py`,
and trains the single-pass bidirectional P-ELECTRA discriminator with BF16 + 80 C ThermalGuard.

Never overwrites existing checkpoints: `--out-dir` must be a new directory.
"""

from __future__ import annotations

import argparse
import glob
import json
import math
import os
import random
import struct
import subprocess
import sys
import time
from pathlib import Path

import torch
import torch.distributed as dist
import torch.nn.functional as F
from torch.nn.parallel import DistributedDataParallel as DDP

from config import BiDeConfig
from model import OpenDictateBiDeDiscriminator
from phonetic_corruptor import corrupt_german_sentence


def read_max_gpu_temp_c() -> int:
    try:
        out = subprocess.check_output(
            ["nvidia-smi", "--query-gpu=temperature.gpu", "--format=csv,noheader,nounits"],
            text=True,
            timeout=5,
        )
        temps = [int(x.strip()) for x in out.splitlines() if x.strip().isdigit()]
        return max(temps) if temps else 0
    except Exception:
        return 0


class StreamingCorruptedBatcher:
    """Streams decoded sentences from uint16 token shards and produces P-ELECTRA `(ids, mask, labels)`."""

    def __init__(self, tokenizer_path: Path, shard_paths: list[Path], max_seq_len: int, seed: int) -> None:
        from tokenizers import Tokenizer

        self.tok = Tokenizer.from_file(str(tokenizer_path))
        self.pad_id = self.tok.token_to_id("<|pad|>") or 1
        self.eos_id = self.tok.token_to_id("<|endoftext|>") or 0
        self.max_seq_len = max_seq_len
        self.shard_paths = shard_paths
        self.rng = random.Random(seed)
        self._sent_pool: list[str] = []
        self._shard_cursor = 0

    def _refill_pool(self) -> None:
        if not self.shard_paths:
            raise RuntimeError("No shard files found")
        path = self.shard_paths[self._shard_cursor % len(self.shard_paths)]
        self._shard_cursor += 1
        with path.open("rb") as fh:
            hdr = fh.read(20)
            if len(hdr) < 20:
                return
            _, _, _, count = struct.unpack("<4sIIQ", hdr)
            take = min(count, 65_536)
            start = self.rng.randint(0, max(0, count - take))
            fh.seek(20 + start * 2)
            chunk = fh.read(take * 2)
        actual = len(chunk) // 2
        if actual <= 0:
            return
        ids = struct.unpack(f"<{actual}H", chunk[: actual * 2])
        cur: list[int] = []
        for tid in ids:
            if tid == self.eos_id:
                if len(cur) >= 6:
                    txt = self.tok.decode(cur)
                    for line in txt.splitlines():
                        s = line.strip()
                        if 18 <= len(s) <= 240:
                            self._sent_pool.append(s)
                cur.clear()
            else:
                cur.append(tid)
        self.rng.shuffle(self._sent_pool)

    def next_batch(self, batch_size: int) -> tuple[torch.Tensor, torch.Tensor, torch.Tensor]:
        while len(self._sent_pool) < batch_size * 2:
            self._refill_pool()

        ids_mat = torch.full((batch_size, self.max_seq_len), self.pad_id, dtype=torch.long)
        mask_mat = torch.zeros((batch_size, self.max_seq_len), dtype=torch.long)
        labels_mat = torch.ones((batch_size, self.max_seq_len), dtype=torch.float32)

        for b in range(batch_size):
            clean = self._sent_pool.pop()
            # Keep 20% completely clean sentences so the discriminator stays calibrated on 100% clean utterances!
            if self.rng.random() < 0.20:
                enc = self.tok.encode(clean).ids[: self.max_seq_len]
                n = len(enc)
                ids_mat[b, :n] = torch.tensor(enc, dtype=torch.long)
                mask_mat[b, :n] = 1
            else:
                _, spans = corrupt_german_sentence(clean, self.rng)
                tok_list: list[int] = []
                lbl_list: list[float] = []
                for span_text, is_ok in spans:
                    sub_ids = self.tok.encode(span_text).ids
                    for sid in sub_ids:
                        if len(tok_list) >= self.max_seq_len:
                            break
                        tok_list.append(sid)
                        lbl_list.append(1.0 if is_ok else 0.0)
                    if len(tok_list) >= self.max_seq_len:
                        break
                n = len(tok_list)
                if n > 0:
                    ids_mat[b, :n] = torch.tensor(tok_list, dtype=torch.long)
                    mask_mat[b, :n] = 1
                    labels_mat[b, :n] = torch.tensor(lbl_list, dtype=torch.float32)

        return ids_mat, mask_mat, labels_mat


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--data-dir", type=Path, required=True, help="Prepared DACH shard directory")
    parser.add_argument("--out-dir", type=Path, required=True, help="New output directory (must not exist)")
    parser.add_argument("--steps", type=int, default=20_000)
    parser.add_argument("--batch-size", type=int, default=64)
    parser.add_argument("--lr", type=float, default=6e-4)
    parser.add_argument("--smoke-test", action="store_true")
    args = parser.parse_args()

    rank = int(os.environ.get("RANK", "0"))
    local_rank = int(os.environ.get("LOCAL_RANK", "0"))
    world_size = int(os.environ.get("WORLD_SIZE", "1"))
    use_ddp = world_size > 1

    if use_ddp:
        dist.init_process_group(backend="nccl")
        torch.cuda.set_device(local_rank)

    device = torch.device(f"cuda:{local_rank}" if torch.cuda.is_available() else "cpu")

    if rank == 0:
        if args.out_dir.exists():
            print(f"error: refusing to overwrite existing output directory {args.out_dir}", file=sys.stderr)
            return 2
        args.out_dir.mkdir(parents=True)

    if use_ddp:
        dist.barrier()

    cfg = BiDeConfig()
    model = OpenDictateBiDeDiscriminator(cfg).to(device)
    raw_model = model
    if use_ddp:
        model = DDP(model, device_ids=[local_rank])

    shards = sorted(Path(p) for p in glob.glob(str(args.data_dir / f"*_rank{rank % 4}_*.bin")))
    if not shards:
        shards = sorted(Path(p) for p in glob.glob(str(args.data_dir / "*.bin")))
    tok_path = args.data_dir / "tokenizer.json"

    batcher = StreamingCorruptedBatcher(tok_path, shards, cfg.max_seq_len, seed=1337 + rank)
    total_steps = 20 if args.smoke_test else args.steps
    eff_batch_size = min(args.batch_size, 16) if args.smoke_test else args.batch_size
    warmup = min(500, max(5, total_steps // 10))
    optimizer = torch.optim.AdamW(model.parameters(), lr=args.lr, weight_decay=0.02, betas=(0.9, 0.95))

    # Pos-weight balances ~85% authentic tokens against ~15% corrupted tokens.
    pos_weight = torch.tensor(0.35, device=device)

    t0 = time.time()
    for step in range(total_steps):
        # 80 C cluster thermal safety check every 25 steps.
        if step % 25 == 0 and torch.cuda.is_available():
            local_t = torch.tensor([read_max_gpu_temp_c()], device=device)
            if use_ddp:
                dist.all_reduce(local_t, op=dist.ReduceOp.MAX)
            if int(local_t.item()) >= 80:
                if rank == 0:
                    print(json.dumps({"event": "thermal_cooldown", "step": step, "temp_c": int(local_t.item())}), flush=True)
                time.sleep(20.0)

        lr_scale = (step + 1) / warmup if step < warmup else 0.5 * (1.0 + math.cos(math.pi * (step - warmup) / max(1, total_steps - warmup)))
        for pg in optimizer.param_groups:
            pg["lr"] = args.lr * max(0.05, lr_scale)

        ids, mask, labels = batcher.next_batch(eff_batch_size)
        ids = ids.to(device, non_blocking=True)
        mask = mask.to(device, non_blocking=True)
        labels = labels.to(device, non_blocking=True)

        optimizer.zero_grad(set_to_none=True)
        with torch.autocast(device_type=device.type, dtype=torch.bfloat16, enabled=(device.type == "cuda")):
            logits = model(ids, mask)
            raw_loss = F.binary_cross_entropy_with_logits(logits, labels, pos_weight=pos_weight, reduction="none")
            valid = mask.to(dtype=raw_loss.dtype)
            loss = (raw_loss * valid).sum() / valid.sum().clamp_min(1.0)

        loss.backward()
        torch.nn.utils.clip_grad_norm_(model.parameters(), 1.0)
        optimizer.step()

        if rank == 0 and (step % 10 == 0 or step == total_steps - 1):
            print(
                json.dumps(
                    {
                        "event": "bide_step",
                        "step": step + 1,
                        "total_steps": total_steps,
                        "loss": round(float(loss.item()), 4),
                        "elapsed_s": round(time.time() - t0, 2),
                    }
                ),
                flush=True,
            )

    if rank == 0:
        ckpt_path = args.out_dir / "bide_48m_final.pt"
        torch.save(
            {
                "model_config": cfg.to_dict(),
                "model_state_dict": raw_model.state_dict(),
                "steps": total_steps,
            },
            ckpt_path,
        )
        print(json.dumps({"event": "bide_train_done", "checkpoint": str(ckpt_path)}), flush=True)

    if use_ddp:
        dist.destroy_process_group()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
