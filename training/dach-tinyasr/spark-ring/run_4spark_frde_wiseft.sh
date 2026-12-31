#!/usr/bin/env bash
# 4-Spark 200 Gbps RoCE WiSE-FT + Cooldown Model Soup Orchestrator for
# OpenDictate-TinyASR-DACH-Pro (31 MB TZF5, Apache-2.0).
#
# Fine-tunes TelegramMessenger/TinyASR checkpoints/float32/fr-de (Apache-2.0)
# on our license-clean 530-hour German + Swiss German + Room-Mic corpus across
# levo-1..4, averages the 4 cooldown checkpoints (1000,1200,1400,1600), and
# exports a 6-point WiSE-FT Model Soup sweep (alpha in {0.35,0.50,0.65,0.80,0.90,1.00})
# into a fresh versioned export directory (never overwriting previous runs).

set -euo pipefail

RUN_ID="${1:-dach_frde_wiseft_4spark_$(date +%Y%m%d_%H%M%S)}"
WORK_HOST_DIR="${SPARK_TINYASR_DIR:-/home/plusultra/opendictate-tinyasr-dach}"
PARAKEET_HOST_DIR="${SPARK_PARAKEET_DIR:-/home/plusultra/opendictate-parakeet-dach}"
IMAGE="${SPARK_PYTORCH_IMAGE:-nvcr.io/nvidia/pytorch:26.07-py3}"

HOSTS=("192.168.178.158" "192.168.178.160" "192.168.178.161" "192.168.178.163")
MASTER_ADDR="192.168.178.158"
MASTER_PORT="${SPARK_TINYASR_WISEFT_PORT:-29544}"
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

run_4spark_stage() {
  local stage_name="$1"
  local run_py_args="$2"
  local extra_env="${3:-}"
  log ">>> Starting 4-Spark DDP Zipformer DACH stage '${stage_name}' across ${HOSTS[*]}"
  local pids=()
  for rank in 0 1 2 3; do
    local host="${HOSTS[$rank]}"
    local cname="opendictate-tinyasr-wiseft-r${rank}"
    local inner_cmd="set -euo pipefail
mkdir -p /work/exp/${RUN_ID} /work/exports/${RUN_ID}
chmod 0777 /work/exp/${RUN_ID} /work/exports/${RUN_ID}
V5_OWN_PIECES=fr,de ${extra_env} /work/.venv/bin/python3 -m torch.distributed.run \
  --nnodes=4 --nproc_per_node=1 --node_rank=${rank} \
  --master_addr=${MASTER_ADDR} --master_port=${MASTER_PORT} \
  /work/hf_train/train/run.py \
  --icefall-root /work/icefall \
  --config /work/prepared_full664h/zipformer_dach_ft.json \
  --tok-dir /work/donor_fr_de/tokenizer \
  --langs fr,de \
  --mix /work/prepared_full664h/mix_de.json \
  --dev /work/prepared_full664h/valid_de.jsonl.gz \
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
      log "ERROR: stage '${stage_name}' failed on rank ${i} (${HOSTS[$i]})"
      fail=1
    fi
  done
  if [[ "$fail" -ne 0 ]]; then
    for rank in 0 1 2 3; do
      ssh ${SSH_OPTS} "${HOSTS[$rank]}" "docker rm -f opendictate-tinyasr-wiseft-r${rank} >/dev/null 2>&1 || true" || true
    done
    exit 1
  fi
  log "<<< Completed 4-Spark DDP stage '${stage_name}'"
}

run_local_tool() {
  docker run --rm --entrypoint bash \
    -e PYTHONPATH=/work/k2_shim:/work/icefall:/work/hf_train/train:/work/hf_train/train/support:/work/hf_train/train/support/tdt:/work/code \
    -v "${WORK_HOST_DIR}:/work" \
    -v "${PARAKEET_HOST_DIR}:/parakeet_data:ro" \
    "${IMAGE}" -c "set -euo pipefail; $1"
}

run_4spark_stage "dach_ft_1600" \
  "--exp-dir /work/exp/${RUN_ID}/ft_1600 --init /work/donor_fr_de/model.dequantized.safetensors --partial-init --start-step 1000 --end-step 2600 --cooldown 600 --lr-scale 0.12 --max-duration 900 --save-every 200"

log "Building Cooldown Model Soup (1000,1200,1400,1600) + WiSE-FT Sweep (alpha=0.35,0.50,0.65,0.80,0.90,1.00)..."
run_local_tool "
/work/.venv/bin/python3 /work/hf_train/train/checkpoint.py \
  /work/exp/${RUN_ID}/ft_1600/checkpoint-{1000,1200,1400,1600}.pt \
  --output /work/exp/${RUN_ID}/dach_ft_soup_1600.pt \
  --step 1600

/work/.venv/bin/python3 - << 'WPY'
import subprocess
import torch
from safetensors.torch import load_file

run_id = '${RUN_ID}'
base_sd = load_file('/work/donor_fr_de/model.dequantized.safetensors')
ft_sd = torch.load(f'/work/exp/{run_id}/dach_ft_soup_1600.pt', map_location='cpu', weights_only=False)['model']

for alpha in (0.35, 0.50, 0.65, 0.80, 0.90, 1.00):
    tag = f'a{int(round(alpha * 100)):03d}'
    blended = {}
    for k, vb in base_sd.items():
        vf = ft_sd.get(k)
        if vf is not None and vf.shape == vb.shape and vb.is_floating_point():
            blended[k] = ((1.0 - alpha) * vb.float() + alpha * vf.float()).contiguous()
        else:
            blended[k] = vb.float().contiguous() if vb.is_floating_point() else vb.clone()
    pt_out = f'/work/exp/{run_id}/wiseft_{tag}.pt'
    tzf_out = f'/work/exports/{run_id}/opendictate-dach-pro-v1-{tag}.tzf'
    torch.save({'model': blended, 'batch_idx_train': 1600}, pt_out)
    subprocess.run(['/work/.venv/bin/python3', '/work/code/export_tzf5_frde.py', pt_out, '/work/donor_fr_de', tzf_out], check=True)
    subprocess.run(['gzip', '-9', '-kf', '-n', tzf_out], check=True)
WPY
cd /work/exports/${RUN_ID}
sha256sum *.tzf *.tzf.gz > SHA256SUMS.txt
chmod -R a+rX /work/exp/${RUN_ID} /work/exports/${RUN_ID}
"
log "=== WISE-FT DACH SWEEP COMPLETE: ${EXPORT_HOST_DIR} ==="
