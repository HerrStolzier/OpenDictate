# OpenDictate TinyASR-DACH (34-MB-Sofort- & Live-Streaming-Engine)

**TL;DR**
- Trainiert ein eigenes `~34 MB` leichtes INT4-`Zapformer-v10`-Sprachmodell (`opendictate-dach-v1.tzf.gz`, `Apache-2.0`) für Deutsch, Österreichisch, Schweizerdeutsch und Alltags-Denglisch (`de` + `en`, `2.080` Tokens).
- Gleiche harte Audio-Lizenz-Firewall wie `training/dach-parakeet/` (`CC0-1.0`, `CC-BY-4.0`, `MIT`, `Apache-2.0`; Non-Commercial- und ShareAlike-Korpora bleiben gesperrt) plus streng wortidentische Großschreibungs- und Satzzeichen-Restaurierung für `MLS-DE` (`CC-BY-4.0`).
- Läuft über `dkaraush/tinyasr` (`0` externe Rust-Abhängigkeiten, `Apache-2.0`) mit ~100–120 MB RAM, Live-Streaming-Vorschau, Silero-VAD und persönlichem Vokabular-Boosting (`tinyasr_session_set_context`) auf Android, iOS, macOS, Windows und Linux — als Sofort-Stufe neben `Parakeet-DACH-v2.1` Pro.

## Dateien

- `config.py`: Audio-Lizenz-Firewall (`is_audio_corpus_allowed`, `assert_corpus_allowed`), Text-Bereinigung (`sanitize_for_tinyasr_vocab` für `ß`, Umlaute, Ziffern und `.,?!-`), strenger Wortgleichheits-Prüfer für `MLS-DE`-Großschreibungs-Restaurierung (`is_word_exact_restoration`), `ZapformerDachConfig` und 80-°C-Thermo-Hysterese.
- `k2_blackwell_compat.py`: Drop-in-`k2`-Kompatibilitätsmodul (reines PyTorch + `@numba.cuda.jit`) für ARM64 NVIDIA Blackwell GB10 (`SM_121`, PyTorch 2.13, CUDA 13.3), implementiert `RaggedTensor`, `swoosh_l`/`swoosh_r`, `rnnt_loss_smoothed`, `get_rnnt_prune_ranges`, `do_rnnt_pruning` und `rnnt_loss_pruned` ohne C++-ABI-Abhängigkeit.
- `prepare_dach_cuts.py`: Überführt die lizenzgeprüften 16-kHz-DACH+EN-Manifeste (inkl. optional restauriertem `MLS-DE`) in Lhotse-Cuts (`train_de.jsonl.gz`, `train_en.jsonl.gz`, `valid.jsonl.gz`, `mix.json`) und trainiert die `de`/`en`-SentencePiece-Blöcke (`1.024 + 1.024` Tokens).
- `restore_mls_de_casing.py`: Stellt auf `MLS-DE` (`CC-BY-4.0`) echte deutsche Groß-/Kleinschreibung, `ß` und Satzzeichen per `Parakeet-DACH-v2.1` wieder her und übernimmt ausschließlich 100 % wortidentische Treffer (`is_word_exact_restoration`).
- `spark-ring/run_tinyasr_spark.sh`: Startet Smoke-Test (`--smoke-test`), 3.000-Step-Kurzvergleich (`--ab-compare`: Apache-2.0-Encoder-Warmstart vs. From-Scratch), Volltraining (`--full`) sowie Model-Soup + INT4-Group-64-QAT-Export (`--qat-export`) wahlweise auf einzelnen freien Sparks (z. B. `levo-4`) oder im 4-Spark-200-Gbps-RoCE-Ring (`levo-1..4`).
