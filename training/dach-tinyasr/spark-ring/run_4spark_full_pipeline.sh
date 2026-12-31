#!/usr/bin/env bash
# Autonomous 4-Spark 200 Gbps RoCE Phase-2 Orchestrator for OpenDictate-Zapformer-DACH.
# Designed to run detached on levo-1 (rank 0 master) so training across levo-1..4
# continues uninterrupted even if the developer workstation disconnects.
#
# Stages (all at world_size=4, max_duration=850s/GPU = 3,400s speech/step = 1 epoch per 703 steps):
#   Stage A: 1,500 4-Spark steps (= 6,000 1-GPU steps, ~2.13 epochs) Apache-2.0 Zapformer encoder warm-start
#            -> exports cand_a_warm_1500.tzf.gz
#   Stage B: 1,500 4-Spark steps (= 6,000 1-GPU steps, ~2.13 epochs) 100% From-Scratch Zapformer v10
#            -> exports cand_b_scratch_1500.tzf.gz + ab_comparison_1500.json
#   Stage C: Broadcasts winning 1,500-step checkpoint to all 4 Sparks & trains 1,500 -> 10,000 4-Spark steps
#            (= 40,000 1-GPU steps, ~14.2 full epochs, 1,600-step linear cooldown)
#   Stage D: Averages 4 cooldown checkpoints (8500,9000,9500,10000) -> opendictate-dach-v1-ptq.tzf.gz,
#            broadcasts soup to all 4 Sparks, runs 600 4-Spark INT4-g64 QAT steps (= 2,400 1-GPU steps),
#            and exports final opendictate-dach-v1-qat.tzf.gz + SHA256SUMS.txt.

set -euo pipefail

RUN_ID="${1:-dach_zapformer_4spark_$(date +%Y%m%d_%H%M%S)}"
WORK_HOST_DIR="${SPARK_TINYASR_DIR:-/home/plusultra/opendictate-tinyasr-dach}"
PARAKEET_HOST_DIR="${SPARK_PARAKEET_DIR:-/home/plusultra/opendictate-parakeet-dach}"
IMAGE="${SPARK_PYTORCH_IMAGE:-nvcr.io/nvidia/pytorch:26.07-py3}"

# Management/rendezvous IPs in ring order (levo-1..4)
HOSTS=("192.168.178.158" "192.168.178.160" "192.168.178.161" "192.168.178.163")
MASTER_ADDR="192.168.178.158"
MASTER_PORT="${SPARK_TINYASR_PORT:-29542}"
SOCKET_IFNAME="${SPARK_SOCKET_IFNAME:-enP7s7}"
MAX_DURATION="${SPARK_TINYASR_MAX_DURATION:-850}"
QAT_MAX_DURATION="${SPARK_TINYASR_QAT_MAX_DURATION:-700}"

RUN_HOST_DIR="${WORK_HOST_DIR}/exp/${RUN_ID}"
EXPORT_HOST_DIR="${WORK_HOST_DIR}/exports/${RUN_ID}"
mkdir -p "${RUN_HOST_DIR}" "${EXPORT_HOST_DIR}"

SSH_OPTS="-o BatchMode=yes -o StrictHostKeyChecking=accept-new -o ServerAliveInterval=15 -o ServerAliveCountMax=4"

log() {
  printf '[%s] %s\n' "$(date -Is)" "$*"
}

broadcast_file_to_workers() {
  local rel_path="$1"
  local src="${WORK_HOST_DIR}/${rel_path}"
  for idx in 1 2 3; do
    local target="${HOSTS[$idx]}"
    ssh ${SSH_OPTS} "${target}" "mkdir -p '$(dirname "${src}")'"
    rsync -a -e "ssh ${SSH_OPTS}" "${src}" "${target}:${src}"
  done
}

