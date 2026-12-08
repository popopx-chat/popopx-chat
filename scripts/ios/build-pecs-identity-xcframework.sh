#!/bin/bash
# Build the static PopopxPECSCore XCFramework from the pinned vendored snapshot.
# Product: apps/ios/Vendor/generated/PopopxPECSCore.xcframework (gitignored).
set -euo pipefail

REPO="$(cd "$(dirname "$0")/../.." && pwd)"
VENDOR="$REPO/apps/ios/Vendor/PopopxPECSCore"
OUT="$REPO/apps/ios/Vendor/generated"
WORK="$OUT/build"
XCF="$OUT/PopopxPECSCore.xcframework"
SOURCES="ed25519 curve25519 sha256 sha512 hmac pal"
COMMON_FLAGS=(-std=c11 -Wall -Wextra -Wpedantic -Werror -fvisibility=hidden)

echo "== verify vendored snapshot =="
"$REPO/scripts/ios/verify-pecs-identity-sources.sh"

echo "== toolchain =="
SDK_DEV="$(xcrun --sdk iphoneos --show-sdk-path)"
SDK_SIM="$(xcrun --sdk iphonesimulator --show-sdk-path)"
echo "sdk_device=$SDK_DEV"
echo "sdk_simulator=$SDK_SIM"

rm -rf "$WORK" "$XCF"
mkdir -p "$WORK"

compile() { # $1 config $2 target $3 sdk $4 outdir
  local config="$1" target="$2" sdk="$3" out="$4" opt
  mkdir -p "$out"
  if [ "$config" = "Release" ]; then opt=(-O2 -DNDEBUG); else opt=(-O0 -g); fi
  for f in $SOURCES; do
    clang -c "${opt[@]}" "${COMMON_FLAGS[@]}" \
      -I"$VENDOR/include" -I"$VENDOR/sources/core" \
      -target "$target" -isysroot "$sdk" \
      "$VENDOR/sources/core/$f.c" -o "$out/$f.o"
  done
}

echo "== compile Debug + Release, device + simulator =="
compile Debug   arm64-apple-ios17.0           "$SDK_DEV" "$WORK/debug-device"
compile Debug   arm64-apple-ios17.0-simulator "$SDK_SIM" "$WORK/debug-simulator"
compile Release arm64-apple-ios17.0           "$SDK_DEV" "$WORK/release-device"
compile Release arm64-apple-ios17.0-simulator "$SDK_SIM" "$WORK/release-simulator"
echo "COMPILE_DEBUG_DEVICE=PASS"
echo "COMPILE_DEBUG_SIMULATOR=PASS"
echo "COMPILE_RELEASE_DEVICE=PASS"
echo "COMPILE_RELEASE_SIMULATOR=PASS"

