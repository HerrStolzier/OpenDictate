#!/usr/bin/env python3
"""Export a Zipformer v9a fr-de/DACH checkpoint (.pt or .safetensors) to exact TZF5 format.

Apache-2.0 licensed. Preserves runtime_config (including first_block_all=0),
text_config (lang.0=fr, lang.1=de), and exact 2,080 SentencePiece pieces from
the donor metadata directory while quantizing weights with the TinyASR INT4-g64
scheme (all=4g64,join=8,dec=8,embed=8).
"""
from __future__ import annotations

import json
import struct
import sys
from pathlib import Path


SKIP_PREFIXES = (
    "simple_am_proj",
    "simple_lm_proj",
    "ctc_output",
    "attention_decoder",
)


def _part_kind(name: str) -> str:
    if name.startswith("encoder_embed.") or name == "lang_embed.weight":
        return "embed"
    if name.startswith("decoder."):
        return "dec"
    if name.startswith("joiner."):
        return "join"
    return "enc"


def _parse_scheme(spec: str) -> dict[str, tuple[int, int]]:
    out: dict[str, tuple[int, int]] = {}
    for item in spec.split(","):
        item = item.strip()
        if not item:
            continue
        key, val = item.split("=", 1)
        if "g" in val:
            b, g = val.split("g", 1)
            out[key] = (int(b), int(g))
        else:
            out[key] = (int(val), 0)
    return out


def _load_state(ckpt_path: Path):
    import torch

    if ckpt_path.suffix == ".safetensors":
        from safetensors.torch import load_file

        raw = load_file(str(ckpt_path))
    else:
        ckpt = torch.load(str(ckpt_path), map_location="cpu", weights_only=False)
        raw = ckpt["model"] if isinstance(ckpt, dict) and "model" in ckpt else ckpt
    out: dict[str, torch.Tensor] = {}
    for key, val in raw.items():
        clean = key.removeprefix("module.")
        if ".parametrizations." in clean:
            if not clean.endswith(".parametrizations.weight.original"):
                continue
            clean = clean.replace(".parametrizations.weight.original", ".weight")
        out[clean] = torch.as_tensor(val)
    return out


def _quantize(weight, bits: int, group: int):
    import torch

    qmax = 2 ** (bits - 1) - 1
    flat = weight.reshape(weight.shape[0], -1).float()
    rows, cols = flat.shape
    if group > 0:
        padded = torch.nn.functional.pad(flat, (0, (-cols) % group)).reshape(rows, -1, group)
        scales = (padded.abs().amax(-1, keepdim=True) / qmax).half()
        safe_scales = scales.float().clamp_min(1e-7)
        codes = (padded / safe_scales).round().clamp(-qmax, qmax).to(torch.int8).reshape(rows, -1)
        return codes, scales.reshape(rows, -1), group, 1
    scales = (flat.abs().amax(-1, keepdim=True) / qmax).clamp_min(1e-12)
    codes = (flat / scales).round().clamp(-qmax, qmax).to(torch.int8)
    return codes, scales.reshape(rows, 1), cols, 0


def export_tzf5(
    ckpt_path: Path,
    donor_dir: Path,
    out_path: Path,
    scheme: str = "all=4g64,join=8,dec=8,embed=8",
) -> None:
    if out_path.exists():
        raise FileExistsError(f"Refusing to overwrite existing export: {out_path}")
    import numpy as np
    meta = json.loads((donor_dir / "runtime_config.json").read_text(encoding="utf-8"))
    cfg = dict(meta["runtime_config"])
    text = dict(meta["text_config"])
    pieces = list(meta["tokens"])

    raw_sd = _load_state(ckpt_path)
    tensors = {}
    for raw_key, tensor in raw_sd.items():
        key = raw_key.replace(".parametrizations.weight.original", ".weight")
        if key.startswith(SKIP_PREFIXES) or key.endswith(".bypass_scale_unused"):
            continue
        if not tensor.is_floating_point():
            continue
        tensors[key] = tensor.float().contiguous()

    parsed_scheme = _parse_scheme(scheme)
    out_path.parent.mkdir(parents=True, exist_ok=True)
    with out_path.open("wb") as fh:
        fh.write(b"TZF5")
        fh.write(struct.pack("<I", len(cfg)))
        for key, val in cfg.items():
            kb = key.encode("utf-8")
            fh.write(struct.pack("<H", len(kb)) + kb + struct.pack("<i", int(val)))
        fh.write(struct.pack("<I", len(text)))
        for key, val in text.items():
            kb = key.encode("utf-8")
            vb = str(val).encode("utf-8")
            fh.write(struct.pack("<H", len(kb)) + kb + struct.pack("<H", len(vb)) + vb)
        fh.write(struct.pack("<I", len(tensors)))
        for key, tensor in tensors.items():
            kb = key.encode("utf-8")
            is_quant = tensor.dim() >= 2 and not key.endswith(".pos")
            fh.write(struct.pack("<H", len(kb)) + kb + struct.pack("<BB", int(is_quant), tensor.dim()))
            fh.write(struct.pack(f"<{tensor.dim()}I", *tensor.shape))
            if not is_quant:
                fh.write(b"\0" * (-fh.tell() % 4))
                fh.write(tensor.numpy().astype("<f4").tobytes())
                continue
            bits, group = parsed_scheme.get(
                _part_kind(key),
                parsed_scheme.get("rest", parsed_scheme.get("all", (8, 0))),
            )
            codes, scales, g_used, scale_type = _quantize(tensor, bits, group)
            fh.write(struct.pack("<BIB", bits, g_used, scale_type))
            fh.write(b"\0" * (-fh.tell() % 4))
            cb = codes.numpy().ravel()
            if bits == 4:
                unsigned = (cb.astype("int16") + 8).astype("uint8")
                if len(unsigned) % 2:
                    unsigned = np.append(unsigned, np.uint8(0))
                packed = (unsigned[0::2] | (unsigned[1::2] << 4)).astype("uint8").tobytes()
            else:
                packed = cb.astype("int8").tobytes()
            fh.write(packed)
            fh.write(b"\0" * (-fh.tell() % 4))
            sb = scales.numpy().astype("<f2" if scale_type else "<f4").tobytes()
            fh.write(sb)
        fh.write(struct.pack("<I", len(pieces)))
        for piece in pieces:
            pb = piece.encode("utf-8")
            fh.write(struct.pack("<H", len(pb)) + pb)
    print(f"Exported TZF5 {out_path}: {out_path.stat().st_size / 1e6:.2f} MB ({len(tensors)} tensors)")


def main() -> None:
    if len(sys.argv) < 4:
        raise SystemExit("Usage: export_tzf5_frde.py <ckpt> <donor_dir> <out.tzf> [scheme]")
    scheme = sys.argv[4] if len(sys.argv) > 4 else "all=4g64,join=8,dec=8,embed=8"
    export_tzf5(Path(sys.argv[1]), Path(sys.argv[2]), Path(sys.argv[3]), scheme)


if __name__ == "__main__":
    main()
