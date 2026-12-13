#!/usr/bin/env bash
# Build the Android Haskell core archives, sanitized by default, injected on request.
#
# Default mode (A layer, round decision 2026-12-08): the archive carries the sanitized
# `example.invalid` presets only. Use it for anything that is not an operator test build - CI,
# open-source clones, F-Droid.
#
# --inject-core (round decision 2026-12-13, iOS parity): the wrapper
# scripts/android/core-with-prod-overrides.sh swaps the four preset-carrying core sources for the
# operator's overrides (local/private-servers/overrides/) for the duration of the nix build and
# restores the placeholders byte-identically on exit. The built libpopopx.so then COMPILES the real
# cluster as its defaults - exactly what scripts/ios/with-prod-overrides.sh does for the iOS core.
# This is the only mode that makes a device dial real nodes: the runtime weak-symbol seam in
# src/Popopx/Chat/Operators/PresetNodes.hs is bound statically inside libpopopx.so (zero dynamic
# relocations), so whatever the app layer's injected table holds, the seam peek reads the core's
# own stub and the compiled defaults win. The seam stays as a second source; correctness does not
# depend on it. In injected mode the archive deliberately carries production literals, so the
# forbidden-literals scan is skipped and `preset_core_gate` proves the compiled host set instead
# (real hosts present, tracked aliases absent; counts only).
#
# usage: build-local-prod-libs.sh [--inject-core] [--install <hold-dir>]
#   --install <hold-dir>  after the build, install the archives into
#                         apps/multiplatform/common/src/commonMain/cpp/android/libs/arm64-v8a/,
#                         moving the current ones to <hold-dir> first
#
# Without --install the injected archive is still verified (extracted to a temp dir). After a
# sanitized install this script proves what it built: the installed libraries must still name
# `example.invalid` (a positive control - a "sanitized" core with no placeholder was not this build)
# and must contain zero literals from local/private-servers/forbidden-literals.txt (the private
# manifest; a checkout without it can only run the placeholder control). Only counts are printed;
# the values never reach the log.
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$REPO_ROOT"

INJECT_CORE=0
INSTALL_HOLD=""
while [ $# -gt 0 ]; do
  case "$1" in
    --inject-core) INJECT_CORE=1; shift ;;
    --install)
      INSTALL_HOLD="${2:?--install needs a hold directory}"
      shift 2
      ;;
    *)
      echo "error: unknown argument '$1' (usage: build-local-prod-libs.sh [--inject-core] [--install <hold-dir>])" >&2
      exit 2
      ;;
  esac
done

source "$REPO_ROOT/scripts/android/preset-core-gate.sh"

export PATH="${HOME}/.nix-profile/bin:${PATH}"
# The Nix daemon pins its own proxy environment; a dead proxy in the caller's shell
# only breaks the CLI, so drop it here rather than debugging a hang later.
unset ALL_PROXY all_proxy http_proxy https_proxy HTTP_PROXY HTTPS_PROXY

if [ "$INJECT_CORE" -eq 1 ]; then
  echo "building the INJECTED core (the operator's real presets are compiled in): $(date '+%F %T')"
  RAW_OUT="$("$REPO_ROOT/scripts/android/core-with-prod-overrides.sh" nix build \
    '.#hydraJobs.x86_64-linux.aarch64-android:lib:popopx-chat' \
    '.#hydraJobs.x86_64-linux.aarch64-android:lib:support' \
    --extra-experimental-features "nix-command flakes" \
    --max-jobs 10 --print-out-paths --no-link \
    --option substituters "https://mirror.sjtu.edu.cn/nix-channels/store https://cache.nixos.org")"
else
  echo "building the sanitized core (production presets are NOT compiled in): $(date '+%F %T')"
  RAW_OUT="$(nix build \
    '.#hydraJobs.x86_64-linux.aarch64-android:lib:popopx-chat' \
    '.#hydraJobs.x86_64-linux.aarch64-android:lib:support' \
    --extra-experimental-features "nix-command flakes" \
    --max-jobs 10 --print-out-paths --no-link \
    --option substituters "https://mirror.sjtu.edu.cn/nix-channels/store https://cache.nixos.org")"
fi
echo "build finished: $(date '+%F %T')"

POPOPX_OUT="$(printf '%s\n' "$RAW_OUT" | grep -E '^/nix/store/[a-z0-9]+-' | sed -n 1p)"
SUPPORT_OUT="$(printf '%s\n' "$RAW_OUT" | grep -E '^/nix/store/[a-z0-9]+-' | sed -n 2p)"
if [ -z "$POPOPX_OUT" ] || [ -z "$SUPPORT_OUT" ]; then
  echo "error: nix build printed fewer than two store paths" >&2
  exit 1
fi

POPOPX_ZIP="$POPOPX_OUT/pkg-aarch64-android-libpopopx.zip"
SUPPORT_ZIP="$SUPPORT_OUT/pkg-aarch64-android-libsupport.zip"
for zip in "$POPOPX_ZIP" "$SUPPORT_ZIP"; do
  if [ ! -f "$zip" ]; then
    echo "error: expected $zip; the derivation output layout changed" >&2
    exit 1
  fi
done
echo "archives: $POPOPX_ZIP $SUPPORT_ZIP"