package_slice() { # $1 objdir $2 outdir $3 platform
  local obj="$1" out="$2" platform="$3"
  local fw="$out/PopopxPECSCore.framework"
  mkdir -p "$fw/Headers/popopx" "$fw/Modules"
  # Archive member mtimes are the only nondeterminism in this pipeline (the
  # .o files are byte-identical across runs); ZERO_AR_DATE pins them to the
  # epoch so two clean builds produce the same slice SHA-256.
  ZERO_AR_DATE=1 libtool -static -o "$fw/PopopxPECSCore" "$obj"/*.o
  cp "$VENDOR"/include/popopx/*.h "$fw/Headers/popopx/"
  # The vendored public headers include each other as "popopx/<name>.h".
  # Quoted includes resolve relative to the including file first, so from
  # Headers/popopx/x.h that spelling needs Headers/popopx/popopx/. A self
  # symlink satisfies it without relying on a search path: Xcode's explicit
  # module scanner builds the module from the product copy, where the
  # consumer target's HEADER_SEARCH_PATHS are not guaranteed to apply.
  ln -s . "$fw/Headers/popopx/popopx"
  : > "$fw/Headers/PopopxPECSCore.h"
  for h in "$VENDOR"/include/popopx/*.h; do
    printf '#include "popopx/%s"\n' "$(basename "$h")"
  done >> "$fw/Headers/PopopxPECSCore.h"
  cat > "$fw/Modules/module.modulemap" <<'EOF'
framework module PopopxPECSCore {
    umbrella header "PopopxPECSCore.h"
    export *
    module * { export * }
}
EOF
  cat > "$fw/Info.plist" <<EOF
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict>
<key>CFBundleIdentifier</key><string>com.popopx.PopopxPECSCore</string>
<key>CFBundleName</key><string>PopopxPECSCore</string>
<key>CFBundlePackageType</key><string>FMWK</string>
<key>CFBundleShortVersionString</key><string>1.0</string>
<key>CFBundleVersion</key><string>1</string>
<key>CFBundleSupportedPlatforms</key><array><string>$platform</string></array>
<key>MinimumOSVersion</key><string>17.0</string>
</dict></plist>
EOF
}

echo "== package static framework slices =="
package_slice "$WORK/release-device" "$WORK/pkg-device" iPhoneOS
package_slice "$WORK/release-simulator" "$WORK/pkg-simulator" iPhoneSimulator

echo "== create xcframework =="
xcodebuild -create-xcframework \
  -framework "$WORK/pkg-device/PopopxPECSCore.framework" \
  -framework "$WORK/pkg-simulator/PopopxPECSCore.framework" \
  -output "$XCF"

echo "== slice assertions =="
SLICES="$(/usr/libexec/PlistBuddy -c 'Print :AvailableLibraries' "$XCF/Info.plist" | grep LibraryIdentifier | sed -E 's/.*= //' | sort | tr '\n' ' ')"
[ "$SLICES" = "ios-arm64 ios-arm64-simulator " ] || { echo "FAIL: unexpected slices: $SLICES"; exit 1; }
echo "SLICES=$SLICES"
for slice in ios-arm64 ios-arm64-simulator; do
  BIN="$XCF/$slice/PopopxPECSCore.framework/PopopxPECSCore"
  lipo -info "$BIN" | grep -q "arm64" || { echo "FAIL: $slice not arm64"; exit 1; }
  nm -g "$BIN" | grep -q "T _popopx_ed25519_public_key_eligible" || { echo "FAIL: predicate not exported in $slice"; exit 1; }
  echo "SLICE_OK=$slice"
done

echo "== swift import + link smoke =="
cat > "$WORK/smoke.swift" <<'EOF'
import PopopxPECSCore
var reason = popopx_ed25519_key_reason(rawValue: 255)
let rc = popopx_ed25519_public_key_eligible(nil, 0, &reason)
precondition(rc == POPOPX_ERR_ARG)
precondition(reason.rawValue == POPOPX_ED25519_KEY_INVALID_ARGUMENT.rawValue)
precondition(POPOPX_ED25519_KEY_OK.rawValue == 0)
EOF
for slice in ios-arm64 ios-arm64-simulator; do
  if [ "$slice" = "ios-arm64" ]; then SDK="$SDK_DEV"; TARGET=arm64-apple-ios17.0; else SDK="$SDK_SIM"; TARGET=arm64-apple-ios17.0-simulator; fi
  swiftc "$WORK/smoke.swift" -o "$WORK/smoke-$slice" -target "$TARGET" -sdk "$SDK" \
    -F "$XCF/$slice" -Xcc -I -Xcc "$XCF/$slice/PopopxPECSCore.framework/Headers" \
    -framework PopopxPECSCore
  echo "SWIFT_LINK_SMOKE=$slice PASS"
  # Same consumer shape Xcode gives the app: framework search path only, no
  # -I. This is the configuration the explicit module scanner uses.
  swiftc "$WORK/smoke.swift" -o "$WORK/smoke-fonly-$slice" -target "$TARGET" -sdk "$SDK" \
    -F "$XCF/$slice" \
    -framework PopopxPECSCore
  echo "SWIFT_FRAMEWORK_ONLY_SMOKE=$slice PASS"
done

echo "== build-info =="
python3 - "$REPO" "$VENDOR" "$XCF" <<'PY'
import datetime, hashlib, json, subprocess, sys
from pathlib import Path

repo, vendor, xcf = Path(sys.argv[1]), Path(sys.argv[2]), Path(sys.argv[3])
manifest = json.loads((vendor / 'MANIFEST.json').read_text())

def sha(p):
    return hashlib.sha256(p.read_bytes()).hexdigest()

def run(*cmd):
    return subprocess.check_output(cmd, text=True).strip()

slices = {}
for s in ('ios-arm64', 'ios-arm64-simulator'):
    binary = xcf / s / 'PopopxPECSCore.framework' / 'PopopxPECSCore'
    syms = [l.split()[-1] for l in run('nm', '-g', str(binary)).splitlines() if ' T ' in l]
    slices[s] = {
        'binary_sha256': sha(binary),
        'global_text_symbols': sorted(syms),
    }

info = {
    'name': 'PopopxPECSCore',
    'embedded_tag': manifest['embedded_tag'],
    'embedded_commit': manifest['embedded_commit'],
    'built_at_utc': datetime.datetime.now(datetime.timezone.utc).strftime('%Y-%m-%dT%H:%M:%SZ'),
    'clang': run('clang', '--version').splitlines()[0],
    'xcodebuild': run('xcodebuild', '-version').splitlines()[0],
    'device_target': 'arm64-apple-ios17.0',
    'simulator_target': 'arm64-apple-ios17.0-simulator',
    'flags': '-std=c11 -Wall -Wextra -Wpedantic -Werror -fvisibility=hidden',
    'sources_sha256': {e['path']: e['sha256'] for e in manifest['files']},
    'corpus_sha256': manifest['corpus']['sha256'],
    'slices': slices,
}
out = xcf.parent / 'build-info.json'
out.write_text(json.dumps(info, indent=2, sort_keys=True) + '\n')
print('BUILD_INFO=' + str(out))
print('BUILD_INFO_SHA256=' + sha(out))
PY

echo "XCFRAMEWORK_BUILD=PASS"
