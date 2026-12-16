#!/usr/bin/env bash
# Build the debug APKs for an operator checkout (round decision 2026-12-08, A + B + C).
#
# Address policy: the dex carries no production address at all. The operator's real values live in the
# git-ignored local/private-servers/ tree and reach a device only through the obfuscated native preset
# tables: popopx-presets-gen.py reads channel/bot (private Swift handler copy) and team (git-ignored
# Local.xcconfig) into an untracked C table that :common's CMake compiles into libapp-lib.so, while the
# gradle step runs through with-prod-overrides.sh, which generates the canonical SMP/XFTP hostname table
# (scripts/preset-nodes/generate.py) from preset-nodes.env when one is present. PopopxPresetUris decodes
# each URI on demand through JNI and wipes the plaintext buffer after copying it into Kotlin.
# The one value still injected into BuildConfigCommon is popopx.admitted.hostname.suffixes - bare
# domain suffixes carry no address, and the signed-channel hostname check needs them at build time.
#
# The generated table is a build artifact, not a source: this script removes it (and the CMake cache
# that selected it) on exit, so a later plain ./gradlew build reconfigures against the tracked
# placeholder default instead of silently linking a stale operator table.
#
# The Haskell core is built separately on an x86_64-linux host by build-local-prod-libs.sh and is
# always sanitized (A layer); this script only assembles the APK. If the libraries in the tree still
# carry production literals (a stale override build), that is reported as a warning - the dex and
# glue-library guarantees below are independent of it.
#
# Post-build probe, per flavor, on the APK itself: the dex must still name example.invalid (positive
# control for the Kotlin fallbacks), libapp-lib.so must carry the preset table, and every literal in
# local/private-servers/forbidden-literals.txt that the deliberately-injected hostname suffixes do not
# carry must appear zero times across classes*.dex and libapp-lib.so. Only counts are printed; the
# values never reach the log.
#
# ICE (STUN/TURN) gate, per flavor: the relay table compiled into libapp-lib.so is decoded from the
# ELF symbol table (scripts/android/preset-core-gate.sh) and must match the build's mode - injected:
# provenance marker 1, at least one STUN url and one credentialed TURN url, no .invalid placeholder;
# fallback: marker 0 and an empty payload. This is what makes the D2 guarantee checkable: an
# operator build can no longer silently ship calls without a relay.
#
# Injected-core hard gate (round decision 2026-12-13): whenever node injection is active for this
# build (POPOPX_PRESET_NODES_ENV set, or local/private-servers/preset-nodes.env present), the core
# packaged into the APK must be the injected one - the runtime seam is statically bound inside
# libpopopx.so, so a sanitized core would silently dial the example.invalid aliases. The gate
# extracts lib/arm64-v8a/libpopopx.so from the assembled APK and blocks the flavor unless every real
# preset host is present and no tracked alias host appears (scripts/android/preset-core-gate.sh).
# Build the injected core on the x86_64-linux host with build-local-prod-libs.sh --inject-core.
#
# usage: build-local-prod-apks.sh [flavor...]   (flavors: foss play; default: both)
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$REPO_ROOT"

OVERRIDES="local/private-servers/overrides"
SWIFT="$OVERRIDES/apps/ios/Shared/Features/ServerConfigSync/PopopxServerConfigSignalHandler.swift"
PRESETS="$OVERRIDES/src/Popopx/Chat/Operators/Presets.hs"
for f in "$SWIFT" "$PRESETS"; do
  if [ ! -f "$f" ]; then
    echo "error: $f is missing; this script exists only for a checkout with local/private-servers" >&2
    exit 1
  fi
done

# The signed-channel hostname check stays a build-time config: those are bare suffixes, not addresses.
SUFFIXES="$(python3 - "$PRESETS" <<'EOF'
import re, sys
hs = open(sys.argv[1]).read()
m = re.search(r'serverDomains\s*=\s*\[(.*?)\]', hs, re.S)
items = re.findall(r'"([^"]*)"', m.group(1)) if m else []
print(",".join("." + i.strip(".") for i in items if i.strip()))
EOF
)"
if [ -z "$SUFFIXES" ]; then
  echo "error: could not extract suffixes from $PRESETS" >&2
  exit 1
fi

GEN_C="$REPO_ROOT/apps/multiplatform/common/build/presets/popopx_presets_gen.c"
CXX_CACHE="$REPO_ROOT/apps/multiplatform/android/.cxx"

# Node injection is active under the same rule with-prod-overrides.sh applies to the gradle step.
source "$REPO_ROOT/scripts/android/preset-core-gate.sh"
INJECT_MODE=0
if [ -n "${POPOPX_PRESET_NODES_ENV:-}" ] || [ -f "$REPO_ROOT/local/private-servers/preset-nodes.env" ]; then
  INJECT_MODE=1
