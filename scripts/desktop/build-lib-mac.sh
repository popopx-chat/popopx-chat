#!/bin/bash

set -e

OS=mac
ARCH="${1:-$(uname -m)}"
COMPOSE_ARCH=$ARCH
GHC_VERSION=9.6.3
DATABASE_BACKEND="${2:-sqlite}"

if [ "$ARCH" == "arm64" ]; then
    ARCH=aarch64
else
    COMPOSE_ARCH=x64
fi

LIB_EXT=dylib
LIB=libpopopx.$LIB_EXT
GHC_LIBS_DIR=$(ghc --print-libdir)

BUILD_DIR=dist-newstyle/build/$ARCH-*/ghc-*/popopx-chat-*

exports=( $(sed 's/foreign export ccall "chat_migrate_init_key"//' src/Popopx/Chat/Mobile.hs | sed 's/foreign export ccall "chat_reopen_store"//' |grep "foreign export ccall" | cut -d '"' -f2) )
for elem in "${exports[@]}"; do count=$(grep -R "$elem$" libpopopx.dll.def | wc -l); if [ $count -ne 1 ]; then echo Wrong exports in libpopopx.dll.def. Add \"$elem\" to that file; exit 1; fi ; done
for elem in "${exports[@]}"; do count=$(grep -R "\"$elem\"" flake.nix | wc -l); if [ $count -ne 1 ]; then echo Wrong exports in flake.nix. Add \"$elem\" to aarch64-android:lib:simplex-chat; exit 1; fi ; done

rm -rf $BUILD_DIR

# macOS 27's /usr/lib/libcrypto.dylib aborts the process when another OpenSSL is
# already loaded. GHC's TemplateHaskell loader preloads each package's
# extra-libraries by leaf name, so building any module with TH dlopens
# "libcrypto.dylib" and dyld picks Apple's stub even though pppxmq already
# linked a real OpenSSL 3. cabal strips DYLD_* from the environments it hands
# to child processes, so the redirect ships as a compiler wrapper selected
# with --with-ghc (see scripts/desktop/ghc-dyld-crypto.sh).
export POPOPX_REAL_GHC="$(command -v ghc)"
GHC_WRAPPER="$(pwd)/scripts/desktop/ghc-dyld-crypto.sh"

