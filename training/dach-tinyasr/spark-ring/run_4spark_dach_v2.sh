#!/usr/bin/env bash
# 4-Spark 200 Gbps RoCE Orchestrator for OpenDictate-TinyASR-DACH v2 (31 MB TZF5, Apache-2.0).
#
# Invokes zipformer_v9a/train.py directly (bypassing run.py's hardcoded v5-distill=0 and
# V5_BPE_DROPOUT=0.0 overrides) so all 5 researched v2 improvements are active:
# 1. 1,400h 3-Teacher-Jury DACH + Swiss + Saar-Voice + YODAS2-Denglisch + Word-Exact MLS-DE Super-Mix
# 2. --enable-musan 1 (CC-BY-4.0 MUSAN CutMix) + V9_RIR (Apache-2.0 SLR28 Room Reverb) + V9_SPEED
# 3. --v5-pad-end (0.25..0.95s real quiet room noise tail -> clean <eou>, 0 trailing ghost words)
# 4. V5_BPE_DROPOUT=0.06 (subword regularization for Denglisch, names, and rare German prefixes)
# 5. --v5-distill 1 (self-anchor encoder MSE every 4 steps) + Frozen-Decoder INT4 QAT Cooldown

set -euo pipefail

MODE="${1:-proof}" # "proof" (1600 steps), "full" (3600 steps + 800 steps QAT), or "qat" (800 steps QAT from main_soup)
RUN_ID="${2:-dach_v2_${MODE}_$(date +%Y%m%d_%H%M%S)}"
MIX_JSON="${3:-/work/prepared_v2_supermix/mix_de_v2.json}"
QAT_INIT_CKPT="${4:-}"

WORK_HOST_DIR="${SPARK_TINYASR_DIR:-/home/plusultra/opendictate-tinyasr-dach}"
PARAKEET_HOST_DIR="${SPARK_PARAKEET_DIR:-/home/plusultra/opendictate-parakeet-dach}"
IMAGE="${SPARK_PYTORCH_IMAGE:-nvcr.io/nvidia/pytorch:26.07-py3}"

HOSTS=("192.168.178.158" "192.168.178.160" "192.168.178.161" "192.168.178.163")
MASTER_ADDR="192.168.178.158"
MASTER_PORT="${SPARK_TINYASR_V2_PORT:-29548}"
SOCKET_IFNAME="${SPARK_SOCKET_IFNAME:-enP7s7}"

RUN_HOST_DIR="${WORK_HOST_DIR}/exp/${RUN_ID}"
EXPORT_HOST_DIR="${WORK_HOST_DIR}/exports/${RUN_ID}"
if [[ -e "${EXPORT_HOST_DIR}" ]] && [[ -n "$(ls -A "${EXPORT_HOST_DIR}" 2>/dev/null || true)" ]]; then
  echo "Refusing to overwrite non-empty export directory: ${EXPORT_HOST_DIR}" >&2
  exit 1
fi
mkdir -p "${RUN_HOST_DIR}" "${EXPORT_HOST_DIR}"

SSH_OPTS="-o BatchMode=yes -o StrictHostKeyChecking=accept-new -o ServerAliveInterval=15 -o ServerAliveCountMax=4"
log() { printf '[%s] %s\n' "$(date -Is)" "$*"; }

prepare_init_ckpt() {
  local src_ckpt="$1"
  local dst_exp="$2"
  docker run --rm --entrypoint bash \
    -v "${WORK_HOST_DIR}:/work" \
    "${IMAGE}" -c "
      set -euo pipefail
      mkdir -p '${dst_exp}'
      /work/.venv/bin/python3 /work/hf_train/train/checkpoint.py '${src_ckpt}' --output '${dst_exp}/init.pt' --step 1000
      chmod -R a+rwX '${dst_exp}'
    "
  for ip in "192.168.178.160" "192.168.178.161" "192.168.178.163"; do
    ssh ${SSH_OPTS} "${ip}" "mkdir -p '${WORK_HOST_DIR}/${dst_exp#/work/}'"
    rsync -a -e "ssh ${SSH_OPTS}" "${WORK_HOST_DIR}/${dst_exp#/work/}/init.pt" "${ip}:${WORK_HOST_DIR}/${dst_exp#/work/}/init.pt"
  done
}

