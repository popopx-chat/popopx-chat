#!/bin/sh
# Compiles and runs the negative CRL-branch harness (negative_tests.c) against
# the built C core. Read-only on the Embedded repo: the binary is written to
# /tmp, nothing inside EMBEDDED is created or modified.
#
#   EMBEDDED=/path/to/popopx-embedded BUILD=build-v11 tools/pecs-interop/run-negative-tests.sh
#
# Set SANITIZE=1 to build the harness with ASan+UBSan (the library itself must
# then be the sanitized build, see the Round G remediation report).
set -eu

here=$(cd "$(dirname "$0")" && pwd)
embedded=${EMBEDDED:-$HOME/popopx-chat/popopx-embedded}
build=${BUILD:-build-v11}
out=${OUT:-/tmp/pecs_negative_tests}

if [ ! -f "$embedded/$build/libpecs.a" ]; then
  echo "missing $embedded/$build/libpecs.a - build the C core first" >&2
  exit 1
fi

extra=
if [ "${SANITIZE:-0}" = "1" ]; then
  extra="-fsanitize=address,undefined -fno-omit-frame-pointer -g"
fi

# shellcheck disable=SC2086 # extra is a flag list
cc -std=c11 -Wall -Wextra -Werror $extra \
  -I "$embedded/include" -I "$embedded/examples/interop" \
  "$here/negative_tests.c" \
  "$embedded/$build/libpecs.a" \
  -o "$out"

"$out"
