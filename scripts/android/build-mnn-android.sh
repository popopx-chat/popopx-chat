#!/usr/bin/env bash
# build-mnn-android.sh — produces libpopopx-mnn.so for arm64-v8a: the MNN LLM engine (static,
# Vulkan + OpenCL + CPU backends) linked with the JNI shim in
# apps/multiplatform/common/src/commonMain/cpp/android/mnn/popopx_mnn_jni.cpp.
#
# The artifact is gitignored; an APK built without this script is a rules-only build and says so
# in the UI (DORMANT_BRIDGE). After building, arm packaging with the one-line guard documented in
# apps/multiplatform/common/src/commonMain/cpp/android/mnn/CMakeLists.txt.
#
# NOT executed by the change that added this script: it needs an MNN checkout and a 30–60 minute
# native build, and the round that added it shipped the dormant seam. Everything up to the first
# cmake invocation is checked here; the rest follows MNN's own Android build recipe.
#
# Env:
#   NDK      — Android NDK (default: the ndkVersion pinned in apps/multiplatform/android/build.gradle.kts)
#   MNN_REF  — alibaba/MNN branch/tag/SHA (default: 3.1.0; the resolved SHA is printed — record it)
#   WORK     — scratch dir (default: apps/multiplatform/build/mnn)

set -euo pipefail

cd "$(dirname "$0")/../.."
REPO_ROOT=$(pwd)
MULTIPLATFORM="$REPO_ROOT/apps/multiplatform"
NDK=${NDK:-$HOME/Library/Android/sdk/ndk/23.1.7779620}
MNN_REF=${MNN_REF:-3.1.0}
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

cmake -S "$WORK/MNN" -B "$WORK/build-arm64" \
  -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
  -DANDROID_ABI=arm64-v8a \
  -DANDROID_PLATFORM=android-26 \
  -DCMAKE_BUILD_TYPE=Release \
  -DMNN_BUILD_SHARED_LIBS=OFF \
  -DMNN_BUILD_LLM=ON \
  -DMNN_SUPPORT_TRANSFORMER_FUSE=ON \
  -DMNN_LOW_MEMORY=ON \
  -DMNN_CPU_WEIGHT_DEQUANT_GEMM=ON \
  -DMNN_VULKAN=ON \
  -DMNN_OPENCL=ON \
  -DMNN_BUILD_TEST=OFF \
  -DMNN_BUILD_BENCHMARK=OFF \
  -DMNN_BUILD_TOOLS=OFF
cmake --build "$WORK/build-arm64" -j"$(sysctl -n hw.ncpu 2>/dev/null || nproc)"

# The static archives the LLM engine needs. Names vary slightly between MNN refs; this links the
# ones the official MnnLlmChat build uses and fails loudly if an expected archive is missing.
ARCHIVES=()
for name in libMNN.a libMNN_Express.a libllm.a; do
  found=$(find "$WORK/build-arm64" -name "$name" -print -quit)
  if [ -z "$found" ]; then
    echo "build-mnn-android: expected $name under $WORK/build-arm64 — inspect the cmake output" >&2
    exit 1
  fi
  ARCHIVES+=("$found")
done

"$TOOL/bin/clang++" \
  --target=aarch64-linux-android26 \
  -std=c++17 -fPIC -O2 \
  -I"$WORK/MNN/include" \
  -I"$WORK/MNN/transformers/llm/engine" \
  -shared -o "$WORK/libpopopx-mnn.so" \
  "$MULTIPLATFORM/common/src/commonMain/cpp/android/mnn/popopx_mnn_jni.cpp" \
  "${ARCHIVES[@]}" \
  -static-libstdc++ -llog \
  -Wl,-z,max-page-size=16384 \
  -Wl,--build-id=none \
  -Wl,--gc-sections \
  -s

mkdir -p "$OUT_DIR"
cp "$WORK/libpopopx-mnn.so" "$OUT_DIR/libpopopx-mnn.so"
echo "build-mnn-android: wrote $OUT_DIR/libpopopx-mnn.so ($(stat -f%z "$OUT_DIR/libpopopx-mnn.so" 2>/dev/null || stat -c%s "$OUT_DIR/libpopopx-mnn.so") bytes)"
echo "build-mnn-android: now arm the packaging guard documented in cpp/android/mnn/CMakeLists.txt"