# cabal runs hsc2hs as its own program, outside the compiler wrapper, and pppxmq's
# extra-libraries put -lcrypto on that link too (as well as on the final one). The
# CLT SDK ships no libcrypto stub, so seed ld with the OpenSSL 3 directories the
# store's pppxmq units reference. This decides only what the helper links against at
# build time; the image the app loads is the one rewritten to @rpath below, and the
# TH loader's leaf-name dlopen is steered by the wrapper with the exact unit.
CRYPTO_LIB_PATH=
for pppxmq_lib in $(find "${XDG_STATE_HOME:-$HOME/.local/state}/cabal/store" "$HOME/.cabal/store" -name 'libHSpppxmq-*-ghc*.dylib' 2>/dev/null); do
    crypto_ref=$(otool -L "$pppxmq_lib" | awk '/\/libcrypto[^ ]*\.dylib/ {print $1; exit}')
    [ -n "$crypto_ref" ] || continue
    crypto_dir=$(dirname "$crypto_ref")
    [ -e "$crypto_dir/libcrypto.dylib" ] || continue
    case ":$CRYPTO_LIB_PATH:" in *":$crypto_dir:"*) continue ;; esac
    case "$crypto_dir" in
        /nix/*) CRYPTO_LIB_PATH="$crypto_dir${CRYPTO_LIB_PATH:+:$CRYPTO_LIB_PATH}" ;;
        *) CRYPTO_LIB_PATH="${CRYPTO_LIB_PATH:+$CRYPTO_LIB_PATH:}$crypto_dir" ;;
    esac
done
if [ -n "$CRYPTO_LIB_PATH" ]; then
    export LIBRARY_PATH="$CRYPTO_LIB_PATH${LIBRARY_PATH:+:$LIBRARY_PATH}"
fi

if [[ "$DATABASE_BACKEND" == "postgres" ]]; then
    echo "Building with postgres backend..."
    cabal build lib:popopx-chat lib:popopx-chat --with-ghc="$GHC_WRAPPER" --ghc-options="-optl-Wl,-rpath,@loader_path -optl-Wl,-install_name,@rpath/$LIB -optl-Wl,-L$GHC_LIBS_DIR/$ARCH-osx-ghc-$GHC_VERSION -optl-lHSrts_thr-ghc$GHC_VERSION -optl-lffi" --constraint 'popopxmq +client_library +client_postgres' --constraint 'popopx-chat +client_library +client_postgres'
else
    echo "Building with sqlite backend..."
    # direct-sqlcipher's crypto provider is flag-gated (manual/default, both False); without one,
    # `PRAGMA key` is a no-op and the database stays plaintext. Flake.nix has always set
    # commoncrypto for darwin, the release script did not.
    cabal build lib:popopx-chat lib:popopx-chat --with-ghc="$GHC_WRAPPER" --ghc-options="-optl-Wl,-rpath,@loader_path -optl-Wl,-install_name,@rpath/$LIB -optl-Wl,-L$GHC_LIBS_DIR/$ARCH-osx-ghc-$GHC_VERSION -optl-lHSrts_thr-ghc$GHC_VERSION -optl-lffi" --constraint 'popopxmq +client_library' --constraint 'popopx-chat +client_library' --constraint 'direct-sqlcipher +commoncrypto'
fi

cd $BUILD_DIR/build
mv libHSpopopx-chat-*-inplace-ghc*.$LIB_EXT libpopopx.dylib 2> /dev/null || true
mkdir deps 2> /dev/null || true

# It's not included by default for some reason. Compiled lib tries to find system one but it's not always available
#cp $GHC_LIBS_DIR/libffi.dylib ./deps
(
  BUILD=$PWD
  cp /tmp/libffi-3.5.2/*-apple-darwin*/.libs/libffi.dylib $BUILD/deps || \
    ( \
    cd /tmp && \
    curl --tlsv1.2 "https://gitlab.haskell.org/ghc/libffi-tarballs/-/raw/3914c27381526ce586ea0ac0359a332fd82987af/libffi-3.5.2.tar.gz?inline=false" -o libffi.tar.gz && \
    tar -xzvf libffi.tar.gz && \
    cd "libffi-3.5.2" && \
    ./configure && \
    make && \
    cp *-apple-darwin*/.libs/libffi.dylib $BUILD/deps \
    )
)

DYLIBS=`otool -L $LIB | grep @rpath | tail -n +2 | cut -d' ' -f 1 | cut -d'/' -f2`
RPATHS=`otool -l $LIB | grep "path "| cut -d' ' -f11`

PROCESSED_LIBS=()

function copy_deps() {
    local LIB=$1
    if [[ "${PROCESSED_LIBS[*]}" =~ "$LIB" ]]; then
    	return 0
    fi

    PROCESSED_LIBS+=$LIB
	local DYLIBS=`otool -L $LIB | grep @rpath | tail -n +2 | cut -d' ' -f 1 | cut -d'/' -f2`
	local NON_FINAL_RPATHS=`otool -l $LIB | grep "path "| cut -d' ' -f11`
	local RPATHS=`otool -l $LIB | grep "path "| cut -d' ' -f11 | sed "s|@loader_path/..|$GHC_LIBS_DIR|"`

	cp $LIB ./deps
    if [[ "$NON_FINAL_RPATHS" == *"@loader_path/.."* ]]; then
        # Need to point the lib to @loader_path instead
		install_name_tool -add_rpath @loader_path ./deps/`basename $LIB`
	fi
	#echo LIB $LIB
	#echo DYLIBS ${DYLIBS[@]}
	#echo RPATHS ${RPATHS[@]}

	for DYLIB in $DYLIBS; do
	    for RPATH in $RPATHS; do
	        if [ -f "$RPATH/$DYLIB" ]; then
	            #echo DEP IS "$RPATH/$DYLIB"
	            if [ ! -f "deps/$DYLIB" ]; then
	            	cp "$RPATH/$DYLIB" ./deps
	            fi
	            copy_deps "$RPATH/$DYLIB"
	        fi
	    done
	done
}

copy_deps $LIB
# Special case
cp $(ghc --print-libdir)/$ARCH-osx-ghc-$GHC_VERSION/libHSghc-boot-th-$GHC_VERSION-ghc$GHC_VERSION.dylib deps
rm deps/`basename $LIB`

cd -