run_4spark_stage() {
  local stage_name="$1"
  local run_py_args="$2"
  local extra_env="${3:-}"
  log ">>> Starting 4-Spark DDP stage '${stage_name}' across ${HOSTS[*]}"

  local pids=()
  for rank in 0 1 2 3; do
    local host="${HOSTS[$rank]}"
    local cname="opendictate-tinyasr-phase2-r${rank}"
    local inner_cmd="set -euo pipefail
mkdir -p /work/exp/${RUN_ID} /work/exports/${RUN_ID}
chmod 0777 /work/exp/${RUN_ID} /work/exports/${RUN_ID}
${extra_env} /work/.venv/bin/python3 -m torch.distributed.run \
  --nnodes=4 --nproc_per_node=1 --node_rank=${rank} \
  --master_addr=${MASTER_ADDR} --master_port=${MASTER_PORT} \
  /work/hf_train/train/run.py \
  --icefall-root /work/icefall \
  --config /work/prepared_full664h/zapformer_dach_c6.json \
  --tok-dir /work/prepared_full664h/tokenizer \
  --langs de,en \
  --mix /work/prepared_full664h/mix.json \
  --dev /work/prepared_full664h/valid.jsonl.gz \
  --gpus 0 \
  ${run_py_args}"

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
      log "ERROR: stage '${stage_name}' failed on rank ${i} (${HOSTS[$i]}). See ${RUN_HOST_DIR}/${stage_name}_rank${i}.log"
      fail=1
    fi
  done
  if [[ "$fail" -ne 0 ]]; then
    for rank in 0 1 2 3; do
      ssh ${SSH_OPTS} "${HOSTS[$rank]}" "docker rm -f opendictate-tinyasr-phase2-r${rank} >/dev/null 2>&1 || true" || true
    done
    exit 1
  fi
  log "<<< Completed 4-Spark DDP stage '${stage_name}'"
}

run_local_tool() {
  local script_body="$1"
  docker run --rm --entrypoint bash \
    -e PYTHONPATH=/work/k2_shim:/work/icefall:/work/hf_train/train:/work/hf_train/train/support:/work/hf_train/train/support/tdt:/work/code \
    -v "${WORK_HOST_DIR}:/work" \
    -v "${PARAKEET_HOST_DIR}:/parakeet_data:ro" \
    "${IMAGE}" -c "set -euo pipefail; ${script_body}"
}

# Ensure updated unpruned-TDT + am_scale=0.25 config (use-ctc=0) on all 4 Sparks before starting
log "Syncing zapformer_dach_c6.json (unpruned TDT + am_scale=0.25, use-ctc=0, num-workers=8) across all 4 Sparks..."
run_local_tool "/work/.venv/bin/python3 - << 'PY'
import json
from pathlib import Path
p = Path('/work/prepared_full664h/zapformer_dach_c6.json')
c = json.loads(p.read_text())
c['args'].update({
    'num-workers': 8,
    'use-ctc': 0,
    'am-scale': 0.25,
    'lm-scale': 0.0,
    'tdt-prune-range': 0,
    'tdt-simple-scale': 0.2,
    'tdt-joiner-lr-scale': 2.0,
})
c['args'].pop('ctc-loss-scale', None)
c['args'].pop('valid-interval', None)
p.write_text(json.dumps(c, indent=2) + '\n')
PY
chown $(id -u):$(id -g) /work/prepared_full664h/zapformer_dach_c6.json"
broadcast_file_to_workers "prepared_full664h/zapformer_dach_c6.json"
broadcast_file_to_workers "donor_zapformer/encoder_only_norm05_v2.safetensors"

# ==============================================================================
# STAGE A0: 500 4-Spark steps (= 2,000 1-GPU steps) Frozen-Encoder Head Alignment
# Aligns fresh German/English CTC + Joiner + Decoder onto intact pretrained
# 23-layer Zapformer encoder (matched out_norm scale=0.50) without gradient shock.
# ==============================================================================
if [[ ! -f "${RUN_HOST_DIR}/cand_a0_head500.pt" ]]; then
  run_4spark_stage "stage_a0_head" \
    "--exp-dir /work/exp/${RUN_ID}/cand_a0_head --init /work/donor_zapformer/encoder_only_norm05_v2.safetensors --partial-init --start-step 1 --end-step 501 --cooldown 100 --lr-scale 0.85 --max-duration ${MAX_DURATION} --save-every 500" \
    "V5_FREEZE_ENCODER=1"

  run_local_tool "
CKPT_A0=\$(ls -1 /work/exp/${RUN_ID}/cand_a0_head/checkpoint-*.pt | sort -V | tail -n 1)
cp -f \"\$CKPT_A0\" /work/exp/${RUN_ID}/cand_a0_head500.pt
/work/.venv/bin/python3 /work/hf_train/train/export_tzf_zapformer.py \
  /work/exp/${RUN_ID}/cand_a0_head500.pt /work/prepared_full664h/tokenizer /work/exports/${RUN_ID}/stage_a0_head500.tzf \
  --langs de,en --int4 1 --int8 0
