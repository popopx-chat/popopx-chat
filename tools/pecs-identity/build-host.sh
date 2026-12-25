#!/bin/sh
# Builds the host copy of libpopopx-pecs-identity for the desktop test suite.
#
#   tools/pecs-identity/build-host.sh
#
# Uses the SAME JNI C file and the SAME popopx-embedded core sources as the
# Android CMake build, so desktopTest exercises the real shared-core path.
set -eu

here=$(cd "$(dirname "$0")" && pwd)
repo=$(cd "$here/../.." && pwd)
embedded=${EMBEDDED:-$HOME/popopx-chat/popopx-embedded}
outdir=$repo/build/pecs-identity

if [ ! -f "$embedded/core/ed25519.c" ]; then
  echo "missing $embedded/core/ed25519.c - set EMBEDDED=/path/to/popopx-embedded" >&2
  exit 1
fi

if [ -z "${JAVA_HOME:-}" ] && [ -x /usr/libexec/java_home ]; then
  JAVA_HOME=$(/usr/libexec/java_home 2>/dev/null || true)
fi
if [ -z "${JAVA_HOME:-}" ] && [ -f /opt/homebrew/opt/openjdk@21/include/jni.h ]; then
  JAVA_HOME=/opt/homebrew/opt/openjdk@21
fi
if [ -z "${JAVA_HOME:-}" ] || [ ! -f "$JAVA_HOME/include/jni.h" ]; then
  echo "JAVA_HOME with headers not found - set JAVA_HOME=/path/to/jdk" >&2
  exit 1
fi

case "$(uname -s)" in
Darwin) jni_platform=darwin libname=libpopopx-pecs-identity.dylib ;;
Linux) jni_platform=linux libname=libpopopx-pecs-identity.so ;;
*)
  echo "unsupported host: $(uname -s)" >&2
  exit 1
  ;;
esac

mkdir -p "$outdir"
cc -std=c11 -Wall -Wextra -Werror -fPIC -shared \
  -I "$embedded/include" -I "$embedded/core" \
  -I "$JAVA_HOME/include" -I "$JAVA_HOME/include/$jni_platform" \
  "$repo/apps/multiplatform/common/src/commonMain/cpp/android/pecs-identity/pecs_identity_jni.c" \
  "$embedded/core/ed25519.c" \
  "$embedded/core/curve25519.c" \
  "$embedded/core/sha256.c" \
  "$embedded/core/sha512.c" \
  "$embedded/core/hmac.c" \
  "$embedded/core/pal.c" \
  -o "$outdir/$libname"

echo "wrote $outdir/$libname"
