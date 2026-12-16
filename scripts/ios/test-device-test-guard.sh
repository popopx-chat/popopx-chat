#!/usr/bin/env bash
#
# Self-test for scripts/ios/device-test-guard.sh.
# Uses an isolated lock root under a temp directory; never touches real device locks.
#
set -u

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
GUARD="$SCRIPT_DIR/device-test-guard.sh"
LOGDIR=""

TMP_ROOT="$(mktemp -d "${TMPDIR:-/tmp}/popopx-device-guard-selftest.XXXXXX")" || exit 1
export POPOPX_DEVICE_GUARD_DIR="$TMP_ROOT/guard"
LOGDIR="$TMP_ROOT/logs"
mkdir -p "$LOGDIR"
trap 'rm -rf "$TMP_ROOT"' EXIT

OUT="$TMP_ROOT/out.log"
ERR="$TMP_ROOT/err.log"
RC=0
PASSES=0
FAILS=0
LOCAL_HOST="$(hostname)"

pass() {
  PASSES=$((PASSES + 1))
  printf 'PASS %s\n' "$1"
}

fail() {
  FAILS=$((FAILS + 1))
  printf 'FAIL %s\n' "$1" >&2
}

capture() {
  "$@" >"$OUT" 2>"$ERR"
  RC=$?
}

check_rc() {
  local name="$1" want="$2"
  if [ "$RC" = "$want" ]; then
    pass "$name"
  else
    fail "$name (rc=$RC want=$want)"
    if [ -s "$ERR" ]; then
      sed 's/^/  stderr: /' "$ERR" >&2
    fi
  fi
}

check_contains() {
  local name="$1" file="$2" needle="$3"
  if grep -qF "$needle" "$file" 2>/dev/null; then
    pass "$name"
  else
    fail "$name (missing in $file: $needle)"
  fi
}

check_not_contains() {
  local name="$1" file="$2" needle="$3"
  if grep -qF "$needle" "$file" 2>/dev/null; then
    fail "$name (unexpected in $file: $needle)"
  else
    pass "$name"
  fi
}

make_lock_dir() {
  local key="$1" device="$2" owner_label="$3" token="$4" pid="$5" pid_start="$6" host="$7"
  local dir="$POPOPX_DEVICE_GUARD_DIR/$key.lock"
  mkdir -p "$dir" || return 1
  cat > "$dir/owner" <<EOF
platform=ios
device=$device
owner=$owner_label
token=$token
pid=$pid
pid_start=$pid_start
host=$host
acquired_at=2020-01-01T00:00:00Z
EOF
}

check_positive_log() {
  local platform="$1" file="$2" label="$3"
  capture "$GUARD" check-log "$platform" "$file"
  check_rc "$label exit 1" 1
  check_contains "$label evidence line" "$OUT" "external kill evidence platform=$platform"
  check_contains "$label verdict" "$ERR" "EXTERNAL_KILL_DETECTED platform=$platform"
}

# --- 1. lock / status / release lifecycle ---

capture "$GUARD" status ios devA
check_rc "status initially unlocked" 0
check_contains "status prints UNLOCKED" "$OUT" "UNLOCKED platform=ios device=devA"

capture "$GUARD" lock ios devA --owner owner-one
check_rc "first lock succeeds" 0
TOKEN_A="$(tr -d '\r\n' < "$OUT")"
if [ -n "$TOKEN_A" ]; then
  pass "lock prints token"
else
  fail "lock prints token"
fi

capture "$GUARD" status ios devA
check_rc "status while locked exits 1" 1
check_contains "status while locked names holder" "$OUT" "LOCKED platform=ios device=devA owner=owner-one"

capture "$GUARD" lock ios devA --owner owner-two
check_rc "second lock same device rejected" 1
check_contains "second lock stderr names holder" "$ERR" "device locked platform=ios device=devA owner=owner-one"

capture "$GUARD" lock IOS devA --owner owner-two
check_rc "platform name is case-insensitive" 1

capture "$GUARD" lock ios devB --owner owner-b
check_rc "lock other device succeeds" 0
TOKEN_B="$(tr -d '\r\n' < "$OUT")"
capture "$GUARD" release ios devB --token "$TOKEN_B"
check_rc "release other device" 0

capture "$GUARD" release ios devA --token "bogus-token"
check_rc "wrong token release rejected" 1
check_contains "wrong token stderr" "$ERR" "mismatched token"
capture "$GUARD" status ios devA
check_rc "lock remains after wrong token" 1

