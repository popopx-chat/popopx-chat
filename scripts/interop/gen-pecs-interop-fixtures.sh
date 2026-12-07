#!/bin/sh
# Regenerate tests/interop/ from the canonical Embedded C Core.
#
#   ./scripts/interop/gen-pecs-interop-fixtures.sh [embedded-dir]
#
# The generator links against the host build of libpecs.a so every 'PC', 'PR',
# B/K/E and auth-status byte in tests/interop/ comes from the same C code the
# firmware compiles. Deterministic seeds keep the manifest stable.
set -eu

ROOT=$(CDPATH= cd -- "$(dirname -- "$0")/../.." && pwd)
EMB=${1:-${POPOPX_EMBEDDED_DIR:-"$HOME/popopx-chat/popopx-embedded"}}
OUT="$ROOT/tests/interop"

if [ ! -f "$EMB/build-local/libpecs.a" ]; then
    echo "error: $EMB/build-local/libpecs.a missing (build the Embedded host archive first)" >&2
    exit 1
fi
if [ ! -f "$EMB/include/popopx/pecs_credential.h" ]; then
    echo "error: $EMB/include does not look like the Embedded tree" >&2
    exit 1
fi

COMMIT=$(git -C "$EMB" rev-parse HEAD)
TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT

cc -std=gnu99 -O2 -Wall -Wextra \
    -I "$EMB/include" -I "$EMB/examples/interop" \
    "$ROOT/scripts/interop/fixture_gen.c" "$EMB/build-local/libpecs.a" \
    -o "$TMP/fixture_gen"

rm -rf "$OUT"
mkdir -p "$OUT"
"$TMP/fixture_gen" "$OUT" "$COMMIT"

echo "embedded commit: $COMMIT"
echo "fixtures: $OUT"
