#!/usr/bin/env bash
# Run a build command with the operator's private preset node and ICE (STUN/TURN) lists
# generated into the tracked fallback tables, then restore both placeholders byte-identically.
#
# scripts/preset-nodes/generate.py and scripts/preset-nodes/generate_ice.py are the
# cross-platform obfuscation contracts (the same ones the iOS lane uses). Node and ICE
# injection are detected independently: an explicit POPOPX_PRESET_NODES_ENV or the
# git-ignored local/private-servers/preset-nodes.env enables preset-node generation, and
# an explicit POPOPX_ICE_XCCONFIG or a candidate Local.xcconfig enables ICE generation.
# Without either kind, the committed fallback ships unchanged (CI, open-source clones,
# F-Droid, desktop tests). Injected preset nodes still require the call relay table (D2),
# so a node-injected build without an ICE config fails instead of shipping call-broken.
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

source "$REPO_ROOT/scripts/android/preset-core-gate.sh"
ICE_CONFIG_FILE="$(popopx_ice_config_path)"
if [ -n "${POPOPX_ICE_XCCONFIG:-}" ] && [ ! -f "$ICE_CONFIG_FILE" ]; then
  echo "error: POPOPX_ICE_XCCONFIG points at missing $ICE_CONFIG_FILE" >&2
  exit 2
fi

NODE_INJECT=0
if [ -n "${POPOPX_PRESET_NODES_ENV:-}" ] || [ -f "$NODE_ENV_FILE" ]; then
  NODE_INJECT=1
fi
if [ "$NODE_INJECT" -eq 1 ] && [ ! -f "$NODE_ENV_FILE" ]; then
  echo "error: POPOPX_PRESET_NODES_ENV points at missing $NODE_ENV_FILE" >&2
  exit 2
fi
ICE_INJECT=0
if [ -n "$ICE_CONFIG_FILE" ]; then
  if [ ! -f "$ICE_CONFIG_FILE" ]; then
    echo "error: ICE config candidate is missing at $ICE_CONFIG_FILE" >&2
    exit 2
  fi
  ICE_INJECT=1
fi
if [ "$NODE_INJECT" -eq 1 ] && [ "$ICE_INJECT" -eq 0 ]; then
  echo "error: injected preset nodes require a call relay ICE config (D2); set POPOPX_ICE_XCCONFIG or provide Local.xcconfig" >&2
  exit 1
fi

if [ "$NODE_INJECT" -eq 0 ] && [ "$ICE_INJECT" -eq 0 ]; then
  echo "preset nodes: no private env, keeping the committed example.invalid fallback" >&2
  echo "ICE (STUN/TURN): no operator config, keeping the committed empty fallback" >&2
  exec "$@"
fi
if [ "$NODE_INJECT" -eq 0 ]; then
  echo "preset nodes: no private env, keeping the committed example.invalid fallback" >&2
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

if [ "$NODE_INJECT" -eq 1 ]; then
  python3 "$REPO_ROOT/scripts/preset-nodes/generate.py" --env "$NODE_ENV_FILE" --require-env --out "$NODE_GENERATED_FILE"
  if ! grep -qE 'popopx_preset_nodes_(smp|xftp)_injected = 1' "$NODE_GENERATED_FILE"; then
    echo "error: $NODE_ENV_FILE injected no kinds (both provenance markers are 0); refusing a silent placeholder build" >&2
    exit 1
  fi
  echo "generated preset-node obfuscation tables from $NODE_ENV_FILE (values withheld)" >&2
fi

if [ "$ICE_INJECT" -eq 1 ]; then
  python3 "$REPO_ROOT/scripts/preset-nodes/generate_ice.py" \
    --xcconfig "$ICE_CONFIG_FILE" --require-env --out "$ICE_GENERATED_FILE"
  if ! grep -q 'popopx_ice_servers_injected = 1' "$ICE_GENERATED_FILE"; then
    echo "error: the ICE table fell back to the empty placeholder; the operator ICE config must inject a relay table (D2)" >&2
    exit 1
  fi
  echo "generated ICE (STUN/TURN) obfuscation table (values withheld)" >&2
fi

"$@"
