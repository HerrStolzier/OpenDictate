#!/usr/bin/env bash
# Launch PyTorch DDP training on the 4x NVIDIA DGX Spark switchless ring (levo-1..4).
# Precondition: stop running inference services first (`modell aus` on the Mac mini)
# and ensure an NVIDIA PyTorch ARM64 image is pulled on all 4 nodes.
set -euo pipefail

REMOTE_USER="${SPARK_USER:-plusultra}"
REMOTE_DIR="${SPARK_WORK_DIR:-/home/${REMOTE_USER}/opendictate-typing-lm}"
IMAGE="${SPARK_PYTORCH_IMAGE:-nvcr.io/nvidia/pytorch:26.07-py3}"
MASTER_ADDR="${SPARK_MASTER_ADDR:-192.168.178.158}"
MASTER_PORT="${SPARK_MASTER_PORT:-29500}"
SOCKET_IFNAME="${SPARK_SOCKET_IFNAME:-enP7s7}"
NCCL_IB_DISABLE="${SPARK_NCCL_IB_DISABLE:-0}"
NCCL_GRAPH_FILE="${SPARK_NCCL_GRAPH_FILE:-}"
MODE=""
DRY_RUN=0

# Ring order: levo-1 -> levo-2 -> levo-3 -> levo-4 -> levo-1
NODES=(
  "${SPARK_HOST_0:-192.168.178.158}"
  "${SPARK_HOST_1:-192.168.178.160}"
  "${SPARK_HOST_2:-192.168.178.161}"
  "${SPARK_HOST_3:-192.168.178.163}"
)

usage() {
  cat <<'EOF'
Usage: run_ring.sh (--smoke-test | --full) [--image <nvcr-image>] [--dry-run]

  --smoke-test   50-step DDP + NCCL ring verification (~2 min, synthetic tokens)
  --full         Full overnight DACH training run (~40k steps, rank-local shards)
  --image IMG    Override Docker image (default: nvcr.io/nvidia/pytorch:26.07-py3)
  --dry-run      Print the SSH/Docker commands without executing them
EOF
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --smoke-test) MODE="smoke"; shift ;;
    --full) MODE="full"; shift ;;
    --image) IMAGE="${2:?missing image}"; shift 2 ;;
    --dry-run) DRY_RUN=1; shift ;;
    -h|--help) usage; exit 0 ;;
    *) echo "Unknown option: $1" >&2; usage >&2; exit 2 ;;
  esac
done

if [[ -z "$MODE" ]]; then
  echo "error: choose --smoke-test or --full" >&2
  usage >&2
  exit 2
fi

TOTAL_STEPS="${SPARK_TOTAL_STEPS:-40000}"
WARMUP_STEPS="${SPARK_WARMUP_STEPS:-1000}"
COOLDOWN_STEPS="${SPARK_COOLDOWN_STEPS:-6000}"

if [[ "$MODE" == "smoke" ]]; then
  TRAIN_ARGS="--smoke-test --out-dir /work/out/smoke"
  LOG_NAME="train-smoke.log"
else
  TRAIN_ARGS="--data-dir /work/data --out-dir /work/out/full --total-steps ${TOTAL_STEPS} --warmup-steps ${WARMUP_STEPS} --cooldown-steps ${COOLDOWN_STEPS} --pause-temp-c 80"
  LOG_NAME="train-full.log"
fi

GRAPH_ENV=""
if [[ -n "$NCCL_GRAPH_FILE" ]]; then
  GRAPH_ENV="-e NCCL_GRAPH_FILE=${NCCL_GRAPH_FILE}"
fi

for rank in 0 1 2 3; do
  host="${NODES[$rank]}"
  cname="opendictate-train-r${rank}"
  remote_cmd=$(cat <<EOF
docker rm -f ${cname} >/dev/null 2>&1 || true
setsid nohup docker run --rm --name ${cname} \
  --network host --ipc host --gpus all \
  -e GLOO_SOCKET_IFNAME='${SOCKET_IFNAME}' \
  -e NCCL_SOCKET_IFNAME='${SOCKET_IFNAME}' \
  -e NCCL_ALGO=Ring \
  -e NCCL_IB_SUBNET_AWARE_ROUTING=1 \
  -e NCCL_IB_SUBNET_PREFIX_LEN=24 \
  -e NCCL_IB_DISABLE='${NCCL_IB_DISABLE}' \
  -e NCCL_DEBUG=WARN \
  -e TORCH_NCCL_ASYNC_ERROR_HANDLING=1 \
  -e PYTORCH_CUDA_ALLOC_CONF=expandable_segments:True \
  ${GRAPH_ENV} \
  -v '${REMOTE_DIR}:/work' \
  -w /work/code \
  '${IMAGE}' \
  torchrun \
    --nnodes=4 \
    --nproc_per_node=1 \
    --node_rank=${rank} \
    --master_addr='${MASTER_ADDR}' \
    --master_port='${MASTER_PORT}' \
    train_ddp.py ${TRAIN_ARGS} \
  >'${REMOTE_DIR}/${LOG_NAME}' 2>&1 </dev/null &
EOF
)
  if [[ "$DRY_RUN" -eq 1 ]]; then
    echo "=== [dry-run] rank ${rank} (${REMOTE_USER}@${host}) ==="
    echo "$remote_cmd"
  else
    echo "==> Launching rank ${rank} on ${host} (${MODE})"
    ssh "${REMOTE_USER}@${host}" "$remote_cmd"
  fi
done

if [[ "$DRY_RUN" -eq 0 ]]; then
  echo "Launched all 4 ranks (${MODE}). Watch rank 0 log with:"
  echo "  ssh ${REMOTE_USER}@${NODES[0]} tail -f '${REMOTE_DIR}/${LOG_NAME}'"
fi
