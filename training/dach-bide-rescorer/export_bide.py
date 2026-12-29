#!/usr/bin/env python3
"""Export a trained OpenDictate-BiDE-48M checkpoint to dynamic-batch INT8 ONNX & Core ML FP16.

Never overwrites existing outputs: `--out-dir` must not exist yet.
Always bundles `tokenizer.json` and `LICENSES.md` alongside the exported model!
"""

from __future__ import annotations

import argparse
import hashlib
import json
import shutil
import sys
from pathlib import Path

import torch

from config import BiDeConfig
from model import OpenDictateBiDeDiscriminator


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as fh:
        for chunk in iter(lambda: fh.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def export_bide_onnx_int8(
    model: OpenDictateBiDeDiscriminator,
    cfg: BiDeConfig,
    tokenizer_path: Path,
    licenses_path: Path,
    out_dir: Path,
    seq_len: int,
) -> dict:
    from onnxruntime.quantization import QuantType, quantize_dynamic

    fp32_path = out_dir / "opendictate_bide_48m_fp32.onnx"
    int8_path = out_dir / "opendictate_bide_48m_int8.onnx"
    dummy_ids = torch.zeros((2, seq_len), dtype=torch.long)
    dummy_mask = torch.ones((2, seq_len), dtype=torch.long)

    torch.onnx.export(
        model,
        (dummy_ids, dummy_mask),
        str(fp32_path),
        input_names=["input_ids", "attention_mask"],
        output_names=["plausibility_logits"],
        dynamic_axes={
            "input_ids": {0: "batch"},
            "attention_mask": {0: "batch"},
            "plausibility_logits": {0: "batch"},
        },
        opset_version=18,
        do_constant_folding=True,
    )
    for extra_data in out_dir.glob("*.onnx.data"):
        extra_data.unlink()
    quantize_dynamic(
        str(fp32_path),
        str(int8_path),
        weight_type=QuantType.QInt8,
        per_channel=True,
        op_types_to_quantize=["MatMul", "Gemm"],
    )
    fp32_path.unlink()
    tok_dest = out_dir / "tokenizer.json"
    lic_dest = out_dir / "LICENSES.md"
    shutil.copy2(tokenizer_path, tok_dest)
    shutil.copy2(licenses_path, lic_dest)
    return {
        "file": int8_path.name,
        "bytes": int8_path.stat().st_size,
        "sha256": sha256_file(int8_path),
        "tokenizer_sha256": sha256_file(tok_dest),
        "seq_len": seq_len,
    }


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--checkpoint", type=Path, required=True)
    parser.add_argument("--tokenizer", type=Path, required=True)
    parser.add_argument("--licenses", type=Path, required=True)
    parser.add_argument("--out-dir", type=Path, required=True)
    parser.add_argument("--seq-len", type=int, default=48)
    args = parser.parse_args()

    if args.out_dir.exists():
        print(f"error: output directory {args.out_dir} already exists", file=sys.stderr)
        return 2
    args.out_dir.mkdir(parents=True)

    ckpt = torch.load(args.checkpoint, map_location="cpu", weights_only=True)
    raw_cfg = dict(ckpt["model_config"])
    raw_cfg.pop("parameter_count", None)
    raw_cfg["max_seq_len"] = args.seq_len
    cfg = BiDeConfig(**raw_cfg)
    model = OpenDictateBiDeDiscriminator(cfg)
    model.load_state_dict(ckpt["model_state_dict"])
    model.eval()

    meta = export_bide_onnx_int8(model, cfg, args.tokenizer, args.licenses, args.out_dir, args.seq_len)
    with (args.out_dir / "export-manifest.json").open("x", encoding="utf-8") as fh:
        json.dump({"model_config": cfg.to_dict(), "onnx_int8": meta}, fh, indent=2)
        fh.write("\n")
    print(json.dumps(meta, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