POPOPX_DEVICE_GUARD_TOKEN="$TOKEN_A" "$GUARD" release ios devA >"$OUT" 2>"$ERR"
RC=$?
check_rc "release via env token" 0

capture "$GUARD" status ios devA
check_rc "status unlocked after env release" 0

capture "$GUARD" lock ios devA --owner owner-three
check_rc "relock after release succeeds" 0
TOKEN_C="$(tr -d '\r\n' < "$OUT")"
capture "$GUARD" release ios devA --token "$TOKEN_C"
check_rc "release with matching token" 0

CMDSUB_TOKEN="$("$GUARD" lock ios cmdsub-dev --owner cmdsub-owner)"
if [ -n "$CMDSUB_TOKEN" ]; then
  pass "lock token captured by command substitution"
else
  fail "lock token captured by command substitution"
fi
capture "$GUARD" lock ios cmdsub-dev --owner second-owner
check_rc "standalone lock survives guard process exit" 1
check_contains "standalone lock reports holder" "$ERR" "owner=cmdsub-owner"
capture "$GUARD" release ios cmdsub-dev --token "$CMDSUB_TOKEN"
check_rc "standalone lock release" 0

capture "$GUARD" release ios devA
check_rc "release without token exits 2" 2

capture "$GUARD" lock windows devA
check_rc "unsupported platform rejected" 2

capture "$GUARD" lock ios "00008130-001828283698001C" --owner udid-owner
check_rc "UDID device id lock" 0
UDID_TOKEN="$(tr -d '\r\n' < "$OUT")"
capture "$GUARD" status ios "00008130-001828283698001C"
check_rc "UDID status locked" 1
check_contains "UDID status text" "$OUT" "LOCKED platform=ios device=00008130-001828283698001C"
capture "$GUARD" release ios "00008130-001828283698001C" --token "$UDID_TOKEN"
check_rc "UDID release" 0

capture "$GUARD" lock ios "dev/with space" --owner sanitized
check_rc "device id with punctuation locks" 0
SANITIZED_TOKEN="$(tr -d '\r\n' < "$OUT")"
if [ -d "$POPOPX_DEVICE_GUARD_DIR/ios-dev_with_space.lock" ]; then
  pass "device id sanitized into lock directory name"
else
  fail "device id sanitized into lock directory name"
fi
capture "$GUARD" release ios "dev/with space" --token "$SANITIZED_TOKEN"
check_rc "sanitized release" 0

# --- 2. check-log kill evidence detection ---

cat > "$LOGDIR/ios-clean.log" <<'EOF'
Test Suite 'All tests' started at 2026-12-16 10:00:00.000
Signal 8 was ignored by the test runner
Test run with 42 tests passed
EOF
capture "$GUARD" check-log ios "$LOGDIR/ios-clean.log"
check_rc "ios clean log accepted" 0
check_contains "ios clean verdict" "$OUT" "clean platform=ios"

printf '%s\n' 'line one' 'device process ended: SIGKILL' > "$LOGDIR/ios-sigkill.log"
printf '%s\n' 'Runner[123] Signal 9 from kernel' > "$LOGDIR/ios-signal9.log"
printf '%s\n' 'xcodebuild: Killed: 9' > "$LOGDIR/ios-killed9.log"
check_positive_log ios "$LOGDIR/ios-sigkill.log" "ios SIGKILL"
check_positive_log ios "$LOGDIR/ios-signal9.log" "ios Signal 9"
check_positive_log ios "$LOGDIR/ios-killed9.log" "ios Killed: 9"

cat > "$LOGDIR/android-clean.log" <<'EOF'
12-16 09:00:00.000  100  100 I ActivityManager: Start proc 4321:com.popopx/u0a1 for activity
Test run finished, 42 passed
EOF
capture "$GUARD" check-log android "$LOGDIR/android-clean.log"
check_rc "android clean log accepted" 0
check_contains "android clean verdict" "$OUT" "clean platform=android"

