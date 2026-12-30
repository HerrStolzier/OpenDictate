#!/usr/bin/env bash
# Launch 4-Spark NeMo DDP fine-tuning for OpenDictate Parakeet-DACH on levo-1..4.
# Uses the proven DGX Spark ring rendezvous (enP7s7 + NCCL_ALGO=Ring) and keeps
# NVIDIA's prebuilt ARM64 PyTorch intact via a persistent --system-site-packages venv.
set -euo pipefail

REMOTE_USER="${SPARK_USER:-plusultra}"
REMOTE_DIR="${SPARK_PARAKEET_DIR:-/home/${REMOTE_USER}/opendictate-parakeet-dach}"
IMAGE="${SPARK_PYTORCH_IMAGE:-nvcr.io/nvidia/pytorch:26.07-py3}"
MASTER_ADDR="${SPARK_MASTER_ADDR:-192.168.178.158}"
MASTER_PORT="${SPARK_PARAKEET_MASTER_PORT:-29510}"
SOCKET_IFNAME="${SPARK_SOCKET_IFNAME:-enP7s7}"
NCCL_IB_DISABLE="${SPARK_NCCL_IB_DISABLE:-0}"
EPOCHS="${SPARK_PARAKEET_EPOCHS:-2}"
BATCH_SIZE="${SPARK_PARAKEET_BATCH_SIZE:-8}"
ACCUM="${SPARK_PARAKEET_ACCUM:-2}"
USE_LHOTSE="${SPARK_PARAKEET_USE_LHOTSE:-1}"
BATCH_DURATION="${SPARK_PARAKEET_BATCH_DURATION:-180}"
MAX_LR="${SPARK_PARAKEET_MAX_LR:-5e-5}"
MIN_LR="${SPARK_PARAKEET_MIN_LR:-1e-6}"
FREEZE_ENCODER_EPOCHS="${SPARK_PARAKEET_FREEZE_ENCODER_EPOCHS:-0}"
DATA_SUBDIR="${SPARK_PARAKEET_DATA_SUBDIR:-data}"
RUN_TAG="${SPARK_PARAKEET_RUN_TAG:-}"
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
Usage: run_ring.sh (--smoke-test | --full) [--image <nvcr-image>] [--run-tag <name>] [--dry-run]

  --smoke-test   8-step synthetic 4-Spark NeMo + NCCL DDP verification (~2-3 min)
  --full         Full DACH fine-tuning run on rank-local FLAC shards (~4-6h overnight)
  --image IMG    Override Docker image (default: nvcr.io/nvidia/pytorch:26.07-py3)
  --run-tag TAG  Subdirectory under /work/out/ (default: smoke or full)
  --dry-run      Print the SSH/Docker commands without executing them
EOF
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --smoke-test) MODE="smoke"; shift ;;
    --full) MODE="full"; shift ;;
    --image) IMAGE="${2:?missing image}"; shift 2 ;;
    --run-tag) RUN_TAG="${2:?missing run tag}"; shift 2 ;;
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

if [[ -z "$RUN_TAG" ]]; then
  RUN_TAG="$MODE"
fi

LHOTSE_FLAG=""
if [[ "${USE_LHOTSE}" == "1" ]]; then
  LHOTSE_FLAG="--use-lhotse --batch-duration ${BATCH_DURATION}"
fi

if [[ "$MODE" == "smoke" ]]; then
  TRAIN_ARGS="--smoke-test --out-dir /work/out/${RUN_TAG} --world-size 4 --batch-size 4 --accumulate-grad-batches 1 --num-workers 2 ${LHOTSE_FLAG}"
  LOG_NAME="train-${RUN_TAG}.log"
else
  TRAIN_ARGS="--data-dir /work/${DATA_SUBDIR} --out-dir /work/out/${RUN_TAG} --world-size 4 --epochs ${EPOCHS} --batch-size ${BATCH_SIZE} --accumulate-grad-batches ${ACCUM} --max-lr ${MAX_LR} --min-lr ${MIN_LR} --freeze-encoder-epochs ${FREEZE_ENCODER_EPOCHS} --pause-temp-c 80 --resume-temp-c 72 ${LHOTSE_FLAG}"
  LOG_NAME="train-${RUN_TAG}.log"
