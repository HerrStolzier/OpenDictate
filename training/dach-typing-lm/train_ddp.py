#!/usr/bin/env python3
"""PyTorch DDP trainer for OpenDictate-DE-38M on 4x NVIDIA DGX Spark (ring topology).

Features:
- Rank-local uint16 memmap shard reading (no shared RW filesystem required)
- WSD (Warmup -> Stable -> 1-sqrt Cooldown) switching cleanly to chat/DACH cooldown shards
- BF16 autocast default on GB10/SM121 (with optional --compile)
- Built-in 80 C cluster-wide GPU thermal guard synchronized across all ranks
- --smoke-test mode (50 steps) to validate ring NCCL, throughput, and checkpointing in ~2 min
"""

from __future__ import annotations

import argparse
import json
import os
import subprocess
import sys
import time
from pathlib import Path

import numpy as np
import torch
import torch.distributed as dist
from torch.nn.parallel import DistributedDataParallel as DDP

from config import SHARD_HEADER_STRUCT, SHARD_MAGIC, SHARD_VERSION, ModelConfig, ThermalGuard, WSDConfig
from model import OpenDictateTypingLM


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


def cluster_max_temp_c(device: torch.device, world_size: int) -> int:
    local_temp = torch.tensor([query_gpu_temp_c()], dtype=torch.int32, device=device)
    if world_size > 1:
        dist.all_reduce(local_temp, op=dist.ReduceOp.MAX)
    return int(local_temp.item())


class RankShardStream:
    """Memory-mapped uint16 token stream over rank-local shards."""

    def __init__(self, shard_paths: list[Path], seq_len: int, batch_size: int, seed: int) -> None:
        if not shard_paths:
            raise ValueError("no shard files found for this rank/phase")
        self.shard_paths = sorted(shard_paths)
        self.seq_len = seq_len
        self.batch_size = batch_size
        self.rng = np.random.default_rng(seed)
        self.shard_idx = 0
        self.offset = 0
        self.tokens = self._open_shard(self.shard_paths[0])

    @staticmethod
    def _open_shard(path: Path) -> np.memmap:
        with path.open("rb") as handle:
            magic, version, _, count = SHARD_HEADER_STRUCT.unpack(handle.read(SHARD_HEADER_STRUCT.size))
        if magic != SHARD_MAGIC or version != SHARD_VERSION:
            raise ValueError(f"invalid shard header in {path}")
        return np.memmap(path, dtype=np.uint16, mode="r", offset=SHARD_HEADER_STRUCT.size, shape=(count,))

    def next_batch(self, device: torch.device) -> tuple[torch.Tensor, torch.Tensor]:
        needed = self.batch_size * self.seq_len + 1
        chunks: list[np.ndarray] = []
        remaining = needed
        while remaining > 0:
            avail = len(self.tokens) - self.offset
            if avail <= 0:
                self.shard_idx = (self.shard_idx + 1) % len(self.shard_paths)
                self.tokens = self._open_shard(self.shard_paths[self.shard_idx])
                self.offset = 0
                avail = len(self.tokens)
            take = min(avail, remaining)
            chunks.append(np.asarray(self.tokens[self.offset : self.offset + take], dtype=np.int64))
            self.offset += take
            remaining -= take
        flat = np.concatenate(chunks)
        x = torch.from_numpy(flat[:-1].reshape(self.batch_size, self.seq_len)).to(device, non_blocking=True)
        y = torch.from_numpy(flat[1:].reshape(self.batch_size, self.seq_len)).to(device, non_blocking=True)
        return x, y


def synthetic_batch(vocab_size: int, batch_size: int, seq_len: int, device: torch.device) -> tuple[torch.Tensor, torch.Tensor]:
    data = torch.randint(0, vocab_size, (batch_size, seq_len + 1), dtype=torch.long, device=device)
    return data[:, :-1], data[:, 1:]


def save_checkpoint(
    path: Path,
    model: OpenDictateTypingLM,
    optimizer: torch.optim.Optimizer,
    step: int,
    cfg: ModelConfig,
    wsd: WSDConfig,
    val_loss: float | None,
) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_suffix(".pt.tmp")
    torch.save(
        {
            "step": step,
            "model_config": cfg.to_dict(),
            "wsd_config": wsd.__dict__,
            "val_loss": val_loss,
            "model_state_dict": model.state_dict(),
            "optimizer_state_dict": optimizer.state_dict(),
        },
        tmp,
    )
    tmp.replace(path)


