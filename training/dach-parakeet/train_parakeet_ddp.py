#!/usr/bin/env python3
"""Multi-node PyTorch Lightning + NeMo DDP fine-tuning for OpenDictate Parakeet-DACH.

Fine-tunes `nvidia/parakeet-tdt-0.6b-v3` (CC-BY-4.0) across Bastis 4x NVIDIA DGX Spark
ring (`levo-1..4`) while preserving:
- The exact pretrained 8,192-token multilingual SentencePiece BPE tokenizer (drop-in
  compatible with Apple FluidAudio .v3 Core ML and onnx-asr 4-file ONNX bundles).
- German capitalization, punctuation, and 'ß' (`use_cuda_graph_decoder=False` for
  PyTorch 2.10-2.13 compatibility).
- Lockstep 80 C GPU thermal guard across all ranks.
- Best-by-val_wer checkpoint selection saved cleanly as `best.nemo` and `final.nemo`.

Never logs transcripts or audio content; never overwrites a non-empty `--out-dir`.
"""

from __future__ import annotations

import argparse
import json
import math
import os
import subprocess
import sys
import time
import wave
from pathlib import Path

from config import ParakeetFineTuneConfig


def query_gpu_temp_c() -> int | None:
    """Return local GPU temperature in Celsius via nvidia-smi, or None if unavailable."""
    try:
        out = subprocess.check_output(
            ["nvidia-smi", "--query-gpu=temperature.gpu", "--format=csv,noheader,nounits"],
            stderr=subprocess.DEVNULL,
            text=True,
            timeout=3,
        )
        first = out.strip().splitlines()[0].strip()
        return int(first)
    except Exception:
        return None


def count_manifest_lines(manifest_path: Path) -> int:
    """Count non-empty JSONL lines in a NeMo manifest."""
    if not manifest_path.is_file():
        raise FileNotFoundError(f"manifest not found: {manifest_path}")
    return sum(1 for raw in manifest_path.read_text(encoding="utf-8").splitlines() if raw.strip())


def manifest_stats(manifest_path: Path) -> tuple[int, float]:
    """Return (clip_count, total_duration_seconds) for a NeMo JSONL manifest."""
    if not manifest_path.is_file():
        raise FileNotFoundError(f"manifest not found: {manifest_path}")
    count = 0
    total_dur = 0.0
    for raw in manifest_path.read_text(encoding="utf-8").splitlines():
        line = raw.strip()
        if not line:
            continue
        row = json.loads(line)
        count += 1
        total_dur += float(row.get("duration") or 0.0)
    return count, total_dur


def build_nemo_dataset_cfg(
    *,
    manifest_filepath: str,
    sample_rate: int,
    batch_size: int,
    shuffle: bool,
    drop_last: bool,
    num_workers: int,
    min_duration: float,
    max_duration: float,
    use_lhotse: bool = False,
    batch_duration: float = 180.0,
    num_buckets: int = 20,
) -> dict:
    """Return a NeMo AudioToBPEDataset config (Lhotse dynamic bucketing or fixed batch_size)."""
    if use_lhotse:
        # Passing a 1-element list routes NeMo's read_nemo_manifest() through mux(..., force_finite=False),
        # making non-tarred JSONL manifests an infinite Lhotse stream so all 4 DDP ranks stay strictly
        # in lockstep up to Lightning's exact `limit_train_batches` / `max_steps` without deadlocking.
        return {
            "manifest_filepath": [manifest_filepath],
            "sample_rate": sample_rate,
            "use_lhotse": True,
            "is_tarred": False,
            "force_iterable_dataset": True,
            "force_finite": False,
            "batch_duration": float(batch_duration),
            "quadratic_duration": 30.0,
            "use_bucketing": True,
            "num_buckets": int(num_buckets),
            "num_cuts_for_bins_estimate": 32 if num_buckets <= 4 else 10_000,
            "bucket_buffer_size": 128 if num_buckets <= 4 else 10_000,
            "shuffle_buffer_size": 128 if num_buckets <= 4 else 10_000,
            "shuffle": shuffle,
            "drop_last": True,
            "shard_seed": "trng",
            "num_workers": num_workers,
            "pin_memory": True,
            "min_duration": min_duration,
            "max_duration": max_duration,
            "text_field": "text",
            "pretokenize": False,
            "skip_missing_manifest_entries": True,
        }
    return {
        "manifest_filepath": manifest_filepath,
        "sample_rate": sample_rate,
        "batch_size": batch_size,
        "shuffle": shuffle,
        "drop_last": drop_last,
        "num_workers": num_workers,
        "pin_memory": True,
        "use_lhotse": False,
        "is_tarred": False,
        "min_duration": min_duration,
        "max_duration": max_duration,
        "trim_silence": False,
        "channel_selector": "average",
    }


