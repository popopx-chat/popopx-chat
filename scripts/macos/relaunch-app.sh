#!/bin/bash
# Relaunch POPOPX.app with a kill-wait guard. Every rebuild changes the ad-hoc signature, and a
# stale instance still holding ~/.local/share/popopx keeps the DB pair open; the new instance then
# hits SQLCipher/ErrorNotADatabase on files the old process is still writing. The guard kills only
# this bundle's executable (never `pkill -f POPOPX`, which also matches unrelated processes whose
# path merely contains POPOPX), waits for a full exit, then launches.
set -euo pipefail

APP="${1:-$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)/apps/multiplatform/release/main/app/POPOPX.app}"
BIN="$APP/Contents/MacOS/POPOPX"
WAIT_SECONDS="${POPOPX_WAIT_SECONDS:-15}"

[ -x "$BIN" ] || { echo "relaunch-app: bundle binary not found: $BIN" >&2; exit 1; }

pids_of_bundle() {
  local pid cmd
  pgrep -f "$BIN" 2>/dev/null | while read -r pid; do
    cmd="$(ps -o command= -p "$pid" 2>/dev/null || true)"
    case "$cmd" in
      "$BIN"|"$BIN "*) echo "$pid" ;;
    esac
  done
}

running="$(pids_of_bundle || true)"
if [ -n "$running" ]; then
  echo "relaunch-app: terminating POPOPX pid(s): $(echo "$running" | tr '\n' ' ')"
  echo "$running" | while read -r pid; do kill -TERM "$pid" 2>/dev/null || true; done
  deadline=$((SECONDS + WAIT_SECONDS))
  while :; do
    alive="$(pids_of_bundle || true)"
    [ -z "$alive" ] && break
    if [ "$SECONDS" -ge "$deadline" ]; then
      echo "relaunch-app: pid(s) $(echo "$alive" | tr '\n' ' ') survived ${WAIT_SECONDS}s, sending SIGKILL" >&2
      echo "$alive" | while read -r pid; do kill -KILL "$pid" 2>/dev/null || true; done
      sleep 1
      alive="$(pids_of_bundle || true)"
      [ -z "$alive" ] || { echo "relaunch-app: failed to terminate: $(echo "$alive" | tr '\n' ' ')" >&2; exit 1; }
      break
    fi
    sleep 0.2
  done
  echo "relaunch-app: all POPOPX instances exited"
fi

open "$APP"
for _ in $(seq 1 50); do
  pids="$(pids_of_bundle || true)"
  if [ -n "$pids" ]; then
    echo "relaunch-app: launched pid(s) $(echo "$pids" | tr '\n' ' ')"
    exit 0
  fi
  sleep 0.2
done
echo "relaunch-app: app did not appear within 10s" >&2
exit 1
