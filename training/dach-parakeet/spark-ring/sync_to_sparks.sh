#!/usr/bin/env bash
# Sync Parakeet-DACH training scripts (and optional rank-local audio shards) to levo-1..4.
# Run from the Mac mini (or levo-1) where passwordless SSH to plusultra@levo-* exists.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
REMOTE_USER="${SPARK_USER:-plusultra}"
REMOTE_DIR="${SPARK_PARAKEET_DIR:-/home/${REMOTE_USER}/opendictate-parakeet-dach}"
DATA_SRC=""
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
Usage: sync_to_sparks.sh [--data-dir /path/to/prepared] [--dry-run]

Copies training/dach-parakeet/*.py, README.md, and spark-ring/*.sh to all 4 Sparks.
When --data-dir is given, copies ONLY each rank's own train_rank<r>.jsonl and
audio/rank<r>/ plus shared val.jsonl, audio/val/, manifest_summary.json, LICENSES.md.
EOF
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --data-dir)
      DATA_SRC="${2:?missing path after --data-dir}"
      shift 2
      ;;
    --dry-run)
      DRY_RUN=1
      shift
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
  if [[ "$DRY_RUN" -eq 1 ]]; then
    echo "=== [dry-run] sync code -> rank ${rank} (${REMOTE_USER}@${host}:${REMOTE_DIR}/code/) ==="
    if [[ -n "$DATA_SRC" ]]; then
      echo "=== [dry-run] sync rank-${rank} audio + manifests from ${DATA_SRC} -> ${REMOTE_DIR}/data/ ==="
    fi
    continue
  fi

  echo "==> Syncing Parakeet code to rank ${rank} (${REMOTE_USER}@${host}:${REMOTE_DIR})"
  ssh "${REMOTE_USER}@${host}" "mkdir -p '${REMOTE_DIR}/code' '${REMOTE_DIR}/data/audio/rank${rank}' '${REMOTE_DIR}/data/audio/val' '${REMOTE_DIR}/out' '${REMOTE_DIR}/.hf-cache'"
  rsync -az --delete \
    --include='*.py' \
    --include='README.md' \
    --include='spark-ring/' \
    --include='spark-ring/*.sh' \
    --exclude='*' \
    "${SCRIPT_DIR}/" "${REMOTE_USER}@${host}:${REMOTE_DIR}/code/"

  if [[ -n "$DATA_SRC" ]]; then
    echo "==> Syncing rank-${rank} audio + manifests from ${DATA_SRC}"
    rsync -az \
      "${DATA_SRC%/}/train_rank${rank}.jsonl" \
      "${DATA_SRC%/}/val.jsonl" \
      "${DATA_SRC%/}/manifest_summary.json" \
      "${DATA_SRC%/}/LICENSES.md" \
      "${REMOTE_USER}@${host}:${REMOTE_DIR}/data/"
    rsync -az "${DATA_SRC%/}/audio/rank${rank}/" "${REMOTE_USER}@${host}:${REMOTE_DIR}/data/audio/rank${rank}/"
    rsync -az "${DATA_SRC%/}/audio/val/" "${REMOTE_USER}@${host}:${REMOTE_DIR}/data/audio/val/"
  fi
done

if [[ "$DRY_RUN" -eq 0 ]]; then
  echo "Parakeet sync complete across all 4 Sparks."
fi
