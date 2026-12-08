#!/usr/bin/env bash
# Roundtrip-test the preset table end to end, host-side (ctest):
#   1. the tracked default table decodes to the exact example.invalid placeholders;
#   2. a generated table decodes, byte for byte, to the fixture plaintext it was generated from;
#   3. two generator runs over the same input are byte-identical (deterministic key), and a one-character
#      change produces a different table (the negative control proving the seed covers the values).
# Fixture values only - this script never touches local/private-servers.
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$REPO_ROOT"

GEN=scripts/android/popopx-presets-gen.py
SRC=apps/multiplatform/common/src/commonMain/cpp/presets
WORK="$(mktemp -d "${TMPDIR:-/tmp}/popopx-presets-selftest.XXXXXX")"
trap 'rm -rf "$WORK"' EXIT

CHANNEL='https://smp2.example.test/g#FIXTURE-CHANNEL-FRAG?c=FIXTUREKEY1AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA'
BOT='https://smp6.example.test/a#FIXTURE-BOT-FRAG?c=FIXTUREKEY2BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB'
TEAM='https://smp1.example.test/a#FIXTURE-TEAM-FRAG?c=FIXTUREKEY3CCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCC'
SMP='smp://FIXTUREKEY4@smp1.example.test,smp://FIXTUREKEY5@smp2.example.test'
XFTP='xftp://FIXTUREKEY6@xftp1.example.test'

cat > "$WORK/fixture.env" <<EOF
NODE_SMP_SERVERS=$SMP
NODE_XFTP_SERVERS=$XFTP
EOF
cat > "$WORK/fixture.xcconfig" <<EOF
POPOPX_TEAM_URL = $TEAM
EOF
cat > "$WORK/fixture.swift" <<EOF
let officialConfigChannelURI = "$CHANNEL"
let officialConfigBotURI = "$BOT"
EOF
cat > "$WORK/expect.txt" <<EOF
EXPECT_CHANNEL=$CHANNEL
EXPECT_BOT=$BOT
EXPECT_TEAM=$TEAM
EXPECT_SMP=$SMP
EXPECT_XFTP=$XFTP
EOF

echo "== generator: determinism and negative control"
python3 "$GEN" --out "$WORK/gen1.c" --swift "$WORK/fixture.swift" --xcconfig "$WORK/fixture.xcconfig" --env "$WORK/fixture.env"
python3 "$GEN" --out "$WORK/gen2.c" --swift "$WORK/fixture.swift" --xcconfig "$WORK/fixture.xcconfig" --env "$WORK/fixture.env"
cmp -s "$WORK/gen1.c" "$WORK/gen2.c" || { echo "FAIL: two runs over the same input differ" >&2; exit 1; }
echo "deterministic: same input, byte-identical table"
sed 's/FIXTUREKEY6/FIXTUREKEY7/' "$WORK/fixture.env" > "$WORK/fixture-changed.env"
python3 "$GEN" --out "$WORK/gen3.c" --swift "$WORK/fixture.swift" --xcconfig "$WORK/fixture.xcconfig" --env "$WORK/fixture-changed.env"
if cmp -s "$WORK/gen1.c" "$WORK/gen3.c"; then
  echo "FAIL: a changed input produced the same table" >&2
  exit 1
fi
echo "negative control: a one-character change produces a different table"
grep -q 'FIXTUREKEY' "$WORK/gen1.c" && { echo "FAIL: plaintext appears in the generated table" >&2; exit 1; }
echo "no plaintext in the generated source"

echo "== ctest: default table"
cmake -S "$SRC/test" -B "$WORK/build-default" >/dev/null
cmake --build "$WORK/build-default" >/dev/null
ctest --test-dir "$WORK/build-default" --output-on-failure | tail -2

echo "== ctest: generated table (fixture)"
cmake -S "$SRC/test" -B "$WORK/build-fixture" \
  -DPOPOPX_PRESETS_GEN="$WORK/gen1.c" -DPOPOPX_PRESETS_EXPECT="$WORK/expect.txt" >/dev/null
cmake --build "$WORK/build-fixture" >/dev/null
ctest --test-dir "$WORK/build-fixture" --output-on-failure | tail -2

echo "PRESETS_SELFTEST_OK"
