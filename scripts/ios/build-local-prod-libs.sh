#!/usr/bin/env bash
# Build the iOS Haskell core archives with the operator's real cluster compiled in.
#
# The tracked sources carry placeholder hosts only. This script applies the real
# production presets from the git-ignored local/private-servers/overrides/ for the
# duration of the same Nix derivation the release build runs
# (`aarch64-darwin-ios:lib:popopx-chat`), and restores the placeholders afterwards —
# the working tree never keeps the real values (see with-prod-overrides.sh).
#
# The build is the long pole (the first run compiles GHC and every dependency);
# a warm Nix store means a rerun only rebuilds the final derivation.
#
# usage: build-local-prod-libs.sh [--install <hold-dir>]
#   --install <hold-dir>  after the build, install the archives into
#                         apps/ios/Libraries/{ios,sim}, moving the current ones to
#                         <hold-dir> first (they are git-ignored but expensive to rebuild)
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$REPO_ROOT"

INSTALL_HOLD=""
if [ "${1:-}" = "--install" ]; then
  INSTALL_HOLD="${2:?--install needs a hold directory}"
fi

export PATH="${HOME}/.nix-profile/bin:${PATH}"
# The Nix daemon pins its own proxy environment; a dead proxy in the caller's shell
# only breaks the CLI, so drop it here rather than debugging a hang later.
unset ALL_PROXY all_proxy http_proxy https_proxy HTTP_PROXY HTTPS_PROXY

echo "building with production presets: $(date '+%F %T')"
RAW_OUT="$(scripts/ios/with-prod-overrides.sh \
  nix build '.#"aarch64-darwin-ios:lib:popopx-chat"' \
    --extra-experimental-features "nix-command flakes" \
    --max-jobs 10 --print-out-paths --no-link \
    --option substituters "https://mirror.sjtu.edu.cn/nix-channels/store https://cache.nixos.org")"
OUT_PATH="$(printf '%s\n' "$RAW_OUT" | grep -E '^/nix/store/[a-z0-9]+-' | tail -1)"
if [ -z "$OUT_PATH" ]; then
  echo "error: nix build printed no store path" >&2
  exit 1
fi
echo "build finished: $(date '+%F %T')"

ZIP="$OUT_PATH/pkg-ios-aarch64-swift-json.zip"
if [ ! -f "$ZIP" ]; then
  echo "error: expected $ZIP; the derivation output layout changed" >&2
  exit 1
fi
echo "archives: $ZIP"

if [ -n "$INSTALL_HOLD" ]; then
  echo "installing into apps/ios/Libraries (hold: $INSTALL_HOLD)"
  mkdir -p "$INSTALL_HOLD"
  if [ -d apps/ios/Libraries/ios ]; then mv apps/ios/Libraries/ios "$INSTALL_HOLD/ios"; fi
  if [ -d apps/ios/Libraries/sim ]; then mv apps/ios/Libraries/sim "$INSTALL_HOLD/sim"; fi
  mkdir -p apps/ios/Libraries/ios apps/ios/Libraries/sim

  UNZIP_DIR="$(mktemp -d "${TMPDIR:-/tmp}/popopx-ios-libs.XXXXXX")"
  (cd "$UNZIP_DIR" && unzip -q "$ZIP")
  chmod u+w "$UNZIP_DIR"/*.a
  cp "$UNZIP_DIR"/*.a apps/ios/Libraries/ios/
  chmod u+w apps/ios/Libraries/ios/*.a
  for f in apps/ios/Libraries/ios/*.a; do
    python3 apps/ios/Libraries/patch_iossim.py "$f" "apps/ios/Libraries/sim/$(basename "$f")"
    chmod u+w "apps/ios/Libraries/sim/$(basename "$f")"
  done
  python3 scripts/ios/set-minos.py 17.0 apps/ios/Libraries/ios/*.a
  python3 scripts/ios/set-minos.py 17.0 apps/ios/Libraries/sim/*.a
  rm -rf "$UNZIP_DIR"
  echo "INSTALL_OK"
fi
