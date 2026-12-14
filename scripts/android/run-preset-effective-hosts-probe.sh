#!/usr/bin/env bash
# Prove on a device that the core's effective preset hosts are the operator's real nodes.
#
# Extracts the packaged libraries from an assembled APK, cross-compiles the probe
# (preset-core-probe/probe_effective_hosts.c) for arm64-v8a with the NDK, pushes both to
# /data/local/tmp and runs it in the app's load order (libapp-lib.so first, RTLD_GLOBAL).
# Asserts the effective lists the core returns:
#   - both provenance markers read 1 (the app layer's injected node table is present),
#   - no host ends in .example.invalid (the tracked alias placeholder),
#   - each list has exactly as many hosts as enabledPopopxChatSMPServers / popopxXFTPServers
#     offer in the checkout's Presets.hs (13 / 5 today; a preview override can pass others),
#   - the ICE (STUN/TURN) table decodes consistently: injected (marker 1, >=1 STUN url and
#     >=1 credentialed TURN group) or fallback (marker 0, no relay records), malformed 0.
# Only counts are printed; the decoded hostnames and relay urls never reach the log.
#
# usage: run-preset-effective-hosts-probe.sh <apk> [expected-smp expected-xftp [ice-mode]]
#        ice-mode: injected | fallback | any (default any: internal consistency only)
# env:   ANDROID_SERIAL picks the device; ANDROID_NDK_HOME/ANDROID_HOME/ANDROID_SDK_ROOT
#        locate the NDK (falls back to ~/Library/Android/sdk/ndk/*).
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
APK="${1:?usage: $0 <apk> [expected-smp expected-xftp [ice-mode]]}"
APK="$(cd "$(dirname "$APK")" && pwd)/$(basename "$APK")"
ICE_MODE="${4:-any}"
case "$ICE_MODE" in
  injected|fallback|any) ;;
  *) echo "error: ice-mode must be injected, fallback or any (got '$ICE_MODE')" >&2; exit 2 ;;
esac

expected_counts() {
  python3 - "$REPO_ROOT/src/Popopx/Chat/Operators/Presets.hs" <<'EOF'
import re, sys

src = open(sys.argv[1]).read()

def rows(name):
    m = re.search(rf'{name} ::.*?{name} =\s*\n?\s*\[(.*?)\n\s*\]', src, re.S)
    if not m:
        sys.exit(f'error: could not locate the {name} list')
    return len(re.findall(r'"(?:smp|xfpt|xftp)://', m.group(1)))

print(rows('enabledPopopxChatSMPServers'), rows('popopxXFTPServers'))
EOF
}

if [ "$#" -ge 3 ]; then
  EXP_SMP="$2"
  EXP_XFTP="$3"
else
  read -r EXP_SMP EXP_XFTP <<<"$(expected_counts)"
fi
if [ -z "${EXP_SMP:-}" ] || [ -z "${EXP_XFTP:-}" ]; then
  echo "error: could not derive the expected host counts from Presets.hs" >&2
  exit 1
fi

find_ndk() {
  if [ -n "${ANDROID_NDK_HOME:-}" ] && [ -d "${ANDROID_NDK_HOME}" ]; then
    printf '%s\n' "$ANDROID_NDK_HOME"
    return
  fi
  local base="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Library/Android/sdk}}"
  ls -d "$base"/ndk/* 2>/dev/null | sort -V | tail -1
}
NDK="$(find_ndk)"
if [ -z "$NDK" ] || [ ! -d "$NDK" ]; then
  echo "error: no NDK found (set ANDROID_NDK_HOME or install one under \$ANDROID_HOME/ndk)" >&2
  exit 1
fi

CC="$(ls "$NDK"/toolchains/llvm/prebuilt/*/bin/aarch64-linux-android26-clang 2>/dev/null | head -1)"
if [ -z "$CC" ]; then
  echo "error: aarch64-linux-android26-clang not found under $NDK" >&2
  exit 1
fi

if ! command -v adb >/dev/null 2>&1; then
  sdk_base="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Library/Android/sdk}}"
  if [ -x "$sdk_base/platform-tools/adb" ]; then
    PATH="$sdk_base/platform-tools:$PATH"
    export PATH
  fi
fi
if ! command -v adb >/dev/null 2>&1; then
  echo "error: adb not found (install platform-tools or set ANDROID_HOME)" >&2
  exit 1
fi

adb_args=()
if [ -n "${ANDROID_SERIAL:-}" ]; then
  adb_args=(-s "$ANDROID_SERIAL")
fi
if ! adb "${adb_args[@]}" get-state >/dev/null 2>&1; then
  echo "error: adb sees no device (set ANDROID_SERIAL)" >&2
  exit 1
fi

TMP="$(mktemp -d "${TMPDIR:-/tmp}/popopx-preset-probe.XXXXXX")"
DEVICE_DIR="/data/local/tmp/popopx-preset-probe"
cleanup() {
  adb "${adb_args[@]}" shell rm -rf "$DEVICE_DIR" >/dev/null 2>&1 || true
  rm -rf "$TMP"
}
trap cleanup EXIT

