#!/usr/bin/env python3
"""Stage verified, ready-to-publish GitHub Release & Hugging Face bundles for OpenDictate-TinyASR-DACH (ZERO upload).

Creates a brand-new local directory containing:
- `huggingface/` (complete Hugging Face model repository with best-practice YAML model card `README.md`,
  `benchmark-dach-v2.svg`, `LICENSE`, `NOTICE`, curated `.tzf.gz` models, `silero_vad.onnx`,
  `SHA256SUMS.txt`, and `benchmarks/`)
- `github-release/` (flat release assets + `SHA256SUMS.txt` + `RELEASE_NOTES.md` + `manifest-tinyasr-dach-<ver>.json`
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
Copyright 2026-2027 OpenDictate Contributors

This product includes software and/or pretrained weights adapted from:
1. TelegramMessenger/TinyASR (https://github.com/TelegramMessenger/TinyASR, https://huggingface.co/TelegramMessenger/TinyASR)
   and dkaraush/tinyasr (https://github.com/dkaraush/tinyasr)
   Licensed under the Apache License, Version 2.0.
2. Silero VAD (`silero_vad.onnx`, https://github.com/snakers4/silero-vad)
   Copyright Silero Team — Licensed under the MIT License.

DACH & English speech fine-tuning corpora (100% commercial-safe, zero NC / zero copyleft):
- Mozilla Common Voice DE & EN (`mozilla-foundation/common_voice_17_0`, CC0-1.0)
- VoxPopuli DE & EN (`facebook/voxpopuli`, CC0-1.0)
- FHNW / i4ds Swiss Parliaments Corpus (MIT License, Fachhochschule Nordwestschweiz)
- TUDA-De German Distant Speech Corpus (CC-BY-4.0, University of Hamburg)
- Multilingual LibriSpeech (MLS) DE & EN (`facebook/multilingual_librispeech`, CC-BY-4.0, Meta Platforms; German casing/punctuation restored)
- Google FLEURS DE & EN (`google/fleurs`, CC-BY-4.0, Google LLC)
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


def build_benchmark_svg() -> str:
    """Clean, theme-adaptive SVG chart comparing DACH-300 WER & Swiss-German WER across 31 MB models."""
    return """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 840 340" width="840" height="340" role="img" aria-label="TinyASR-DACH v2 Benchmark Comparison">
  <rect width="840" height="340" rx="14" fill="#13171f"/>
  <rect x="1" y="1" width="838" height="338" rx="13" fill="none" stroke="#2c3442" stroke-width="1.5"/>

  <text x="28" y="38" fill="#f3f5f8" font-family="system-ui,-apple-system,Segoe UI,Roboto,sans-serif" font-size="17.5" font-weight="700">TinyASR-DACH v2 — Word Error Rate on Unseen DACH Speech (Lower is Better)</text>
  <text x="28" y="60" fill="#9aa4b2" font-family="system-ui,-apple-system,Segoe UI,Roboto,sans-serif" font-size="12">300-clip frozen DACH v2 suite (44.6 min unseen audio: DE, AT, CH, Far-Field &amp; Quiet) · 30.8 MiB INT4</text>

  <!-- Left Panel: Overall DACH-300 & Hochdeutsch -->
  <text x="28" y="96" fill="#dbe2ec" font-family="system-ui,-apple-system,Segoe UI,Roboto,sans-serif" font-size="13.5" font-weight="600">Overall DACH WER (7 Categories)</text>

  <text x="28" y="126" fill="#b7c0ce" font-family="system-ui,-apple-system,Segoe UI,Roboto,sans-serif" font-size="12">Upstream TinyASR fr-de (31 MiB)</text>
  <rect x="28" y="133" width="276" height="18" rx="5" fill="#3b4454"/>
  <text x="312" y="147" fill="#cbd3df" font-family="ui-monospace,SFMono-Regular,Menlo,monospace" font-size="12" font-weight="600">19.75%</text>

  <text x="28" y="172" fill="#b7c0ce" font-family="system-ui,-apple-system,Segoe UI,Roboto,sans-serif" font-size="12">TinyASR-DACH v1 (31 MiB)</text>
  <rect x="28" y="179" width="205" height="18" rx="5" fill="#4f6b8a"/>
  <text x="241" y="193" fill="#cbd3df" font-family="ui-monospace,SFMono-Regular,Menlo,monospace" font-size="12" font-weight="600">14.69%</text>

  <text x="28" y="218" fill="#e9f7d0" font-family="system-ui,-apple-system,Segoe UI,Roboto,sans-serif" font-size="12" font-weight="600">TinyASR-DACH v2 Allrounder (31 MiB)</text>
  <rect x="28" y="225" width="188" height="18" rx="5" fill="#7bd827"/>
  <text x="224" y="239" fill="#9fef24" font-family="ui-monospace,SFMono-Regular,Menlo,monospace" font-size="12" font-weight="700">13.49% (6.42% DE · 8.77% AT)</text>

  <text x="28" y="264" fill="#e9f7d0" font-family="system-ui,-apple-system,Segoe UI,Roboto,sans-serif" font-size="12" font-weight="600">TinyASR-DACH v2 Schweiz / Live (31 MiB)</text>
  <rect x="28" y="271" width="185" height="18" rx="5" fill="#9fef24"/>
  <text x="221" y="285" fill="#b8ff54" font-family="ui-monospace,SFMono-Regular,Menlo,monospace" font-size="12" font-weight="700">13.27% live (6.05% DE live)</text>

  <!-- Divider -->
  <line x1="452" y1="84" x2="452" y2="300" stroke="#262e3b" stroke-width="1.5"/>

  <!-- Right Panel: Swiss German Dialect -> Standard German -->
  <text x="474" y="96" fill="#dbe2ec" font-family="system-ui,-apple-system,Segoe UI,Roboto,sans-serif" font-size="13.5" font-weight="600">Swiss German Dialect → Standard German WER</text>

  <text x="474" y="126" fill="#b7c0ce" font-family="system-ui,-apple-system,Segoe UI,Roboto,sans-serif" font-size="12">Upstream TinyASR fr-de (31 MiB)</text>
  <rect x="474" y="133" width="272" height="18" rx="5" fill="#3b4454"/>
  <text x="754" y="147" fill="#cbd3df" font-family="ui-monospace,SFMono-Regular,Menlo,monospace" font-size="12" font-weight="600">64.89%</text>

  <text x="474" y="172" fill="#b7c0ce" font-family="system-ui,-apple-system,Segoe UI,Roboto,sans-serif" font-size="12">TinyASR-DACH v1 (31 MiB)</text>
  <rect x="474" y="179" width="145" height="18" rx="5" fill="#4f6b8a"/>
  <text x="627" y="193" fill="#cbd3df" font-family="ui-monospace,SFMono-Regular,Menlo,monospace" font-size="12" font-weight="600">34.57%</text>

  <text x="474" y="218" fill="#b7c0ce" font-family="system-ui,-apple-system,Segoe UI,Roboto,sans-serif" font-size="12">Parakeet-DACH v2.1 (881 MiB reference)</text>
  <rect x="474" y="225" width="130" height="18" rx="5" fill="#63748a"/>
  <text x="612" y="239" fill="#cbd3df" font-family="ui-monospace,SFMono-Regular,Menlo,monospace" font-size="12" font-weight="600">30.97%</text>

  <text x="474" y="264" fill="#e9f7d0" font-family="system-ui,-apple-system,Segoe UI,Roboto,sans-serif" font-size="12" font-weight="600">TinyASR-DACH v2 Schweiz (31 MiB · 28× smaller)</text>
  <rect x="474" y="271" width="125" height="18" rx="5" fill="#9fef24"/>
  <text x="607" y="285" fill="#b8ff54" font-family="ui-monospace,SFMono-Regular,Menlo,monospace" font-size="12" font-weight="700">29.84%</text>

  <text x="28" y="320" fill="#7f8a9a" font-family="system-ui,-apple-system,Segoe UI,Roboto,sans-serif" font-size="11.5">On-Device CPU: 48.2× real-time · 49.1 MB RAM · 603 ms cold load (Pixel 11 Pro XL) · 226 ms stop-to-text (iPhone 15) · Apache-2.0</text>
