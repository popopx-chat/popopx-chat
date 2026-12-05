#!/usr/bin/env bash
# Rebuilds distribute/popopx.icns from the official 1024x1024 brand mark using only macOS
# system tools (sips + iconutil). Run after changing the brand artwork; verifyDistributeIcons
# in build.gradle.kts then re-decodes the result with the Dock's own decoder on every package.
set -euo pipefail
cd "$(dirname "$0")/.."

SRC="src/jvmMain/resources/brand/popopx_appicon.png"
IOS_ORIGINAL="../../ios/Shared/Assets.xcassets/AppIcon.appiconset/1024.png"
OUT="src/jvmMain/resources/distribute/popopx.icns"

# The in-lane brand icon must stay byte-identical to the iOS App Store original.
if [ -f "$IOS_ORIGINAL" ]; then
  if [ "$(shasum -a 256 "$IOS_ORIGINAL" | cut -d' ' -f1)" != "$(shasum -a 256 "$SRC" | cut -d' ' -f1)" ]; then
    echo "error: $SRC differs from the iOS original $IOS_ORIGINAL" >&2
    exit 1
  fi
else
  echo "warning: iOS original not found at $IOS_ORIGINAL; using the in-lane copy" >&2
fi

set_dir="$(mktemp -d)/POPOPX.iconset"
mkdir -p "$set_dir"
for spec in "16 16x16" "32 16x16@2x" "32 32x32" "64 32x32@2x" "128 128x128" \
            "256 128x128@2x" "256 256x256" "512 256x256@2x" "512 512x512" "1024 512x512@2x"; do
  px="${spec%% *}"
  name="${spec#* }"
  sips -z "$px" "$px" "$SRC" --out "$set_dir/icon_${name}.png" >/dev/null
done

iconutil -c icns "$set_dir" -o "$OUT"
sips -g pixelWidth -g typeIdentifier "$OUT" | tail -2
ls -la "$OUT"
