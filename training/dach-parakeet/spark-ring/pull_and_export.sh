#!/usr/bin/env bash
# Pull a finished Parakeet-DACH .nemo checkpoint from levo-1 onto the Mac mini
# into a new local directory (never overwrites an existing non-empty folder)
# and print the exact post-training benchmark & dual drop-in export commands.
set -euo pipefail

REMOTE_USER="${SPARK_USER:-plusultra}"
REMOTE_HOST="${SPARK_HOST_0:-levo-1}"
REMOTE_DIR="${SPARK_PARAKEET_DIR:-/home/${REMOTE_USER}/opendictate-parakeet-dach}"
RUN_NAME="${SPARK_RUN_NAME:-full}"
OUT_DIR="${HOME}/opendictate-models/parakeet-dach-v1"
DRY_RUN=0

usage() {
  cat <<'EOF'
Usage: pull_and_export.sh [--out-dir /path/to/new/dir] [--host levo-1] [--run full] [--dry-run]

Copies best.nemo, train_summary.json, and LICENSES.md from the Spark rank-0 node
into a new local directory, then prints the benchmark and dual drop-in export commands
(Linux/Windows/Android 4-file per-channel INT8 ONNX + Apple FluidAudio Core ML).
EOF
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --out-dir) OUT_DIR="${2:?missing path after --out-dir}"; shift 2 ;;
    --host) REMOTE_HOST="${2:?missing host after --host}"; shift 2 ;;
    --run) RUN_NAME="${2:?missing run name after --run}"; shift 2 ;;
    --dry-run) DRY_RUN=1; shift ;;
    -h|--help) usage; exit 0 ;;
    *) echo "Unknown option: $1" >&2; usage >&2; exit 2 ;;
  esac
done

if [[ "$DRY_RUN" -eq 0 && -d "$OUT_DIR" ]] && [[ -n "$(ls -A "$OUT_DIR" 2>/dev/null)" ]]; then
  echo "error: output directory already exists and is non-empty: ${OUT_DIR}" >&2
  exit 2
fi

PULL_CMD=$(cat <<EOF
mkdir -p '${OUT_DIR}'
rsync -avz --progress \
  '${REMOTE_USER}@${REMOTE_HOST}:${REMOTE_DIR}/out/${RUN_NAME}/best.nemo' \
  '${REMOTE_USER}@${REMOTE_HOST}:${REMOTE_DIR}/out/${RUN_NAME}/train_summary.json' \
  '${REMOTE_USER}@${REMOTE_HOST}:${REMOTE_DIR}/data/LICENSES.md' \
  '${OUT_DIR}/'
EOF
)

if [[ "$DRY_RUN" -eq 1 ]]; then
  echo "=== [dry-run] pull command ==="
  echo "$PULL_CMD"
  exit 0
fi

eval "$PULL_CMD"

cat <<EOF

Pull complete: ${OUT_DIR}

Next — benchmark best.nemo on the Step 3 DACH eval manifests (levo-1 GPU):
  python3 training/dach-parakeet/benchmark_parakeet.py \\
    --manifest ~/opendictate-parakeet-eval/dach_manifest.jsonl \\
    --backend nemo --model '${OUT_DIR}/best.nemo' \\
    --output '${OUT_DIR}/eval_parakeet_dach.json'

Next — export dual drop-in bundles (per-channel INT8 ONNX + Apple FluidAudio Core ML):
  python3 training/dach-parakeet/export_parakeet.py \\
    --nemo '${OUT_DIR}/best.nemo' \\
    --fp32-onnx-dir '${OUT_DIR}/onnx_fp32' \\
    --mobius-dir ~/src/mobius \\
    --out '${OUT_DIR}/release_bundle'
EOF