</svg>
"""


def build_hf_readme(
    hf_repo_id: str, gh_repo: str, gh_tag: str, assets: list[dict], version_slug: str = "v2"
) -> str:
    rows = "\n".join(
        f"| `{a['target_name']}` | {a['size_mb']:.1f} MiB ({a['bytes'] / 1e6:.1f} MB) | {a['variant']} | `{a['sha256'][:16]}…` |"
        for a in assets
    )
    if version_slug == "v2":
        yaml_frontmatter = f"""---
license: apache-2.0
library_name: tinyasr
pipeline_tag: automatic-speech-recognition
base_model:
  - TelegramMessenger/TinyASR
base_model_relation: finetune
language:
  - de
  - gsw
  - en
  - fr
datasets:
  - mozilla-foundation/common_voice_17_0
  - facebook/multilingual_librispeech
  - facebook/voxpopuli
  - espnet/yodas2
  - google/fleurs
  - UdS-LSV/Saar-Voice
metrics:
  - wer
tags:
  - automatic-speech-recognition
  - asr
  - tinyasr
  - zapformer
  - zipformer
  - on-device
  - streaming
  - streaming-asr
  - quantized
  - int4
  - german
  - swiss-german
  - austrian-german
  - dach
model-index:
  - name: TinyASR-DACH v2
    results:
      - task:
          type: automatic-speech-recognition
          name: Automatic Speech Recognition
        dataset:
          name: DACH-300 Frozen Evaluation Suite (DE / AT / CH / Far-Field / Quiet)
          type: dach-300-v2
        metrics:
          - type: wer
            value: 13.27
            name: Overall Live-Streaming WER (%)
          - type: wer
            value: 13.49
            name: Overall Offline QAT WER (%)
      - task:
          type: automatic-speech-recognition
          name: Automatic Speech Recognition
        dataset:
          name: Google FLEURS German (Hochdeutsch Subset)
          type: google/fleurs
          config: de_de
          split: test
        metrics:
          - type: wer
            value: 6.05
            name: Live-Streaming WER (%)
          - type: wer
            value: 6.42
            name: Offline QAT WER (%)
      - task:
          type: automatic-speech-recognition
          name: Automatic Speech Recognition
        dataset:
          name: FHNW Swiss Parliaments Corpus (Swiss-German Dialect -> Standard German)
          type: swiss-parliaments-dach300
        metrics:
          - type: wer
            value: 29.84
            name: Swiss-German Specialist WER (%)
          - type: wer
            value: 32.21
            name: DACH Allrounder WER (%)
