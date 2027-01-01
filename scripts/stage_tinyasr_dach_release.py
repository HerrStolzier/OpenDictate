#!/usr/bin/env python3
"""Stage verified, ready-to-publish GitHub Release & Hugging Face bundles for OpenDictate-TinyASR-DACH (ZERO upload).

Creates a brand-new local directory containing:
- `huggingface/` (complete Hugging Face model repository with YAML model card `README.md`, `LICENSE`, `NOTICE`,
  curated `.tzf.gz` models, `silero_vad.onnx`, `SHA256SUMS.txt`, and `benchmarks/`)
- `github-release/` (flat release assets + `SHA256SUMS.txt` + `RELEASE_NOTES.md` + `manifest-tinyasr-dach-v1.json`
  with dual GitHub Releases + Hugging Face download URLs)

Never overwrites an existing `--out-dir` and never uploads anything over the network.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import shutil
import sys
from pathlib import Path

APACHE_2_HEADER = """Apache License
Version 2.0, January 2004
http://www.apache.org/licenses/

Licensed under the Apache License, Version 2.0 (the "License");
you may not use these model weights or files except in compliance with the License.
You may obtain a copy of the License at

    http://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing, software and model weights
distributed under the License are distributed on an "AS IS" BASIS,
WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
See the License for the specific language governing permissions and
limitations under the License.
"""

NOTICE_TEXT = """OpenDictate-TinyASR-DACH
Copyright 2026 OpenDictate Contributors

