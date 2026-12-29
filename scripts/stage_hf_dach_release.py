#!/usr/bin/env python3
"""Stage a verified, ready-to-upload Hugging Face DACH model bundle + manifest (ZERO network upload).

Prepares a brand-new local staging directory containing:
- `parakeet-dach-v2.1-int8/` (ONNX INT8 speech bundle + `LICENSES.md`)
- `dach-typing-lm-v2-int8/` (`opendictate_typing_lm_int8.onnx` + extracted `tokenizer.json` + `vocab.tsv` + `LICENSES.md`)
- `README.md` (Hugging Face model card with full CC-BY-4.0 / CC0 / ODC-By / Apache-2.0 / MIT attributions)
- `manifest-staged.json` (drop-in SHA-256-pinned section for `fixtures/local-models/manifest.json`)

Refuses to overwrite an existing `--out-dir` and never uploads without Basti's separate Go.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import shutil
import sys
import zipfile
from pathlib import Path


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as fh:
        for chunk in iter(lambda: fh.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def stage_release(
    parakeet_dir: Path,
    de38m_export_dir: Path,
    out_dir: Path,
    hf_repo_id: str,
) -> dict:
    if out_dir.exists():
        raise FileExistsError(f"Refusing to overwrite existing staging directory: {out_dir}")

    speech_out = out_dir / "parakeet-dach-v2.1-int8"
    lm_out = out_dir / "dach-typing-lm-v2-int8"
    speech_out.mkdir(parents=True)
    lm_out.mkdir(parents=True)

    # 1. Stage Parakeet-DACH v2.1-clean ONNX INT8 files.
    speech_files = ("nemo128.onnx", "encoder-model.int8.onnx", "decoder_joint-model.int8.onnx", "vocab.txt", "config.json")
    speech_manifest_files: dict[str, dict] = {}
    for name in speech_files:
        src = parakeet_dir / "pixel-onnx-int8" / name
        if not src.is_file():
            raise FileNotFoundError(f"Missing Parakeet ONNX file: {src}")
        dst = speech_out / name
        shutil.copy2(src, dst)
        speech_manifest_files[name] = {"bytes": dst.stat().st_size, "sha256": sha256_file(dst)}

    lic_speech = parakeet_dir / "LICENSES.md"
    if lic_speech.is_file():
        shutil.copy2(lic_speech, speech_out / "LICENSES.md")

    # 2. Stage OpenDictate-DE-38M v2 ONNX INT8 + mandatory `tokenizer.json`!
    onnx_src = de38m_export_dir / "opendictate_typing_lm_int8.onnx"
    vocab_src = de38m_export_dir / "vocab.tsv"
    ios_zip_src = de38m_export_dir / "OpenDictateTypingLM-DE-38M-v1-fp16.zip"
    if not onnx_src.is_file() or not ios_zip_src.is_file():
        raise FileNotFoundError(f"Missing DE-38M export files in {de38m_export_dir}")

    shutil.copy2(onnx_src, lm_out / onnx_src.name)
    if vocab_src.is_file():
        shutil.copy2(vocab_src, lm_out / vocab_src.name)

    with zipfile.ZipFile(ios_zip_src, "r") as zf:
        (lm_out / "tokenizer.json").write_bytes(zf.read("tokenizer.json"))
        (lm_out / "LICENSES.md").write_bytes(zf.read("LICENSES.md"))

    lm_manifest_files: dict[str, dict] = {}
    for name in ("opendictate_typing_lm_int8.onnx", "tokenizer.json", "vocab.tsv"):
        p = lm_out / name
        if p.is_file():
            lm_manifest_files[name] = {"bytes": p.stat().st_size, "sha256": sha256_file(p)}

    # 3. Write Hugging Face model card README.md with complete commercial-safe attributions.
    card = f"""---
license: cc-by-4.0
language:
  - de
  - en
tags:
  - speech-recognition
  - parakeet-tdt
  - onnx
  - german
  - dach
---

# OpenDictate DACH Local Models (`{hf_repo_id}`)

100% local on-device German/DACH speech recognition (`Parakeet-DACH-v2.1-clean`, CC-BY-4.0) and
sentence-context typing/grammar model (`OpenDictate-DE-38M-v2`, MIT).

## Attribution & Licenses

- **Speech (`parakeet-dach-v2.1-int8/` — CC-BY-4.0):** Derived from `nvidia/parakeet-tdt-0.6b-v3`
  (NVIDIA Corporation, CC-BY-4.0) fine-tuned exclusively on verified commercial-safe DACH & English
  speech corpora (`Mozilla Common Voice 22 DE` CC0-1.0, `VoxPopuli DE/EN` CC0-1.0,
  `TUDA-De` University of Hamburg CC-BY-4.0, `Swiss Parliaments Corpus` FHNW/i4ds MIT,
  `Google FLEURS DE/EN` CC-BY-4.0). Zero third-party fine-tunes or non-commercial corpora.
- **Typing & Context LM (`dach-typing-lm-v2-int8/` — MIT):** Trained from scratch on
  `HuggingFaceFW/fineweb-2 (deu_Latn)` (ODC-By-1.0), `HPLT/HPLT2.0_cleaned (deu_Latn)` (CC0-1.0),
  `HuggingFaceFW/fineweb-edu` (ODC-By-1.0), `OpenAssistant/oasst2` (Apache-2.0), and
  `CohereForAI/aya_dataset` (Apache-2.0).
"""
    (out_dir / "README.md").write_text(card, encoding="utf-8")

    staged_manifest = {
        "hf_repo_id": hf_repo_id,
        "speech": {
            "id": "opendictate-parakeet-dach-v2.1-int8",
            "name": "OpenDictate Parakeet-DACH v2.1 (ONNX INT8)",
            "license": "CC-BY-4.0",
            "base_url": f"https://huggingface.co/{hf_repo_id}/resolve/main/parakeet-dach-v2.1-int8",
            "files": speech_manifest_files,
        },
        "typing_lm": {
            "id": "opendictate-de-38m-v2-int8",
            "name": "OpenDictate-DE-38M v2 (ONNX INT8 + 32k BPE)",
            "license": "MIT",
            "base_url": f"https://huggingface.co/{hf_repo_id}/resolve/main/dach-typing-lm-v2-int8",
            "files": lm_manifest_files,
        },
    }
    with (out_dir / "manifest-staged.json").open("x", encoding="utf-8") as fh:
        json.dump(staged_manifest, fh, indent=2)
        fh.write("\n")
    return staged_manifest


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument(
        "--parakeet-dir",
        type=Path,
        default=Path.home() / "opendictate-models/parakeet-dach-v2.1-clean",
    )
    parser.add_argument(
        "--de38m-export-dir",
        type=Path,
        default=Path.home() / "opendictate-models/de-38m-v2/export",
    )
    parser.add_argument(
        "--out-dir",
        type=Path,
        default=Path.home() / "opendictate-models/hf-staging-dach-v3",
    )
    parser.add_argument("--hf-repo-id", default="OpenDictate/dach-local-models-v3")
    args = parser.parse_args(argv)

    staged = stage_release(args.parakeet_dir, args.de38m_export_dir, args.out_dir, args.hf_repo_id)
    print(json.dumps(staged, indent=2))
    return 0


if __name__ == "__main__":
    sys.exit(main())