unzip -o -q "$APK" 'lib/arm64-v8a/*.so' -d "$TMP/apk"
if [ ! -f "$TMP/apk/lib/arm64-v8a/libpopopx.so" ] || [ ! -f "$TMP/apk/lib/arm64-v8a/libapp-lib.so" ]; then
  echo "error: the APK carries no arm64-v8a core/glue pair at lib/arm64-v8a/" >&2
  exit 1
fi

"$CC" -O2 -o "$TMP/probe" "$REPO_ROOT/scripts/android/preset-core-probe/probe_effective_hosts.c"

adb "${adb_args[@]}" push -q "$TMP/apk/lib/arm64-v8a/." "$DEVICE_DIR/" >/dev/null
adb "${adb_args[@]}" push -q "$TMP/probe" "$DEVICE_DIR/probe" >/dev/null
adb "${adb_args[@]}" shell chmod 755 "$DEVICE_DIR/probe"

out="$TMP/device.out"
if ! adb "${adb_args[@]}" shell "cd $DEVICE_DIR && LD_LIBRARY_PATH=. ./probe app" >"$out" 2>&1; then
  echo "error: the probe exited non-zero on the device" >&2
  exit 1
fi

if ! grep -E '^SYMS smp_marker=1 xftp_marker=1 ' "$out" >/dev/null; then
  echo "error: the core does not see injected node markers on the device (SYMS line withheld)" >&2
  exit 1
fi

ice_field() { awk -F'[ =]' -v k="$1" '/^ICE marker=/{for (i = 1; i < NF; i++) if ($i == k) { print $(i + 1); exit }}' "$out"; }
ice_marker="$(ice_field marker)"
ice_rc="$(ice_field rc)"
ice_stun="$(ice_field stun_urls)"
ice_turn="$(ice_field turn_urls)"
ice_groups="$(ice_field turn_groups)"
ice_malformed="$(ice_field malformed)"
if [ -z "${ice_marker:-}" ] || [ -z "${ice_rc:-}" ]; then
  echo "error: the device probe printed no ICE line" >&2
  exit 1
fi
if [ "$ice_rc" != 0 ]; then
  echo "error: the ICE table did not decode on the device (rc=$ice_rc; values withheld)" >&2
  exit 1
fi
if [ "${ice_malformed:-0}" -ne 0 ]; then
  echo "error: the decoded ICE table has $ice_malformed malformed record url(s) (values withheld)" >&2
  exit 1
fi
if [ "$ice_marker" = 1 ]; then
  if [ "${ice_stun:-0}" -lt 1 ] || [ "${ice_turn:-0}" -lt 1 ] || [ "${ice_groups:-0}" -lt 1 ]; then
    echo "error: the injected ICE table is incomplete (stun=$ice_stun turn=$ice_turn groups=$ice_groups; values withheld)" >&2
    exit 1
  fi
elif [ "$ice_marker" = 0 ]; then
  if [ "${ice_stun:-0}" -ne 0 ] || [ "${ice_turn:-0}" -ne 0 ]; then
    echo "error: a fallback ICE table still carries relay records (stun=$ice_stun turn=$ice_turn; values withheld)" >&2
    exit 1
  fi
else
  echo "error: the ICE provenance marker is unreadable (marker=$ice_marker)" >&2
  exit 1
fi
if [ "$ICE_MODE" = injected ] && [ "$ice_marker" != 1 ]; then
  echo "error: this APK was expected to carry injected ICE servers, but the table is the fallback" >&2
  exit 1
fi
if [ "$ICE_MODE" = fallback ] && [ "$ice_marker" != 0 ]; then
  echo "error: this APK was expected to carry no ICE servers, but the table is injected" >&2
  exit 1
fi

section() { # section <SMP|XFTP>
  awk -v h="^$1 rc=0$" -v kind="$1" '
    $0 ~ h { on = 1; next }
    /^(SMP|XFTP) rc=/ { on = 0 }
    on && NF { print }
  ' "$out"
}
for kind in SMP XFTP; do
  hosts="$(section "$kind")"
  count="$(printf '%s\n' "$hosts" | grep -c . || true)"
  alias="$(printf '%s\n' "$hosts" | grep -c '\.example\.invalid$' || true)"
  if [ "${count:-0}" -eq 0 ]; then
    echo "error: the core returned an empty $kind list on the device" >&2
    exit 1
  fi
  if [ "${alias:-0}" -ne 0 ]; then
    echo "error: $kind effective hosts still contain $alias tracked alias host(s) (values withheld)" >&2
    exit 1
  fi
  if [ "$kind" = SMP ] && [ "$count" -ne "$EXP_SMP" ]; then
    echo "error: SMP effective list has $count host(s), expected $EXP_SMP" >&2
    exit 1
  fi
  if [ "$kind" = XFTP ] && [ "$count" -ne "$EXP_XFTP" ]; then
    echo "error: XFTP effective list has $count host(s), expected $EXP_XFTP" >&2
    exit 1
  fi
  echo "$kind effective hosts: $count host(s), 0 alias"
done

echo "markers: smp=1 xftp=1"
echo "ICE relay: marker=$ice_marker stun_urls=$ice_stun turn_urls=$ice_turn turn_groups=$ice_groups malformed=0 (values withheld)"
echo "effective-hosts probe passed (real hosts and relay configuration confirmed; values withheld)"