@torch.no_grad()
def evaluate_val(
    model: OpenDictateTypingLM,
    val_stream: RankShardStream | None,
    device: torch.device,
    steps: int = 40,
) -> float | None:
    if val_stream is None:
        return None
    model.eval()
    losses = []
    for _ in range(steps):
        x, y = val_stream.next_batch(device)
        with torch.amp.autocast("cuda", dtype=torch.bfloat16):
            losses.append(float(model.loss(x, y).item()))
    model.train()
    return sum(losses) / len(losses)


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--data-dir", type=Path, help="directory containing rank-local .bin shards")
    parser.add_argument("--out-dir", type=Path, required=True, help="checkpoint and metrics output directory")
    parser.add_argument("--total-steps", type=int, default=40_000)
    parser.add_argument("--warmup-steps", type=int, default=1_000)
    parser.add_argument("--cooldown-steps", type=int, default=6_000)
    parser.add_argument("--micro-batch-size", type=int, default=256)
    parser.add_argument("--grad-accum", type=int, default=8)
    parser.add_argument("--max-lr", type=float, default=1.2e-3)
    parser.add_argument("--min-lr", type=float, default=3.0e-5)
    parser.add_argument("--weight-decay", type=float, default=0.1)
    parser.add_argument("--save-every", type=int, default=2_000)
    parser.add_argument("--log-every", type=int, default=25)
    parser.add_argument("--temp-check-every", type=int, default=25)
    parser.add_argument("--pause-temp-c", type=int, default=80)
    parser.add_argument("--resume", type=Path, help="checkpoint path to resume from")
    parser.add_argument("--compile", action="store_true", help="enable torch.compile")
    parser.add_argument("--smoke-test", action="store_true", help="run 50-step DDP + NCCL ring verification")
    args = parser.parse_args()

    world_size = int(os.environ.get("WORLD_SIZE", "1"))
    rank = int(os.environ.get("RANK", "0"))
    local_rank = int(os.environ.get("LOCAL_RANK", "0"))

    if world_size > 1:
        dist.init_process_group(backend="nccl")
    device = torch.device(f"cuda:{local_rank}" if torch.cuda.is_available() else "cpu")
    if device.type == "cuda":
        torch.cuda.set_device(device)

    cfg = ModelConfig()
    wsd = WSDConfig(
        max_lr=args.max_lr,
        min_lr=args.min_lr,
        total_steps=50 if args.smoke_test else args.total_steps,
        warmup_steps=10 if args.smoke_test else args.warmup_steps,
        cooldown_steps=10 if args.smoke_test else args.cooldown_steps,
    )
    wsd.validate()

    torch.manual_seed(1337 + rank)
    raw_model = OpenDictateTypingLM(cfg).to(device)
    if args.compile and device.type == "cuda":
        raw_model = torch.compile(raw_model)
    model = DDP(raw_model, device_ids=[local_rank]) if world_size > 1 else raw_model

    decay_params = [p for n, p in raw_model.named_parameters() if p.requires_grad and p.ndim >= 2]
    nodecay_params = [p for n, p in raw_model.named_parameters() if p.requires_grad and p.ndim < 2]
    optimizer = torch.optim.AdamW(
        [
            {"params": decay_params, "weight_decay": args.weight_decay},
            {"params": nodecay_params, "weight_decay": 0.0},
        ],
        lr=wsd.max_lr,
        betas=(0.9, 0.95),
        eps=1e-8,
        fused=(device.type == "cuda"),
    )

    start_step = 0
    if args.resume and args.resume.is_file():
        ckpt = torch.load(args.resume, map_location=device, weights_only=True)
        raw_model.load_state_dict(ckpt["model_state_dict"])
        optimizer.load_state_dict(ckpt["optimizer_state_dict"])
        start_step = int(ckpt["step"])
        if rank == 0:
            print(f"Resumed from {args.resume} at step {start_step}")

    stable_stream = None
    cooldown_stream = None
    val_stream = None
    if not args.smoke_test:
        if not args.data_dir:
            raise SystemExit("error: --data-dir is required unless --smoke-test is set")
        stable_shards = sorted(args.data_dir.glob(f"stable_rank{rank}_*.bin"))
        cooldown_shards = sorted(args.data_dir.glob(f"cooldown_rank{rank}_*.bin"))
        stable_stream = RankShardStream(stable_shards, cfg.max_seq_len, args.micro_batch_size, seed=100 + rank)
        if cooldown_shards:
            cooldown_stream = RankShardStream(cooldown_shards, cfg.max_seq_len, args.micro_batch_size, seed=200 + rank)
        val_path = args.data_dir / "val.bin"
        if rank == 0 and val_path.is_file():
            val_stream = RankShardStream([val_path], cfg.max_seq_len, args.micro_batch_size, seed=999)

    guard = ThermalGuard(pause_temp_c=args.pause_temp_c)
    tokens_per_step = world_size * args.micro_batch_size * args.grad_accum * cfg.max_seq_len
    if rank == 0:
        print(
            json.dumps(
                {
                    "event": "train_start",
                    "params": cfg.parameter_count(),
                    "world_size": world_size,
                    "tokens_per_step": tokens_per_step,
                    "total_steps": wsd.total_steps,
                    "planned_tokens": tokens_per_step * wsd.total_steps,
                    "smoke_test": args.smoke_test,
                }
            ),
            flush=True,
        )

    t0 = time.monotonic()
    for step in range(start_step, wsd.total_steps):
        if step > start_step and step % args.temp_check_every == 0:
            while True:
                max_temp = cluster_max_temp_c(device, world_size)
                action = guard.evaluate(max_temp)
                if action == "continue":
                    break
                if rank == 0:
                    print(f"[thermal-guard] step={step} max_gpu_temp={max_temp}C action={action}", flush=True)
                if action == "abort":
                    if rank == 0:
                        save_checkpoint(args.out_dir / f"thermal_abort_step{step:06d}.pt", raw_model, optimizer, step, cfg, wsd, None)
                    if world_size > 1:
                        dist.destroy_process_group()
                    return 3
                time.sleep(30)

        lr = wsd.lr_at(step)
        for group in optimizer.param_groups:
            group["lr"] = lr

        optimizer.zero_grad(set_to_none=True)
        loss_accum = 0.0
        use_cooldown = wsd.is_cooldown(step) and cooldown_stream is not None
        active_stream = cooldown_stream if use_cooldown else stable_stream

        for micro in range(args.grad_accum):
            if args.smoke_test:
                x, y = synthetic_batch(cfg.vocab_size, args.micro_batch_size, cfg.max_seq_len, device)
            else:
                assert active_stream is not None
                x, y = active_stream.next_batch(device)
            sync_ctx = model.no_sync() if (world_size > 1 and micro < args.grad_accum - 1) else torch.enable_grad()
            with sync_ctx:
                with torch.amp.autocast(device.type, dtype=torch.bfloat16, enabled=(device.type == "cuda")):
                    logits = model(x)
                    loss = torch.nn.functional.cross_entropy(logits.reshape(-1, cfg.vocab_size), y.reshape(-1))
                    scaled = loss / args.grad_accum
                scaled.backward()
                loss_accum += float(loss.detach().item()) / args.grad_accum

        torch.nn.utils.clip_grad_norm_(raw_model.parameters(), 1.0)
        optimizer.step()

        if rank == 0 and ((step + 1) % args.log_every == 0 or step == wsd.total_steps - 1):
            dt = max(time.monotonic() - t0, 1e-6)
            tok_s = tokens_per_step * (step + 1 - start_step) / dt
            print(
                json.dumps(
                    {
                        "step": step + 1,
                        "phase": "cooldown" if use_cooldown else "stable",
                        "lr": round(lr, 8),
                        "loss": round(loss_accum, 4),
                        "tok_per_s": int(tok_s),
                        "gpu_temp_c": query_gpu_temp_c(),
                    }
                ),
                flush=True,
            )

        if rank == 0 and not args.smoke_test and (step + 1) % args.save_every == 0:
            val_loss = evaluate_val(raw_model, val_stream, device)
            save_checkpoint(args.out_dir / f"ckpt_step{step + 1:06d}.pt", raw_model, optimizer, step + 1, cfg, wsd, val_loss)
            save_checkpoint(args.out_dir / "latest.pt", raw_model, optimizer, step + 1, cfg, wsd, val_loss)

    if rank == 0:
        val_loss = None if args.smoke_test else evaluate_val(raw_model, val_stream, device)
        save_checkpoint(args.out_dir / "final.pt", raw_model, optimizer, wsd.total_steps, cfg, wsd, val_loss)
        print(json.dumps({"event": "train_done", "step": wsd.total_steps, "val_loss": val_loss}), flush=True)

    if world_size > 1:
        dist.destroy_process_group()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
