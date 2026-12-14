#!/usr/bin/env bash
# Run a build command with the operator's private preset node and ICE (STUN/TURN) lists
# generated into the tracked fallback tables, then restore both placeholders byte-identically.
#
# scripts/preset-nodes/generate.py and scripts/preset-nodes/generate_ice.py are the
# cross-platform obfuscation contracts (the same ones the iOS lane uses). Detection follows
# the iOS wrapper: an explicit POPOPX_PRESET_NODES_ENV or the git-ignored
# local/private-servers/preset-nodes.env triggers --require-env generation; without either,
# the committed example.invalid fallback ships unchanged (CI, open-source clones, F-Droid,
# desktop tests). An injected build must also carry the call relay configuration: the ICE
# table is generated from the operator's iOS Local.xcconfig (POPOPX_ICE_XCCONFIG overrides
# the candidate search) and the build fails instead of shipping a call-broken APK (D2).
#
# usage: with-prod-overrides.sh <command> [args...]
#
# The command runs in the caller's working directory (so `cd apps/multiplatform &&
# ../<this script> ./gradlew ...` behaves like the bare gradle call).
#
# The restore is hash-verified on success, failure and interrupt alike, so the private
# lists never linger in the working tree. A crash that kills this process before the EXIT
# trap runs leaves the generated tables in place; rerunning the script (or
# `git checkout -- <files>`) restores the committed fallbacks.
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"

NODE_GENERATED_FILE="$REPO_ROOT/apps/multiplatform/common/src/commonMain/cpp/presets/PopopxPresetNodesData.generated.c"
ICE_GENERATED_FILE="$REPO_ROOT/apps/multiplatform/common/src/commonMain/cpp/presets/PopopxIceServersData.generated.c"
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
for f in "$NODE_GENERATED_FILE" "$ICE_GENERATED_FILE"; do
  if [ ! -f "$f" ]; then
    echo "error: committed fallback table is missing at $f" >&2
    exit 2
  fi
done

BACKUPS=()
SHAS=()
restore() {
  local rc=$? now b i
  trap - EXIT INT TERM
  for i in "${!BACKUPS[@]}"; do
    b="${BACKUPS[$i]}"
    case "$i" in
      0) f="$NODE_GENERATED_FILE" ;;
      1) f="$ICE_GENERATED_FILE" ;;
    esac
    cp -p "$b" "$f"
    now="$(shasum -a 256 "$f" | awk '{print $1}')"
    if [ "$now" != "${SHAS[$i]}" ]; then
      echo "error: $f did not restore byte-identically (backup left at $b)" >&2
      exit 1
    fi
    rm -f "$b"
  done
  echo "restored 2 files to their placeholder state (nodes sha ${SHAS[0]}, ice sha ${SHAS[1]})" >&2
  exit "$rc"
}
for f in "$NODE_GENERATED_FILE" "$ICE_GENERATED_FILE"; do
  b="$(mktemp "${TMPDIR:-/tmp}/popopx-generated.XXXXXX")"
  cp -p "$f" "$b"
  BACKUPS+=("$b")
  SHAS+=("$(shasum -a 256 "$f" | awk '{print $1}')")
done
trap restore EXIT INT TERM

python3 "$REPO_ROOT/scripts/preset-nodes/generate.py" --env "$NODE_ENV_FILE" --require-env --out "$NODE_GENERATED_FILE"
if ! grep -qE 'popopx_preset_nodes_(smp|xftp)_injected = 1' "$NODE_GENERATED_FILE"; then
  echo "error: $NODE_ENV_FILE injected no kinds (both provenance markers are 0); refusing a silent placeholder build" >&2
  exit 1
fi
echo "generated preset-node obfuscation tables from $NODE_ENV_FILE (values withheld)" >&2

ice_args=("$REPO_ROOT/scripts/preset-nodes/generate_ice.py" --require-env --out "$ICE_GENERATED_FILE")
if [ -n "${POPOPX_ICE_XCCONFIG:-}" ]; then
  ice_args+=(--xcconfig "$POPOPX_ICE_XCCONFIG")
fi
python3 "${ice_args[@]}"
if ! grep -q 'popopx_ice_servers_injected = 1' "$ICE_GENERATED_FILE"; then
  echo "error: the ICE table fell back to the empty placeholder; an injected build must carry the call relay configuration (D2)" >&2
  exit 1
fi
echo "generated ICE (STUN/TURN) obfuscation table (values withheld)" >&2

"$@"
