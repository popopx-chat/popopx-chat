#!/usr/bin/env bash
# Run a command with the operator's real preset sources swapped into the tracked tree,
# then restore every placeholder byte-identically on exit.
#
# The four files below are the complete set of core sources that carry preset topology
# (hosts, .onion mirrors, server keys, relay short-link keys). Their override copies live
# under local/private-servers/overrides/ (git-ignored, mirrors the repository layout).
# With them swapped in, the nix build compiles the real cluster into libpopopx.so as the
# core's own defaults - the same mechanism scripts/ios/with-prod-overrides.sh gives the
# iOS core. The runtime weak-symbol seam in PresetNodes.hs stays as a second source, but
# correctness no longer depends on it: the seam references are bound statically at link
# time (zero dynamic relocations), so the compiled defaults ARE what the app dials.
#
# usage: core-with-prod-overrides.sh <command> [args...]
#
# The restore is hash-verified on success, failure and interrupt alike. A crash that kills
# this process before the EXIT trap runs leaves the overrides applied; rerunning the script
# (or `git checkout -- <file>`) restores the committed placeholders.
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

if [ $# -eq 0 ]; then
  echo "usage: core-with-prod-overrides.sh <command> [args...]" >&2
  exit 2
fi

for rel in "${FILES[@]}"; do
  if [ ! -f "$OVERRIDES_DIR/$rel" ]; then
    echo "error: missing override $OVERRIDES_DIR/$rel (private tree; a clone does not have it)" >&2
    exit 2
  fi
done

BACKUP_DIR="$(mktemp -d "${TMPDIR:-/tmp}/popopx-core-overrides.XXXXXX")"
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
    echo "restored ${#FILES[@]} core sources to their placeholder state" >&2
  else
    rc=1
  fi
  exit "$rc"
}
trap cleanup EXIT INT TERM

for rel in "${FILES[@]}"; do
  mkdir -p "$BACKUP_DIR/$(dirname "$rel")"
  cp -p "$rel" "$BACKUP_DIR/$rel"
  shasum -a 256 "$rel" | awk '{print $1}' > "$BACKUP_DIR/$rel.sha256"
  cp "$OVERRIDES_DIR/$rel" "$rel"
done
echo "applied ${#FILES[@]} production core overrides from $OVERRIDES_DIR (values withheld)" >&2

"$@"
