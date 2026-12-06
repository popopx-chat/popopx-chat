#!/bin/sh
#
# mesh-vectors.sh — verify the frozen cross-platform mesh vectors with the MeshVec tool.
#
#   scripts/ios/mesh-vectors.sh [path-to-PopopxMeshSwiftVectors.kt]
#
# Builds the MeshVec executable once and runs it against the Kotlin freeze. Exit status is the
# tool's: 0 means every row was re-derived and matched, nonzero means drift (or a build failure).
# No network is needed; the proxies are unset so a local `swift build` never tries one.
#
set -eu

SCRIPT_DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
REPO_ROOT=$(CDPATH= cd -- "$SCRIPT_DIR/../.." && pwd)

KOTLIN_PATH=${1:-"$REPO_ROOT/apps/multiplatform/common/src/desktopTest/kotlin/chat/popopx/app/mesh/PopopxMeshSwiftVectors.kt"}
PACKAGE_PATH="$REPO_ROOT/apps/ios/PopopxMeshKit"
TOOL="$PACKAGE_PATH/.build/debug/MeshVec"

unset ALL_PROXY HTTP_PROXY HTTPS_PROXY http_proxy https_proxy

if [ ! -f "$KOTLIN_PATH" ]; then
    echo "mesh-vectors: no such vector file: $KOTLIN_PATH" >&2
    exit 2
fi

swift build --package-path "$PACKAGE_PATH" --product MeshVec

exec "$TOOL" --check "$KOTLIN_PATH"
