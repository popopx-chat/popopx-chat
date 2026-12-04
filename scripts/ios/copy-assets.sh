#!/bin/sh
set -eu

# Copies generated iOS assets into POPOPXAssets.xcassets.
# Intended to run as an Xcode Run Script build phase.
# Skips silently if neither POPOPX_ASSETS nor SIMPLEX_ASSETS is in
# SWIFT_ACTIVE_COMPILATION_CONDITIONS, or if the source directory is not found.
#
# The source path is resolved in order:
#   1. Command-line argument
#   2. POPOPX_ASSETS_DIR build setting (set in Local.xcconfig); SIMPLEX_ASSETS_DIR still works
#   3. No default — skips if neither is set
#
# Manual usage: ./scripts/copy-assets.sh path/to/assets

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"

# These localizations are added outside the Xcode project: project.pbxproj is not edited, so the
# Resources phase never sees them. Copy them into the built app here, renaming the Info.plist
# table to the name the bundle loads. Kept before the assets-flag exit so normal builds get them.
if [ -n "${TARGET_BUILD_DIR:-}" ] && [ -n "${UNLOCALIZED_RESOURCES_FOLDER_PATH:-}" ]; then
  DEST_DIR="$TARGET_BUILD_DIR/$UNLOCALIZED_RESOURCES_FOLDER_PATH"
  for lang in ar ko pt-BR; do
    SRC_LANG="$SCRIPT_DIR/../../apps/ios/$lang.lproj"
    if [ -d "$SRC_LANG" ]; then
      mkdir -p "$DEST_DIR/$lang.lproj"
      if [ -f "$SRC_LANG/Localizable.strings" ]; then
        cp "$SRC_LANG/Localizable.strings" "$DEST_DIR/$lang.lproj/Localizable.strings"
      fi
      if [ -f "$SRC_LANG/POPOPX--iOS--InfoPlist.strings" ]; then
        cp "$SRC_LANG/POPOPX--iOS--InfoPlist.strings" "$DEST_DIR/$lang.lproj/InfoPlist.strings"
      fi
    fi
  done
fi

# Skip if the assets flag is not set (unless run manually outside Xcode).  Both spellings count:
# Local.xcconfig is not tracked here, so a setup written before the rename must keep working.
# The gate keys on being inside an Xcode build, not on the variable being non-empty: Release
# defines no SWIFT_ACTIVE_COMPILATION_CONDITIONS at all, and treating that as "flag on" made
# every Release/Archive build print the missing-path warning below.
if [ $# -eq 0 ] && [ -n "${TARGET_BUILD_DIR:-}" ]; then
  case " ${SWIFT_ACTIVE_COMPILATION_CONDITIONS:-} " in
    *" POPOPX_ASSETS "* | *" SIMPLEX_ASSETS "*) ;;
    *) exit 0 ;;
  esac
fi

IOS_DIR="$SCRIPT_DIR/../../apps/ios/Shared/POPOPXAssets.xcassets"

ASSETS_ROOT="${1:-${POPOPX_ASSETS_DIR:-${SIMPLEX_ASSETS_DIR:-}}}"
if [ -z "$ASSETS_ROOT" ]; then
  echo "warning: POPOPX_ASSETS_DIR not set and no path argument provided" >&2
  exit 0
fi

SRC_DIR="$ASSETS_ROOT/ios/Assets.xcassets"

if [ ! -d "$SRC_DIR" ]; then
  echo "warning: source assets not found: $SRC_DIR (run resize.sh first)" >&2
  exit 0
fi

# Remove old imagesets but keep root Contents.json
find "$IOS_DIR" -name "*.imageset" -type d -exec rm -rf {} + 2>/dev/null || true

# Copy imagesets
for imageset in "$SRC_DIR"/*.imageset; do
  [ -d "$imageset" ] || continue
  cp -r "$imageset" "$IOS_DIR/"
  echo "Copied $(basename "$imageset")"
done

echo "Done. Assets copied to $IOS_DIR"
