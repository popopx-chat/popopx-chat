#!/usr/bin/env bash
# Build the Android Haskell core archives with the operator's real cluster compiled in.
#
# The tracked sources carry placeholder hosts only. This script applies the real
# production presets from the git-ignored local/private-servers/overrides/ for the
# duration of the same Nix derivations the release build runs
# (`aarch64-android:lib:popopx-chat` and `aarch64-android:lib:support`), and restores
# the placeholders afterwards — the working tree never keeps the real values
# (see scripts/ios/with-prod-overrides.sh).
#
# usage: build-local-prod-libs.sh [--install <hold-dir>]
#   --install <hold-dir>  after the build, install the archives into
#                         apps/multiplatform/common/src/commonMain/cpp/android/libs/arm64-v8a/,
#                         moving the current ones to <hold-dir> first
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
  nix build \
    '.#hydraJobs.x86_64-linux.aarch64-android:lib:popopx-chat' \
    '.#hydraJobs.x86_64-linux.aarch64-android:lib:support' \
    --extra-experimental-features "nix-command flakes" \
    --max-jobs 10 --print-out-paths --no-link \
    --option substituters "https://mirror.sjtu.edu.cn/nix-channels/store https://cache.nixos.org")"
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
fi
