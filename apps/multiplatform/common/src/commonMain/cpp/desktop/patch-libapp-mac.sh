#!/bin/bash
set -e

lib=libapp-lib.dylib
RPATHS=$(otool -l $lib | grep -E '/Users|/opt/|/usr/local' | cut -d' ' -f11)
for RPATH in $RPATHS; do
    install_name_tool -delete_rpath $RPATH $lib
done
# Any install_name_tool edit invalidates the ad-hoc signature CMake/linker produced, and an
# arm64 dyld refuses to load the image afterwards (SIGKILL). Re-sign the patched bytes.
codesign --force --sign - --timestamp=none $lib