gzip -9 -kf -n /work/exports/${RUN_ID}/stage_a0_head500.tzf
chown $(id -u):$(id -g) /work/exp/${RUN_ID}/cand_a0_head500.pt
chmod -R a+rX /work/exp/${RUN_ID} /work/exports/${RUN_ID}
chmod 0777 /work/exp/${RUN_ID} /work/exports/${RUN_ID}
"
  log "Exported Stage A0 aligned-head model: ${EXPORT_HOST_DIR}/stage_a0_head500.tzf.gz"
else
  log "Resuming existing Stage A0 checkpoint: ${RUN_HOST_DIR}/cand_a0_head500.pt"
fi
broadcast_file_to_workers "exp/${RUN_ID}/cand_a0_head500.pt"

# ==============================================================================
# STAGE A: 500 -> 1,500 4-Spark steps (= 6,000 1-GPU steps) Joint Unfrozen Warm-Start
# ==============================================================================
run_4spark_stage "stage_a_warm" \
  "--exp-dir /work/exp/${RUN_ID}/cand_a_warm --init /work/exp/${RUN_ID}/cand_a0_head500.pt --start-step 500 --end-step 1500 --cooldown 300 --lr-scale 0.40 --max-duration ${MAX_DURATION} --save-every 500"

run_local_tool "
CKPT_A=\$(ls -1 /work/exp/${RUN_ID}/cand_a_warm/checkpoint-*.pt | sort -V | tail -n 1)
/work/.venv/bin/python3 /work/hf_train/train/export_tzf_zapformer.py \
  \"\$CKPT_A\" /work/prepared_full664h/tokenizer /work/exports/${RUN_ID}/cand_a_warm_1500.tzf \
  --langs de,en --int4 1 --int8 0
gzip -9 -kf -n /work/exports/${RUN_ID}/cand_a_warm_1500.tzf
chmod -R a+rX /work/exp/${RUN_ID} /work/exports/${RUN_ID}
"
log "Exported Stage A model: ${EXPORT_HOST_DIR}/cand_a_warm_1500.tzf.gz"

# ==============================================================================
# STAGE B: 1,500 4-Spark steps (= 6,000 1-GPU steps) 100% From-Scratch
# ==============================================================================
run_4spark_stage "stage_b_scratch" \
  "--exp-dir /work/exp/${RUN_ID}/cand_b_scratch --end-step 1500 --cooldown 300 --lr-scale 1.00 --max-duration ${MAX_DURATION} --save-every 500"

WINNER_LINE="$(run_local_tool "
CKPT_A=\$(ls -1 /work/exp/${RUN_ID}/cand_a_warm/checkpoint-*.pt | sort -V | tail -n 1)
CKPT_B=\$(ls -1 /work/exp/${RUN_ID}/cand_b_scratch/checkpoint-*.pt | sort -V | tail -n 1)
/work/.venv/bin/python3 /work/hf_train/train/export_tzf_zapformer.py \
  \"\$CKPT_B\" /work/prepared_full664h/tokenizer /work/exports/${RUN_ID}/cand_b_scratch_1500.tzf \
  --langs de,en --int4 1 --int8 0
gzip -9 -kf -n /work/exports/${RUN_ID}/cand_b_scratch_1500.tzf

/work/.venv/bin/python3 - \"\$CKPT_A\" \"\$CKPT_B\" /work/exports/${RUN_ID}/ab_comparison_1500.json /work/exp/${RUN_ID}/winner_1500.pt << 'WPY'
import json, shutil, sys, torch
from pathlib import Path
pa, pb, out_json, win_dst = map(Path, sys.argv[1:5])
ca = torch.load(pa, map_location='cpu', weights_only=False)
cb = torch.load(pb, map_location='cpu', weights_only=False)
va = float(ca.get('best_valid_loss', ca.get('valid_loss', 1e9)))
vb = float(cb.get('best_valid_loss', cb.get('valid_loss', 1e9)))
ta = float(ca.get('best_train_loss', 1e9))
tb = float(cb.get('best_train_loss', 1e9))
sa = va if va < 1e8 else ta
sb = vb if vb < 1e8 else tb
winner = 'cand_a_warm' if sa <= sb else 'cand_b_scratch'
chosen = pa if winner == 'cand_a_warm' else pb
lr_full = '0.45' if winner == 'cand_a_warm' else '0.90'
shutil.copy2(chosen, win_dst)
rep = {
    'world_size': 4,
    'steps_4gpu': 1500,
    'equiv_1gpu_steps': 6000,
    'cand_a_warm': {'ckpt': str(pa), 'best_valid_loss': va, 'best_train_loss': ta, 'score': sa},
    'cand_b_scratch': {'ckpt': str(pb), 'best_valid_loss': vb, 'best_train_loss': tb, 'score': sb},
    'winner': winner,
    'lr_full': float(lr_full),
}
out_json.write_text(json.dumps(rep, indent=2) + '\n')
print(f'{winner} {lr_full}')
WPY
chown $(id -u):$(id -g) /work/exp/${RUN_ID}/winner_1500.pt
chmod -R a+rX /work/exp/${RUN_ID} /work/exports/${RUN_ID}
" | tail -n 1)"

