#!/usr/bin/env python3
"""Export a trained OpenDictate-DE-38M PyTorch checkpoint to iOS Core ML (fp16) and Android ONNX (int8).

Design constraints (verified against Hex 1.0.6 iOS/Android behavior):
- iOS Core ML uses fp16 weights (not int8!) to keep cold-load keyboard extension RAM rise ~21 MB
  instead of ~129 MB, packaged as a SHA-256-pinned zip for App-Group download.
- Android uses dynamic int8-quantized ONNX (~38 MB) for fast ARM64 / Pixel Tensor execution.
- Outputs are written to a new directory only (never overwrites existing artifacts).
"""

from __future__ import annotations

import argparse
import hashlib
import json
import shutil
import sys
import zipfile
from pathlib import Path

import torch

from config import ModelConfig
from model import OpenDictateTypingLM


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def load_export_model(checkpoint_path: Path, seq_len: int) -> tuple[OpenDictateTypingLM, ModelConfig]:
    ckpt = torch.load(checkpoint_path, map_location="cpu", weights_only=True)
    raw_cfg = dict(ckpt["model_config"])
    raw_cfg.pop("parameter_count", None)
    raw_cfg["max_seq_len"] = seq_len
    cfg = ModelConfig(**raw_cfg)
    model = OpenDictateTypingLM(cfg, export_mode=True)
    model.load_state_dict(ckpt["model_state_dict"])
    model.eval()
    return model, cfg


ONNX_DYNAMIC_AXES: dict[str, dict[int, str]] = {
    "input_ids": {0: "batch"},
    "logits": {0: "batch"},
}


def export_onnx_int8(
    model: OpenDictateTypingLM,
    cfg: ModelConfig,
    tokenizer_path: Path,
    licenses_path: Path,
    out_dir: Path,
) -> dict:
    from onnxruntime.quantization import QuantType, quantize_dynamic

    fp32_path = out_dir / "opendictate_typing_lm_fp32.onnx"
    int8_path = out_dir / "opendictate_typing_lm_int8.onnx"
    tok_dest = out_dir / "tokenizer.json"
    lic_dest = out_dir / "LICENSES.md"
    dummy = torch.zeros((1, cfg.max_seq_len), dtype=torch.long)

    torch.onnx.export(
        model,
        (dummy,),
        str(fp32_path),
        input_names=["input_ids"],
        output_names=["logits"],
        dynamic_axes=ONNX_DYNAMIC_AXES,
        opset_version=17,
        do_constant_folding=True,
    )
    quantize_dynamic(str(fp32_path), str(int8_path), weight_type=QuantType.QInt8)
    fp32_path.unlink()
    shutil.copy2(tokenizer_path, tok_dest)
    shutil.copy2(licenses_path, lic_dest)
    return {
        "file": int8_path.name,
        "bytes": int8_path.stat().st_size,
        "sha256": sha256_file(int8_path),
        "tokenizer_file": tok_dest.name,
        "tokenizer_bytes": tok_dest.stat().st_size,
        "tokenizer_sha256": sha256_file(tok_dest),
        "quantization": "int8_dynamic",
        "seq_len": cfg.max_seq_len,
    }


def export_coreml_fp16(
    model: OpenDictateTypingLM,
    cfg: ModelConfig,
    tokenizer_path: Path,
    licenses_path: Path,
    out_dir: Path,
) -> dict:
    import coremltools as ct

    dummy = torch.zeros((1, cfg.max_seq_len), dtype=torch.int32)

    class Int32Wrapper(torch.nn.Module):
        def __init__(self, inner: OpenDictateTypingLM) -> None:
            super().__init__()
            self.inner = inner

        def forward(self, input_ids: torch.Tensor) -> torch.Tensor:
            return self.inner(input_ids.long())

    traced = torch.jit.trace(Int32Wrapper(model), dummy)
    mlmodel = ct.convert(
        traced,
        convert_to="mlprogram",
        inputs=[ct.TensorType(name="input_ids", shape=(1, cfg.max_seq_len), dtype=int)],
        outputs=[ct.TensorType(name="logits")],
        compute_precision=ct.precision.FLOAT16,
        minimum_deployment_target=ct.target.iOS18,
    )
    stage = out_dir / "ios_stage"
    stage.mkdir(parents=True)
    pkg_path = stage / "OpenDictateTypingLM.mlpackage"
    mlmodel.save(str(pkg_path))
    shutil.copy2(tokenizer_path, stage / "tokenizer.json")
    shutil.copy2(licenses_path, stage / "LICENSES.md")

    metadata = {
        "format": "coreml-mlprogram",
        "packing": "fp16",
        "seq_len": cfg.max_seq_len,
        "vocab_size": cfg.vocab_size,
        "model_config": cfg.to_dict(),
    }
    (stage / "metadata.json").write_text(json.dumps(metadata, indent=2) + "\n", encoding="utf-8")

    zip_path = out_dir / "OpenDictateTypingLM-DE-38M-v1-fp16.zip"
    with zipfile.ZipFile(zip_path, "w", compression=zipfile.ZIP_DEFLATED) as zf:
        for file_path in sorted(stage.rglob("*")):
            if file_path.is_file():
                zf.write(file_path, arcname=file_path.relative_to(stage).as_posix())
    shutil.rmtree(stage)

    digest = sha256_file(zip_path)
    (out_dir / f"{zip_path.name}.sha256").write_text(f"{digest}  {zip_path.name}\n", encoding="utf-8")
    return {
        "file": zip_path.name,
        "bytes": zip_path.stat().st_size,
        "sha256": digest,
        "packing": "fp16",
        "seq_len": cfg.max_seq_len,
    }


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--checkpoint", type=Path, required=True, help="trained PyTorch checkpoint (.pt)")
    parser.add_argument("--tokenizer", type=Path, required=True, help="BPE tokenizer.json")
    parser.add_argument("--licenses", type=Path, required=True, help="LICENSES.md from data preparation")
    parser.add_argument("--out-dir", type=Path, required=True, help="new output directory for exported artifacts")
    parser.add_argument("--seq-len", type=int, default=32, help="static context length for mobile export (default 32)")
    parser.add_argument("--skip-coreml", action="store_true", help="skip iOS Core ML export (e.g. on Linux)")
    parser.add_argument("--skip-onnx", action="store_true", help="skip Android ONNX export")
    args = parser.parse_args()

    if args.out_dir.exists():
        print(f"error: output directory {args.out_dir} already exists", file=sys.stderr)
        return 2
    args.out_dir.mkdir(parents=True)

    model, cfg = load_export_model(args.checkpoint, args.seq_len)
    summary: dict = {"model_config": cfg.to_dict()}

    if not args.skip_onnx:
        summary["android_onnx"] = export_onnx_int8(model, cfg, args.tokenizer, args.licenses, args.out_dir)
    if not args.skip_coreml:
        summary["ios_coreml"] = export_coreml_fp16(model, cfg, args.tokenizer, args.licenses, args.out_dir)

    with (args.out_dir / "export-manifest.json").open("x", encoding="utf-8") as handle:
        json.dump(summary, handle, indent=2, ensure_ascii=False)
        handle.write("\n")
    print(json.dumps(summary, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
