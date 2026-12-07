#!/usr/bin/env bash
# Build libpopopx-mnn.dylib — the self-contained MNN LLM runtime behind PopopxMnnJni.
#
# The shim (common/src/commonMain/cpp/desktop/mnn/popopx_mnn_jni.cpp) plus MNN's static
# libraries are linked into one dylib so the app carries exactly one extra file, which
# desktop/build.gradle.kts injects into Contents/app/resources before signing the bundle.
#
# usage: scripts/desktop/build-mnn-mac.sh [MNN_SOURCE_DIR] [CMake_BUILD_DIR]
#   defaults: /tmp/mnnbuild/MNN-3.6.2 and /tmp/mnnbuild/build
#   the source tree is the GitHub tag archive (MNN-3.6.2), fetched separately.
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
MNN_SRC="${1:-/tmp/mnnbuild/MNN-3.6.2}"
BUILD_DIR="${2:-/tmp/mnnbuild/build}"
ARCH="$(uname -m)"

if [ "$ARCH" != "arm64" ]; then
  echo "error: this script targets Apple Silicon (arm64); got $ARCH" >&2
  exit 2
fi
if [ ! -f "$MNN_SRC/transformers/llm/engine/include/llm/llm.hpp" ]; then
  echo "error: MNN source missing at $MNN_SRC (expected the 3.6.2 tag archive)" >&2
  exit 2
fi

echo "== configure MNN (Metal + LLM, static)"
cmake -S "$MNN_SRC" -B "$BUILD_DIR" \
  -DCMAKE_BUILD_TYPE=Release \
  -DMNN_BUILD_LLM=ON \
  -DMNN_METAL=ON \
  -DMNN_BUILD_SHARED_LIBS=OFF \
  -DMNN_BUILD_DEMO=OFF \
  -DMNN_BUILD_TEST=OFF \
  -DMNN_BUILD_TOOLS=OFF \
  -DMNN_BUILD_QUANTOOLS=OFF \
  -DMNN_BUILD_CONVERTER=OFF

echo "== build MNN"
cmake --build "$BUILD_DIR" -j "$(sysctl -n hw.ncpu)"

# With MNN_SEP_BUILD=OFF (the default) the top-level build folds the Express and LLM-engine
# objects into libMNN.a itself — llm_demo links nothing else. Guard that shape, not filenames
# of archives that never exist in this configuration.
CORE_LIB="$(find "$BUILD_DIR" -maxdepth 1 -name 'libMNN.a' | head -1)"
if [ -z "$CORE_LIB" ] || [ ! -f "$CORE_LIB" ]; then
  echo "error: expected static library missing under $BUILD_DIR (core=$CORE_LIB)" >&2
  exit 3
fi
if ! ar t "$CORE_LIB" | grep -qx 'llm.cpp.o' || ! ar t "$CORE_LIB" | grep -qx 'Expr.cpp.o'; then
  echo "error: $CORE_LIB does not carry the LLM engine objects (SEP_BUILD off shape expected)" >&2
  exit 3
fi

CPP_DIR="$REPO_ROOT/apps/multiplatform/common/src/commonMain/cpp/desktop"
OUT_DIR="$CPP_DIR/libs/mac-aarch64"
OUT="$OUT_DIR/libpopopx-mnn.dylib"
mkdir -p "$OUT_DIR"

echo "== link $OUT"
# JNI headers are vendored in the repo (desktop/include) because find_package(JNI) does not
# work in this build; the Unix jni_md.h lives next to them.
clang++ -O2 -std=c++17 -fPIC -dynamiclib \
  -I"$CPP_DIR/include" -I"$CPP_DIR/include/unix" \
  -I"$MNN_SRC/include" \
  -I"$MNN_SRC/transformers/llm/engine/include" \
  "$CPP_DIR/mnn/popopx_mnn_jni.cpp" \
  "$CORE_LIB" \
  -framework Metal -framework MetalPerformanceShaders \
  -framework Foundation -framework CoreGraphics -framework CoreVideo \
  -framework QuartzCore -framework Accelerate \
  -lz \
  -Wl,-install_name,libpopopx-mnn.dylib \
  -o "$OUT"

# Dylibs inside the bundle are ad-hoc signed, matching libapp-lib.dylib and the Haskell set.
codesign --force --sign - "$OUT"

echo "== verify"
# Capture first, grep after: under `set -o pipefail` a `grep -q` that exits at its first match
# SIGPIPEs the producer and turns a successful pipeline red.
SYMS="$(nm -gU "$OUT")"
for entry in nativeCreate nativeGenerate; do
  case "$SYMS" in
    *"_Java_chat_popopx_desktop_localai_PopopxMnnJni_$entry"*) ;;
    *) echo "error: $entry symbol missing from $OUT" >&2; exit 4 ;;
  esac
done
LINKS="$(otool -L "$OUT" | tail -n +3)"
FOREIGN="$(printf '%s\n' "$LINKS" | grep -Ev '^[[:space:]]*/usr/lib/|^[[:space:]]*/System/' || true)"
if [ -n "$FOREIGN" ]; then
  echo "error: $OUT links a non-system library:" >&2
  otool -L "$OUT" >&2
  exit 5
fi
SIZE=$(stat -f%z "$OUT")
if [ "$SIZE" -lt 1000000 ]; then
  echo "error: $OUT is implausibly small ($SIZE B)" >&2
  exit 6
fi
echo "ok: $OUT ($SIZE B, $(lipo -archs "$OUT"))"
