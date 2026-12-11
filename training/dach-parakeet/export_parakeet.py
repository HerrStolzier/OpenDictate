#!/usr/bin/env python3
"""Dual drop-in export helper for fine-tuned Parakeet-TDT-0.6B-v3 (.nemo) checkpoints.

Target 1 — Linux / Windows / Android (OpenDictate local_engine.rs + Android):
  Produces the exact 4-file istupakov/onnx-asr layout:
    - nemo128.onnx
    - encoder-model.int8.onnx          (per-channel INT8 by default to preserve DE WER)
    - decoder_joint-model.int8.onnx    (per-channel INT8)
    - vocab.txt
  plus SHA-256 checksums and LICENSES.md attribution chain.

Target 2 — Apple iOS / macOS (FluidAudio ParakeetTranscriber.swift):
  Invokes FluidInference/mobius models/stt/parakeet-tdt-v3-0.6b/coreml/convert-parakeet.py
  on macOS to produce the drop-in Core ML bundle for FluidAudio .v3.

Never overwrites an existing non-empty --out directory.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import subprocess
import sys
from pathlib import Path

from config import DACH_AUDIO_SOURCES, ParakeetFineTuneConfig

REQUIRED_ONNX_FILES: tuple[str, ...] = (
    "nemo128.onnx",
    "encoder-model.int8.onnx",
    "decoder_joint-model.int8.onnx",
    "vocab.txt",
)


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(1 << 20), b""):
            digest.update(chunk)
    return digest.hexdigest()


def render_licenses_md(base_model: str, base_license: str) -> str:
    lines = [
        "# OpenDictate Parakeet-DACH — Model & Corpus Attribution",
        "",
        f"- **Base model:** `{base_model}` ({base_license}, NVIDIA Corporation).",
        "- **Audio license firewall:** Every fine-tuning corpus passed `training/dach-parakeet/config.py:is_audio_corpus_allowed` (blocking `CC-BY-NC`, `CC-BY-SA`, `CC-BY-ND`, `META-SHARE NonCommercial`, `STT4SG-350`, `SDS-200`, `Emilia`, `GigaSpeech`, and `TED-LIUM`).",
        "",
        "| Corpus | Language | License | Attribution |",
        "| --- | --- | --- | --- |",
    ]
    for spec in DACH_AUDIO_SOURCES:
        lines.append(f"| `{spec.corpus_id}` | {spec.language} | {spec.license} | {spec.attribution} |")
    return "\n".join(lines) + "\n"


def build_onnx_quant_plan(onnx_dir: Path, per_channel: bool = True) -> dict:
    """Return the exact quantization specification for OpenDictate's 4-file ONNX bundle."""
    return {
        "layout": "istupakov/onnx-asr",
        "quantization": "int8_per_channel" if per_channel else "int8_per_tensor",
        "per_channel": per_channel,
        "required_files": list(REQUIRED_ONNX_FILES),
        "out_dir": str(onnx_dir),
    }


def build_coreml_command(nemo_path: Path, mobius_dir: Path, out_dir: Path) -> list[str]:
    """Return the FluidInference/mobius Core ML conversion command for macOS."""
    converter = mobius_dir / "models/stt/parakeet-tdt-v3-0.6b/coreml/convert-parakeet.py"
    return [
        sys.executable,
        str(converter),
        "--checkpoint",
        str(nemo_path),
        "--output-dir",
        str(out_dir / "coreml"),
    ]


def quantize_onnx_bundle(fp32_dir: Path, out_dir: Path, per_channel: bool = True) -> dict:
    """Quantize exported fp32 encoder/decoder_joint ONNX files with per-channel INT8."""
    from onnxruntime.quantization import QuantType, quantize_dynamic

    out_dir.mkdir(parents=True, exist_ok=True)
    encoder_src = fp32_dir / "encoder-model.onnx"
    decoder_src = fp32_dir / "decoder_joint-model.onnx"
    preproc_src = fp32_dir / "nemo128.onnx"
    vocab_src = fp32_dir / "vocab.txt"

    for needed in (encoder_src, decoder_src, preproc_src, vocab_src):
        if not needed.is_file():
            raise FileNotFoundError(f"missing expected fp32 ONNX artifact: {needed}")

    quantize_dynamic(
        str(encoder_src),
        str(out_dir / "encoder-model.int8.onnx"),
        weight_type=QuantType.QInt8,
        per_channel=per_channel,
        op_types_to_quantize=["MatMul", "Gemm"],
        use_external_data_format=False,
    )
    quantize_dynamic(
        str(decoder_src),
        str(out_dir / "decoder_joint-model.int8.onnx"),
        weight_type=QuantType.QInt8,
        per_channel=per_channel,
        op_types_to_quantize=["MatMul", "Gemm"],
        use_external_data_format=False,
    )
    (out_dir / "nemo128.onnx").write_bytes(preproc_src.read_bytes())
    (out_dir / "vocab.txt").write_bytes(vocab_src.read_bytes())

    checksums = {}
    for name in REQUIRED_ONNX_FILES:
        file_path = out_dir / name
        checksums[name] = {
            "bytes": file_path.stat().st_size,
            "sha256": sha256_file(file_path),
        }
    return checksums


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--nemo", type=Path, required=True, help="fine-tuned .nemo checkpoint path")
    parser.add_argument("--out", type=Path, required=True, help="new output directory (never overwrites)")
    parser.add_argument("--fp32-onnx-dir", type=Path, help="existing fp32 ONNX export directory to quantize")
    parser.add_argument("--mobius-dir", type=Path, help="local clone of FluidInference/mobius for macOS Core ML export")
    parser.add_argument("--per-tensor", action="store_true", help="disable per-channel INT8 quantization (not recommended for DE)")
    parser.add_argument("--dry-run", action="store_true", help="print export plan without touching files or running converters")
    args = parser.parse_args()

    cfg = ParakeetFineTuneConfig()
    cfg.validate()
    per_channel = not args.per_tensor

    plan = {
        "nemo": str(args.nemo),
        "onnx": build_onnx_quant_plan(args.out / "onnx", per_channel=per_channel),
        "coreml_cmd": build_coreml_command(args.nemo, args.mobius_dir, args.out) if args.mobius_dir else None,
    }
    if args.dry_run:
        print(json.dumps(plan, indent=2))
        return 0

    if args.out.exists() and any(args.out.iterdir()):
        print(f"error: output directory already exists and is non-empty: {args.out}", file=sys.stderr)
        return 2
    args.out.mkdir(parents=True, exist_ok=True)
    (args.out / "LICENSES.md").write_text(render_licenses_md(cfg.base_model, cfg.base_license), encoding="utf-8")

    manifest: dict = {"base_model": cfg.base_model, "base_license": cfg.base_license}
    if args.fp32_onnx_dir is not None:
        manifest["onnx"] = {
            "quantization": "int8_per_channel" if per_channel else "int8_per_tensor",
            "files": quantize_onnx_bundle(args.fp32_onnx_dir, args.out / "onnx", per_channel=per_channel),
        }
    if args.mobius_dir is not None:
        cmd = build_coreml_command(args.nemo, args.mobius_dir, args.out)
        subprocess.run(cmd, check=True)
        manifest["coreml_dir"] = str(args.out / "coreml")

    with (args.out / "export_manifest.json").open("x", encoding="utf-8") as handle:
        json.dump(manifest, handle, indent=2)
        handle.write("\n")
    print(json.dumps(manifest, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