fi
# The ICE (STUN/TURN) table is injected from the operator Local.xcconfig whenever one is
# available (POPOPX_ICE_XCCONFIG overrides the candidate search), independently of nodes.
# A node-injected build must also carry relay records (D2), while a public clone keeps the
# empty fallback with no relay records at all.
ICE_CONFIG_FILE="$(popopx_ice_config_path)"
if [ -n "${POPOPX_ICE_XCCONFIG:-}" ] && [ ! -f "$ICE_CONFIG_FILE" ]; then
  echo "error: POPOPX_ICE_XCCONFIG points at missing $ICE_CONFIG_FILE" >&2
  exit 2
fi
ICE_INJECT=0
if [ -n "$ICE_CONFIG_FILE" ]; then
  if [ ! -f "$ICE_CONFIG_FILE" ]; then
    echo "error: ICE config candidate is missing at $ICE_CONFIG_FILE" >&2
    exit 2
  fi
  ICE_INJECT=1
fi
if [ "$INJECT_MODE" -eq 1 ] && [ "$ICE_INJECT" -eq 0 ]; then
  echo "error: injected preset nodes require a call relay ICE config (D2); set POPOPX_ICE_XCCONFIG or provide Local.xcconfig" >&2
  exit 1
fi
if [ "$ICE_INJECT" -eq 1 ]; then ICE_MODE=injected; else ICE_MODE=fallback; fi

# Absolute paths on purpose: the gradle step below runs from apps/multiplatform, and the EXIT trap must
# still find the same files if that step fails.
cleanup() {
  rm -f "$GEN_C"
  rm -rf "$CXX_CACHE"
}
trap cleanup EXIT

# The generator resolves the private sources itself (overrides copy, this checkout, sibling checkout
# for Local.xcconfig; preset-nodes.env is optional). It prints only counts and byte sizes.
python3 scripts/android/popopx-presets-gen.py --out "$GEN_C"

flavors=("$@")
if [ ${#flavors[@]} -eq 0 ]; then
  flavors=(foss play)
fi
tasks=()
for flavor in "${flavors[@]}"; do
  case "$flavor" in
    foss) tasks+=(":android:assembleFossDebug") ;;
    play) tasks+=(":android:assemblePlayDebug") ;;
    *) echo "error: unknown flavor '$flavor' (foss|play)" >&2; exit 1 ;;
  esac
done

# A fresh configure is what selects the generated table; a cached one would keep the previous answer.
rm -rf "$CXX_CACHE"

LIBS_DIR="apps/multiplatform/common/src/commonMain/cpp/android/libs/arm64-v8a"
if [ "$INJECT_MODE" -eq 1 ]; then
  # Injection is on, so the packaged core must compile the same real cluster. A sanitized core here
  # is exactly the 2026-12-13 cross-e2e failure; block the build instead of shipping it.
  preset_core_gate "$LIBS_DIR/libpopopx.so" "installed core (pre-build)" || exit 1
else
  # grep -c rather than -q: an early-exiting grep hands `strings` a SIGPIPE, and pipefail then reports the
  # pipeline as failed even though the match was found.
  core_hits=0
  if [ -d "$LIBS_DIR" ]; then
    manifest="local/private-servers/forbidden-literals.txt"
    if [ -f "$manifest" ]; then
      while IFS= read -r literal; do
        [ -n "$literal" ] || continue
        n="$(LC_ALL=C grep -a -F -c -e "$literal" "$LIBS_DIR"/libpopopx.so 2>/dev/null || true)"
        if [ "${n:-0}" -gt 0 ]; then
          core_hits=$((core_hits + 1))
        fi
      done <"$manifest"
    fi
  fi
  if [ "$core_hits" -gt 0 ]; then
    echo "warning: the installed core library still carries production literals ($core_hits manifest entr(y/ies))." >&2
    echo "         That is a stale override build; run scripts/android/build-local-prod-libs.sh --install on the" >&2
    echo "         x86_64-linux host and rebuild. The dex and glue-library guarantees are unaffected." >&2
  fi
fi

echo "building ${flavors[*]} with the native preset table (generated, not printed): $(date '+%F %T')"

# This Mac has no system Java and the Android SDK sits outside the default lookup; both fallbacks are the ones
# the dmg and APK rounds on this machine were built with. A caller who exported either keeps their value.
if [ -z "${JAVA_HOME:-}" ]; then
  for candidate in "$HOME/Library/Caches/popopx-desktop-build/jdk-extract/jdk-17.0.13+11/Contents/Home" \
    /opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home; do
    if [ -x "$candidate/bin/java" ]; then export JAVA_HOME="$candidate"; break; fi
  done
fi
if [ -z "${ANDROID_HOME:-}" ] && [ -d "$HOME/Library/Android/sdk" ]; then
  export ANDROID_HOME="$HOME/Library/Android/sdk"
  export ANDROID_SDK_ROOT="$ANDROID_HOME"