def build_nemo_optim_cfg(cfg: ParakeetFineTuneConfig, total_steps: int) -> dict:
    """Return AdamW + CosineAnnealing config overriding pretrained Noam schedules."""
    safe_steps = max(1, int(total_steps))
    warmup_steps = max(1, int(round(safe_steps * cfg.warmup_ratio))) if safe_steps >= 10 else 0
    return {
        "name": "adamw",
        "lr": cfg.max_lr,
        "betas": [0.9, 0.98],
        "weight_decay": cfg.weight_decay,
        "sched": {
            "name": "CosineAnnealing",
            "warmup_steps": warmup_steps,
            "warmup_ratio": None,
            "min_lr": cfg.min_lr,
            "max_steps": safe_steps,
        },
    }


def generate_synthetic_smoke_dataset(smoke_dir: Path, rank: int, num_train: int = 32, num_val: int = 8) -> tuple[Path, Path]:
    """Generate tiny valid 16 kHz mono WAV clips + NeMo manifests for offline/ring smoke tests."""
    wav_dir = smoke_dir / f"wav_r{rank}"
    wav_dir.mkdir(parents=True, exist_ok=True)
    sample_rate = 16_000
    duration_s = 1.5
    n_samples = int(sample_rate * duration_s)

    # Tiny deterministic gentle sine tone (valid PCM16 audio, zero external deps).
    pcm = bytearray()
    for i in range(n_samples):
        val = int(1200.0 * math.sin(2.0 * math.pi * 220.0 * (i / sample_rate)))
        pcm += val.to_bytes(2, byteorder="little", signed=True)

    phrases = (
        "Guten Morgen, wir testen heute das deutsche Sprachmodell.",
        "Das ist größer als gedacht, aber die Straße bleibt frei.",
        "Bitte schick mir gleich das Update für den Pull Request.",
        "In Zürich, Wien und München funktioniert alles offline.",
    )

    def _write_set(manifest_path: Path, count: int, prefix: str) -> None:
        lines = []
        for idx in range(count):
            wav_path = wav_dir / f"{prefix}_{idx:03d}.wav"
            if not wav_path.exists():
                with wave.open(str(wav_path), "wb") as wf:
                    wf.setnchannels(1)
                    wf.setsampwidth(2)
                    wf.setframerate(sample_rate)
                    wf.writeframes(pcm)
            lines.append(
                json.dumps(
                    {
                        "audio_filepath": str(wav_path),
                        "duration": duration_s,
                        "text": phrases[idx % len(phrases)],
                    },
                    ensure_ascii=False,
                )
            )
        manifest_path.write_text("\n".join(lines) + "\n", encoding="utf-8")

    train_manifest = smoke_dir / f"train_rank{rank}.jsonl"
    val_manifest = smoke_dir / f"val_rank{rank}.jsonl"
    _write_set(train_manifest, num_train, "train")
    _write_set(val_manifest, num_val, "val")
    return train_manifest, val_manifest


