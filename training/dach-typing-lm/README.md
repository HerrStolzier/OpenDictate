# OpenDictate DACH Typing LM (`training/dach-typing-lm/`)

Trainings-, Evaluations- und Export-Paket für unser eigenes reines Deutsch-Tippmodell (**OpenDictate-DE-38M**, ~37,9M Parameter, Llama-GQA, 32.768er DACH-BPE-Tokenizer) für **iOS (Core ML fp16)** und **Android / Pixel 11 Pro XL (ONNX int8)**.

## Dateien

- `config.py`: Modell-Konfiguration (~37,9M Parameter), WSD-Lernratenplan (`1-sqrt` Cooldown), **Lizenz-Firewall** (blockt `CC-BY-SA`, `CC-BY-NC`, `GPL` und unbekannte Lizenzen hart), `uint16`-Shard-IO und 80-°C-Temperatur-Guard.
- `model.py`: Reines Llama-GQA-PyTorch-Modell (RoPE, RMSNorm, SwiGLU, tied embeddings), ohne Custom-Ops für sauberen Core-ML- und ONNX-Export.
- `prepare_data.py`: Streamt `FineWeb-2 (deu_Latn)` (ODC-By 1.0), `coral-nlp/german-commons` v1.1 (nur `CC0-1.0`/`CC-BY-4.0`, `CC-BY-SA` wird verworfen), `OpenAssistant/oasst2` + `Aya DE` (Apache-2.0) und 8 % Englisch (Denglisch), trainiert den 32k-Tokenizer und erzeugt 4 Rank-Shards (`~25–30 GB` pro Spark).
- `train_ddp.py`: PyTorch-DDP-Training (BF16, WSD-Wechsel auf Chat-Cooldown-Shards, eingebauter 80-°C-Cluster-Guard, `--smoke-test`).
- `eval_suite_dach.json` + `eval_dach.py`: DACH-Autokorrektur-Benchmark (`das/dass`, `seid/seit`, Homophone, Groß/Klein, Rückwärts-Korrektur `t-1`, QWERTZ-Vertipper/Umlaute, DACH/Denglisch + 16 Struktur-Fallen für URLs/E-Mails/Code).
- `export_models.py`: Exportiert denselben Checkpoint als **iOS Core ML fp16 ZIP** (~68 MB, ~21 MB RAM-Anstieg) und **Android ONNX int8** (~38 MB) mit SHA-256-Prüfsummen.
- `spark-ring/sync_to_sparks.sh` & `spark-ring/run_ring.sh`: Verteilen und Starten per Docker + `torchrun` auf `levo-1..4` (`NCCL_ALGO=Ring`, `NCCL_IB_SUBNET_AWARE_ROUTING=1`, `NCCL_IB_SUBNET_PREFIX_LEN=24`).

## Ablauf auf den 4× DGX Spark (`levo-1..4`)

1. **Einmalig auf dem Mac mini (oder `levo-1`) Skripte verteilen:**
   ```bash
   bash training/dach-typing-lm/spark-ring/sync_to_sparks.sh
   ```
2. **Auf allen 4 Sparks ein aktuelles NVIDIA-PyTorch-Image ziehen** (Host-Python bleibt sauber):
   ```bash
   for h in 192.168.178.158 192.168.178.160 192.168.178.161 192.168.178.163; do
     ssh plusultra@"$h" "docker pull nvcr.io/nvidia/pytorch:26.07-py3"
   done
   ```
3. **Daten auf `levo-1` vorbereiten (mit 8-GiB-RAM-Deckel zum Schutz von `modell pico`) und direkt von `levo-1` verteilen:**
   ```bash
   ssh plusultra@192.168.178.158 "setsid nohup docker run --rm --name opendictate-prep \
     --memory=8g --memory-swap=8g \
     -v ~/opendictate-typing-lm:/work -w /work/code nvcr.io/nvidia/pytorch:26.07-py3 \
     bash -lc 'pip install -q datasets tokenizers && python3 prepare_data.py --out /work/prepared' \
     >~/opendictate-typing-lm/prepare.log 2>&1 </dev/null &"
   # Nach Abschluss von prepare.log direkt auf levo-1 die Rank-Shards verteilen (~10 GB pro Spark):
   ssh plusultra@192.168.178.158 "bash ~/opendictate-typing-lm/code/spark-ring/sync_to_sparks.sh --data-dir ~/opendictate-typing-lm/prepared"
   ```
4. **Vor dem Lauf am Mac mini:** `modell aus` ausführen (stoppt `modell pico`, macht RAM/GPU auf `levo-1..4` frei).
5. **2-Minuten-Smoke-Test im 4er-Ring:**
   ```bash
   bash training/dach-typing-lm/spark-ring/run_ring.sh --smoke-test
   ```
6. **Nachtlauf starten (~8–12 Std. für ~20 Mrd. Tokens; danach `modell pico` wieder an):**
   ```bash
   bash training/dach-typing-lm/spark-ring/run_ring.sh --full
   ```
7. **Fertigen Checkpoint (~150 MB) per `scp` auf den Mac mini holen, messen und exportieren:**
   ```bash
   scp plusultra@192.168.178.158:~/opendictate-typing-lm/out/full/final.pt ./final.pt
   python3 training/dach-typing-lm/eval_dach.py --checkpoint ./final.pt --tokenizer ./tokenizer.json
   python3 training/dach-typing-lm/export_models.py --checkpoint ./final.pt --tokenizer ./tokenizer.json --licenses ./LICENSES.md --out-dir ./exported
   ```

## Offline-Prüfung ohne GPU

```bash
PYTHONDONTWRITEBYTECODE=1 python3 -m unittest discover -s scripts/tests -p 'test_dach_typing_lm.py' -v
python3 training/dach-typing-lm/eval_dach.py --check-suite-only
```