printf '%s\n' '12-16 09:00:01.000  200  200 I am_kill : [0,1234,com.popopx,900]' > "$LOGDIR/android-amkill.log"
printf '%s\n' 'shell: am force-stop com.popopx' > "$LOGDIR/android-forcestop.log"
printf '%s\n' '12-16 09:00:02.000  300  300 I ActivityManager: Killing 4321:com.popopx/u0a1' > "$LOGDIR/android-killing.log"
printf '%s\n' '12-16 09:00:03.000  400  400 W Process com.popopx (pid 555) has died' > "$LOGDIR/android-died.log"
check_positive_log android "$LOGDIR/android-amkill.log" "android am_kill"
check_positive_log android "$LOGDIR/android-forcestop.log" "android am force-stop"
check_positive_log android "$LOGDIR/android-killing.log" "android Killing <pid>:"
check_positive_log android "$LOGDIR/android-died.log" "android has died"

capture "$GUARD" check-log ios "$LOGDIR/does-not-exist.log"
check_rc "missing log file exits 2" 2

capture "$GUARD" check-log windows "$LOGDIR/ios-clean.log"
check_rc "check-log unsupported platform exits 2" 2

# --- 3. stale lock recovery ---

make_lock_dir "ios-dead-dev" "dead-dev" "dead-owner" "dead-token" "999999" "old-start" "$LOCAL_HOST"
capture "$GUARD" lock ios dead-dev --owner fresh-owner
check_rc "dead pid stale lock reclaimed" 0
DEAD_TOKEN="$(tr -d '\r\n' < "$OUT")"
if [ -n "$DEAD_TOKEN" ] && [ "$DEAD_TOKEN" != "dead-token" ]; then
  pass "reclaimed lock gets a fresh token"
else
  fail "reclaimed lock gets a fresh token (token=$DEAD_TOKEN)"
fi
capture "$GUARD" release ios dead-dev --token "$DEAD_TOKEN"
check_rc "reclaimed lock release" 0

make_lock_dir "ios-reused-dev" "reused-dev" "reused-owner" "reused-old-token" "$$" "Mon Jan  1 00:00:00 1990" "$LOCAL_HOST"
capture "$GUARD" lock ios reused-dev --owner reused-new
check_rc "pid reuse stale lock reclaimed" 0
REUSED_TOKEN="$(tr -d '\r\n' < "$OUT")"
capture "$GUARD" release ios reused-dev --token "$REUSED_TOKEN"
check_rc "pid reuse lock release" 0

mkdir -p "$POPOPX_DEVICE_GUARD_DIR/ios-ownerless-dev.lock"
touch -t 202001010000 "$POPOPX_DEVICE_GUARD_DIR/ios-ownerless-dev.lock"
capture "$GUARD" lock ios ownerless-dev --owner ownerless-new
check_rc "ownerless old lock reclaimed" 0
OWNERLESS_TOKEN="$(tr -d '\r\n' < "$OUT")"
capture "$GUARD" release ios ownerless-dev --token "$OWNERLESS_TOKEN"
check_rc "ownerless lock release" 0

sleep 5 &
LIVE_PID=$!
LIVE_START="$(ps -o lstart= -p "$LIVE_PID" 2>/dev/null | sed 's/^[[:space:]]*//')"
make_lock_dir "ios-live-dev" "live-dev" "live-owner" "live-token" "$LIVE_PID" "$LIVE_START" "$LOCAL_HOST"
capture "$GUARD" lock ios live-dev --owner blocked
check_rc "live owner lock blocks acquire" 1
check_contains "live lock holder reported" "$ERR" "owner=live-owner"
kill "$LIVE_PID" 2>/dev/null || true
wait "$LIVE_PID" 2>/dev/null || true
capture "$GUARD" lock ios live-dev --owner after-live
check_rc "dead owner lock reclaimed after process exit" 0
AFTER_LIVE_TOKEN="$(tr -d '\r\n' < "$OUT")"
capture "$GUARD" release ios live-dev --token "$AFTER_LIVE_TOKEN"
check_rc "after-live lock release" 0

make_lock_dir "ios-foreign-dev" "foreign-dev" "foreign-owner" "foreign-token" "$$" "foreign-start" "some-other-host.invalid"
capture "$GUARD" lock ios foreign-dev --owner local-owner
check_rc "foreign host lock never reclaimed" 1
check_contains "foreign lock holder reported" "$ERR" "owner=foreign-owner"
capture "$GUARD" release ios foreign-dev --token "foreign-token"
check_rc "cleanup foreign lock fixture" 0

# --- 4. run wrapper ---

