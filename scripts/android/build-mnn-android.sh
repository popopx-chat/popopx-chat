#!/usr/bin/env bash
# build-mnn-android.sh — produces libpopopx-mnn.so for arm64-v8a: the MNN 3.6.2 LLM engine
# (Vulkan + OpenCL + CPU backends) linked with the JNI shim in
# apps/multiplatform/common/src/commonMain/cpp/android/mnn/popopx_mnn_jni.cpp.
#
# The artifact is gitignored; an APK built without this script is a rules-only build and says so
# in the UI (DORMANT_BRIDGE). After building, arm the packaging with the one-line guard documented
# in apps/multiplatform/common/src/commonMain/cpp/android/mnn/CMakeLists.txt.
#
# NOT executed by the change that added this script, nor by the 3.6.2-alignment round: it needs
# an MNN checkout and a 30–60 minute native build, so both rounds shipped the dormant seam.
# Everything up to the first cmake invocation is checked here; the rest follows MNN's own
# Android LLM build recipe. The link-time shape below — one libMNN.a carrying llm.cpp.o and
# Expr.cpp.o, no separate Express/LLM archives — is the shape the desktop lane measured with
# the same MNN 3.6.2 tag (scripts/desktop/build-mnn-mac.sh).
#
# Env:
#   NDK      — Android NDK (default: $HOME/Library/Android/sdk/ndk/23.1.7779620)
#   MNN_REF  — alibaba/MNN branch/tag/SHA (default: 3.6.2; the resolved SHA is printed — record it)
#   WORK     — scratch dir (default: apps/multiplatform/build/mnn)

set -euo pipefail

cd "$(dirname "$0")/../.."
REPO_ROOT=$(pwd)
MULTIPLATFORM="$REPO_ROOT/apps/multiplatform"
NDK=${NDK:-$HOME/Library/Android/sdk/ndk/23.1.7779620}
MNN_REF=${MNN_REF:-3.6.2}
WORK=${WORK:-$MULTIPLATFORM/build/mnn}
OUT_DIR="$MULTIPLATFORM/common/src/commonMain/cpp/android/libs/arm64-v8a"

if [ ! -d "$NDK" ]; then
  echo "build-mnn-android: NDK not found at $NDK (set NDK=...)" >&2
  exit 1
fi
TOOL="$NDK/toolchains/llvm/prebuilt/$(uname -s | tr '[:upper:]' '[:lower:]')-x86_64"
if [ ! -x "$TOOL/bin/clang++" ]; then
  echo "build-mnn-android: clang++ not found under $TOOL" >&2
  exit 1
fi

mkdir -p "$WORK"
if [ ! -d "$WORK/MNN/.git" ]; then
  git clone --filter=blob:none https://github.com/alibaba/MNN.git "$WORK/MNN"
fi
git -C "$WORK/MNN" fetch --depth 1 origin "$MNN_REF"
git -C "$WORK/MNN" checkout --detach FETCH_HEAD
echo "build-mnn-android: MNN $(git -C "$WORK/MNN" rev-parse HEAD) (requested $MNN_REF)"

# MNN_BUILD_FOR_ANDROID_COMMAND=ON routes MNN's Android header staging away from a POST_BUILD
# command on an OBJECT library, which CMake rejects at configure time (measured on 4.5.1 and the
# SDK's 3.22.1); with the flag the staging becomes an install-time rule, harmless for a static lib.
# -include cmath: NDK 23's libc++ no longer provides std::sqrt transitively where MNN's
# Arm82Functions.cpp calls it after only <math.h>; forcing the header fixes the TU family at once.
cmake -S "$WORK/MNN" -B "$WORK/build-arm64" \
  -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
  -DANDROID_ABI=arm64-v8a \
  -DANDROID_PLATFORM=android-26 \
  -DCMAKE_BUILD_TYPE=Release \
  -DCMAKE_CXX_FLAGS="-include cmath" \
  -DMNN_BUILD_SHARED_LIBS=OFF \
  -DMNN_BUILD_LLM=ON \
  -DMNN_BUILD_FOR_ANDROID_COMMAND=ON \
  -DMNN_SUPPORT_TRANSFORMER_FUSE=ON \
  -DMNN_LOW_MEMORY=ON \
  -DMNN_CPU_WEIGHT_DEQUANT_GEMM=ON \
  -DMNN_ARM82=ON \
  -DMNN_VULKAN=ON \
  -DMNN_OPENCL=ON \
  -DMNN_BUILD_TEST=OFF \
  -DMNN_BUILD_BENCHMARK=OFF \
  -DMNN_BUILD_TOOLS=OFF
cmake --build "$WORK/build-arm64" -j"$(sysctl -n hw.ncpu 2>/dev/null || nproc)"

# With MNN_SEP_BUILD=OFF (the default) the top-level build folds the Express and LLM-engine
# objects into libMNN.a itself — llm_demo links nothing else. Guard that SHAPE, not filenames
# of archives that never exist in this configuration (the desktop lane measured the same tag).
CORE_LIB=$(find "$WORK/build-arm64" -name 'libMNN.a' -print -quit)
if [ -z "$CORE_LIB" ]; then
  echo "build-mnn-android: libMNN.a missing under $WORK/build-arm64 — inspect the cmake output" >&2
  exit 1
fi
# The archive is GNU-format with long-name members; macOS cctools `ar` misparses that table
# (it lists `llm.cpp.o/`), so the shape is checked with the NDK's own llvm-ar. No pipe into
# `grep -q` here: under pipefail, grep's early exit SIGPIPEs the listing tool and the pipeline
# goes red exactly when the members ARE present (a build5/build6 alternation caught it).
AR_TOOL="$TOOL/bin/llvm-ar"
AR_MEMBERS=$'\n'"$("$AR_TOOL" t "$CORE_LIB")"$'\n'
if [[ "$AR_MEMBERS" != *$'\n'llm.cpp.o$'\n'* || "$AR_MEMBERS" != *$'\n'Expr.cpp.o$'\n'* ]]; then
  echo "build-mnn-android: $CORE_LIB does not carry the LLM engine objects (MNN_SEP_BUILD=OFF shape expected)" >&2
  exit 1
fi

# -soname matters beyond hygiene: the gradle-side CMake links this file as an imported library,
# and without a SONAME the linker records the absolute build-tree path in app-lib's DT_NEEDED,
# which can never resolve on a device (measured: UnsatisfiedLinkError at app startup).
"$TOOL/bin/clang++" \
  --target=aarch64-linux-android26 \
  -std=c++17 -fPIC -O2 \
  -I"$WORK/MNN/include" \
  -I"$WORK/MNN/transformers/llm/engine/include" \
  -shared -o "$WORK/libpopopx-mnn.so" \
  "$MULTIPLATFORM/common/src/commonMain/cpp/android/mnn/popopx_mnn_jni.cpp" \
  "$CORE_LIB" \
  -static-libstdc++ -llog -lvulkan -landroid \
  -Wl,-soname,libpopopx-mnn.so \
  -Wl,-z,max-page-size=16384 \
  -Wl,--build-id=none \
  -Wl,--gc-sections \
  -s

mkdir -p "$OUT_DIR"
cp "$WORK/libpopopx-mnn.so" "$OUT_DIR/libpopopx-mnn.so"
echo "build-mnn-android: wrote $OUT_DIR/libpopopx-mnn.so ($(stat -f%z "$OUT_DIR/libpopopx-mnn.so" 2>/dev/null || stat -c%s "$OUT_DIR/libpopopx-mnn.so") bytes)"
echo "build-mnn-android: now arm the packaging guard documented in cpp/android/mnn/CMakeLists.txt"
