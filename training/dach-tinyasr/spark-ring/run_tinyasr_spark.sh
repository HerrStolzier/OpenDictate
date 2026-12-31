#!/usr/bin/env bash
# Launch OpenDictate TinyASR-DACH (Zapformer v10 + INT4 QAT) on DGX Spark(s).
# Supports 1-node (e.g. levo-4), 2-node, or full 4-Spark 200 Gbps ConnectX-7 RoCE v2
# ring execution (--nodes levo-1,levo-2,levo-3,levo-4) via torchrun multi-node DDP.
set -euo pipefail

REMOTE_USER="${SPARK_USER:-plusultra}"
REMOTE_DIR="${SPARK_TINYASR_DIR:-/home/${REMOTE_USER}/opendictate-tinyasr-dach}"
PARAKEET_DATA_DIR="${SPARK_PARAKEET_DIR:-/home/${REMOTE_USER}/opendictate-parakeet-dach}"
IMAGE="${SPARK_PYTORCH_IMAGE:-nvcr.io/nvidia/pytorch:26.07-py3}"
NODES_CSV="${SPARK_TINYASR_NODES:-levo-1,levo-2,levo-3,levo-4}"
MASTER_ADDR="${SPARK_MASTER_ADDR:-192.168.178.158}"
MASTER_PORT="${SPARK_TINYASR_PORT:-29540}"
SOCKET_IFNAME="${SPARK_SOCKET_IFNAME:-enP7s7}"
MAX_DURATION="${SPARK_TINYASR_MAX_DURATION:-850}"
PREP_SUBDIR="${SPARK_TINYASR_PREP_SUBDIR:-prepared_full664h}"
RUN_TAG=""
MODE=""
DRY_RUN=0

usage() {
  cat <<'EOF'
Usage: run_tinyasr_spark.sh (--smoke-test | --ab-compare | --full | --qat-export) [options]

  --smoke-test     30-step 4-Spark 200G RoCE Blackwell SM_121 Zapformer-v10 DDP check (~2 min)
  --ab-compare     Run 4-Spark A/B comparison (Apache-2.0 Zapformer encoder warm-start vs From-Scratch)
  --full           Run full 4-Spark DACH+EN Zapformer-v10 training with linear cooldown
  --qat-export     Average cooldown Model Soup + INT4-g64 QAT + export opendictate-dach-v1-qat.tzf.gz
  --nodes CSV      Target Spark hosts (default: levo-1,levo-2,levo-3,levo-4)
  --master-addr IP Out-of-band rendezvous IP on rank 0 (default: 192.168.178.158)
  --run-tag TAG    Unique output subdirectory under /work/exp/ (never overwrites existing runs)
  --dry-run        Print Docker/training commands without executing
EOF
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --smoke-test) MODE="smoke"; shift ;;
    --ab-compare) MODE="ab_compare"; shift ;;
    --full) MODE="full"; shift ;;
    --qat-export) MODE="qat_export"; shift ;;
    --nodes) NODES_CSV="${2:?missing nodes}"; shift 2 ;;
    --master-addr) MASTER_ADDR="${2:?missing master addr}"; shift 2 ;;
    --run-tag) RUN_TAG="${2:?missing run tag}"; shift 2 ;;
    --dry-run) DRY_RUN=1; shift ;;
    -h|--help) usage; exit 0 ;;
    *) echo "Unknown option: $1" >&2; usage >&2; exit 2 ;;
  esac
done

if [[ -z "$MODE" ]]; then
  echo "error: select one of --smoke-test, --ab-compare, --full, --qat-export" >&2
  usage >&2; exit 2
fi

if [[ -z "$RUN_TAG" ]]; then
  RUN_TAG="${MODE}_$(date +%Y%m%d_%H%M%S)"
fi

IFS=',' read -r -a NODES <<< "$NODES_CSV"
NNODES="${#NODES[@]}"

DOCKER_COMMON=(
  docker run --rm
  --gpus all
  --network host
  --ipc host
  --ulimit memlock=-1
  --ulimit stack=67108864
  -e CUDA_CACHE_PATH=/work/.cuda-cache
  -e CUDA_CACHE_MAXSIZE=2147483648
  -e GLOO_SOCKET_IFNAME="${SOCKET_IFNAME}"
  -e NCCL_SOCKET_IFNAME="${SOCKET_IFNAME}"
  -e NCCL_ALGO=Ring
  -e NCCL_IB_SUBNET_AWARE_ROUTING=1
  -e NCCL_IB_SUBNET_PREFIX_LEN=24
  -e NCCL_NVLS_ENABLE=0
  -e TORCH_NCCL_ASYNC_ERROR_HANDLING=1
  -e PYTORCH_CUDA_ALLOC_CONF=expandable_segments:True
  -e PYTHONPATH=/work/k2_shim:/work/icefall:/work/hf_train/train/support:/work/hf_train/train/support/tdt:/work/code
  -v "${REMOTE_DIR}:/work"
  -v "${PARAKEET_DATA_DIR}:/parakeet_data:ro"
)

