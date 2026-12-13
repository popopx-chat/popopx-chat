#!/usr/bin/env bash
# Shared hard gate for injected preset builds: the compiled core must name every real
# preset host from local/private-servers/overrides/ and none of the tracked aliases.
#
# The runtime seam cannot save a sanitized core: the seam symbols inside libpopopx.so are
# bound statically at link time (zero dynamic relocations; see the 2026-12-13 cross-e2e
# report), so `popopx_chat_preset_effective_hosts` keeps returning the compiled defaults.
# A build that ships real nodes therefore has to compile them in, and this function is the
# static proof of that. Values are never printed - only host counts.
#
# usage: source scripts/android/preset-core-gate.sh; preset_core_gate <libpopopx.so> <label>
# Requires REPO_ROOT to point at the checkout root.

preset_core_gate() {
  local so="$1" label="$2"
  if [ ! -f "$so" ]; then
    echo "error: $label: $so is missing; an injected build needs the core library in place" >&2
    return 1
  fi
  local tmp
  tmp="$(mktemp -d "${TMPDIR:-/tmp}/popopx-coregate.XXXXXX")"
  if ! python3 - "$REPO_ROOT/src/Popopx/Chat/Operators/Presets.hs" \
    "$REPO_ROOT/local/private-servers/overrides/src/Popopx/Chat/Operators/Presets.hs" \
    "$tmp" <<'EOF'
import re, sys

tracked, over, outdir = sys.argv[1:4]
t = open(tracked).read()
o = open(over).read()
host_re = re.compile(r'@([A-Za-z0-9.-]+)')
alias = sorted({h for h in host_re.findall(t) if h.endswith('.example.invalid')})
real = sorted({h for h in host_re.findall(o) if '.' in h and not h.endswith('.invalid')})
if not alias or not real:
    print(f'error: host census came back empty (real={len(real)} alias={len(alias)})', file=sys.stderr)
    sys.exit(1)
open(outdir + '/alias.txt', 'w').write('\n'.join(alias) + '\n')
open(outdir + '/real.txt', 'w').write('\n'.join(real) + '\n')
EOF
  then
    rm -rf "$tmp"
    return 1
  fi

  local n=0 miss=0 h c
  while IFS= read -r h; do
    [ -n "$h" ] || continue
    n=$((n + 1))
    c="$(LC_ALL=C grep -a -F -c -e "$h" "$so" 2>/dev/null || true)"
    if [ "${c:-0}" -lt 1 ]; then miss=$((miss + 1)); fi
  done <"$tmp/real.txt"

  local a=0 hit=0
  while IFS= read -r h; do
    [ -n "$h" ] || continue
    a=$((a + 1))
    c="$(LC_ALL=C grep -a -F -c -e "$h" "$so" 2>/dev/null || true)"
    if [ "${c:-0}" -gt 0 ]; then hit=$((hit + 1)); fi
  done <"$tmp/alias.txt"
  rm -rf "$tmp"

  if [ "$miss" -ne 0 ] || [ "$hit" -ne 0 ]; then
    echo "error: $label: injected-core gate failed (real hosts present $((n - miss))/$n, alias hosts present $hit/$a; values withheld)" >&2
    return 1
  fi
  echo "$label: injected-core gate passed (real hosts present $n/$n, alias hosts present 0/$a)"
  return 0
}
