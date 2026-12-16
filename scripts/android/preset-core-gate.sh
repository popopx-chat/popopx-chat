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

# Prints the operator ICE xcconfig path, or nothing when no candidate exists. The candidate order
# matches scripts/preset-nodes/generate_ice.py; an explicit POPOPX_ICE_XCCONFIG wins even when the
# file is missing so callers fail fast instead of silently falling back to an empty relay table.
popopx_ice_config_path() {
  if [ -n "${POPOPX_ICE_XCCONFIG:-}" ]; then
    printf '%s\n' "$POPOPX_ICE_XCCONFIG"
    return 0
  fi
  local candidate
  for candidate in \
    "$REPO_ROOT/local/private-servers/overrides/apps/ios/Local.xcconfig" \
    "$REPO_ROOT/apps/ios/Local.xcconfig" \
    "$REPO_ROOT/../popopx-chat/apps/ios/Local.xcconfig"; do
    if [ -f "$candidate" ]; then
      printf '%s\n' "$candidate"
      return 0
    fi
  done
  return 0
}

# Hard gate for the packaged ICE (STUN/TURN) obfuscation table: decode the generated arrays
# straight out of the glue library's ELF symbol table (the payload is XOR-obfuscated at rest,
# so strings never see it) and assert the build is in the state it claims. injected: marker=1,
# at least one stun url and one turn url with a credential pair, no .invalid placeholder host.
# fallback: marker=0 and the empty payload - a public build must carry no relay at all.
# Only counts are printed; urls and credentials never reach the log.
#
# usage: source scripts/android/preset-core-gate.sh; preset_ice_gate <libapp-lib.so> <label> <injected|fallback>
preset_ice_gate() {
  local so="$1" label="$2" mode="$3"
  if [ ! -f "$so" ]; then
    echo "error: $label: $so is missing; the ICE table lives in the packaged glue library" >&2
    return 1
  fi
  case "$mode" in
    injected|fallback) ;;
    *) echo "error: $label: unknown ICE gate mode '$mode' (injected|fallback)" >&2; return 1 ;;
  esac
  local out
  if ! out="$(python3 - "$so" "$mode" <<'EOF'
import struct, sys

path, mode = sys.argv[1], sys.argv[2]

with open(path, 'rb') as f:
    data = f.read()

if len(data) < 64 or data[:4] != b'\x7fELF' or data[4] != 2 or data[5] != 1:
    sys.exit('not a 64-bit little-endian ELF')

(e_shoff,) = struct.unpack_from('<Q', data, 0x28)
e_shentsize, e_shnum, _ = struct.unpack_from('<HHH', data, 0x3A)

sections = []
for i in range(e_shnum):
    off = e_shoff + i * e_shentsize
    _, sh_type = struct.unpack_from('<II', data, off)
    (sh_addr,) = struct.unpack_from('<Q', data, off + 0x10)
    (sh_offset,) = struct.unpack_from('<Q', data, off + 0x18)
    (sh_size,) = struct.unpack_from('<Q', data, off + 0x20)
    (sh_link,) = struct.unpack_from('<I', data, off + 0x28)
    sections.append({'type': sh_type, 'addr': sh_addr, 'offset': sh_offset,
                     'size': sh_size, 'link': sh_link})

symbols = {}
for sec in sections:
    if sec['type'] not in (2, 11):  # SHT_SYMTAB, SHT_DYNSYM
        continue
    strtab = sections[sec['link']]
    for j in range(sec['size'] // 24):
        off = sec['offset'] + j * 24
        (st_name,) = struct.unpack_from('<I', data, off)
        (st_shndx,) = struct.unpack_from('<H', data, off + 6)
        (st_value,) = struct.unpack_from('<Q', data, off + 8)
        (st_size,) = struct.unpack_from('<Q', data, off + 16)
        if st_name == 0 or st_shndx == 0:
            continue
        name_off = strtab['offset'] + st_name
        end = data.index(b'\0', name_off)
        name = data[name_off:end].decode('ascii', 'replace')
        if st_size > 0 or name not in symbols:
            symbols[name] = (st_value, st_size, st_shndx)

def symbol_bytes(name, size_hint=None):
    if name not in symbols:
        sys.exit(f'symbol {name} is missing from the glue library')
    value, size, shndx = symbols[name]
    if shndx >= len(sections):
        sys.exit(f'symbol {name} has no file-backed section')
    sec = sections[shndx]
    if size == 0:
        if size_hint is None:
            sys.exit(f'symbol {name} has no usable size')
        size = size_hint
    start = sec['offset'] + (value - sec['addr'])
    if start < 0 or start + size > len(data):
        sys.exit(f'symbol {name} lies outside the file')
    return data[start:start + size]

(length,) = struct.unpack('<I', symbol_bytes('popopx_ice_servers_length', 4))
if not 1 <= length <= (1 << 18):
    sys.exit(f'implausible payload length {length}')
segments = (length + 15) // 16
order = symbol_bytes('popopx_ice_servers_order', segments)
stream = symbol_bytes('popopx_ice_servers_stream', segments * 16)
table = symbol_bytes('popopx_ice_servers_data', segments * 16)

payload = bytearray(length)
for i in range(segments):
    base = order[i] * 16
    if base + 16 > len(table):
        sys.exit('segment order points outside the data table')
    n = min(16, length - i * 16)
    for j in range(n):
        payload[i * 16 + j] = table[base + j] ^ stream[i * 16 + j]
payload = bytes(payload)

(marker,) = struct.unpack('<i', symbol_bytes('popopx_ice_servers_injected', 4))

def fail(reason):
    sys.exit(f'{reason} (mode={mode}, marker={marker})')

stun_urls = turn_urls = turn_groups = malformed = 0
placeholder = 0
for line in payload.split(b'\n'):
    if not line:
        continue
    fields = line.split(b'\t')
    if len(fields) != 3:
        malformed += 1
        continue
    urls = fields[2].split()
    has_turn = False
    for url in urls:
        if url.startswith(b'turn:') or url.startswith(b'turns:'):
            turn_urls += 1
            has_turn = True
        elif url.startswith(b'stun:') or url.startswith(b'stuns:'):
            stun_urls += 1
        else:
            malformed += 1
    if has_turn:
        turn_groups += 1
        if not fields[0] or not fields[1]:
            malformed += 1
    if b'.invalid' in line:
        placeholder += 1

if mode == 'injected':
    if marker != 1:
        fail('the provenance marker is not 1')
    if malformed or placeholder:
        fail(f'the payload has {malformed} malformed record(s) and {placeholder} placeholder line(s)')
    if stun_urls < 1 or turn_urls < 1 or turn_groups < 1:
        fail(f'relay configuration is incomplete (stun={stun_urls}, turn={turn_urls})')
    print(f'mode=injected marker=1 stun_urls={stun_urls} turn_groups={turn_groups} '
          f'turn_urls={turn_urls} malformed=0 placeholder=0')
else:
    if marker != 0:
        fail('a non-injected build carries an injected provenance marker')
    if stun_urls or turn_urls or malformed or placeholder:
        fail(f'a non-injected build carries relay records (stun={stun_urls}, turn={turn_urls})')
    print('mode=fallback marker=0 records=0')
EOF
)"; then
    echo "error: $label: ICE gate failed (packaged table did not decode to the expected $mode state; values withheld)" >&2
    return 1
  fi
  echo "$label: ICE gate passed ($out)"
  return 0
}
