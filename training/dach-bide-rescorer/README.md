# OpenDictate-BiDE-48M (`P-ELECTRA` German ASR & Grammar Rescorer)

100% MIT-owned, single-pass bidirectional German sentence-plausibility discriminator (`~47.6M` parameters) designed for mobile on-device ASR N-best and morphosyntactic case/homophone rescoring (`Passt dir` vs `Passt ihr`, `ich nehme mir ... frei` vs `mich`, `mit dem Auto` vs `mit den Auto`, `abfahrt` vs `Abfahrt`).

## Why `P-ELECTRA` instead of BERT / `ModernGBERT`

1. **License Firewall:** Third-party German encoders such as `LSX-UniWue/ModernGBERT_134M` carry a research-only `RAIL-M` license and are blocked by `config.py` (`is_bide_source_allowed`). `OpenDictate-BiDE-48M` trains from scratch exclusively on our verified commercial-safe DACH shards (`HPLT 2.0 DE` CC0, `FineWeb-2 DE` ODC-By, `OASST2/Aya` Apache-2.0, and `Common Voice 22 / VoxPopuli / TUDA-De / SPC` CC0/CC-BY-4.0/MIT).
2. **Single-Pass Mobile Latency:** Masked-LM pseudo-log-likelihood requires `L` separate forward passes and a heavy `32,768`-way output softmax. `OpenDictate-BiDE-48M` uses a bidirectional RoPE-SwiGLU encoder (`d_model=512, n_layers=9, n_heads=8, n_kv_heads=4, max_seq_len=64`) ending in a **1-logit token-plausibility head (`Linear(512, 1)`)**, scoring a batch of 4–6 candidate sentences in **one pass (~6–10 ms in ONNX INT8 / Core ML FP16)**.

## Directory Layout

- `config.py` — `BiDeConfig` (`47,633,409` params) and commercial-safe license firewall.
- `phonetic_corruptor.py` — Phone-attentive German ASR assimilation, dative/accusative case, suffix, and noun-casing corruptor producing token-level authentic/corrupted labels.
- `model.py` — Bidirectional RoPE + GQA + RMSNorm + SwiGLU PyTorch module + `compute_bide_loss`.
- `train_bide_ddp.py` — Multi-node `torchrun` DDP trainer reading `/work/prepared/` shards and `Parakeet-DACH` spoken transcripts on `levo-1..4`.
- `export_bide.py` — MatMul-only dynamic INT8 ONNX exporter (`opendictate_bide_int8.onnx` + `tokenizer.json` + `LICENSES.md`) and Core ML FP16 exporter (`OpenDictateBiDE.mlpackage`).
- `spark-ring/run_ring.sh` — 4x NVIDIA DGX Spark (`levo-1..4`) RoCE/InfiniBand launcher (`--smoke-test` or `--full`).

## 4-Spark Ring Workflow (`levo-1..4`)

```bash
# 1. Sync code to all 4 Spark nodes:
for h in levo-1 levo-2 levo-3 levo-4; do
  rsync -az training/dach-bide-rescorer/ "$h:~/opendictate-typing-lm/bide-code/"
done

# 2. Run mandatory 4-node RoCE smoke test first (never overwrites existing runs):
./training/dach-bide-rescorer/spark-ring/run_ring.sh --smoke-test

# 3. Launch full ~35-minute 20k-step DDP training run:
./training/dach-bide-rescorer/spark-ring/run_ring.sh --full
```
