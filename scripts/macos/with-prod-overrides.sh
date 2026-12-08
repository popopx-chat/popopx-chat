#!/usr/bin/env bash
# Run a command with the production preset-node tables patched in, then put the
# tracked placeholder back on exit — success, failure and interrupt alike.
#
# The public repository carries the deterministic example.invalid fallback in
# apps/multiplatform/common/src/commonMain/cpp/PopopxPresetNodesData.generated.c.
# When POPOPX_PRESET_NODES_ENV points at a git-ignored env file (or the default
# local/private-servers/preset-nodes.env exists), scripts/preset-nodes/generate.py
# rewrites that tracked file in place before the command runs. The cleanup trap
# restores the pre-build bytes from a hash-verified backup, so the working tree
# never keeps the private hosts after the run.
#
# usage: with-prod-overrides.sh <command> [args...]
#
# A crash that kills this process without letting the EXIT trap run leaves the
# private tables applied; rerunning the script (or `git checkout -- <file>`)
# restores the committed placeholder.
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$REPO_ROOT"

GENERATED_FILE="apps/multiplatform/common/src/commonMain/cpp/PopopxPresetNodesData.generated.c"
NODE_ENV_FILE="${POPOPX_PRESET_NODES_ENV:-local/private-servers/preset-nodes.env}"

if [ "$#" -eq 0 ]; then
  echo "usage: $0 <command> [args...]" >&2
  exit 2
fi

BACKUP_DIR="$(mktemp -d "${TMPDIR:-/tmp}/popopx-macos-preset-nodes.XXXXXX")"
REGENERATED_NODES=0
cleanup() {
  local rc=$?
  local restore_failed=0
  if [ "$REGENERATED_NODES" -eq 1 ]; then
    cp -p "$BACKUP_DIR/placeholder.c" "$GENERATED_FILE"
    local now expected
    now="$(shasum -a 256 "$GENERATED_FILE" | awk '{print $1}')"
    expected="$(cat "$BACKUP_DIR/placeholder.sha256")"
    if [ "$now" != "$expected" ]; then
      echo "error: $GENERATED_FILE did not restore byte-identically (left the backup at $BACKUP_DIR/placeholder.c)" >&2
      restore_failed=1
    else
      # The build tools shipped with macOS compare mtimes at whole-second
      # granularity, so a file restored in the same second as the private
      # build's objects would look unchanged and those objects (with the
      # private tables compiled in) would be reused. Stamp it one second
      # ahead so the next build must recompile from the restored bytes.
      touch -t "$(date -v+1S '+%Y%m%d%H%M.%S')" "$GENERATED_FILE"
    fi
  fi
  if [ "$restore_failed" -eq 0 ]; then
    rm -rf "$BACKUP_DIR"
    if [ "$REGENERATED_NODES" -eq 1 ]; then
      echo "restored the preset-nodes data file to its placeholder state" >&2
    fi
  else
    rc=1
  fi
  exit "$rc"
}
trap cleanup EXIT

if [ -n "${POPOPX_PRESET_NODES_ENV:-}" ] || [ -f "$NODE_ENV_FILE" ]; then
  cp -p "$GENERATED_FILE" "$BACKUP_DIR/placeholder.c"
  shasum -a 256 "$GENERATED_FILE" | awk '{print $1}' > "$BACKUP_DIR/placeholder.sha256"
  python3 scripts/preset-nodes/generate.py --env "$NODE_ENV_FILE" --require-env --out "$GENERATED_FILE"
  REGENERATED_NODES=1
  echo "generated preset-node obfuscation tables from $NODE_ENV_FILE" >&2
fi

"$@"
