#!/usr/bin/env bash
# Build the desktop Haskell core (macOS dylib bundle) with the operator's real
# cluster compiled in.
#
# Mirrors scripts/ios/build-local-prod-libs.sh: the tracked sources carry
# placeholder hosts only; the real values live in the git-ignored
# local/private-servers/overrides/ tree. This script swaps the Haskell sources
# for their overrides for the duration of scripts/desktop/build-lib-mac.sh and
# restores the placeholders afterwards (hash-verified, on success and failure
# alike), so the working tree never keeps the real values.
#
# Only the Haskell sources are swapped: the desktop library build never reads
# apps/ios paths, and those belong to a separate lane.
#
# usage: build-local-prod-libs.sh [-- <build-lib-mac.sh args>]
#   default command: bash scripts/desktop/build-lib-mac.sh
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$REPO_ROOT"

OVERRIDES_DIR="local/private-servers/overrides"
FILES=(
  "src/Popopx/Chat/Operators/Presets.hs"
  "src/Popopx/Chat/Library/Commands.hs"
  "src/Popopx/Chat/Library/Internal.hs"
  "src/Popopx/Chat/Terminal.hs"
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

export PATH="${HOME}/.ghcup/bin:${PATH}"

BACKUP_DIR="$(mktemp -d "${TMPDIR:-/tmp}/popopx-prod-overrides.XXXXXX")"
cleanup() {
  local rc=$?
  local restore_failed=0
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
  if [ "$restore_failed" -eq 0 ]; then
    rm -rf "$BACKUP_DIR"
    echo "restored ${#FILES[@]} files to their placeholder state" >&2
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

if [ "$#" -gt 0 ]; then
  "$@"
else
  bash scripts/desktop/build-lib-mac.sh
fi