# Cross-library symbol topology (the preset-node seam keeps exactly this shape in both modes):
# the effective-hosts probe is exported, the decoder and both provenance markers are the WEAK
# stub definitions (the strong ones - and any build-time injected values - live in libapp-lib.so),
# and no static node table is compiled into the core.
seam_probe() {
  local so="$1"
  READELF=""
  if command -v readelf >/dev/null 2>&1; then
    READELF=readelf
  elif command -v llvm-readelf >/dev/null 2>&1; then
    READELF=llvm-readelf
  fi
  if [ -n "$READELF" ]; then
    dyn="$("$READELF" --dyn-syms --wide "$so")"
    missing=""
    # grep must consume the whole 35 MB stream: `grep -q` exits at the first match,
    # printf dies of SIGPIPE and `pipefail` turns a found symbol into a 141 failure.
    printf '%s\n' "$dyn" | LC_ALL=C grep 'popopx_chat_preset_effective_hosts' >/dev/null || missing="$missing export"
    printf '%s\n' "$dyn" | LC_ALL=C grep -E 'WEAK.*popopx_preset_nodes_copy' >/dev/null || missing="$missing weak-copy"
    printf '%s\n' "$dyn" | LC_ALL=C grep -E 'WEAK.*popopx_preset_nodes_smp_injected' >/dev/null || missing="$missing weak-smp-marker"
    printf '%s\n' "$dyn" | LC_ALL=C grep -E 'WEAK.*popopx_preset_nodes_xftp_injected' >/dev/null || missing="$missing weak-xftp-marker"
    if [ -n "$missing" ]; then
      echo "error: $so lacks preset-node seam symbols:$missing" >&2
      exit 1
    fi
    if printf '%s\n' "$dyn" | LC_ALL=C grep 'popopx_preset_nodes_smp_data' >/dev/null; then
      echo "error: $so defines a static preset-node table; the core must not carry one" >&2
      exit 1
    fi
    echo "seam probe: effective-hosts export, weak decoder + weak markers, no static node table"
  else
    echo "seam probe: readelf/llvm-readelf absent; run the handoff-listed readelf checks before installing" >&2
  fi
}

if [ "$INJECT_CORE" -eq 1 ] && [ -z "$INSTALL_HOLD" ]; then
  VERIFY_DIR="$(mktemp -d "${TMPDIR:-/tmp}/popopx-injected-core.XXXXXX")"
  unzip -o -q "$POPOPX_ZIP" -d "$VERIFY_DIR"
  preset_core_gate "$VERIFY_DIR/libpopopx.so" "built archive" || { rm -rf "$VERIFY_DIR"; exit 1; }
  seam_probe "$VERIFY_DIR/libpopopx.so"
  rm -rf "$VERIFY_DIR"
fi

if [ -n "$INSTALL_HOLD" ]; then
  LIBS_DIR="apps/multiplatform/common/src/commonMain/cpp/android/libs/arm64-v8a"
  echo "installing into $LIBS_DIR (hold: $INSTALL_HOLD)"
  mkdir -p "$INSTALL_HOLD"
  for f in "$LIBS_DIR"/*.so; do
    [ -e "$f" ] && mv "$f" "$INSTALL_HOLD/"
  done
  mkdir -p "$LIBS_DIR"
  unzip -o -q "$SUPPORT_ZIP" -d "$LIBS_DIR"
  unzip -o -q "$POPOPX_ZIP" -d "$LIBS_DIR"
  chmod u+w "$LIBS_DIR"/*.so
  ls -l "$LIBS_DIR"
  echo "INSTALL_OK"

  if [ "$INJECT_CORE" -eq 1 ]; then
    preset_core_gate "$LIBS_DIR/libpopopx.so" "installed core" || exit 1
    seam_probe "$LIBS_DIR/libpopopx.so"
    echo "injected-core: forbidden-literals scan skipped (the real topology is this build's payload)"
  else
    placeholders="$(LC_ALL=C grep -a -F -c 'example.invalid' "$LIBS_DIR"/*.so 2>/dev/null || true)"
    placeholders="$(printf '%s\n' "$placeholders" | awk -F: '{s += $NF} END {print s + 0}')"
    if [ "${placeholders:-0}" -eq 0 ]; then
      echo "error: the installed libraries name no example.invalid placeholder; this is not the sanitized build" >&2
      exit 1
    fi
    echo "sanitized-core probe: placeholder control hit"

    seam_probe "$LIBS_DIR/libpopopx.so"

    manifest="local/private-servers/forbidden-literals.txt"
    if [ -f "$manifest" ]; then
      checked=0
      leaked=0
      while IFS= read -r literal; do
        [ -n "$literal" ] || continue
        checked=$((checked + 1))
        n="$(LC_ALL=C grep -a -F -c -e "$literal" "$LIBS_DIR"/*.so 2>/dev/null || true)"
        n="$(printf '%s\n' "$n" | awk -F: '{s += $NF} END {print s + 0}')"
        if [ "${n:-0}" -gt 0 ]; then
          leaked=$((leaked + 1))
          echo "error: an installed library names a production literal ($n occurrence(s); value withheld)" >&2
        fi
      done <"$manifest"
      echo "sanitized-core probe: $checked forbidden literal(s) checked, $leaked leaked"
      if [ "$leaked" -ne 0 ]; then
        exit 1
      fi
    else
      echo "sanitized-core probe: private manifest absent (public clone); placeholder control only"
    fi
  fi
fi