BOOTSTRAP_SNIPPET='
set -euo pipefail
mkdir -p /work/.cuda-cache /work/k2_shim/k2
cp -f /work/code/k2_blackwell_compat.py /work/k2_shim/k2/__init__.py
cat > /work/k2_shim/k2/version.py << "VEOF"
__version__ = "1.24.4.blackwell_compat"
__build_type__ = "Release"
__git_sha1__ = "blackwell-sm121-compat"
__git_date__ = "2026-12-30"
with_cuda = True
VEOF
python3 - << "PPY"
from pathlib import Path

mio = Path("/work/hf_train/train/model_io.py")
if mio.exists() and "def load_model_state(" not in mio.read_text():
    mio.write_text(mio.read_text() + """
def load_model_state(path):
    import torch
    from pathlib import Path
    p = Path(path)
    if p.suffix == ".safetensors":
        from safetensors.torch import load_file
        raw = load_file(str(p))
    else:
        ckpt = torch.load(str(p), map_location="cpu", weights_only=False)
        raw = ckpt["model"] if isinstance(ckpt, dict) and "model" in ckpt else ckpt
    sd = {}
    for k, v in raw.items():
        if ".parametrizations." in k:
            if not k.endswith(".parametrizations.weight.original"):
                continue
            k = k.replace(".parametrizations.weight.original", ".weight")
        sd[k] = v
    return sd
""")

tpy = Path("/work/hf_train/train/zapformer_v10/train.py")
if tpy.exists() and "LOCAL_RANK" not in tpy.read_text():
    txt = tpy.read_text()
    txt = txt.replace(
        "    if world_size > 1:\n        setup_dist(rank, world_size, params.master_port)",
        "    local_rank = int(os.environ.get(\"LOCAL_RANK\", rank))\n    if world_size > 1:\n        setup_dist(rank, world_size, params.master_port, use_ddp_launch=(\"RANK\" in os.environ))"
    )
    txt = txt.replace(
        "    if torch.cuda.is_available():\n        device = torch.device(\"cuda\", rank)",
        "    if torch.cuda.is_available():\n        torch.cuda.set_device(local_rank)\n        device = torch.device(\"cuda\", local_rank)"
    )
    txt = txt.replace("device_ids=[rank]", "device_ids=[local_rank]")
    txt = txt.replace(
        "    world_size = args.world_size\n    assert world_size >= 1\n    if world_size > 1:\n        mp.spawn(run, args=(world_size, args), nprocs=world_size, join=True)\n    else:\n        run(rank=0, world_size=1, args=args)",
        "    world_size = args.world_size\n    assert world_size >= 1\n    if \"RANK\" in os.environ and \"WORLD_SIZE\" in os.environ:\n        env_rank = int(os.environ[\"RANK\"])\n        env_ws = int(os.environ[\"WORLD_SIZE\"])\n        args.world_size = env_ws\n        run(rank=env_rank, world_size=env_ws, args=args)\n    elif world_size > 1:\n        mp.spawn(run, args=(world_size, args), nprocs=world_size, join=True)\n    else:\n        run(rank=0, world_size=1, args=args)"
    )
    tpy.write_text(txt)

rpy = Path("/work/hf_train/train/run.py")
if rpy.exists() and "WORLD_SIZE" not in rpy.read_text():
    rt = rpy.read_text()
    rt = rt.replace(
        "\x27world-size\x27: len(a.gpus.split(\x27,\x27)),",
        "\x27world-size\x27: int(os.environ.get(\x27WORLD_SIZE\x27, len(a.gpus.split(\x27,\x27)))),"
    )
    rt = rt.replace(
        "if a.exp_dir.exists() and any(a.exp_dir.iterdir()):",
        "if int(os.environ.get(\x27RANK\x27, \x270\x27)) == 0 and a.exp_dir.exists() and any(a.exp_dir.iterdir()):"
    )
    rpy.write_text(rt)

cpy = Path("/work/hf_train/train/checkpoint.py")
if cpy.exists() and "weights_only=True" in cpy.read_text():
    cpy.write_text(cpy.read_text().replace("weights_only=True", "weights_only=False"))
PPY
if [ ! -x /work/.venv/bin/python3 ] || ! /work/.venv/bin/python3 -c "import lhotse, sentencepiece, soundfile, torchaudio, kaldialign, pypinyin, typeguard; assert int(lhotse.__version__.split(\".\")[0]) < 2" >/dev/null 2>&1; then
  python3 -m venv --system-site-packages --without-pip /work/.venv
  python3 -m pip --python /work/.venv/bin/python3 install -q --no-input --upgrade-strategy only-if-needed \
    "lhotse<2.0" sentencepiece soundfile tensorboard kaldialign dill pypinyin typeguard num2words packaging
  python3 -m pip --python /work/.venv/bin/python3 install -q --no-input --no-deps torchaudio || true
fi
'

