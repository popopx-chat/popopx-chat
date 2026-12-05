#!/usr/bin/env bash
# Rebuilds the macOS app icon from the square brand artwork: the iOS master is composed into a
# superellipse ("squircle") body at 83% of the canvas, over a transparent field with a soft drop
# shadow, then the 16..512@2x iconset and distribute/popopx.icns are generated from it with the
# system tools. macOS does not mask .icns artwork itself, so the shape has to live in the pixels.
#
# Run after changing the brand artwork. verifyDistributeIcons in build.gradle.kts then re-decodes
# the result with the Dock's own decoder on every package.
set -euo pipefail
cd "$(dirname "$0")/.."

SRC="src/jvmMain/resources/brand/popopx_appicon.png"
DIST_PNG="src/jvmMain/resources/distribute/popopx.png"
IOS_ORIGINAL="../../ios/Shared/Assets.xcassets/AppIcon.appiconset/1024.png"
COMPOSER="scripts/compose-macos-squircle.swift"
OUT="src/jvmMain/resources/distribute/popopx.icns"

if [ ! -f "$IOS_ORIGINAL" ]; then
  echo "error: iOS master artwork not found at $IOS_ORIGINAL." >&2
  echo "       The committed popopx_appicon.png already carries the macOS shape; this script" >&2
  echo "       only needs re-running when the artwork itself changes." >&2
  exit 1
fi

# The square master must never be shipped as the macOS icon: compose the squircle first.
swift "$COMPOSER" "$IOS_ORIGINAL" "$SRC" 1024 0.83
cp "$SRC" "$DIST_PNG"

set_dir="$(mktemp -d)/POPOPX.iconset"
mkdir -p "$set_dir"
for spec in "16 16x16" "32 16x16@2x" "32 32x32" "64 32x32@2x" "128 128x128" \
            "256 128x128@2x" "256 256x256" "512 256x256@2x" "512 512x512" "1024 512x512@2x"; do
  px="${spec%% *}"
  name="${spec#* }"
  sips -z "$px" "$px" "$SRC" --out "$set_dir/icon_${name}.png" >/dev/null
done

iconutil -c icns "$set_dir" -o "$OUT"
sips -g pixelWidth -g hasAlpha "$SRC" | tail -2
ls -la "$OUT"
