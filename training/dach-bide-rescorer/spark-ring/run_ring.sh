#!/usr/bin/env bash
# Launch 4-node RoCE-accelerated DDP training of OpenDictate-BiDE-48M (P-ELECTRA) on levo-1..4.
# Uses Ethernet (enP7s7 / 192.168.178.158) for torchrun TCP rendezvous on the switchless ring,
# and exposes /dev/infiniband + NCCL_IB_SUBNET_AWARE_ROUTING=1 for 200 Gbps RoCE gradient sync.
set -euo pipefail

MODE="${1:---smoke-test}"
RUN_TAG="bide-48m-$(date +%Y%m%d-%H%M%S)"
HOSTS=("levo-1" "levo-2" "levo-3" "levo-4")
MASTER_ADDR="${MASTER_ADDR:-192.168.178.158}"
MASTER_PORT="${MASTER_PORT:-29541}"
SOCKET_IFNAME="${SPARK_SOCKET_IFNAME:-enP7s7}"
IMAGE="${IMAGE:-nvcr.io/nvidia/pytorch:26.07-py3}"

EXTRA_ARGS=""
if [[ "$MODE" == "--smoke-test" ]]; then
  EXTRA_ARGS="--smoke-test"
elif [[ "$MODE" == "--full" ]]; then
  EXTRA_ARGS="--steps 20000 --batch-size 64"
else
  echo "Usage: $0 [--smoke-test | --full]" >&2
  exit 2
fi

for rank in 0 1 2 3; do
  host="${HOSTS[$rank]}"
  echo "==> Launching rank $rank on $host (out=/work/out/$RUN_TAG)"
  ssh -o BatchMode=yes "$host" "
    docker rm -f opendictate-bide-r${rank} >/dev/null 2>&1 || true
    IB_ARGS=''
    if [[ -e /dev/infiniband ]]; then
      IB_ARGS='--device=/dev/infiniband --ulimit memlock=-1'
    fi
    mkdir -p ~/opendictate-typing-lm/.cuda-cache
    setsid nohup docker run --rm --name opendictate-bide-r${rank} \
      --gpus all --network host --ipc host \$IB_ARGS \
      -e GLOO_SOCKET_IFNAME='${SOCKET_IFNAME}' \
      -e NCCL_SOCKET_IFNAME='${SOCKET_IFNAME}' \
      -e NCCL_ALGO=Ring \
      -e NCCL_IB_SUBNET_AWARE_ROUTING=1 \
      -e NCCL_IB_SUBNET_PREFIX_LEN=24 \
      -e TORCH_NCCL_ASYNC_ERROR_HANDLING=1 \
      -e CUDA_CACHE_PATH=/work/.cuda-cache \
      -e CUDA_CACHE_MAXSIZE=2147483648 \
      -e NCCL_DEBUG=WARN \
      -v ~/opendictate-typing-lm:/work \
      -w /work/bide-code \
      $IMAGE \
      torchrun --nnodes=4 --nproc_per_node=1 --node_rank=${rank} \
        --master_addr=${MASTER_ADDR} --master_port=${MASTER_PORT} \
        train_bide_ddp.py --data-dir /work/data --out-dir /work/out/${RUN_TAG} ${EXTRA_ARGS} \
      >~/opendictate-typing-lm/bide-${RUN_TAG}-r${rank}.log 2>&1 </dev/null &
  "
done

echo "Launched 4-Spark BiDE-48M run: $RUN_TAG (logs: ~/opendictate-typing-lm/bide-${RUN_TAG}-r0.log on levo-1)"