read -r WINNER LR_FULL <<< "${WINNER_LINE}"
log "A/B Winner at 1,500 4-Spark steps (= 6,000 1-GPU steps): ${WINNER} (lr_scale=${LR_FULL})"
log "Broadcasting winner_1500.pt to levo-2..4..."
broadcast_file_to_workers "exp/${RUN_ID}/winner_1500.pt"

# ==============================================================================
# STAGE C: Full 10,000 4-Spark steps (= 40,000 1-GPU steps = 14.2 full epochs!)
# ==============================================================================
run_4spark_stage "stage_c_full10k" \
  "--exp-dir /work/exp/${RUN_ID}/full_10k_${WINNER} --init /work/exp/${RUN_ID}/winner_1500.pt --start-step 1500 --end-step 10000 --cooldown 1600 --lr-scale ${LR_FULL} --max-duration ${MAX_DURATION} --save-every 500"

# ==============================================================================
# STAGE D: Cooldown Model Soup (8500..10000) + 600-Step 4-Spark INT4-g64 QAT
# ==============================================================================
log "Averaging 4 cooldown checkpoints (8500, 9000, 9500, 10000) into Model Soup..."
run_local_tool "
/work/.venv/bin/python3 /work/hf_train/train/checkpoint.py \
  /work/exp/${RUN_ID}/full_10k_${WINNER}/checkpoint-{8500,9000,9500,10000}.pt \
  --output /work/exp/${RUN_ID}/avg_float_soup_10k.pt \
  --step 10000
/work/.venv/bin/python3 /work/hf_train/train/export_tzf_zapformer.py \
  /work/exp/${RUN_ID}/avg_float_soup_10k.pt \
  /work/prepared_full664h/tokenizer \
  /work/exports/${RUN_ID}/opendictate-dach-v1-ptq.tzf \
  --langs de,en --int4 1 --int8 0
gzip -9 -kf -n /work/exports/${RUN_ID}/opendictate-dach-v1-ptq.tzf
chown $(id -u):$(id -g) /work/exp/${RUN_ID}/avg_float_soup_10k.pt
chmod -R a+rX /work/exp/${RUN_ID} /work/exports/${RUN_ID}
"
log "Exported PTQ Model Soup: ${EXPORT_HOST_DIR}/opendictate-dach-v1-ptq.tzf.gz"
log "Broadcasting avg_float_soup_10k.pt to levo-2..4 for 4-Spark INT4-g64 QAT..."
broadcast_file_to_workers "exp/${RUN_ID}/avg_float_soup_10k.pt"

run_4spark_stage "stage_d_qat" \
  "--exp-dir /work/exp/${RUN_ID}/qat_10600_${WINNER} --init /work/exp/${RUN_ID}/avg_float_soup_10k.pt --start-step 10000 --end-step 10600 --cooldown 600 --lr-scale 0.12 --qat --max-duration ${QAT_MAX_DURATION} --save-every 200" \
  "V5_FREEZE_DEC_JOIN=1"

run_local_tool "
/work/.venv/bin/python3 /work/hf_train/train/export_tzf_zapformer.py \
  /work/exp/${RUN_ID}/qat_10600_${WINNER}/checkpoint-10600.pt \
  /work/prepared_full664h/tokenizer \
  /work/exports/${RUN_ID}/opendictate-dach-v1-qat.tzf \
  --langs de,en --int4 1 --int8 0
gzip -9 -kf -n /work/exports/${RUN_ID}/opendictate-dach-v1-qat.tzf
cd /work/exports/${RUN_ID}
sha256sum *.tzf *.tzf.gz ab_comparison_1500.json > SHA256SUMS.txt
chmod -R a+rX /work/exp/${RUN_ID} /work/exports/${RUN_ID}
"

log "=== ALL 4 STAGES COMPLETE: ${EXPORT_HOST_DIR}/opendictate-dach-v1-qat.tzf.gz ==="
