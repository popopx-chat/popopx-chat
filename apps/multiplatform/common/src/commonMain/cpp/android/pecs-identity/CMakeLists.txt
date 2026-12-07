# JNI bridge for the shared PECS C core identity eligibility predicate.
#
# The sources are compiled HERE from the popopx-embedded checkout - not imported
# as a prebuilt archive - so the APK carries the same Ed25519 code the host test
# suites audit. The embedded tree is located by POPOPX_EMBEDDED_DIR (default:
# the monorepo sibling), overridable from gradle/parent CMake.
#
# If the tree is missing, this directory reports dormant and builds nothing:
# the Kotlin probe then reports UNAVAILABLE and every production identity gate
# fails closed (no BC fallback). There is no empty-shell .so.

cmake_minimum_required(VERSION 3.18.1)
project(popopx_pecs_identity C)

set(POPOPX_EMBEDDED_DIR
    "$ENV{HOME}/popopx-chat/popopx-embedded"
    CACHE PATH "popopx-embedded checkout (shared PECS C core)")

if(NOT EXISTS "${POPOPX_EMBEDDED_DIR}/core/ed25519.c")
  message(STATUS
      "pecs-identity: dormant - ${POPOPX_EMBEDDED_DIR}/core/ed25519.c not found")
  return()
endif()

add_library(popopx-pecs-identity SHARED
    pecs_identity_jni.c
    ${POPOPX_EMBEDDED_DIR}/core/ed25519.c
    ${POPOPX_EMBEDDED_DIR}/core/curve25519.c
    ${POPOPX_EMBEDDED_DIR}/core/sha256.c
    ${POPOPX_EMBEDDED_DIR}/core/sha512.c
    ${POPOPX_EMBEDDED_DIR}/core/hmac.c
    ${POPOPX_EMBEDDED_DIR}/core/pal.c)

target_include_directories(popopx-pecs-identity PRIVATE
    ${POPOPX_EMBEDDED_DIR}/include
    ${POPOPX_EMBEDDED_DIR}/core)

set_target_properties(popopx-pecs-identity PROPERTIES
    C_STANDARD 11
    C_STANDARD_REQUIRED ON
    C_VISIBILITY_PRESET hidden)

target_compile_options(popopx-pecs-identity PRIVATE -Wall -Wextra)

target_link_options(popopx-pecs-identity PRIVATE
    "-Wl,-z,max-page-size=16384"
    "-Wl,--build-id=none")