fi
# Gradle-spawned helpers (cmake for :external, anything else shelled out) must be findable.
export PATH="/opt/homebrew/bin:$PATH"

cd apps/multiplatform
# The Play license public key (public material, but production config) lives with the other local
# overrides; without the file the play build bakes an empty key, which refuses every Play purchase.
gradle_args=(
  --no-daemon
  -Pandroid.injected.build.abi=arm64-v8a
  "-Ppopopx.admitted.hostname.suffixes=$SUFFIXES"
)
license_key_file="$REPO_ROOT/local/private-servers/play-license-public-key.txt"
if [ -f "$license_key_file" ]; then
  gradle_args+=("-Ppopopx.playLicensePublicKey=$(tr -d '\r\n' <"$license_key_file")")
fi
gradle_args+=("${tasks[@]}")
# Route gradle through the preset-node wrapper: with a private env it generates the
# obfuscated node tables for this build and restores the committed fallback on exit;
# without one it is a passthrough (CI / F-Droid / clones behave exactly as before).
"$REPO_ROOT/scripts/android/with-prod-overrides.sh" ./gradlew "${gradle_args[@]}"
cd "$REPO_ROOT"

manifest="local/private-servers/forbidden-literals.txt"
for flavor in "${flavors[@]}"; do
  apk="apps/multiplatform/android/build/intermediates/apk/$flavor/debug/android-$flavor-arm64-v8a-debug.apk"
  if [ ! -f "$apk" ]; then
    echo "error: expected APK $apk; the output layout changed" >&2
    exit 1
  fi

  probe="$(mktemp -d "${TMPDIR:-/tmp}/popopx-apkprobe.XXXXXX")"
  unzip -o -q "$apk" 'classes*.dex' 'lib/arm64-v8a/libapp-lib.so' 'lib/arm64-v8a/libpopopx.so' -d "$probe"

  placeholders="$(LC_ALL=C grep -a -F -c 'example.invalid' "$probe"/classes*.dex 2>/dev/null || true)"
  placeholders="$(printf '%s\n' "$placeholders" | awk -F: '{s += $NF} END {print s + 0}')"
  blob="$(LC_ALL=C grep -a -F -c 'popopx_presets_cipher' "$probe/lib/arm64-v8a/libapp-lib.so" 2>/dev/null || true)"
  markers="$(LC_ALL=C grep -a -c 'popopx_preset_nodes_smp_injected' "$probe/lib/arm64-v8a/libapp-lib.so" 2>/dev/null || true)"
  markers="${markers:-0}"
  if [ "${placeholders:-0}" -eq 0 ] || [ "${blob:-0}" -eq 0 ] || [ "$markers" -eq 0 ]; then
    echo "error: $flavor probe failed (placeholder control $placeholders, preset table $blob, node markers $markers)" >&2
    rm -rf "$probe"
    exit 1
  fi

  if [ "$INJECT_MODE" -eq 1 ]; then
    preset_core_gate "$probe/lib/arm64-v8a/libpopopx.so" "$flavor packaged core" || { rm -rf "$probe"; exit 1; }
  fi
  preset_ice_gate "$probe/lib/arm64-v8a/libapp-lib.so" "$flavor packaged ICE table" "$ICE_MODE" || { rm -rf "$probe"; exit 1; }

  if [ -f "$manifest" ]; then
    checked=0
    exempted=0
    leaked=0
    while IFS= read -r literal; do
      [ -n "$literal" ] || continue
      # The bare-domain suffixes are injected on purpose; a manifest entry they carry cannot be gated.
      if [[ "$SUFFIXES" == *"$literal"* ]]; then
        exempted=$((exempted + 1))
        continue
      fi
      checked=$((checked + 1))
      n="$(cat "$probe"/classes*.dex "$probe/lib/arm64-v8a/libapp-lib.so" 2>/dev/null | LC_ALL=C grep -a -F -c -e "$literal" || true)"
      if [ "${n:-0}" -gt 0 ]; then
        leaked=$((leaked + 1))
        echo "error: $flavor carries a production literal in the dex or glue library ($n occurrence(s); value withheld)" >&2
      fi
    done <"$manifest"
    echo "$flavor probe: $checked literal(s) checked, $exempted exempted by the injected suffixes, $leaked leaked"
    if [ "$leaked" -ne 0 ]; then
      rm -rf "$probe"
      exit 1
    fi
  else
    echo "$flavor probe: private manifest absent (public clone); placeholder and table controls only"
  fi
  rm -rf "$probe"

  printf '%s  %s bytes  %s\n' "$(shasum -a 256 "$apk" | cut -d' ' -f1)" "$(stat -f%z "$apk")" "$apk"
done
