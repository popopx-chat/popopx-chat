#!/usr/bin/env bash
# Run a command with the real production cluster patched into the tracked sources,
# then put every placeholder back on exit.
#
# The public repository carries placeholder hosts only. The real values (domains,
# .onion mirrors, server keys, link keys) live in local/private-servers/overrides/,
# a git-ignored tree that mirrors the repository layout. This script swaps each
# listed file for its override, runs the command, and restores the placeholder
# from a hash-verified backup — on success, on failure and on interrupt alike —
# so the working tree never keeps the real values after the run.
#
# usage: with-prod-overrides.sh <command> [args...]
#
# A crash that kills this process without letting the EXIT trap run leaves the
# overrides applied; rerunning the script (or `git checkout -- <file>`) restores
# the committed placeholders.
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$REPO_ROOT"

OVERRIDES_DIR="local/private-servers/overrides"

# Every tracked file that carries injected values.
FILES=(
  "src/Popopx/Chat/Operators/Presets.hs"
  "src/Popopx/Chat/Library/Commands.hs"
  "src/Popopx/Chat/Library/Internal.hs"
  "src/Popopx/Chat/Terminal.hs"
  "apps/ios/POPOPX (iOS).entitlements"
  "apps/ios/POPOPX (iOS) Release.entitlements"
  "apps/ios/Shared/Features/ServerConfigSync/PopopxServerConfigSignalHandler.swift"
)

if [ ! -d "$OVERRIDES_DIR" ]; then
  echo "error: $OVERRIDES_DIR is missing." >&2
  echo "       It is git-ignored and holds the operator's real cluster; a clone does not have it." >&2
  exit 2
fi

for rel in "${FILES[@]}"; do
  if [ ! -f "$OVERRIDES_DIR/$rel" ]; then
    echo "error: missing override $OVERRIDES_DIR/$rel" >&2
    exit 2
  fi
done

BACKUP_DIR="$(mktemp -d "${TMPDIR:-/tmp}/popopx-prod-overrides.XXXXXX")"
GENERATED_FILE="apps/ios/POPOPXChat/PopopxPresetNodesData.generated.c"
REGENERATED_NODES=0
cleanup() {
  local rc=$?
  local restore_failed=0
  local restored=${#FILES[@]}
  for rel in "${FILES[@]}"; do
    cp -p "$BACKUP_DIR/$rel" "$rel"
    local now expected
    now="$(shasum -a 256 "$rel" | awk '{print $1}')"
    expected="$(cat "$BACKUP_DIR/$rel.sha256")"
    if [ "$now" != "$expected" ]; then
      echo "error: $rel did not restore byte-identically (left the backup at $BACKUP_DIR/$rel)" >&2
      restore_failed=1
    fi
  done
  if [ "$REGENERATED_NODES" -eq 1 ]; then
    cp -p "$BACKUP_DIR/$GENERATED_FILE" "$GENERATED_FILE"
    local now expected
    now="$(shasum -a 256 "$GENERATED_FILE" | awk '{print $1}')"
    expected="$(cat "$BACKUP_DIR/$GENERATED_FILE.sha256")"
    if [ "$now" != "$expected" ]; then
      echo "error: $GENERATED_FILE did not restore byte-identically (left the backup at $BACKUP_DIR/$GENERATED_FILE)" >&2
      restore_failed=1
    fi
    restored=$((restored + 1))
  fi
  if [ "$restore_failed" -eq 0 ]; then
    rm -rf "$BACKUP_DIR"
    echo "restored $restored files to their placeholder state" >&2
  else
    rc=1
  fi
  exit "$rc"
}
trap cleanup EXIT

for rel in "${FILES[@]}"; do
  mkdir -p "$BACKUP_DIR/$(dirname "$rel")"
  cp -p "$rel" "$BACKUP_DIR/$rel"
  shasum -a 256 "$rel" | awk '{print $1}' > "$BACKUP_DIR/$rel.sha256"
  cp "$OVERRIDES_DIR/$rel" "$rel"
done
echo "applied ${#FILES[@]} production overrides from $OVERRIDES_DIR" >&2

# Preset node lists ride the build-time obfuscator instead of a file swap: the
# env file feeds scripts/preset-nodes/generate.py and the generated C is put
# back on exit. An unset POPOPX_PRESET_NODES_ENV with no private env file keeps
# the committed example.invalid fallback tables.
NODE_ENV_FILE="${POPOPX_PRESET_NODES_ENV:-local/private-servers/preset-nodes.env}"
if [ -n "${POPOPX_PRESET_NODES_ENV:-}" ] || [ -f "$NODE_ENV_FILE" ]; then
  mkdir -p "$BACKUP_DIR/$(dirname "$GENERATED_FILE")"
  cp -p "$GENERATED_FILE" "$BACKUP_DIR/$GENERATED_FILE"
  shasum -a 256 "$GENERATED_FILE" | awk '{print $1}' > "$BACKUP_DIR/$GENERATED_FILE.sha256"
  python3 scripts/preset-nodes/generate.py --env "$NODE_ENV_FILE" --require-env --out "$GENERATED_FILE"
  REGENERATED_NODES=1
  echo "generated preset-node obfuscation tables from $NODE_ENV_FILE" >&2
fi

"$@"