rm -rf apps/multiplatform/common/src/commonMain/cpp/desktop/libs/$OS-$ARCH/
rm -rf apps/multiplatform/desktop/build/cmake

mkdir -p apps/multiplatform/common/src/commonMain/cpp/desktop/libs/$OS-$ARCH/
cp -r $BUILD_DIR/build/deps/* apps/multiplatform/common/src/commonMain/cpp/desktop/libs/$OS-$ARCH/
cp $BUILD_DIR/build/$LIB apps/multiplatform/common/src/commonMain/cpp/desktop/libs/$OS-$ARCH/

cd apps/multiplatform/common/src/commonMain/cpp/desktop/libs/$OS-$ARCH/

LIBCRYPTO_PATH=$(otool -l libHSpppxmq-*.$LIB_EXT | grep libcrypto | cut -d' ' -f11)
install_name_tool -change $LIBCRYPTO_PATH @rpath/libcrypto.3.0.$LIB_EXT libHSpppxmq-*.$LIB_EXT
cp $LIBCRYPTO_PATH libcrypto.3.0.$LIB_EXT
chmod 755 libcrypto.3.0.$LIB_EXT
install_name_tool -id "libcrypto.3.0.$LIB_EXT" libcrypto.3.0.$LIB_EXT
install_name_tool -id "libffi.8.$LIB_EXT" libffi.$LIB_EXT

LIBCRYPTO_PATH=$(otool -l $LIB | grep libcrypto | cut -d' ' -f11)
if [ -n "$LIBCRYPTO_PATH" ]; then
    install_name_tool -change $LIBCRYPTO_PATH @rpath/libcrypto.3.0.$LIB_EXT $LIB
fi

# We could change libpq and libHSpstgrsql for postgres (?), remove sqlite condition for exit below.
# Unnecessary for now as app with postgres backend is not for distribution.
if [[ "$DATABASE_BACKEND" == "sqlite" ]]; then
    LIBCRYPTO_PATH=$(otool -l libHSdrct-*.$LIB_EXT | grep libcrypto | cut -d' ' -f11)
    if [ -n "$LIBCRYPTO_PATH" ]; then
        install_name_tool -change $LIBCRYPTO_PATH @rpath/libcrypto.3.0.$LIB_EXT libHSdrct-*.$LIB_EXT
    fi

    LIBCRYPTO_PATH=$(otool -l libHSsqlcphr-*.$LIB_EXT | grep libcrypto | cut -d' ' -f11)
    if [ -n "$LIBCRYPTO_PATH" ]; then
        install_name_tool -change $LIBCRYPTO_PATH @rpath/libcrypto.3.0.$LIB_EXT libHSsqlcphr-*.$LIB_EXT
    fi
fi

for lib in $(find . -type f -name "*.$LIB_EXT"); do
    RPATHS=`otool -l $lib | grep -E "path /Users/|path /usr/local|path /opt/" | cut -d' ' -f11`
    for RPATH in $RPATHS; do
        install_name_tool -delete_rpath $RPATH $lib
    done
done

# install_name_tool rewrites the Mach-O and invalidates whatever signature the dylib had.
# On Apple Silicon dyld refuses to load an image whose signature no longer matches its bytes
# (the process is SIGKILLed), so every dylib edited above - and every copy that may have been
# carried along - must be ad-hoc signed again before packaging. Release builds replace this
# ad-hoc signature with the Developer ID one in sign-libs-mac.sh.
for lib in $(find . -type f -name "*.$LIB_EXT"); do
    codesign --force --sign - --timestamp=none "$lib" || exit 1
done

LOCAL_DIRS=`for lib in $(find . -type f -name "*.$LIB_EXT"); do otool -l $lib | grep -E "/Users|/opt/|/usr/local" && echo $lib || true; done`
if [ -n "$LOCAL_DIRS" ]; then
    echo These libs still point to local directories:
    echo $LOCAL_DIRS
    if [[ "$DATABASE_BACKEND" == "sqlite" ]]; then
        exit 1
    fi
fi

cd -
[ -n "$SKIP_VLC" ] || scripts/desktop/prepare-vlc-mac.sh

links_dir=apps/multiplatform/build/links
mkdir -p $links_dir
cd $links_dir
rm macos-$COMPOSE_ARCH 2>/dev/null | true
ln -sf ../../common/src/commonMain/cpp/desktop/libs/$OS-$ARCH/ macos-$COMPOSE_ARCH