build_runner_prefix() {
  local rank="$1"
  if [[ "$NNODES" -gt 1 ]]; then
    printf '/work/.venv/bin/python3 -m torch.distributed.run --nnodes=%d --nproc_per_node=1 --node_rank=%d --master_addr=%s --master_port=%s' \
      "$NNODES" "$rank" "$MASTER_ADDR" "$MASTER_PORT"
  else
    printf '/work/.venv/bin/python3'
  fi
}

build_train_cmd() {
  local rank="$1"
  local runner
  runner="$(build_runner_prefix "$rank")"
  local prep="/work/${PREP_SUBDIR}"

  case "$MODE" in
    smoke)
      printf '%s /work/hf_train/train/run.py --icefall-root /work/icefall --config %s/zapformer_dach_c6.json --exp-dir /work/exp/%s --tok-dir %s/tokenizer --langs de,en --mix %s/mix.json --dev %s/valid.jsonl.gz --gpus 0 --end-step 100 --cooldown 20 --lr-scale 0.35 --max-duration %s --save-every 100' \
        "$runner" "$prep" "$RUN_TAG" "$prep" "$prep" "$prep" "$MAX_DURATION"
      ;;
    ab_compare)
      printf 'set -euo pipefail
%s /work/hf_train/train/run.py --icefall-root /work/icefall --config %s/zapformer_dach_c6.json --exp-dir /work/exp/%s_warm_encoder --init /work/donor_zapformer/model.safetensors --partial-init --start-step 1 --end-step 1501 --cooldown 300 --lr-scale 0.45 --tok-dir %s/tokenizer --langs de,en --mix %s/mix.json --dev %s/valid.jsonl.gz --gpus 0 --max-duration %s --save-every 500
%s /work/hf_train/train/run.py --icefall-root /work/icefall --config %s/zapformer_dach_c6.json --exp-dir /work/exp/%s_from_scratch --end-step 1500 --cooldown 300 --lr-scale 1.00 --tok-dir %s/tokenizer --langs de,en --mix %s/mix.json --dev %s/valid.jsonl.gz --gpus 0 --max-duration %s --save-every 500' \
        "$runner" "$prep" "$RUN_TAG" "$prep" "$prep" "$prep" "$MAX_DURATION" \
        "$runner" "$prep" "$RUN_TAG" "$prep" "$prep" "$prep" "$MAX_DURATION"
      ;;
    full)
      printf '%s /work/hf_train/train/run.py --icefall-root /work/icefall --config %s/zapformer_dach_c6.json --exp-dir /work/exp/%s --tok-dir %s/tokenizer --langs de,en --mix %s/mix.json --dev %s/valid.jsonl.gz --gpus 0 --end-step 10000 --cooldown 1600 --lr-scale 0.85 --max-duration %s --save-every 500' \
        "$runner" "$prep" "$RUN_TAG" "$prep" "$prep" "$prep" "$MAX_DURATION"
      ;;
    qat_export)
      printf 'EXP_DIR=/work/exp/${SOURCE_EXP:?set SOURCE_EXP} QAT_DIR=/work/exp/%s_qat TOK_DIR=%s/tokenizer MIX_JSON=%s/mix.json DEV_CUTS=%s/valid.jsonl.gz MODEL_LANGS=de,en GPUS=0 SOUP_CKPTS=${SOUP_CKPTS:-8500,9000,9500,10000} QAT_STEPS=600 OUT_TZF=/work/exports/%s_opendictate-dach-v1-qat.tzf.gz bash /work/hf_train/train/qat_and_export.sh' \
        "$RUN_TAG" "$prep" "$prep" "$prep" "$RUN_TAG"
      ;;
  esac
}

if [[ "$DRY_RUN" -eq 1 ]]; then
  echo "[DRY-RUN] nodes=${NODES_CSV} nnodes=${NNODES} master=${MASTER_ADDR}:${MASTER_PORT} tag=${RUN_TAG}"
  for idx in "${!NODES[@]}"; do
    echo "--- rank ${idx} (${NODES[$idx]}) ---"
    echo "${DOCKER_COMMON[*]} ${IMAGE} bash -lc '... $(build_train_cmd "$idx")'"
  done
  exit 0
fi

PIDS=()
for idx in "${!NODES[@]}"; do
  host="${NODES[$idx]}"
  cname="opendictate-tinyasr-r${idx}"
  train_cmd="$(build_train_cmd "$idx")"
  echo "Launching ${MODE} (tag=${RUN_TAG}) on ${host} (rank ${idx}/${NNODES})..."
  ssh "${REMOTE_USER}@${host}" "
    docker rm -f ${cname} >/dev/null 2>&1 || true
    IB_FLAG=''
    if [ -e /dev/infiniband ]; then IB_FLAG='--device=/dev/infiniband'; fi
    ${DOCKER_COMMON[*]} --name ${cname} \$IB_FLAG ${IMAGE} bash -lc $(printf '%q' "${BOOTSTRAP_SNIPPET}
${train_cmd}")
  " &
  PIDS+=("$!")
done

FAIL=0
for pid in "${PIDS[@]}"; do
  if ! wait "$pid"; then
    FAIL=1
  fi
done
exit "$FAIL"