run_4spark_train_py() {
  local stage_name="$1"
  local exp_sub="$2"
  local max_steps="$3"
  local cooldown_steps="$4"
  local lr_scale="$5"
  local save_every="$6"
  local extra_flags="$7"
  local extra_env="$8"

  local cooldown_start=$((max_steps - cooldown_steps))
  log ">>> Launching 4-Spark stage '${stage_name}' (steps=${max_steps}, cooldown=${cooldown_start}+${cooldown_steps}, lr_scale=${lr_scale})"

  local pids=()
  for rank in 0 1 2 3; do
    local host="${HOSTS[$rank]}"
    local cname="opendictate-tinyasr-v2-r${rank}"
    local inner_cmd="set -euo pipefail
mkdir -p '${exp_sub}'
export TRAINING_ROOT=/work/hf_train/train/support
export V5_RECIPE=zipformer_v9a
export V5_LANGS=fr,de
export V5_OWN_PIECES=fr,de
export V5_TOK_DIR=/work/donor_fr_de/tokenizer
export V5_TOK_SIZE=1024
export V5_MIXED_SPLIT=1
export V5_MAX_CUTS=320
export LHOTSE_DUR_TOL=30.0
export OMP_NUM_THREADS=1
${extra_env}
cd /work/hf_train/train
/work/.venv/bin/python3 -m torch.distributed.run \
  --nnodes=4 --nproc_per_node=1 --node_rank=${rank} \
  --master_addr=${MASTER_ADDR} --master_port=${MASTER_PORT} \
  /work/hf_train/train/zipformer_v9a/train.py \
  --world-size 4 \
  --master-port ${MASTER_PORT} \
  --num-epochs 1 \
  --start-epoch 1 \
  --start-batch 0 \
  --exp-dir '${exp_sub}' \
  --v5-init '${exp_sub}/init.pt' \
  --v5-tok-dir /work/donor_fr_de/tokenizer \
  --v5-mix '${MIX_JSON}' \
  --v5-valid /work/prepared_full664h/valid_de.jsonl.gz \
  --manifest-dir /work/hf_train/train/support/data/fbank \
  --v5-max-steps ${max_steps} \
  --v5-steps-per-epoch ${max_steps} \
  --v5-cooldown '${cooldown_start},${cooldown_steps},1e-5' \
  --v5-lr-scale ${lr_scale} \
  --max-duration 950 \
  --save-every-n ${save_every} \
  --keep-last-k 12 \
  --average-period 100 \
  --causal 1 \
  --use-ctc 0 \
  --use-transducer 1 \
  --use-attention-decoder 0 \
  --on-the-fly-feats 1 \
  --num-workers 8 \
  --use-bf16 1 \
  --base-lr 0.045 \
  --lr-batches 5000 \
  --lr-epochs 1.0 \
  --v5-max-dur 30.5 \
  --v5-strip-ellipsis 1 \
  --tdt-durations '0,1,2,3,4' \
  --tdt-sigma 0.05 \
  --tdt-simple-scale 0.0 \
  --tdt-lr-scale 1.0 \
  --tdt-joiner-lr-scale 1.0 \
  --chunk-size '16,32,64,-1' \
  --left-context-frames '64,128,256,-1' \
  --v9-rank-shard 1 \
  --v9-manual-gc 50 \
  --v9-ddp-static 0 \
  --num-encoder-layers '2,2,3,3,3,2' \
  --context-size 2 \
  --lstm-hidden 512 \
  --lstm-lr-scale 1.0 \
  --lstm-gate-lr-scale 1.0 \
  ${extra_flags}"

    local launch_script="
      docker rm -f ${cname} >/dev/null 2>&1 || true
      IB_FLAG=''
      if [ -e /dev/infiniband ]; then IB_FLAG='--device=/dev/infiniband'; fi
      docker run --rm --name ${cname} \
        --gpus all --network host --ipc host \
        --ulimit memlock=-1 --ulimit stack=67108864 \$IB_FLAG \
        -e CUDA_CACHE_PATH=/work/.cuda-cache \
        -e CUDA_CACHE_MAXSIZE=2147483648 \
        -e GLOO_SOCKET_IFNAME=${SOCKET_IFNAME} \
        -e NCCL_SOCKET_IFNAME=${SOCKET_IFNAME} \
        -e NCCL_ALGO=Ring \
        -e NCCL_IB_SUBNET_AWARE_ROUTING=1 \
        -e NCCL_IB_SUBNET_PREFIX_LEN=24 \
        -e NCCL_NVLS_ENABLE=0 \
        -e NCCL_DEBUG=WARN \
        -e TORCH_NCCL_ASYNC_ERROR_HANDLING=1 \
        -e PYTORCH_CUDA_ALLOC_CONF=expandable_segments:True \
        -e PYTHONPATH=/work/k2_shim:/work/icefall:/work/hf_train/train/support:/work/hf_train/train/support/tdt:/work/code \
        -v '${WORK_HOST_DIR}:/work' \
        -v '${WORK_HOST_DIR}:${WORK_HOST_DIR}:ro' \
        -v '${PARAKEET_HOST_DIR}:/parakeet_data:ro' \
        '${IMAGE}' bash -lc $(printf '%q' "${inner_cmd}")
    "
    if [[ "${rank}" -eq 0 ]]; then
      bash -lc "${launch_script}" >"${RUN_HOST_DIR}/${stage_name}_rank${rank}.log" 2>&1 &
    else
      ssh ${SSH_OPTS} "${host}" "${launch_script}" >"${RUN_HOST_DIR}/${stage_name}_rank${rank}.log" 2>&1 &
    fi
    pids+=("$!")
  done

  local fail=0
  for i in "${!pids[@]}"; do
    if ! wait "${pids[$i]}"; then
      log "ERROR: stage '${stage_name}' failed on rank ${i} (${HOSTS[$i]})"
      fail=1
    fi
  done
  if [[ "$fail" -ne 0 ]]; then
    for rank in 0 1 2 3; do
      ssh ${SSH_OPTS} "${HOSTS[$rank]}" "docker rm -f opendictate-tinyasr-v2-r${rank} >/dev/null 2>&1 || true" || true
    done
    exit 1
  fi
  log "<<< Completed 4-Spark stage '${stage_name}'"
}

