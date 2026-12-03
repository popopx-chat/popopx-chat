#!/usr/bin/env bash
# scripts/ci/check-no-prod-servers.sh
# Automated security gate: the public repository must never name the private production
# server topology (hosts, v3 onions, server-link keys). Production values live only in the
# git-ignored local/private-servers/ tree and are injected into local builds by
# scripts/ios/build-local-prod-libs.sh; every tracked file must carry placeholders instead.
#
# Two layers:
#   1. The production domains themselves must appear zero times in tracked files.
#   2. When the private manifest local/private-servers/forbidden-literals.txt is present
#      (developer machines only - a CI clone never has it), every recorded production
#      literal is checked with a fixed-string scan. Only counts are printed; the values
#      themselves never reach the log.
#
# Each domain below is spelled with a backslash so this script does not match its own scan.

set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$REPO_ROOT"

fail=0

for domain_re in 'popopx\.im' 'rwadep\.com'; do
  if hits="$(git grep -in "$domain_re" -- . || true)" && [ -n "$hits" ]; then
    echo "$hits"
    echo "check-no-prod-servers: FAIL - tracked files name a production domain" >&2
    fail=1
  fi
done

manifest="local/private-servers/forbidden-literals.txt"
if [ -f "$manifest" ]; then
  checked=0
  leaked=0
  while IFS= read -r literal; do
    [ -n "$literal" ] || continue
    checked=$((checked + 1))
    n="$(git grep -F -o -e "$literal" -- . 2>/dev/null | wc -l | tr -d ' ' || true)"
    if [ "${n:-0}" -gt 0 ]; then
      leaked=$((leaked + 1))
      fail=1
      echo "check-no-prod-servers: FAIL - a production literal from the private manifest is still tracked ($n occurrence(s); value withheld)" >&2
    fi
  done <"$manifest"
  echo "check-no-prod-servers: private manifest checked $checked literals, $leaked leaked"
else
  echo "check-no-prod-servers: private manifest absent (public clone); domain check only"
fi

if [ "$fail" -ne 0 ]; then
  exit 1
fi

echo "check-no-prod-servers: OK - no production server topology in tracked files"
