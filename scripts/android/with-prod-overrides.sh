#!/usr/bin/env bash
# Run a build command with the operator's private preset node lists generated into
# the tracked fallback table, then restore the placeholder byte-identically on exit.
#
# scripts/preset-nodes/generate.py is the cross-platform obfuscation contract (the
# same one the iOS lane uses). Detection follows the iOS wrapper: an explicit
# POPOPX_PRESET_NODES_ENV or the git-ignored local/private-servers/preset-nodes.env
# triggers --require-env generation; without either, the committed example.invalid
# fallback ships unchanged (CI, open-source clones, F-Droid, desktop tests).
#
# usage: with-prod-overrides.sh <command> [args...]
#
# The command runs in the caller's working directory (so `cd apps/multiplatform &&
# ../<this script> ./gradlew ...` behaves like the bare gradle call).
#
# The restore is hash-verified on success, failure and interrupt alike, so the
# private node lists never linger in the working tree. A crash that kills this
# process before the EXIT trap runs leaves the generated table in place; rerunning
# the script (or `git checkout -- <file>`) restores the committed fallback.
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"

GENERATED_FILE="$REPO_ROOT/apps/multiplatform/common/src/commonMain/cpp/presets/PopopxPresetNodesData.generated.c"
NODE_ENV_FILE="${POPOPX_PRESET_NODES_ENV:-$REPO_ROOT/local/private-servers/preset-nodes.env}"

if [ $# -eq 0 ]; then
  echo "usage: with-prod-overrides.sh <command> [args...]" >&2
  exit 2
fi

if [ -z "${POPOPX_PRESET_NODES_ENV:-}" ] && [ ! -f "$NODE_ENV_FILE" ]; then
  echo "preset nodes: no private env, keeping the committed example.invalid fallback" >&2
  exec "$@"
fi

if [ ! -f "$NODE_ENV_FILE" ]; then
  echo "error: POPOPX_PRESET_NODES_ENV points at missing $NODE_ENV_FILE" >&2
  exit 2
fi
if [ ! -f "$GENERATED_FILE" ]; then
  echo "error: committed fallback table is missing at $GENERATED_FILE" >&2
  exit 2
fi

BACKUP="$(mktemp "${TMPDIR:-/tmp}/popopx-preset-nodes.XXXXXX")"
cp -p "$GENERATED_FILE" "$BACKUP"
EXPECTED_SHA="$(shasum -a 256 "$GENERATED_FILE" | awk '{print $1}')"

restore() {
  local rc=$?
  trap - EXIT INT TERM
  cp -p "$BACKUP" "$GENERATED_FILE"
  local now
  now="$(shasum -a 256 "$GENERATED_FILE" | awk '{print $1}')"
  if [ "$now" != "$EXPECTED_SHA" ]; then
    echo "error: $GENERATED_FILE did not restore byte-identically (backup left at $BACKUP)" >&2
    exit 1
  fi
  rm -f "$BACKUP"
  echo "restored 1 file to its placeholder state ($GENERATED_FILE, sha $now)" >&2
  exit "$rc"
}
trap restore EXIT INT TERM

python3 "$REPO_ROOT/scripts/preset-nodes/generate.py" --env "$NODE_ENV_FILE" --require-env --out "$GENERATED_FILE"
if ! grep -qE 'popopx_preset_nodes_(smp|xftp)_injected = 1' "$GENERATED_FILE"; then
  echo "error: $NODE_ENV_FILE injected no kinds (both provenance markers are 0); refusing a silent placeholder build" >&2
  exit 1
fi
echo "generated preset-node obfuscation tables from $NODE_ENV_FILE (values withheld)" >&2

"$@"