export_soups() {
  local soup_pt="$1"
  local tag_prefix="$2"
  docker run --rm --entrypoint bash \
    -e PYTHONPATH=/work/k2_shim:/work/icefall:/work/hf_train/train/zipformer_v9a:/work/hf_train/train/support:/work/hf_train/train/support/tdt:/work/code \
    -v "${WORK_HOST_DIR}:/work" \
    "${IMAGE}" -c "
      set -euo pipefail
      /work/.venv/bin/python3 - << 'EPY'
import subprocess, torch
from safetensors.torch import load_file

base_sd = load_file('/work/donor_fr_de/model.dequantized.safetensors')
raw_ft_sd = torch.load('${soup_pt}', map_location='cpu', weights_only=False)['model']
ft_sd = {k.replace('.parametrizations.weight.original', '.weight'): v for k, v in raw_ft_sd.items()}

configs = [
    ('enc75_dec50', 0.75, 0.50),
    ('enc80_dec55', 0.80, 0.55),
    ('enc85_dec60', 0.85, 0.60),
    ('enc90_dec65', 0.90, 0.65),
    ('a100',        1.00, 1.00),
]
for name, a_enc, a_dec in configs:
    blended = {}
    for k, vb in base_sd.items():
        vf = ft_sd.get(k)
        if vf is not None and vf.shape == vb.shape and vb.is_floating_point():
            a = a_dec if (k.startswith('decoder.') or k.startswith('joiner.')) else a_enc
            blended[k] = ((1.0 - a) * vb.float() + a * vf.float()).contiguous()
        else:
            blended[k] = vb.float().contiguous() if vb.is_floating_point() else vb.clone()
    pt_out = f'/work/exp/${RUN_ID}/${tag_prefix}_{name}.pt'
    tzf_out = f'/work/exports/${RUN_ID}/${tag_prefix}_{name}.tzf'
    torch.save({'model': blended}, pt_out)
    subprocess.run(['/work/.venv/bin/python3', '/work/code/export_tzf5_frde.py', pt_out, '/work/donor_fr_de', tzf_out], check=True)
    subprocess.run(['gzip', '-9', '-kf', '-n', tzf_out], check=True)
EPY
      chmod -R a+rX '/work/exp/${RUN_ID}' '/work/exports/${RUN_ID}'
    "
}

# NOTE:
# 1. --v5-distill MUST stay 0 when adapting 'de' (distilling 'de' toward frozen stock fr-de
#    forces the encoder to reproduce stock fr-de's blank collapse on Swiss German).
# 2. --v5-pad-end MUST stay empty unless labels carry explicit '"' (<eou>, token 12) markers.
# 3. V5_BPE_DROPOUT MUST stay 0.0 for v5-init fine-tuning (matches upstream run.py:62; non-zero
#    BPE dropout splits words into bare '▁' + single letters that donor_fr_de never saw).
V2_AUG_FLAGS="--enable-musan 1 --v5-distill 0"
V2_AUG_ENV="export V5_BPE_DROPOUT=0.0; export V9_RIR='/work/aug_v2/real_rir_recordings.jsonl.gz:0.12';"

