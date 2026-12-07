#!/bin/sh
# Regenerates apps/multiplatform/common/src/desktopTest/resources/pecs-v03-interop-vectors.txt
# from the C core. The committed file is what the Kotlin desktop tests read, so CI
# does not need the C toolchain; run this only when the wire rules change.
#
#   EMBEDDED=/path/to/popopx-embedded BUILD=build-v11 tools/pecs-interop/run.sh
set -eu

here=$(cd "$(dirname "$0")" && pwd)
repo=$(cd "$here/../.." && pwd)
embedded=${EMBEDDED:-$HOME/popopx-chat/popopx-embedded}
build=${BUILD:-build-v11}
out=$repo/apps/multiplatform/common/src/desktopTest/resources/pecs-v03-interop-vectors.txt

if [ ! -f "$embedded/$build/libpecs.a" ]; then
  echo "missing $embedded/$build/libpecs.a - build the C core first" >&2
  exit 1
fi

mkdir -p "$(dirname "$out")"
cc -std=c11 -Wall -Wextra -Werror \
  -I "$embedded/include" -I "$embedded/examples/interop" \
  "$here/pecs_vectors.c" \
  "$embedded/$build/libpecs.a" \
  -o /tmp/pecs_vectors

/tmp/pecs_vectors > "$out"
echo "wrote $out"
