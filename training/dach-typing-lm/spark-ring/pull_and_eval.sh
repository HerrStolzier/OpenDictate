#!/usr/bin/env bash
# Pull a finished OpenDictate-DE-38M checkpoint from levo-1 onto the Mac mini
# into a new local directory (never overwrites an existing non-empty folder)
# and print the exact offline eval & Core ML / ONNX export commands.
set -euo pipefail

REMOTE_USER="${SPARK_USER:-plusultra}"
REMOTE_HOST="${SPARK_HOST_0:-levo-1}"
REMOTE_DIR="${SPARK_WORK_DIR:-/home/${REMOTE_USER}/opendictate-typing-lm}"
RUN_NAME="${SPARK_RUN_NAME:-full}"
OUT_DIR="${HOME}/opendictate-models/de-38m-v1"
DRY_RUN=0

usage() {
  cat <<'EOF'
Usage: pull_and_eval.sh [--out-dir /path/to/new/dir] [--host levo-1] [--run full] [--dry-run]

Copies final.pt (or latest.pt if final.pt is absent), tokenizer.json,
manifest.json, and LICENSES.md from the Spark rank-0 node into a new local
directory, then prints the exact eval_dach.py and export_models.py commands.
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
  '${REMOTE_USER}@${REMOTE_HOST}:${REMOTE_DIR}/out/${RUN_NAME}/final.pt' \
  '${REMOTE_USER}@${REMOTE_HOST}:${REMOTE_DIR}/data/tokenizer.json' \
  '${REMOTE_USER}@${REMOTE_HOST}:${REMOTE_DIR}/data/manifest.json' \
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

Next — evaluate on held-out DACH suite:
  python3 training/dach-typing-lm/eval_dach.py \\
    --checkpoint '${OUT_DIR}/final.pt' \\
    --tokenizer '${OUT_DIR}/tokenizer.json' \\
    --output '${OUT_DIR}/eval_v1.json'

Next — export for iOS (Core ML fp16) & Android (ONNX int8):
  python3 training/dach-typing-lm/export_models.py \\
    --checkpoint '${OUT_DIR}/final.pt' \\
    --tokenizer '${OUT_DIR}/tokenizer.json' \\
    --licenses '${OUT_DIR}/LICENSES.md' \\
    --out '${OUT_DIR}/export'
EOF