def build_training_plan(args: argparse.Namespace, cfg: ParakeetFineTuneConfig) -> dict:
    """Validate flags and build a serializable summary of the training run."""
    cfg.validate()
    if args.world_size <= 0:
        raise ValueError("world_size must be positive")
    if args.num_workers < 0:
        raise ValueError("num_workers must be non-negative")
    if args.freeze_encoder_epochs < 0:
        raise ValueError("freeze_encoder_epochs must be non-negative")

    effective_batch = cfg.batch_size * cfg.accumulate_grad_batches * args.world_size
    return {
        "mode": "smoke_test" if args.smoke_test else "full",
        "base_model": args.init_from_nemo or cfg.base_model,
        "out_dir": str(args.out_dir),
        "data_dir": str(args.data_dir) if args.data_dir else None,
        "world_size": args.world_size,
        "sharded_by_rank": args.sharded_by_rank,
        "precision": cfg.precision,
        "epochs": 1 if args.smoke_test else cfg.epochs,
        "max_steps": args.max_steps if args.max_steps is not None else (8 if args.smoke_test else None),
        "batch_size_per_gpu": cfg.batch_size,
        "accumulate_grad_batches": cfg.accumulate_grad_batches,
        "effective_batch_size": effective_batch,
        "use_lhotse": cfg.use_lhotse,
        "batch_duration_s": cfg.batch_duration_s if cfg.use_lhotse else None,
        "max_lr": cfg.max_lr,
        "min_lr": cfg.min_lr,
        "val_check_interval": cfg.val_check_interval,
        "freeze_encoder_epochs": args.freeze_encoder_epochs,
        "pause_temp_c": cfg.pause_temp_c,
        "resume_temp_c": cfg.resume_temp_c,
        "use_cuda_graph_decoder": False,
    }


