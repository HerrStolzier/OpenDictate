#!/usr/bin/env bash
# Sync training scripts (and optional rank-local data shards) to levo-1..4.
# Run from the Mac mini (or levo-1) where passwordless SSH to plusultra@levo-* exists.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
REMOTE_USER="${SPARK_USER:-plusultra}"
REMOTE_DIR="${SPARK_WORK_DIR:-/home/${REMOTE_USER}/opendictate-typing-lm}"
DATA_SRC=""

# LAN IPs (1 GbE) for script sync; switchless 200G ring uses 10.20.0-7.x/24.
NODES=(
  "${SPARK_HOST_0:-192.168.178.158}"
  "${SPARK_HOST_1:-192.168.178.160}"
  "${SPARK_HOST_2:-192.168.178.161}"
  "${SPARK_HOST_3:-192.168.178.163}"
)

usage() {
  cat <<'EOF'
Usage: sync_to_sparks.sh [--data-dir /path/to/prepared-shards]

Copies training/dach-typing-lm/*.py and eval_suite_dach.json to all 4 Sparks.
When --data-dir is given, copies ONLY each rank's own shards (*_rank<r>_*.bin)
plus tokenizer.json, manifest.json, LICENSES.md (and val.bin on rank 0).
EOF
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --data-dir)
      DATA_SRC="${2:?missing path after --data-dir}"
      shift 2
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    *)
      echo "Unknown option: $1" >&2
      usage >&2
      exit 2
      ;;
  esac
done

for rank in 0 1 2 3; do
  host="${NODES[$rank]}"
  echo "==> Syncing code to rank ${rank} (${REMOTE_USER}@${host}:${REMOTE_DIR})"
  ssh "${REMOTE_USER}@${host}" "mkdir -p '${REMOTE_DIR}/code' '${REMOTE_DIR}/data' '${REMOTE_DIR}/out'"
  rsync -az --delete \
    --include='*.py' \
    --include='eval_suite_dach.json' \
    --include='README.md' \
    --include='spark-ring/' \
    --include='spark-ring/*.sh' \
    --exclude='*' \
    "${SCRIPT_DIR}/" "${REMOTE_USER}@${host}:${REMOTE_DIR}/code/"

  if [[ -n "$DATA_SRC" ]]; then
    echo "==> Syncing rank-${rank} shards from ${DATA_SRC}"
    rsync -az \
      --include="*_rank${rank}_*.bin" \
      --include='tokenizer.json' \
      --include='manifest.json' \
      --include='LICENSES.md' \
      --exclude='*' \
      "${DATA_SRC%/}/" "${REMOTE_USER}@${host}:${REMOTE_DIR}/data/"
    if [[ "$rank" -eq 0 && -f "${DATA_SRC%/}/val.bin" ]]; then
      rsync -az "${DATA_SRC%/}/val.bin" "${REMOTE_USER}@${host}:${REMOTE_DIR}/data/val.bin"
    fi
  fi
done

echo "Sync complete across all 4 Sparks."
