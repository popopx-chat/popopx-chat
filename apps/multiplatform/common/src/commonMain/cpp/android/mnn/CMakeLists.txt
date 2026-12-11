# Standalone packaging seam for the MNN inference shim.
#
# NOT included from ../CMakeLists.txt, on purpose — the same dormancy rule as ../cactus:
#
# 1. libpopopx-mnn.so is built by scripts/android/build-mnn-android.sh (it statically links the
#    MNN + LLM engine archives, Vulkan/OpenCL/CPU). The artifact does not exist on a fresh clone;
#    `*.so` and `libs/` are gitignored (apps/multiplatform/.gitignore:13, ../../../../../../../.gitignore:5).
# 2. The Kotlin side (PopopxMnnJni) probes System.loadLibrary once and reports DORMANT_BRIDGE when
#    the library is missing, so a tree without the artifact builds and ships a rules-only APK.
#
# To arm it: no edits in this file. Add ONE guarded line to ../CMakeLists.txt, after the
# `add_library(app-lib ...)` / `target_link_libraries(app-lib ...)` blocks (placement matters:
# this file links the import into app-lib so gradle packages it):
#
#   if(EXISTS ${CMAKE_SOURCE_DIR}/libs/${ANDROID_ABI}/libpopopx-mnn.so)
#     add_subdirectory(mnn)
#   endif()
#
# The ABI guard below exists because the app splits arm64-v8a and armeabi-v7a, and MNN here is
# arm64-only. The armeabi-v7a split stays a rules-only build.

cmake_minimum_required(VERSION 3.18.1)
project(popopx_mnn C CXX)

if(NOT ANDROID_ABI STREQUAL "arm64-v8a")
  message(STATUS "popopx-mnn: skipped for ${ANDROID_ABI} (MNN is built for arm64-v8a only)")
  return()
endif()

set(POPOPX_MNN_SO ${CMAKE_CURRENT_SOURCE_DIR}/../libs/${ANDROID_ABI}/libpopopx-mnn.so)
if(NOT EXISTS ${POPOPX_MNN_SO})
  message(STATUS "popopx-mnn: dormant — run scripts/android/build-mnn-android.sh first")
  return()
endif()

add_library(popopx-mnn SHARED IMPORTED)
set_target_properties(popopx-mnn PROPERTIES IMPORTED_LOCATION ${POPOPX_MNN_SO})

# An imported shared library is packaged by gradle when a built target links it; app-lib is that
# target (same mechanism that packages libpopopx.so/libsupport.so). Plain signature: the parent's
# target_link_libraries call is plain, and CMake rejects mixing plain and keyword forms on one target.
target_link_libraries(app-lib popopx-mnn)