def run_training(args: argparse.Namespace, cfg: ParakeetFineTuneConfig) -> int:
    """Execute NeMo + Lightning DDP fine-tuning across all Spark ranks."""
    import lightning.pytorch as pl
    import nemo.collections.asr as nemo_asr
    import torch
    import torch.distributed as dist
    from lightning.pytorch.callbacks import Callback, ModelCheckpoint
    from lightning.pytorch.strategies import DDPStrategy
    from omegaconf import OmegaConf, open_dict

    rank = int(os.environ.get("RANK", "0"))
    world_size = int(os.environ.get("WORLD_SIZE", str(args.world_size)))
    is_rank0 = rank == 0

    out_dir: Path = args.out_dir
    if is_rank0 and out_dir.exists() and any(out_dir.iterdir()):
        print(f"error: output directory already exists and is non-empty: {out_dir}", file=sys.stderr)
        return 2
    out_dir.mkdir(parents=True, exist_ok=True)

    # Resolve manifests per rank.
    if args.smoke_test:
        smoke_dir = out_dir / "_smoke_data"
        train_manifest, val_manifest = generate_synthetic_smoke_dataset(smoke_dir, rank=rank)
        sharded_by_rank = True
    else:
        if args.data_dir is None:
            print("error: --data-dir is required unless --smoke-test is set", file=sys.stderr)
            return 2
        sharded_by_rank = args.sharded_by_rank
        train_manifest = (
            args.data_dir / f"train_rank{rank}.jsonl"
            if sharded_by_rank
            else args.data_dir / "train.jsonl"
        )
        val_manifest = args.data_dir / "val.jsonl"

    train_count, train_duration_s = manifest_stats(train_manifest)
    val_count = count_manifest_lines(val_manifest)
    lockstep_duration_s = train_duration_s
    if not args.smoke_test and args.data_dir is not None:
        summary_path = args.data_dir / "manifest_summary.json"
        if summary_path.is_file():
            try:
                ms = json.loads(summary_path.read_text(encoding="utf-8"))
                if float(ms.get("min_rank_train_seconds") or 0.0) > 0.0:
                    lockstep_duration_s = float(ms["min_rank_train_seconds"])
            except Exception:
                pass
    effective_batch_duration = min(cfg.batch_duration_s, 6.0) if (args.smoke_test and cfg.use_lhotse) else cfg.batch_duration_s
    if cfg.use_lhotse:
        batches_per_epoch = max(8 if args.smoke_test else 1, int(lockstep_duration_s // max(1.0, effective_batch_duration)))
    else:
        batches_per_epoch = max(1, train_count // cfg.batch_size)
    optim_steps_per_epoch = max(1, batches_per_epoch // cfg.accumulate_grad_batches)
    planned_epochs = 1 if args.smoke_test else cfg.epochs
    total_optim_steps = (
        args.max_steps
        if args.max_steps is not None
        else (8 if args.smoke_test else optim_steps_per_epoch * planned_epochs)
    )

    if is_rank0:
        print(
            json.dumps(
                {
                    "event": "parakeet_train_start",
                    "base_model": args.init_from_nemo or cfg.base_model,
                    "world_size": world_size,
                    "train_clips_rank0": train_count,
                    "train_hours_rank0": round(train_duration_s / 3600.0, 3),
                    "val_clips": val_count,
                    "epochs": planned_epochs,
                    "use_lhotse": cfg.use_lhotse,
                    "batch_duration_s": effective_batch_duration if cfg.use_lhotse else None,
                    "batches_per_epoch": batches_per_epoch,
                    "planned_optim_steps": total_optim_steps,
                    "smoke_test": args.smoke_test,
                }
            ),
            flush=True,
        )

    torch.set_float32_matmul_precision("high")

    if args.init_from_nemo:
        model = nemo_asr.models.ASRModel.restore_from(str(args.init_from_nemo), map_location="cpu")
    else:
        model = nemo_asr.models.ASRModel.from_pretrained(model_name=cfg.base_model, map_location="cpu")

    # Disable CUDA graph decoder for PyTorch 2.10-2.13 compatibility during validation decoding.
    if hasattr(model.cfg, "decoding") and model.cfg.decoding is not None:
        decoding_cfg = OmegaConf.create(OmegaConf.to_container(model.cfg.decoding, resolve=True))
        with open_dict(decoding_cfg):
            if "greedy" in decoding_cfg and decoding_cfg.greedy is not None:
                decoding_cfg.greedy.use_cuda_graph_decoder = False
        model.change_decoding_strategy(decoding_cfg)

    train_ds_cfg = OmegaConf.create(
        build_nemo_dataset_cfg(
            manifest_filepath=str(train_manifest),
            sample_rate=cfg.sample_rate_hz,
            batch_size=cfg.batch_size,
            shuffle=True,
            drop_last=True,
            num_workers=args.num_workers,
            min_duration=cfg.min_duration_s,
            max_duration=cfg.max_duration_s,
            use_lhotse=cfg.use_lhotse,
            batch_duration=effective_batch_duration,
            num_buckets=4 if args.smoke_test else 20,
        )
    )
    val_ds_cfg = OmegaConf.create(
        build_nemo_dataset_cfg(
            manifest_filepath=str(val_manifest),
            sample_rate=cfg.sample_rate_hz,
            batch_size=min(max(cfg.batch_size, 16), max(1, val_count)),
            shuffle=False,
            drop_last=False,
            num_workers=min(2, args.num_workers),
            min_duration=cfg.min_duration_s,
            max_duration=cfg.max_duration_s,
            use_lhotse=False,
        )
    )

    with open_dict(model.cfg):
        model.cfg.train_ds = train_ds_cfg
        model.cfg.validation_ds = val_ds_cfg
        model.cfg.optim = OmegaConf.create(build_nemo_optim_cfg(cfg, total_optim_steps))

    model.setup_training_data(train_ds_cfg)
    model.setup_validation_data(val_ds_cfg)
    model.setup_optimization(model.cfg.optim)

    thermal_state = {"pauses": 0}

    class ThermalAndLogCallback(Callback):
        def __init__(self) -> None:
            self._consecutive_pauses = 0

        def on_train_epoch_start(self, trainer, pl_module) -> None:
            if args.freeze_encoder_epochs > 0 and hasattr(pl_module, "encoder"):
                freeze = trainer.current_epoch < args.freeze_encoder_epochs
                for p in pl_module.encoder.parameters():
                    p.requires_grad = not freeze
                if is_rank0:
                    print(
                        json.dumps(
                            {"event": "encoder_freeze", "epoch": trainer.current_epoch, "frozen": freeze}
                        ),
                        flush=True,
                    )

        def on_train_batch_end(self, trainer, pl_module, outputs, batch, batch_idx) -> None:
            step = int(trainer.global_step)
            if step <= 0 or (not args.smoke_test and step % 25 != 0):
                return
            temp = query_gpu_temp_c()
            max_temp = temp if temp is not None else 0
            if dist.is_available() and dist.is_initialized():
                t_tensor = torch.tensor([max_temp], device=pl_module.device, dtype=torch.int32)
                dist.all_reduce(t_tensor, op=dist.ReduceOp.MAX)
                max_temp = int(t_tensor.item())

            if is_rank0:
                loss_val = None
                if isinstance(outputs, dict) and "loss" in outputs:
                    loss_val = round(float(outputs["loss"].detach().cpu().item()), 4)
                elif isinstance(outputs, torch.Tensor):
                    loss_val = round(float(outputs.detach().cpu().item()), 4)
                lr_val = None
                if trainer.optimizers:
                    lr_val = float(trainer.optimizers[0].param_groups[0]["lr"])
                print(
                    json.dumps(
                        {
                            "step": step,
                            "epoch": int(trainer.current_epoch),
                            "loss": loss_val,
                            "lr": round(lr_val, 8) if lr_val is not None else None,
                            "max_gpu_temp_c": max_temp,
                        }
                    ),
                    flush=True,
                )

            if max_temp >= cfg.pause_temp_c:
                thermal_state["pauses"] += 1
                self._consecutive_pauses += 1
                if is_rank0:
                    print(
                        json.dumps(
                            {
                                "event": "thermal_pause",
                                "step": step,
                                "max_gpu_temp_c": max_temp,
                                "consecutive": self._consecutive_pauses,
                            }
                        ),
                        flush=True,
                    )
                if self._consecutive_pauses >= 3:
                    trainer.should_stop = True
                    return
                while True:
                    time.sleep(10)
                    cur = query_gpu_temp_c() or 0
                    if dist.is_available() and dist.is_initialized():
                        c_tensor = torch.tensor([cur], device=pl_module.device, dtype=torch.int32)
                        dist.all_reduce(c_tensor, op=dist.ReduceOp.MAX)
                        cur = int(c_tensor.item())
                    if cur <= cfg.resume_temp_c:
                        break
            else:
                self._consecutive_pauses = 0

        def on_validation_epoch_end(self, trainer, pl_module) -> None:
            if not is_rank0:
                return
            val_wer = trainer.callback_metrics.get("val_wer")
            val_loss = trainer.callback_metrics.get("val_loss")
            print(
                json.dumps(
                    {
                        "event": "val_end",
                        "step": int(trainer.global_step),
                        "epoch": int(trainer.current_epoch),
                        "val_wer": round(float(val_wer.item()), 4) if val_wer is not None else None,
                        "val_loss": round(float(val_loss.item()), 4) if val_loss is not None else None,
                    }
                ),
                flush=True,
            )

    ckpt_cb = ModelCheckpoint(
        dirpath=str(out_dir / "checkpoints"),
        filename="parakeet-dach-ep{epoch:02d}-step{step:06d}-wer{val_wer:.4f}",
        monitor="val_wer",
        mode="min",
        save_top_k=2,
        save_last=True,
        auto_insert_metric_name=False,
    )

    strategy = DDPStrategy(find_unused_parameters=False) if world_size > 1 else "auto"
    val_check = 1.0 if args.smoke_test else cfg.val_check_interval
    if cfg.use_lhotse and not args.smoke_test:
        # Lhotse uses an IterableDataset, so Lightning expects integer batch intervals + fixed epoch cap
        # to keep all 4 Spark DDP ranks strictly in lockstep.
        val_check = max(1, int(round(batches_per_epoch * cfg.val_check_interval)))

    trainer_kwargs = {
        "accelerator": "gpu",
        "devices": 1,
        "num_nodes": world_size,
        "strategy": strategy,
        "precision": cfg.precision,
        "max_epochs": planned_epochs,
        "accumulate_grad_batches": cfg.accumulate_grad_batches,
        "gradient_clip_val": cfg.gradient_clip_val,
        "val_check_interval": val_check,
        "use_distributed_sampler": False if cfg.use_lhotse else (not sharded_by_rank),
        "num_sanity_val_steps": 0,
        "enable_progress_bar": False,
        "logger": False,
        "callbacks": [ckpt_cb, ThermalAndLogCallback()],
        "default_root_dir": str(out_dir),
    }
    if cfg.use_lhotse:
        trainer_kwargs["limit_train_batches"] = batches_per_epoch
    if args.smoke_test or args.max_steps is not None or cfg.use_lhotse:
        trainer_kwargs["max_steps"] = total_optim_steps

    trainer = pl.Trainer(**trainer_kwargs)
    trainer.fit(model)

    if dist.is_available() and dist.is_initialized():
        dist.barrier()

    if is_rank0:
        model.cpu()
        final_nemo = out_dir / "final.nemo"
        model.save_to(str(final_nemo))

        best_nemo = out_dir / "best.nemo"
        best_path = ckpt_cb.best_model_path
        best_score = float(ckpt_cb.best_model_score.item()) if ckpt_cb.best_model_score is not None else None
        if best_path and Path(best_path).is_file():
            ckpt = torch.load(best_path, map_location="cpu", weights_only=False)
            model.load_state_dict(ckpt["state_dict"], strict=True)
            model.save_to(str(best_nemo))
        else:
            model.save_to(str(best_nemo))

        summary = {
            "event": "parakeet_train_done",
            "base_model": args.init_from_nemo or cfg.base_model,
            "world_size": world_size,
            "global_step": int(trainer.global_step),
            "best_val_wer": round(best_score, 4) if best_score is not None else None,
            "best_ckpt": best_path or None,
            "best_nemo": str(best_nemo),
            "final_nemo": str(final_nemo),
            "thermal_pauses": thermal_state["pauses"],
            "smoke_test": args.smoke_test,
        }
        (out_dir / "train_summary.json").write_text(
            json.dumps(summary, indent=2) + "\n",
            encoding="utf-8",
        )
        print(json.dumps(summary), flush=True)

    if dist.is_available() and dist.is_initialized():
        dist.barrier()
    return 0


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--data-dir", type=Path, default=None, help="directory with train_rank*.jsonl and val.jsonl")
    parser.add_argument("--out-dir", type=Path, required=True, help="new output directory (never overwrites)")
    parser.add_argument("--init-from-nemo", type=str, default=None, help="optional local .nemo path instead of HF download")
    parser.add_argument("--world-size", type=int, default=4, help="number of Spark nodes")
    parser.add_argument("--epochs", type=int, default=2, help="training epochs (default 2 to avoid overfitting)")
    parser.add_argument("--max-steps", type=int, default=None, help="optional optimizer step cap")
    parser.add_argument("--batch-size", type=int, default=8, help="micro-batch size per GPU (when Lhotse is off)")
    parser.add_argument("--accumulate-grad-batches", type=int, default=2, help="gradient accumulation steps")
    parser.add_argument("--use-lhotse", action="store_true", help="enable Lhotse dynamic duration bucketing (3-6x faster)")
    parser.add_argument("--batch-duration", type=float, default=180.0, help="seconds of audio per dynamic Lhotse batch per GPU")
    parser.add_argument("--max-lr", type=float, default=1e-4, help="peak learning rate")
    parser.add_argument("--min-lr", type=float, default=1e-6, help="cosine floor learning rate")
    parser.add_argument("--val-check-interval", type=float, default=0.5, help="fraction of epoch between val runs")
    parser.add_argument("--num-workers", type=int, default=4, help="DataLoader workers per rank")
    parser.add_argument("--freeze-encoder-epochs", type=int, default=0, help="optional initial epochs with frozen encoder")
    parser.add_argument("--pause-temp-c", type=int, default=80, help="GPU temperature pause threshold (Celsius)")
    parser.add_argument("--resume-temp-c", type=int, default=72, help="GPU temperature resume threshold (Celsius)")
    parser.add_argument(
        "--shared-manifest",
        action="store_true",
        help="read a single replicated train.jsonl with DistributedSampler instead of train_rank{r}.jsonl",
    )
    parser.add_argument("--smoke-test", action="store_true", help="fast 8-step synthetic 4-Spark DDP verification")
    parser.add_argument("--dry-run", action="store_true", help="validate config and print training plan offline")
    args = parser.parse_args()
    args.sharded_by_rank = not args.shared_manifest

    cfg = ParakeetFineTuneConfig(
        epochs=args.epochs,
        batch_size=args.batch_size,
        accumulate_grad_batches=args.accumulate_grad_batches,
        use_lhotse=args.use_lhotse,
        batch_duration_s=args.batch_duration,
        max_lr=args.max_lr,
        min_lr=args.min_lr,
        val_check_interval=args.val_check_interval,
        pause_temp_c=args.pause_temp_c,
        resume_temp_c=args.resume_temp_c,
    )
    plan = build_training_plan(args, cfg)
    if args.dry_run:
        print(json.dumps(plan, indent=2))
        return 0

    return run_training(args, cfg)


if __name__ == "__main__":
    raise SystemExit(main())