---"""

        body = f"""# TinyASR-DACH `v2` — 31 MiB On-Device Streaming ASR for German, Austrian & Swiss German

[![License: Apache-2.0](https://img.shields.io/badge/License-Apache_2.0-2ea44f)](https://huggingface.co/{hf_repo_id}/blob/main/LICENSE)
[![Runtime: tinyasr](https://img.shields.io/badge/Runtime-tinyasr_(0_deps)-blue)](https://github.com/dkaraush/tinyasr)
[![Quantization: INT4 QAT](https://img.shields.io/badge/Weights-INT4_QAT_(30.8_MiB)-7bd827)](#model-architecture--training-recipe)
[![RAM: 49 MB](https://img.shields.io/badge/Runtime_RAM-~49_MB-informational)](#2-on-device-hardware-latency--memory)
[![Speed: 48.2x RTF](https://img.shields.io/badge/Phone_CPU-48.2x_Real--Time-brightgreen)](#2-on-device-hardware-latency--memory)

**Quick Links:** [Which Variant Should I Pick?](#which-model-should-i-download) · [Benchmarks](#verified-benchmarks) · [Quickstart (CLI / C / Rust / Python / WASM)](#quickstart) · [Architecture & Training](#model-architecture--training-recipe) · [GitHub Release Mirror](https://github.com/{gh_repo}/releases/tag/{gh_tag})

**TinyASR-DACH `v2`** is a family of ultra-compact (**`30.8–35.1 MiB`** compressed `.tzf.gz`, **`~49 MB`** runtime RAM) offline streaming speech-to-text models purpose-built for the **DACH region (Germany, Austria, Switzerland)**.
Adapted from [`TelegramMessenger/TinyASR`](https://huggingface.co/TelegramMessenger/TinyASR) on **1,036.3 hours** of 3-teacher-verified permissive DACH speech with **Frozen-Decoder INT4 Quantization-Aware Training (QAT)** and **Subsystem-Split WiSE-FT**, it runs **100% locally on CPU** (ARM64 NEON/`i8mm`, x86_64 `AVX2`, Apple Silicon, and Browser WebAssembly) via the zero-dependency [`tinyasr`](https://github.com/dkaraush/tinyasr) C/Rust engine — outputting **cased and punctuated Standard German** with real-time word-by-word streaming previews and custom BPE vocabulary boosting.

![TinyASR-DACH v2 Benchmark Chart](./benchmark-dach-v2.svg)

---

## Which Model Should I Download?

All files in this repository are ready-to-run `.tzf.gz` archives (`silero_vad.onnx` is the optional `2.1 MiB` MIT-licensed voice-activity detector used by `tinyasr` for end-of-utterance segmentation; note that Hugging Face auto-displays an `ONNX` badge because of this companion VAD file, while the ASR weights themselves use `tinyasr`'s native `.tzf.gz` INT4 format):

| File | Size | Best For | SHA-256 (prefix) |
| --- | :--- | :--- | :--- |
{rows}

- **Pick `opendictate-tinyasr-dach-v2.tzf.gz` *(Recommended Default)*** if your users speak **Standard German (Deutschland), Austrian German, or quiet/far-field desk-microphone speech**. Best all-around balance (`6.42%` Hochdeutsch, `8.77%` Austria, `6.65%` room mic, `8.46%` quiet `-21 dBFS`), while still handling Swiss German (`32.21%`) and occasional French/Romandy loanwords inherited from the `fr-de` subword backbone.
- **Pick `opendictate-tinyasr-dach-v2-schweiz.tzf.gz` *(Swiss & Live-Streaming Champion)*** if you transcribe **Swiss-German dialects (`Mundart` → Standard German text)** or prioritize lowest live-streaming WER (`29.84%` Swiss German — outperforming an `881 MiB` `Parakeet-DACH v2.1` reference at **28× smaller size** — and `6.05%` live Hochdeutsch streaming).
- **Pick `opendictate-tinyasr-dach-en-v2.tzf.gz` *(Bilingual DE + EN)*** only when speakers switch between **full German and full English sentences** in the same session (`Zapformer v10` `TZF7`, `35.1 MiB`). *Trade-off:* pure German WER is higher (`11.51%` vs. `6.42%`) because capacity is split across two full languages.

---

## Verified Benchmarks

### 1. Accuracy on 300 Unseen DACH Audio Clips (`WER %`, lower is better)

Evaluated on a strictly held-out **300-clip (`44.6 min`) DACH v2 benchmark** (`0` speaker/text overlap with training; exact German casing & `ß`/Swiss-`ss` orthography, `0 <unk>` emissions across all models):

| Model | Size | Overall (300) | Hochdeutsch | Österreich / Raum | Schweizerdeutsch |
| --- | :--- | ---: | ---: | ---: | ---: |
| Upstream `TinyASR fr-de` *(30-clip baseline)* | 30.8 MiB | 19.75% | 8.27% | — / 10.53% | 64.89% |
| `TinyASR-DACH v1` *(prior release)* | 30.8 MiB | 14.69% | 6.79% | 10.72% / 7.39% | 34.57% |
| **`opendictate-tinyasr-dach-v2.tzf.gz`** | **30.8 MiB** | **13.49%** | **6.42%** | **8.77% / 6.65%** | 32.21% |
| **`opendictate-tinyasr-dach-v2-schweiz.tzf.gz`** | **30.8 MiB** | **13.37% (13.27% live)** | **6.05% (live)** | 9.09% / 6.90% | **29.84%** |
| `opendictate-tinyasr-dach-en-v2.tzf.gz` *(DE+EN, 30-clip)* | 35.1 MiB | 16.05% | 11.51% | — / 14.04% | 31.91% |

*(Additional `dach-v2` categories on DACH-300: Quiet speech `-21 dBFS`: **`8.46%`** vs `8.67%` in v1; Conversational Denglisch & Proper Nouns: **`18.76%`** vs `21.28%` in v1; Sentence-end / trailing silence: **`18.44%`** vs `19.74%` in v1. Full JSON reports are included in [`benchmarks/`](./benchmarks/).)*

### 2. On-Device Hardware Latency & Memory

| Device | CPU Target | Cold Load | Runtime RAM | Measured Throughput / Latency |
| --- | :--- | ---: | ---: | :--- |
| **Google Pixel 11 Pro XL** | ARM64 (`NEON` / `i8mm`) | `603 ms` | **`49.1 MB`** | **`48.2×` faster than real-time** + live preview |
| **Apple iPhone 15** | Apple A16 (`arm64`) | `< 450 ms` | **`~48 MB`** *(App)* / **`21 MB`** *(Keyboard)* | **`226–495 ms`** stop-to-inserted-text in Notes |
| **Desktop Linux / macOS / Windows** | `AVX2` / Apple M-Series | `< 180 ms` | **`~52 MB`** | **`> 100×` real-time** (`< 15 ms` tail after key-up) |

---

## Quickstart

### 1. Download Weights via Hugging Face CLI

```bash
hf download {hf_repo_id} \\
  opendictate-tinyasr-dach-v2.tzf.gz \\
  silero_vad.onnx \\
  --local-dir ./models
```

### 2. Standalone `tinyasr` CLI & OpenDictate Linux CLI

```bash
# A) Standalone tinyasr CLI (https://github.com/dkaraush/tinyasr):
cargo install --git https://github.com/dkaraush/tinyasr tinyasr-cli
tinyasr transcribe \\
  --model ./models/opendictate-tinyasr-dach-v2.tzf.gz \\
  --vad ./models/silero_vad.onnx \\
  --lang de \\
  sample_16khz.wav

# B) OpenDictate Linux CLI (one-command local setup + live streaming):
opendictate model download tinyasr
opendictate settings model tinyasr
opendictate live
```

### 3. C API (`tinyasr.h`) — Live Streaming + Custom Vocabulary Boosting

`tinyasr` compiles as a single dependency-free static/shared library (`libtinyasr.a` / `.so` / `.dylib` / `.dll`) and supports **BPE context biasing** (`tinyasr_session_set_context`) for domain terms, names, and product vocabulary:

```c
#include "tinyasr.h"

TinyAsrModel *model = tinyasr_model_load_path(
    "models/opendictate-tinyasr-dach-v2.tzf.gz",
    "models/silero_vad.onnx"
);
TinyAsrSession *session = tinyasr_session_new(model, "de");

// Boost domain terms, DACH names, or technical jargon during beam/greedy decoding:
tinyasr_session_set_context(session, "Zürich, Graubünden, OpenDictate, Kubernetes");

// Feed 16 kHz mono float32 PCM chunks [-1.0, 1.0] as microphone audio arrives:
tinyasr_session_accept_waveform(session, pcm_16k_chunk, num_samples);
const char *partial_json = tinyasr_session_poll_events(session);

// Flush at end of utterance:
tinyasr_session_input_finished(session);
const char *final_json = tinyasr_session_poll_events(session);

tinyasr_session_free(session);
tinyasr_model_free(model);
```

### 4. Rust & Python Integration

```python
# Minimal Python wrapper invoking the compiled tinyasr binary on 16 kHz WAV files:
import subprocess

out = subprocess.check_output([
    "tinyasr", "transcribe",
    "--model", "models/opendictate-tinyasr-dach-v2.tzf.gz",
    "--vad", "models/silero_vad.onnx",
    "--lang", "de",
    "sample_16khz.wav",
], text=True)
print(out.strip())
```

For browser **WebAssembly (`wasm32-unknown-unknown` + SIMD128)** and **Rust crate** integration, drop `opendictate-tinyasr-dach-v2.tzf.gz` directly into [`dkaraush/tinyasr`](https://github.com/dkaraush/tinyasr)'s `Model::from_gzip_bytes(...)` loader — the `TZF5` / `TZF7` container headers are 100% upstream-compatible.

---

## Model Architecture & Training Recipe

- **Input Specification:** `16,000 Hz` mono audio (`float32` PCM in `[-1.0, 1.0]` or 16-bit PCM WAV). For 48 kHz mobile microphones, a steep low-pass anti-aliasing filter before 16 kHz decimation preserves German sibilants (`s`, `ß`, `sch`, `ch`, `z`).
- **Output Specification:** Directly emits **cased and punctuated Standard German** (including `ä/ö/ü/ß`; Swiss-German dialect speech is transcribed into Standard High German text, matching standard DACH dictation conventions), with streaming partial hypotheses and `0 <unk>` tokens.
- **Architecture & Quantization:**
  - `opendictate-tinyasr-dach-v2.tzf.gz` & `v2-schweiz.tzf.gz`: ~60M-parameter streaming **Zipformer/Zapformer RNN-T** (`TZF5` container, INT4 group-64 weights + FP16/INT8 activations).
  - `opendictate-tinyasr-dach-en-v2.tzf.gz`: Bilingual `de,en` **Zapformer v10** (`TZF7` container, INT4 group-64).
- **v2 Training Pipeline (4× NVIDIA DGX Spark):**
  1. **1,036.3-Hour 3-Teacher-Verified DACH Super-Mix:** `293.6 h` Swiss-German dialect (`FHNW SPC`, MIT), `462.1 h` German/Austrian/Far-Field (`Common Voice DE`, `VoxPopuli DE`, `TUDA-De`, `Saar-Voice`, CC0/CC-BY-4.0), `157.6 h` 2-of-3 teacher-consensus conversational German/Denglisch (`YODAS2-DE`, CC-BY-4.0), and `123.0 h` strictly word-exact casing/punctuation-restored `MLS-DE` (CC-BY-4.0), augmented with `MUSAN` noise and `SLR28` room impulse responses.
  2. **Frozen-Decoder INT4 QAT:** `3,600` distributed BF16 steps followed by `800` quantization-aware training steps with fake INT4 group-64 encoder quantization so 4-bit export suffers near-zero quantization degradation.
  3. **Subsystem-Split WiSE-FT Model Soup:** Interpolates fine-tuned DACH encoder and decoder/joiner weights at distinct mixing ratios (`enc75/dec50` for the QAT Allrounder, `enc85/dec60` for the Swiss/Streaming Champion) against the pretrained backbone to maximize dialect adaptation without catastrophic forgetting.

---

## Limitations & Intended Use

- **Intended Use:** Local, privacy-preserving voice dictation, live captioning, desktop/mobile keyboard input, and embedded/edge German speech interfaces across Germany, Austria, and Switzerland.
- **Known Limitations:**
  - Swiss-German dialects (`Mundart`) have no single standardized dialect spelling and are transcribed into **Standard German** (`Schriftdeutsch`); very strong regional Alpine dialects or overlapping multi-speaker cross-talk still exhibit ~25–32% WER.
  - Rare non-DACH proper nouns or specialized medical/legal acronyms may require passing a short hint string via `tinyasr_session_set_context(...)`.
  - Not intended or certified for safety-critical, medical-diagnostic, or emergency-dispatch transcription without human review.

---

## License & Citation

Released under **Apache-2.0** (`silero_vad.onnx` companion file under **MIT**). Trained exclusively on commercially permissive speech corpora (`CC0-1.0`, `CC-BY-4.0`, `MIT` — **zero** Non-Commercial `NC` and **zero** copyleft `SA` datasets). See [`LICENSE`](./LICENSE) and [`NOTICE`](./NOTICE) for full attributions.

```bibtex
@misc{{tinyasr_dach_v2_2027,
  title        = {{TinyASR-DACH v2: 31 MiB INT4 On-Device Streaming Speech Recognition for German, Austrian, and Swiss German}},
  author       = {{Claessens, Sebastian and OpenDictate Contributors}},
  year         = {{2027}},
  publisher    = {{Hugging Face}},
  howpublished = {{\\url{{https://huggingface.co/{hf_repo_id}}}}}
}}
```
"""
        return yaml_frontmatter + "\n\n" + body

    bench_section = """## Verified Benchmarks (30-Clip DACH Suite + Live Pixel 11 Pro XL E2E)

| Model | Size | All-DE WER | Hochdeutsch | Raum-Mikrofon | Quiet (-21 dB) | Schweizerdeutsch | `<unk>` |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| Upstream `tinyasr` `fr-de` baseline | 31 MB | 19.75% | **8.27%** | 10.53% | 9.44% | 64.89% | 0 |
| **`opendictate-tinyasr-dach-v1.tzf.gz`** *(Allrounder)* | **31 MB** | **13.99%** | 8.63% | **8.77%** | **9.18%** | 36.17% | **0** |
| **`opendictate-tinyasr-dach-v1-schweiz.tzf.gz`** *(Swiss-Max)* | **31 MB** | **13.79%** | 10.07% | **8.77%** | 11.48% | **27.66%** | **0** |
| **`opendictate-tinyasr-dach-en-v1.tzf.gz`** *(Bilingual DE+EN)* | **35 MB** | 16.05% | 11.51% | 14.04% | — | 31.91% | **0** |"""

    return f"""---
license: apache-2.0
library_name: tinyasr
pipeline_tag: automatic-speech-recognition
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
---

# OpenDictate-TinyASR-DACH `{version_slug}` (`31–35 MB` On-Device Streaming ASR, `Apache-2.0`)

Also mirrored on GitHub Releases: `https://github.com/{gh_repo}/releases/tag/{gh_tag}`

## Included Models

| File | Size | Description | SHA-256 (prefix) |
| --- | :--- | :--- | :--- |
{rows}

{bench_section}
"""


def build_gh_release_notes(
    hf_repo_id: str, gh_tag: str, assets: list[dict], version_slug: str = "v2"
) -> str:
    bullets = "\n".join(
        f"- **`{a['target_name']}`** ({a['size_mb']:.1f} MiB) — {a['variant']} (`SHA-256: {a['sha256']}`)"
        for a in assets
    )
    if version_slug == "v2":
        summary = (
            "Sofort startendes, winziges Offline-Sprachmodell (**`30,8 MiB`**, **`~49 MB` RAM**, **`48,2×` Echtzeit** auf "
            "Smartphone-CPU, **`226 ms`** Stopp-bis-Einfügen auf dem iPhone 15) für **Deutschland, Österreich und die Schweiz** "
            "— trainiert auf `1.036 Stunden` 3-Lehrer-geprüftem DACH-Sprachmix mit flüssiger Wort-für-Wort-Vorschau beim Sprechen "
            "und `Apache-2.0`-Lizenz."
        )
        highlights = (
            "- **Besser als `v1` in allen 7 DACH-Kategorien (300 ungesehene Prüfsätze):** **`13,49 %` Gesamt-WER** im QAT-Allrounder "
            "bzw. **`13,27 %` Live-Streaming-WER** im Streaming-/Schweiz-Champion (`Hochdeutsch 6,05–6,42 %`, `Österreich 8,77 %`, "
            "`Raum-Mikrofon 6,65 %`, `Leise Sprache 8,46 %`, `Schweizerdeutsch 29,84–32,21 %`, `0 <unk>`).\n"
            "- **Ein-Befehl-Installation unter Linux:** `opendictate model download tinyasr && opendictate settings model tinyasr`.\n"
            "- **100 % lokal & lizenzsauber (`Apache-2.0` / `MIT`):** Ausschließlich auf kommerziell freien Sprachkorpora "
            "(`CC0`, `CC-BY-4.0`, `MIT`) auf 4× NVIDIA DGX Spark feingetunt."
        )
    else:
        summary = (
            "Sofort startendes, winziges Offline-Sprachmodell (`31 MB`, `~47 MB` RAM, `23×` Echtzeit auf Smartphone-CPU) "
            "für **Deutschland, Österreich und die Schweiz** — mit flüssiger Wort-für-Wort-Vorschau beim Sprechen und `Apache-2.0`-Lizenz."
        )
        highlights = (
            "- **29 % weniger Gesamtfehler** im DACH-Benchmark gegenüber dem Standard-`fr-de`-Modell (`13,99 %` vs. `19,75 %`), "
            "**Schweizerdeutsch fast halbiert** (`36,17 %` im Allrounder bzw. **`27,66 %`** im Schweiz-Spezialisten statt `64,89 %`), "
            "**Raum-Mikrofon `8,77 %`**.\n"
            "- **100 % lokal & lizenzsauber (`Apache-2.0` / `MIT`):** Ausschließlich auf kommerziell freien Sprachkorpora "
            "(`CC0`, `CC-BY-4.0`, `MIT`) auf 4× NVIDIA DGX Spark feingetunt."
        )
    return f"""# OpenDictate TinyASR-DACH `{gh_tag}` (`31–35 MiB`, `Apache-2.0`)

{summary}

Hugging Face Modellkarte: `https://huggingface.co/{hf_repo_id}`

## Enthaltene Dateien

{bullets}

## Eckdaten

{highlights}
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
            "DACH Allrounder (Subsystem-Split WiSE-FT + INT4 QAT, TZF5, recommended default)",
        ),
        (
            pro_dir / "opendictate-tinyasr-dach-schweiz-max-31mb.tzf.gz",
            f"opendictate-tinyasr-dach-{version_slug}-schweiz.tzf.gz",
            "Swiss-German & Live-Streaming Champion (TZF5 INT4)",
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
    if version_slug == "v2":
        write_exclusive_text(hf_dir / "benchmark-dach-v2.svg", build_benchmark_svg())

    for rpt in sorted(pro_dir.glob("*.json")):
        shutil.copy2(rpt, hf_bench_dir / rpt.name)

    write_exclusive_text(
        hf_dir / "README.md",
        build_hf_readme(
            hf_repo_id=hf_repo_id,
            gh_repo=gh_repo,
            gh_tag=gh_tag,
            assets=assets_meta,
            version_slug=version_slug,
        ),
    )
    write_exclusive_text(
        gh_dir / "RELEASE_NOTES.md",
        build_gh_release_notes(
            hf_repo_id=hf_repo_id,
            gh_tag=gh_tag,
            assets=assets_meta,
            version_slug=version_slug,
        ),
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