This product includes software and/or pretrained weights adapted from:
1. TelegramMessenger/TinyASR (https://github.com/TelegramMessenger/TinyASR)
   and dkaraush/tinyasr (https://github.com/dkaraush/tinyasr)
   Licensed under the Apache License, Version 2.0.
2. Silero VAD (`silero_vad.onnx`, https://github.com/snakers4/silero-vad)
   Copyright Silero Team — Licensed under the MIT License.

DACH & English speech fine-tuning corpora (100% commercial-safe, zero NC / zero copyleft):
- Mozilla Common Voice DE & EN (CC0-1.0)
- VoxPopuli DE & EN (CC0-1.0)
- FHNW / i4ds Swiss Parliaments Corpus (MIT License, Fachhochschule Nordwestschweiz)
- TUDA-De German Distant Speech Corpus (CC-BY-4.0, University of Hamburg)
- Multilingual LibriSpeech (MLS) DE & EN (CC-BY-4.0, Meta Platforms; German casing/punctuation restored)
- Google FLEURS DE & EN (CC-BY-4.0, Google LLC)
- LibriSpeech EN (CC-BY-4.0, Vassil Panayotov / OpenSLR)
- YODAS2 German conversational subset (`espnet/yodas2`, CC-BY-4.0; curated via 2-of-3 teacher consensus)
- Saar-Voice German regional speech (`UdS-LSV/Saar-Voice`, CC-BY-4.0, Saarland University)
- MUSAN ambient noise (`CC-BY-4.0`, OpenSLR SLR17) & RIRS_NOISES room impulse responses (`Apache-2.0`, OpenSLR SLR28)
- Multi-teacher casing/consensus verification powered by `CohereLabs/cohere-transcribe-2.0` (Apache-2.0),
  `Qwen/Qwen3-ASR-1.7B` (Apache-2.0), and `OpenDictate Parakeet-DACH v2.1` (adapted from NVIDIA Parakeet-TDT-0.6B-v3, CC-BY-4.0)
"""


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as fh:
        for chunk in iter(lambda: fh.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def write_exclusive_text(path: Path, content: str) -> None:
    with path.open("x", encoding="utf-8") as fh:
        fh.write(content)


def build_hf_readme(hf_repo_id: str, gh_repo: str, gh_tag: str, assets: list[dict]) -> str:
    rows = "\n".join(
        f"| `{a['target_name']}` | {a['size_mb']:.1f} MB | {a['variant']} | `{a['sha256'][:16]}…` |"
        for a in assets
    )
    return f"""---
license: apache-2.0
language:
  - de
  - gsw
  - fr
  - en
tags:
  - automatic-speech-recognition
  - tinyasr
  - zapformer
  - zipformer
  - on-device
  - streaming-asr
  - german
  - swiss-german
  - dach
  - int4
pipeline_tag: automatic-speech-recognition
---

# OpenDictate-TinyASR-DACH (`31–35 MB` On-Device Streaming ASR, `Apache-2.0`)

Ultra-compact (`31–35 MB` download, `~47–57 MB` runtime RAM) offline streaming speech recognition models
tailored for the **DACH region (Germany, Austria, Switzerland)** — compatible out-of-the-box with the
dependency-free [`tinyasr`](https://github.com/dkaraush/tinyasr) C/Rust/WebAssembly runtime (`CPU`, `ARM64 NEON/i8mm`, `AVX2`, `WASM`).

 Also mirrored on GitHub Releases: `https://github.com/{gh_repo}/releases/tag/{gh_tag}`

## Included Models

| File | Size | Description | SHA-256 (prefix) |
| --- | ---: | --- | --- |
{rows}

## Verified Benchmarks (30-Clip DACH Suite + Live Pixel 11 Pro XL E2E)

| Model | Size | All-DE WER | Hochdeutsch | Raum-Mikrofon | Quiet (-21 dB) | Schweizerdeutsch | `<unk>` |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| Upstream `tinyasr` `fr-de` baseline | 31 MB | 19.75% | **8.27%** | 10.53% | 9.44% | 64.89% | 0 |
| **`opendictate-tinyasr-dach-v1.tzf.gz`** *(Allrounder)* | **31 MB** | **13.99%** | 8.63% | **8.77%** | **9.18%** | 36.17% | **0** |
| **`opendictate-tinyasr-dach-v1-schweiz.tzf.gz`** *(Swiss-Max)* | **31 MB** | **13.79%** | 10.07% | **8.77%** | 11.48% | **27.66%** | **0** |
| **`opendictate-tinyasr-dach-en-v1.tzf.gz`** *(Bilingual DE+EN)* | **35 MB** | 16.05% | 11.51% | 14.04% | — | 31.91% | **0** |

**On-Device Performance (Google Pixel 11 Pro XL CPU, ARM64 `i8mm`):**
- Cold load (incl. `.tzf.gz` decompression): **`581 ms`**
- Native RAM delta: **`47.3 MB`**
- Speed: **`23.3×` faster than real-time** (`233.8 s` speech transcribed in `10.05 s`)
- Supports live streaming partial previews + custom BPE vocabulary boosting (`tinyasr_session_set_context`).

## Quickstart (`tinyasr` CLI / C / Rust)

```bash
tinyasr transcribe \\
  --model opendictate-tinyasr-dach-v1.tzf.gz \\
  --vad silero_vad.onnx \\
  --lang de \\
  sample.wav
```

## License & Attribution

Released under **Apache-2.0** (with `silero_vad.onnx` under **MIT**). See `LICENSE` and `NOTICE` for full upstream
and dataset attributions (`CC0-1.0`, `CC-BY-4.0`, `MIT` — zero Non-Commercial or copyleft data).
"""


def build_gh_release_notes(hf_repo_id: str, gh_tag: str, assets: list[dict]) -> str:
    bullets = "\n".join(
        f"- **`{a['target_name']}`** ({a['size_mb']:.1f} MB) — {a['variant']} (`SHA-256: {a['sha256']}`)"
        for a in assets
    )
    return f"""# OpenDictate TinyASR-DACH `{gh_tag}` (`31–35 MB`, `Apache-2.0`)

Sofort startendes, winziges Offline-Sprachmodell (`31 MB`, `~47 MB` RAM, `23×` Echtzeit auf Smartphone-CPU) für **Deutschland, Österreich und die Schweiz** — mit flüssiger Wort-für-Wort-Vorschau beim Sprechen und `Apache-2.0`-Lizenz.

Parallel verfügbar auf Hugging Face: `https://huggingface.co/{hf_repo_id}`

## Enthaltene Dateien

{bullets}

## Eckdaten

- **29 % weniger Gesamtfehler** im DACH-Benchmark gegenüber dem Standard-`fr-de`-Modell (`13,99 %` vs. `19,75 %`), **Schweizerdeutsch fast halbiert** (`36,17 %` im Allrounder bzw. **`27,66 %`** im Schweiz-Spezialisten statt `64,89 %`), **Raum-Mikrofon `8,77 %`**.
- **100 % lokal & lizenzsauber (`Apache-2.0` / `MIT`):** Ausschließlich auf kommerziell freien Sprachkorpora (`CC0`, `CC-BY-4.0`, `MIT`) auf 4× NVIDIA DGX Spark feingetunt.
"""


def stage_tinyasr_release(
    pro_dir: Path,
    bilingual_dir: Path,
    vad_path: Path,
    out_dir: Path,
    hf_repo_id: str = "OpenDictate/tinyasr-dach-v1",
    gh_repo: str = "HerrStolzier/OpenDictate",
    gh_tag: str = "tinyasr-dach-v1.0.0",
    version_slug: str = "v1",
) -> dict:
    if out_dir.exists():
        raise FileExistsError(f"Refusing to overwrite existing staging directory: {out_dir}")

    hf_dir = out_dir / "huggingface"
    hf_bench_dir = hf_dir / "benchmarks"
    gh_dir = out_dir / "github-release"
    hf_bench_dir.mkdir(parents=True)
    gh_dir.mkdir(parents=True)

    asset_specs = [
        (
            pro_dir / "opendictate-tinyasr-dach-allrounder-31mb.tzf.gz",
            f"opendictate-tinyasr-dach-{version_slug}.tzf.gz",
            "DACH Allrounder (Subsystem-Split WiSE-FT Model Soup, TZF5 INT4, recommended default)",
        ),
        (
            pro_dir / "opendictate-tinyasr-dach-schweiz-max-31mb.tzf.gz",
            f"opendictate-tinyasr-dach-{version_slug}-schweiz.tzf.gz",
            "Swiss-German Specialist (TZF5 INT4)",
        ),
        (
            bilingual_dir / "opendictate-dach-v1-ptq.tzf.gz",
            f"opendictate-tinyasr-dach-en-{version_slug}.tzf.gz",
            "Bilingual German + English Zapformer v10 (TZF7 INT4)",
        ),
        (
            vad_path,
            "silero_vad.onnx",
            "Silero VAD v5 ONNX companion model (MIT License)",
        ),
    ]

    assets_meta: list[dict] = []
    sums_lines: list[str] = []
    for src, target_name, variant in asset_specs:
        if not src.is_file():
            raise FileNotFoundError(f"Missing required release asset: {src}")
        hf_dst = hf_dir / target_name
        gh_dst = gh_dir / target_name
        shutil.copy2(src, hf_dst)
        shutil.copy2(src, gh_dst)
        digest = sha256_file(hf_dst)
        size_bytes = hf_dst.stat().st_size
        sums_lines.append(f"{digest}  {target_name}")
        assets_meta.append(
            {
                "target_name": target_name,
                "variant": variant,
                "bytes": size_bytes,
                "size_mb": round(size_bytes / (1024 * 1024), 2),
                "sha256": digest,
                "github_release_url": f"https://github.com/{gh_repo}/releases/download/{gh_tag}/{target_name}",
                "huggingface_url": f"https://huggingface.co/{hf_repo_id}/resolve/main/{target_name}",
            }
        )

    sums_text = "\n".join(sums_lines) + "\n"
    write_exclusive_text(hf_dir / "SHA256SUMS.txt", sums_text)
    write_exclusive_text(gh_dir / "SHA256SUMS.txt", sums_text)
    write_exclusive_text(hf_dir / "LICENSE", APACHE_2_HEADER)
    write_exclusive_text(hf_dir / "NOTICE", NOTICE_TEXT)
    write_exclusive_text(gh_dir / "NOTICE.txt", NOTICE_TEXT)

    for rpt in sorted(pro_dir.glob("*.json")):
        shutil.copy2(rpt, hf_bench_dir / rpt.name)

    write_exclusive_text(
        hf_dir / "README.md",
        build_hf_readme(hf_repo_id=hf_repo_id, gh_repo=gh_repo, gh_tag=gh_tag, assets=assets_meta),
    )
    write_exclusive_text(
        gh_dir / "RELEASE_NOTES.md",
        build_gh_release_notes(hf_repo_id=hf_repo_id, gh_tag=gh_tag, assets=assets_meta),
    )

    manifest_filename = f"manifest-tinyasr-dach-{version_slug}.json"
    manifest = {
        "schema_version": 1,
        "id": f"opendictate-tinyasr-dach-{version_slug}",
        "license": "Apache-2.0",
        "github_release_tag": gh_tag,
        "huggingface_repo_id": hf_repo_id,
        "default_model": f"opendictate-tinyasr-dach-{version_slug}.tzf.gz",
        "vad_model": "silero_vad.onnx",
        "assets": {a["target_name"]: a for a in assets_meta},
    }
    write_exclusive_text(gh_dir / manifest_filename, json.dumps(manifest, indent=2) + "\n")
    write_exclusive_text(hf_dir / manifest_filename, json.dumps(manifest, indent=2) + "\n")
    return manifest


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument(
        "--pro-dir",
        type=Path,
        default=Path.home() / "opendictate-models/opendictate-tinyasr-dach-pro-v1",
    )
    parser.add_argument(
        "--bilingual-dir",
        type=Path,
        default=Path.home() / "opendictate-models/opendictate-tinyasr-dach-v1",
    )
    parser.add_argument(
        "--vad-path",
        type=Path,
        default=Path.home() / "opendictate-models/tinyasr-dach-phase0-bench/models/silero_vad.onnx",
    )
    parser.add_argument(
        "--out-dir",
        type=Path,
        default=Path.home() / "opendictate-models/release-staging-tinyasr-dach-v1",
    )
    parser.add_argument("--hf-repo-id", default="OpenDictate/tinyasr-dach-v1")
    parser.add_argument("--gh-repo", default="HerrStolzier/OpenDictate")
    parser.add_argument("--gh-tag", default="tinyasr-dach-v1.0.0")
    parser.add_argument("--version-slug", default="v1")
    args = parser.parse_args(argv)

    manifest = stage_tinyasr_release(
        pro_dir=args.pro_dir,
        bilingual_dir=args.bilingual_dir,
        vad_path=args.vad_path,
        out_dir=args.out_dir,
        hf_repo_id=args.hf_repo_id,
        gh_repo=args.gh_repo,
        gh_tag=args.gh_tag,
        version_slug=args.version_slug,
    )
    print(json.dumps(manifest, indent=2))
    return 0


if __name__ == "__main__":
    sys.exit(main())
