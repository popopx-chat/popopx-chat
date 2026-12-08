#!/bin/sh
# Regenerate tests/interop/credential-uri/ from the Embedded C Core.
#
#   ./scripts/interop/gen-cred-uri-fixtures.sh [embedded-dir]
#
# Builds libpecs.a out of tree (never touches the checkout's build dirs),
# then links scripts/interop/cred_uri_gen.c against it. The archive digest
# goes into the manifest so the oracle is auditable. Only
# tests/interop/credential-uri/ is replaced; every other corpus is left
# exactly as it is.
set -eu

ROOT=$(CDPATH= cd -- "$(dirname -- "$0")/../.." && pwd)
EMB=${1:-${POPOPX_EMBEDDED_DIR:-"$HOME/popopx-chat/popopx-embedded"}}
OUT="$ROOT/tests/interop/credential-uri"

if [ ! -f "$EMB/include/popopx/pecs_pairing.h" ]; then
    echo "error: $EMB does not look like the Embedded tree" >&2
    exit 1
fi

COMMIT=$(git -C "$EMB" rev-parse HEAD)
TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT

cmake -S "$EMB" -B "$TMP/build" \
    -DPECS_BUILD_TESTS=OFF -DPECS_BUILD_TOOLS=OFF >/dev/null
ZERO_AR_DATE=1 cmake --build "$TMP/build" --target pecs -j 8 >/dev/null
ORACLE_SHA=$(shasum -a 256 "$TMP/build/libpecs.a" | cut -d' ' -f1)

cc -std=gnu99 -O2 -Wall -Wextra \
    -I "$EMB/include" \
    "$ROOT/scripts/interop/cred_uri_gen.c" "$TMP/build/libpecs.a" \
    -o "$TMP/cred_uri_gen"

rm -rf "$OUT"
mkdir -p "$OUT"
"$TMP/cred_uri_gen" "$OUT" "$COMMIT" "$ORACLE_SHA"

echo "embedded commit: $COMMIT"
echo "oracle sha256:   $ORACLE_SHA"
echo "fixtures:        $OUT"