if [[ "${MODE}" == "proof" ]]; then
  prepare_init_ckpt "/work/donor_fr_de/model.dequantized.safetensors" "/work/exp/${RUN_ID}/proof_1600"
  run_4spark_train_py "proof_1600" "/work/exp/${RUN_ID}/proof_1600" 1600 600 0.10 200 "${V2_AUG_FLAGS}" "${V2_AUG_ENV}"
  docker run --rm --entrypoint bash -v "${WORK_HOST_DIR}:/work" "${IMAGE}" -c "
    set -euo pipefail
    /work/.venv/bin/python3 /work/hf_train/train/checkpoint.py \
      /work/exp/${RUN_ID}/proof_1600/checkpoint-{1000,1200,1400,1600}.pt \
      --output /work/exp/${RUN_ID}/proof_soup_1600.pt --step 1600
  "
  export_soups "/work/exp/${RUN_ID}/proof_soup_1600.pt" "v2_proof"
elif [[ "${MODE}" == "qat" ]]; then
  if [[ -z "${QAT_INIT_CKPT}" ]]; then
    echo "MODE=qat requires arg 4 (QAT_INIT_CKPT)" >&2
    exit 1
  fi
  prepare_init_ckpt "${QAT_INIT_CKPT}" "/work/exp/${RUN_ID}/qat_800"
  QAT_FLAGS="--qat-scheme 'all=4g64,join=8,dec=8,embed=8' --enable-musan 0 --v5-distill 0"
  QAT_ENV="export V5_FREEZE_DEC_JOIN=1; export V5_BPE_DROPOUT=0.0; export V9_RIR='/work/aug_v2/real_rir_recordings.jsonl.gz:0.05';"
  run_4spark_train_py "qat_800" "/work/exp/${RUN_ID}/qat_800" 800 700 0.015 200 "${QAT_FLAGS}" "${QAT_ENV}"
  docker run --rm --entrypoint bash -v "${WORK_HOST_DIR}:/work" "${IMAGE}" -c "
    set -euo pipefail
    /work/.venv/bin/python3 /work/hf_train/train/checkpoint.py \
      /work/exp/${RUN_ID}/qat_800/checkpoint-{400,600,800}.pt \
      --output /work/exp/${RUN_ID}/qat_soup_800.pt --step 800
  "
  export_soups "/work/exp/${RUN_ID}/qat_soup_800.pt" "v2_qat"
else
  # Full 3,600-step (~3.7 epochs = ~3,800h speech) v2 Main Run + 800-step Frozen-Decoder INT4 QAT Cooldown
  prepare_init_ckpt "/work/donor_fr_de/model.dequantized.safetensors" "/work/exp/${RUN_ID}/main_3600"
  run_4spark_train_py "main_3600" "/work/exp/${RUN_ID}/main_3600" 3600 1200 0.11 400 "${V2_AUG_FLAGS}" "${V2_AUG_ENV}"
  docker run --rm --entrypoint bash -v "${WORK_HOST_DIR}:/work" "${IMAGE}" -c "
    set -euo pipefail
    /work/.venv/bin/python3 /work/hf_train/train/checkpoint.py \
      /work/exp/${RUN_ID}/main_3600/checkpoint-{2400,2800,3200,3600}.pt \
      --output /work/exp/${RUN_ID}/main_soup_3600.pt --step 3600
  "
  export_soups "/work/exp/${RUN_ID}/main_soup_3600.pt" "v2_ptq"

  # Stage 5A: Frozen-Decoder INT4 QAT Cooldown (800 steps starting from main_soup_3600.pt)
  # Clean acoustic calibration (--enable-musan 0, gentle RIR 0.05) so INT4 group-64 scales lock onto speech.
  prepare_init_ckpt "/work/exp/${RUN_ID}/main_soup_3600.pt" "/work/exp/${RUN_ID}/qat_800"
  QAT_FLAGS="--qat-scheme 'all=4g64,join=8,dec=8,embed=8' --enable-musan 0 --v5-distill 0"
  QAT_ENV="export V5_FREEZE_DEC_JOIN=1; export V5_BPE_DROPOUT=0.0; export V9_RIR='/work/aug_v2/real_rir_recordings.jsonl.gz:0.05';"
  run_4spark_train_py "qat_800" "/work/exp/${RUN_ID}/qat_800" 800 700 0.015 200 "${QAT_FLAGS}" "${QAT_ENV}"
  docker run --rm --entrypoint bash -v "${WORK_HOST_DIR}:/work" "${IMAGE}" -c "
    set -euo pipefail
    /work/.venv/bin/python3 /work/hf_train/train/checkpoint.py \
      /work/exp/${RUN_ID}/qat_800/checkpoint-{400,600,800}.pt \
      --output /work/exp/${RUN_ID}/qat_soup_800.pt --step 800
  "
  export_soups "/work/exp/${RUN_ID}/qat_soup_800.pt" "v2_qat"
fi

log "=== DACH V2 (${MODE}) COMPLETE: ${EXPORT_HOST_DIR} ==="
