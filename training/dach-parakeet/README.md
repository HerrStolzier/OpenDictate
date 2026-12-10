# OpenDictate Parakeet-DACH (Spracherkennung)

**TL;DR**
- Veredelt NVIDIAs `parakeet-tdt-0.6b-v3` (`CC-BY-4.0`) auf Bastis 4× DGX Sparks gezielt für Deutsch, Österreichisch, Schweizerdeutsch und Alltags-Denglisch.
- Harte Audio-Lizenz-Firewall in `config.py`: erlaubt nur geprüfte `CC0`/`CC-BY-4.0`/`MIT`-Korpora (Common Voice DE, MLS DE, VoxPopuli DE, TUDA-De, Swiss Parliaments Corpus + Englisch-Anteil) und blockt Non-Commercial-Fallen (`STT4SG-350`, `SDS-200`, `Emilia`, `GigaSpeech`, `TED-LIUM`).
- Drop-in-Export für beide OpenDictate-Welten: Apple FluidAudio Core ML (`iOS`/`macOS`) und 4-Datei-ONNX mit Per-Channel-INT8 (`Linux`/`Windows`/`Android`).

## Dateien

- `config.py`: Audio-Lizenz-Firewall (`is_audio_corpus_allowed`), geprüfte DACH-Korpusliste und NeMo-Feintuning-Parameter (16 kHz, BF16, 80-°C-Guard).
- `benchmark_parakeet.py`: Misst Wortfehler (WER) und Zeichenfehler (CER) mit und ohne Satzzeichen/Großschreibung sowie Denglisch-Trefferquote für `nvidia/parakeet-tdt-0.6b-v3`, `primeline/parakeet-primeline` und eigene Checkpoints (`--check-manifest-only` für Offline-Prüfung).
- `export_parakeet.py`: Erzeugt das 4-Datei-ONNX-Paket (Per-Channel-INT8 + SHA-256 + `LICENSES.md`) für `linux/src/local_engine.rs` & Android sowie den `FluidInference/mobius`-Aufruf für Apple Core ML (`--dry-run` offline prüfbar).

## Typischer Ablauf

1. **Stufe P0 (Vergleich vor eigenem Training):**
   ```bash
   python3 training/dach-parakeet/benchmark_parakeet.py \
     --manifest /work/eval/dach_manifest.jsonl \
     --backend nemo --model nvidia/parakeet-tdt-0.6b-v3 \
     --output /work/eval/baseline_v3.json
   ```
2. **Stufe P3 (Drop-in-Export nach dem 4-Spark-Fine-Tuning):**
   ```bash
   python3 training/dach-parakeet/export_parakeet.py \
     --nemo /work/out/parakeet_dach.nemo \
     --fp32-onnx-dir /work/out/onnx_fp32 \
     --out /work/out/release_bundle
   ```
