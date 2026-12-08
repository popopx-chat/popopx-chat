#!/bin/sh
# macOS's /usr/lib/libcrypto.dylib refuses to load (SIGABRT in its initializer)
# when another libcrypto is already in the process. GHC's TemplateHaskell loader
# preloads each package's extra-libraries by leaf name (`dlopen("libcrypto.dylib")`),
# and dyld resolves that leaf to Apple's stub even when popopxmq has already
# loaded an OpenSSL 3 (nix store or Homebrew). Point DYLD_LIBRARY_PATH at the
# directory of the libcrypto the pppxmq unit on this compile line links, so the
# leaf name resolves to that same image (dyld dedupes by realpath) instead of
# Apple's. cabal scrubs DYLD_* from the environments it passes to children, so
# this has to run as the compiler itself, selected with --with-ghc.
set -e

REAL_GHC=${POPOPX_REAL_GHC:-$(command -v ghc)}
if [ -z "$REAL_GHC" ] || [ ! -x "$REAL_GHC" ]; then
    echo "ghc-dyld-crypto: cannot locate the real ghc (set POPOPX_REAL_GHC)" >&2
    exit 1
fi
if [ "$REAL_GHC" = "$0" ]; then
    echo "ghc-dyld-crypto: refusing to exec itself; set POPOPX_REAL_GHC" >&2
    exit 1
fi

# ghcup and bindist `ghc` entries are `#!` script shims that exec the real
# compiler from a sibling bin directory. dyld silently drops DYLD_* when a
# script hands the process to the platform shell (SIP), so exporting the
# variable and exec'ing the shim would lose it before ghc ever runs. Resolve
# the Mach-O binary the shim wraps and exec that directly. Bindists differ in
# whether the bin directory sits at $LIBDIR/bin or a level above it, so try
# both.
case "$(head -c 2 "$REAL_GHC" 2>/dev/null)" in
    '#!')
        LIBDIR=$("$REAL_GHC" --print-libdir 2>/dev/null || true)
        if [ -n "$LIBDIR" ]; then
            for bindir in "$LIBDIR/bin" "$(dirname "$LIBDIR")/bin"; do
                [ -d "$bindir" ] || continue
                for cand in "$bindir/ghc" "$bindir"/ghc-[0-9]*; do
                    case $(basename "$cand") in
                        ghc|ghc-[0-9]*) ;;
                        *) continue ;;
                    esac
                    if [ -x "$cand" ] && file "$cand" 2>/dev/null | grep -q Mach-O; then
                        REAL_GHC=$cand
                        break 2
                    fi
                done
            done
        fi
        ;;
esac

RSP=
for a in "$@"; do
    case "$a" in
        @*) RSP=${a#@} ;;
    esac
done

if command -v otool >/dev/null 2>&1; then
    # Small invocations arrive as plain argv; large ones as a response file. Look in both.
    ARGS="$*"
    if [ -n "$RSP" ] && [ -f "$RSP" ]; then
        ARGS="$ARGS $(cat "$RSP" 2>/dev/null || true)"
    fi
    UNIT=$(printf '%s\n' "$ARGS" | grep -o 'pppxmq-[0-9][0-9.]*-[0-9a-f][0-9a-f]*' | head -n 1)
    DYLIB=
    if [ -n "$UNIT" ]; then
        for store in "${XDG_STATE_HOME:-$HOME/.local/state}/cabal/store" "$HOME/.cabal/store"; do
            [ -d "$store" ] || continue
            DYLIB=$(find "$store" -name "libHS${UNIT}-ghc*.dylib" 2>/dev/null | head -n 1)
            [ -n "$DYLIB" ] && break
        done
    fi
    if [ -n "$DYLIB" ]; then
        CRYPTO=$(otool -L "$DYLIB" | awk '/\/libcrypto[^ ]*\.dylib/ {print $1; exit}')
        CRYPTO_DIR=$(dirname "$CRYPTO" 2>/dev/null || true)
        if [ -n "$CRYPTO" ] && [ -e "$CRYPTO_DIR/libcrypto.dylib" ]; then
            # DYLD_LIBRARY_PATH steers the TH loader's leaf-name dlopen; LIBRARY_PATH is
            # for ld: pppxmq's extra-libraries add -lcrypto to hsc2hs helper and final
            # links, and the CLT SDK carries no libcrypto stub to satisfy it.
            DYLD_LIBRARY_PATH="$CRYPTO_DIR${DYLD_LIBRARY_PATH:+:$DYLD_LIBRARY_PATH}"
            export DYLD_LIBRARY_PATH
            LIBRARY_PATH="$CRYPTO_DIR${LIBRARY_PATH:+:$LIBRARY_PATH}"
            export LIBRARY_PATH
        fi
    fi
fi

exec "$REAL_GHC" "$@"
