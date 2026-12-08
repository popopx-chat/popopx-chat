#!/usr/bin/env bash
# Build the debug APKs with the operator's real bootstrap values compiled in.
#
# The tracked sources carry placeholder addresses only (build-local-prod-libs.sh covers the core library half of
# the same problem). This script reads the real values from the git-ignored local/private-servers/overrides/ -
# the same copies the Nix/CI builds swap in - and passes them to the gradle build as -P properties, which
# :common bakes into BuildConfigCommon. Nothing is printed and nothing is written to the tracked tree; the
# generated BuildConfig and the APKs under build/ hold the values, as any operator build's outputs do.
#
# What the values feed:
#   popopx.config.channel.uri          PopopxOfficialConfigLinks.CHANNEL_URI   (signed cluster config channel)
#   popopx.config.bot.uri              PopopxOfficialConfigLinks.BOT_URI       (receipts for applied configs)
#   popopx.admitted.hostname.suffixes  PopopxServerConfigLimits.ADMITTED_HOSTNAME_SUFFIXES
#   popopx.team.uri                    popopxTeamUri (Settings support contact; iOS: POPOPX_TEAM_URL)
#
# The two halves are built separately because they need different hosts: the core libraries are x86_64-linux
# derivations (build-local-prod-libs.sh, run there), while the APK assembles natively here. If the libraries in
# the tree still carry placeholder presets this script says so up front - the APK will run, the runtime signed
# channel can still deliver the real roster as frames, but the compiled-in relay roster stays a placeholder
# roster until the library half is built with overrides and the APK rebuilt.
#
# usage: build-local-prod-apks.sh [flavor...]   (flavors: foss google; default: both)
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

# Read into variables and never echo: a printed address lives on in scrollback and every pasted log.
CHANNEL="$(sed -nE 's/.*officialConfigChannelURI = "([^"]*)".*/\1/p' "$SWIFT")"
BOT="$(sed -nE 's/.*officialConfigBotURI = "([^"]*)".*/\1/p' "$SWIFT")"
# The support contact is not in the overrides tree: iOS reads it straight from the git-ignored
# apps/ios/Local.xcconfig into Info.plist as `$(POPOPX_TEAM_URL)`. Take it from, in order, an override
# copy, this checkout's own Local.xcconfig, or the sibling checkout this worktree was cut from.
TEAM_XC="$OVERRIDES/apps/ios/Local.xcconfig"
[ -f "$TEAM_XC" ] || TEAM_XC="$REPO_ROOT/apps/ios/Local.xcconfig"
[ -f "$TEAM_XC" ] || TEAM_XC="$REPO_ROOT/../popopx-chat/apps/ios/Local.xcconfig"
if [ ! -f "$TEAM_XC" ]; then
  echo "error: Local.xcconfig with POPOPX_TEAM_URL not found (checked the overrides tree, this checkout and ../popopx-chat)" >&2
  exit 1
fi
TEAM="$(sed -nE 's/^[[:space:]]*POPOPX_TEAM_URL[[:space:]]*=[[:space:]]*([^[:space:]]+).*/\1/p' "$TEAM_XC")"
SUFFIXES="$(python3 - "$PRESETS" <<'EOF'
import re, sys
hs = open(sys.argv[1]).read()
m = re.search(r'serverDomains\s*=\s*\[(.*?)\]', hs, re.S)
items = re.findall(r'"([^"]*)"', m.group(1)) if m else []
print(",".join("." + i.strip(".") for i in items if i.strip()))
EOF
)"

for name_value in "channel:$CHANNEL" "bot:$BOT" "suffixes:$SUFFIXES" "team:$TEAM"; do
  if [ -z "${name_value#*:}" ]; then
    echo "error: could not extract ${name_value%%:*} from $OVERRIDES" >&2
    exit 1
  fi
done

flavors=("$@")
if [ ${#flavors[@]} -eq 0 ]; then
  flavors=(foss google)
fi
tasks=()
for flavor in "${flavors[@]}"; do
  case "$flavor" in
    foss) tasks+=(":android:assembleFossDebug") ;;
    google) tasks+=(":android:assembleGoogleDebug") ;;
    *) echo "error: unknown flavor '$flavor' (foss|google)" >&2; exit 1 ;;
  esac
done

LIBS_DIR="apps/multiplatform/common/src/commonMain/cpp/android/libs/arm64-v8a"
# grep -c rather than -q: an early-exiting grep hands `strings` a SIGPIPE, and pipefail then reports the
# pipeline as failed even though the match was found.
placeholder_rows=0
if [ -d "$LIBS_DIR" ]; then
  placeholder_rows="$(strings -a "$LIBS_DIR"/*.so 2>/dev/null | grep -c 'example\.invalid' || true)"
fi
if [ "${placeholder_rows:-0}" -gt 0 ]; then
  echo "warning: the core libraries still carry placeholder presets; the compiled-in relay roster will be" >&2
  echo "         placeholders until scripts/android/build-local-prod-libs.sh runs on an x86_64-linux host" >&2
  echo "         and this script rebuilds the APK from the installed libraries." >&2
fi

echo "building ${flavors[*]} with the real bootstrap (injected, not printed): $(date '+%F %T')"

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
./gradlew --no-daemon \
  -Pandroid.injected.build.abi=arm64-v8a \
  "-Ppopopx.config.channel.uri=$CHANNEL" \
  "-Ppopopx.config.bot.uri=$BOT" \
  "-Ppopopx.admitted.hostname.suffixes=$SUFFIXES" \
  "-Ppopopx.team.uri=$TEAM" \
  "${tasks[@]}"

for flavor in "${flavors[@]}"; do
  apk="android/build/intermediates/apk/$flavor/debug/android-$flavor-arm64-v8a-debug.apk"
  if [ ! -f "$apk" ]; then
    echo "error: expected APK $apk; the output layout changed" >&2
    exit 1
  fi
  printf '%s  %s bytes  %s\n' "$(shasum -a 256 "$apk" | cut -d' ' -f1)" "$(stat -f%z "$apk")" "$apk"
done
