# OpenDictate Parakeet-DACH (Spracherkennung)

**TL;DR**
- Veredelt NVIDIAs `parakeet-tdt-0.6b-v3` (`CC-BY-4.0`) auf Bastis 4× DGX Sparks gezielt für Deutsch, Österreichisch, Schweizerdeutsch und Alltags-Denglisch.
- Harte Audio-Lizenz-Firewall in `config.py`: erlaubt nur geprüfte `CC0`/`CC-BY-4.0`/`MIT`-Korpora (Common Voice DE, MLS DE, VoxPopuli DE, TUDA-De, Swiss Parliaments Corpus + Englisch-Anteil) und blockt Non-Commercial-Fallen (`STT4SG-350`, `SDS-200`, `Emilia`, `GigaSpeech`, `TED-LIUM`).
- Drop-in-Export für beide OpenDictate-Welten: Apple FluidAudio Core ML (`iOS`/`macOS`) und 4-Datei-ONNX mit Per-Channel-INT8 (`Linux`/`Windows`/`Android`).

## Dateien

- `config.py`: Audio-Lizenz-Firewall (`is_audio_corpus_allowed`), geprüfte DACH-Korpusliste (`STREAMING_DACH_SOURCES`, nur echte Groß-/Kleinschreibung & Satzzeichen), Textreinigung (`clean_transcript` gegen `TUDA-De`-Leerzeichen vor Satzzeichen) und NeMo-Parameter (16 kHz, BF16, 80-°C-Guard).
- `prepare_audio_data.py`: Lädt kommerziell sichere Audio-Korpora (`VoxPopuli DE` CC0, `TUDA-De` CC-BY-4.0, `i4ds/SPC` MIT max. 10 %, `FLEURS DE/EN train` CC-BY-4.0, `VoxPopuli EN` CC0 + optional lokales `Common Voice DE`), prüft Anti-Leakage gegen Eval-Manifeste, schreibt 16-kHz-FLACs und rank-gleiche NeMo-Manifeste (`train_rank0..3.jsonl` + `val.jsonl` + `LICENSES.md`).
- `train_parakeet_ddp.py`: 4-Spark-DDP-Feintuning direkt auf `nvidia/parakeet-tdt-0.6b-v3` (Original-Tokenizer bleibt unangetastet, `use_cuda_graph_decoder=False` für PyTorch 2.10–2.13, verteiltes 80-°C-Thermo-Pause-Callback, automatischer `best.nemo`-Export nach niedrigster `val_wer`).
- `spark-ring/sync_to_sparks.sh`, `run_ring.sh`, `pull_and_export.sh`: Sync, 4-Spark-Ring-Start (`enP7s7` + `NCCL_ALGO=Ring`, `--smoke-test` / `--full`) und Abholen nach `/Users/.../opendictate-models/parakeet-dach-v1`.
- `benchmark_parakeet.py`: Misst Wortfehler (WER) und Zeichenfehler (CER) mit und ohne Satzzeichen/Großschreibung sowie Denglisch-Trefferquote (`--check-manifest-only` für Offline-Prüfung).
- `export_parakeet.py`: Erzeugt das 4-Datei-ONNX-Paket (Per-Channel-INT8 + SHA-256 + `LICENSES.md`) für `linux/src/local_engine.rs` & Android sowie den `FluidInference/mobius`-Aufruf für Apple Core ML (`--dry-run` offline prüfbar).

## Ergebnis Stufe P0 (9. Dezember 2026, `levo-1`, 220 Clips / 33 Min.)

- Startbasis ist **`nvidia/parakeet-tdt-0.6b-v3`** (nicht `primeline/parakeet-primeline`): Primeline senkte zwar die normalisierte Wortfehlerrate leicht (`2,97 %` vs. `3,86 %` auf FLEURS DE), zerstörte dabei aber Satzpunkte (Kommas statt Punkte) und ersetzte `ß` durch `ss`.
- Größter Hebel für das eigene Feintuning: Schweizerdeutsch (`i4ds/SPC_test`: `40,66 %` normalisiert) und fernes Mikrofon / Alltagssprache (`TUDA-De`: `4,96 %` normalisiert, vorher Leerzeichen vor Satzzeichen bereinigen).

## Typischer Ablauf (4× DGX Spark `levo-1..4`)

1. **Code auf alle 4 Sparks synchronisieren & 2-Min.-Ring-Smoke-Test:**
   ```bash
   SPARK_HOST_0=levo-1 SPARK_HOST_1=levo-2 SPARK_HOST_2=levo-3 SPARK_HOST_3=levo-4 \
     bash training/dach-parakeet/spark-ring/sync_to_sparks.sh
   SPARK_HOST_0=levo-1 SPARK_HOST_1=levo-2 SPARK_HOST_2=levo-3 SPARK_HOST_3=levo-4 \
     bash training/dach-parakeet/spark-ring/run_ring.sh --smoke-test
   ```
2. **Audio-Daten auf `levo-1` vorbereiten & pro Rank verteilen:**
   ```bash
   python3 training/dach-parakeet/prepare_audio_data.py \
     --out /work/prepared --total-hours 200 --world-size 4 \
     --exclude-manifest /work/eval/dach_manifest.jsonl
   ```
3. **4-Spark-Overnight-Training (`--full`) starten & anschließend abholen/exportieren:**
   ```bash
   SPARK_HOST_0=levo-1 SPARK_HOST_1=levo-2 SPARK_HOST_2=levo-3 SPARK_HOST_3=levo-4 \
     bash training/dach-parakeet/spark-ring/run_ring.sh --full
   bash training/dach-parakeet/spark-ring/pull_and_export.sh
   ```