capture "$GUARD" run ios run-ok --log "$TMP_ROOT/run-ok.log" -- bash -c 'printf "guarded hello\n"'
check_rc "run clean command exit 0" 0
check_contains "run tees stdout to log" "$TMP_ROOT/run-ok.log" "guarded hello"
check_contains "run passes stdout through" "$OUT" "guarded hello"
check_contains "run reports clean log" "$OUT" "clean platform=ios"
capture "$GUARD" status ios run-ok
check_rc "run releases lock on success" 0

capture "$GUARD" run ios run-fail --log "$TMP_ROOT/run-fail.log" -- bash -c 'echo child-failing; exit 7'
check_rc "run preserves child nonzero exit" 7
check_contains "run failure log captured" "$TMP_ROOT/run-fail.log" "child-failing"
capture "$GUARD" status ios run-fail
check_rc "lock released after child failure" 0

capture "$GUARD" run ios run-kill --log "$TMP_ROOT/run-kill.log" -- bash -c 'echo "simulated external termination by Signal 9"; exit 0'
check_rc "run detects iOS kill evidence" 4
check_contains "run kill log captured" "$TMP_ROOT/run-kill.log" "Signal 9"
check_contains "run kill verdict printed" "$ERR" "EXTERNAL_KILL_DETECTED platform=ios"
capture "$GUARD" status ios run-kill
check_rc "lock released after kill evidence" 0

capture "$GUARD" run android run-amkill --log "$TMP_ROOT/run-amkill.log" -- bash -c 'echo "am_kill: [0,1234,com.popopx]"; exit 0'
check_rc "run detects Android am_kill evidence" 4
check_contains "run am_kill log captured" "$TMP_ROOT/run-amkill.log" "am_kill"
check_contains "run am_kill verdict printed" "$ERR" "EXTERNAL_KILL_DETECTED platform=android"
capture "$GUARD" status android run-amkill
check_rc "android lock released after kill evidence" 0

capture "$GUARD" run ios run-temp -- bash -c 'echo temp-log-line'
check_rc "run without --log succeeds" 0
check_contains "run without --log streams output" "$OUT" "temp-log-line"
capture "$GUARD" status ios run-temp
check_rc "run without --log releases lock" 0

capture "$GUARD" lock ios run-locked --owner holder
check_rc "pre-lock for run rejection test" 0
HOLD_TOKEN="$(tr -d '\r\n' < "$OUT")"
MARKER="$TMP_ROOT/should-not-exist"
capture "$GUARD" run ios run-locked --log "$TMP_ROOT/run-locked.log" -- bash -c "touch '$MARKER'"
check_rc "run exits 1 when device locked" 1
if [ -e "$MARKER" ]; then
  fail "locked run must not execute command"
else
  pass "locked run must not execute command"
fi
check_contains "locked run reports holder" "$ERR" "device locked platform=ios device=run-locked owner=holder"
capture "$GUARD" release ios run-locked --token "$HOLD_TOKEN"
check_rc "cleanup pre-lock" 0

# --- 5. concurrent run vs lock race ---

RACE_STARTED="$TMP_ROOT/race-started"
RACE_LOG="$TMP_ROOT/race.log"
"$GUARD" run ios race-device --log "$RACE_LOG" -- bash -c "touch '$RACE_STARTED'; sleep 1" \
  >"$TMP_ROOT/race-first.out" 2>"$TMP_ROOT/race-first.err" &
RACE_PID=$!
waited=0
while [ "$waited" -lt 60 ] && [ ! -f "$RACE_STARTED" ]; do
  sleep 0.05
  waited=$((waited + 1))
done
if [ -f "$RACE_STARTED" ]; then
  pass "concurrent run started under lock"
else
  fail "concurrent run started under lock"
fi
capture "$GUARD" lock ios race-device --owner intruder
check_rc "concurrent second lock rejected while run active" 1
check_contains "concurrent lock reports holder" "$ERR" "device locked platform=ios device=race-device"
RACE_RC=0
wait "$RACE_PID" || RACE_RC=$?
if [ "$RACE_RC" = "0" ]; then
  pass "concurrent run completes cleanly"
else
  fail "concurrent run completes cleanly (rc=$RACE_RC)"
fi
capture "$GUARD" status ios race-device
check_rc "concurrent run releases lock" 0

printf 'device-test-guard self-test: %s passed, %s failed\n' "$PASSES" "$FAILS"
[ "$FAILS" -eq 0 ]