fi

# Bootstrap persistent --system-site-packages --without-pip venv once per Spark
# so the container's fast pip is used without backtracking or replacing NVIDIA PyTorch,
# and ensure persistent CUDA PTX cache (eliminates Blackwell GB10 SM_121 JIT stalls).
BOOTSTRAP_CMD='
set -e
mkdir -p /work/.cuda-cache
if [ ! -x /work/.venv/bin/python3 ] || ! /work/.venv/bin/python3 -c "import nemo.collections.asr, soundfile, lhotse" >/dev/null 2>&1; then
  python3 -m venv --system-site-packages --without-pip /work/.venv
  /work/.venv/bin/python3 -m pip install -q --no-input --upgrade-strategy only-if-needed "nemo_toolkit[asr]" soundfile librosa lhotse
fi
'

for rank in 0 1 2 3; do
  host="${NODES[$rank]}"
  cname="opendictate-parakeet-r${rank}"
  inner_cmd="${BOOTSTRAP_CMD}
exec /work/.venv/bin/python3 -m torch.distributed.run \
  --nnodes=4 \
  --nproc_per_node=1 \
  --node_rank=${rank} \
  --master_addr='${MASTER_ADDR}' \
  --master_port='${MASTER_PORT}' \
  /work/code/train_parakeet_ddp.py ${TRAIN_ARGS}"

  remote_cmd=$(cat <<EOF
docker rm -f ${cname} >/dev/null 2>&1 || true
IB_ARGS=""
if [[ -d /dev/infiniband ]]; then
  IB_ARGS="--device=/dev/infiniband --ulimit memlock=-1"
fi
setsid nohup docker run --rm --name ${cname} \
  --network host --ipc host --gpus all \
  \${IB_ARGS} \
  -e NODE_RANK=${rank} \
  -e HF_HOME=/work/.hf-cache \
  -e CUDA_CACHE_PATH=/work/.cuda-cache \
  -e CUDA_CACHE_MAXSIZE=2147483648 \
  -e GLOO_SOCKET_IFNAME='${SOCKET_IFNAME}' \
  -e NCCL_SOCKET_IFNAME='${SOCKET_IFNAME}' \
  -e NCCL_ALGO=Ring \
  -e NCCL_IB_SUBNET_AWARE_ROUTING=1 \
  -e NCCL_IB_SUBNET_PREFIX_LEN=24 \
  -e NCCL_IB_DISABLE='${NCCL_IB_DISABLE}' \
  -e NCCL_DEBUG=WARN \
  -e TORCH_NCCL_ASYNC_ERROR_HANDLING=1 \
  -e PYTORCH_CUDA_ALLOC_CONF=expandable_segments:True \
  -v '${REMOTE_DIR}:/work' \
  -w /work/code \
  '${IMAGE}' \
  bash -lc $(printf '%q' "$inner_cmd") \
  >'${REMOTE_DIR}/${LOG_NAME}' 2>&1 </dev/null &
EOF
)
  if [[ "$DRY_RUN" -eq 1 ]]; then
    echo "=== [dry-run] rank ${rank} (${REMOTE_USER}@${host}) ==="
    echo "$remote_cmd"
  else
    echo "==> Launching Parakeet rank ${rank} on ${host} (${MODE} -> ${RUN_TAG})"
    ssh "${REMOTE_USER}@${host}" "$remote_cmd"
  fi
done

if [[ "$DRY_RUN" -eq 0 ]]; then
  echo "Launched all 4 Parakeet ranks (${MODE}). Watch rank 0 log with:"
  echo "  ssh ${REMOTE_USER}@${NODES[0]} tail -f '${REMOTE_DIR}/${LOG_NAME}'"
fi
