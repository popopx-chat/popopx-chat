# For more information about using CMake with Android Studio, read the
# documentation: https://d.android.com/studio/projects/add-native-code.html

# Sets the minimum version of CMake required to build the native library.

cmake_minimum_required(VERSION 3.10.2)

# Declares and names the project.

project("app")

# Creates and names a library, sets it as either STATIC
# or SHARED, and provides the relative paths to its source code.
# You can define multiple libraries, and CMake builds them for you.
# Gradle automatically packages shared libraries with your APK.

# Cross-platform preset-node contract (shared with iOS): scripts/preset-nodes/generate.py emits
# PopopxPresetNodesData.generated.c and PopopxPresetNodes.c decodes it at runtime. The tracked
# .generated.c carries the deterministic example.invalid fallback; a private build regenerates
# it in place through scripts/macos/with-prod-overrides.sh, which restores the placeholder
# (hash-verified) when the build exits.
set(POPOPX_CPP_DIR "${CMAKE_CURRENT_SOURCE_DIR}/..")
set(POPOPX_SECURITY_SRC
    "${POPOPX_CPP_DIR}/popopx_guard.c"
    "${POPOPX_CPP_DIR}/PopopxPresetNodes.c"
    "${POPOPX_CPP_DIR}/PopopxPresetNodesData.generated.c")

add_library( # Sets the name of the library.
    app-lib

    # Sets the library as a shared library.
    SHARED

    # Provides a relative path to your source file(s).
    popopx-api.c

    ${POPOPX_SECURITY_SRC})

# Phase 2: preset decode is refused while a debugger is attached. Debug builds keep the seam
# open for local development, and POPOPX_PRESETS_ALLOW_DEBUG=1 is the runtime opt-out.
if(NOT CMAKE_BUILD_TYPE STREQUAL "Debug")
    target_compile_definitions(app-lib PRIVATE POPOPX_ANTIDEBUG_ENFORCE=1)
endif()
option(POPOPX_PTRACE_DENY_ATTACH "Call ptrace(PT_DENY_ATTACH) when the library loads" OFF)
if(POPOPX_PTRACE_DENY_ATTACH)
    target_compile_definitions(app-lib PRIVATE POPOPX_PTRACE_DENY_ATTACH=1)
endif()

# Searches for a specified prebuilt library and stores the path as a
# variable. Because CMake includes system libraries in the search path by
# default, you only need to specify the name of the public NDK library
# you want to add. CMake verifies that the library exists before
# completing its build.

find_library( # Sets the name of the path variable.
    log-lib

    # Specifies the name of the NDK library that
    # you want CMake to locate.
    log)

find_library( # Sets the name of the path variable.
    c-lib

    # Specifies the name of the NDK library that
    # you want CMake to locate.
    c
    NAMES libc.so
    REQUIRED)

add_library( popopx SHARED IMPORTED )
set_target_properties( popopx PROPERTIES IMPORTED_LOCATION
    ${CMAKE_SOURCE_DIR}/libs/${ANDROID_ABI}/libpopopx.so)

add_library( support SHARED IMPORTED )
set_target_properties( support PROPERTIES IMPORTED_LOCATION
    ${CMAKE_SOURCE_DIR}/libs/${ANDROID_ABI}/libsupport.so)

target_compile_options(app-lib PRIVATE
    -g0
)

# Specifies libraries CMake should link to your target library. You
# can link multiple libraries, such as libraries you define in this
# build script, prebuilt third-party libraries, or system libraries.

# https://developer.android.com/guide/practices/page-sizes#cmake
target_link_options(app-lib PRIVATE
    "-Wl,-z,max-page-size=16384"
    "-Wl,--build-id=none"
)

target_link_libraries( # Specifies the target library.
    app-lib

    popopx support

    # Links the target library to the log library
    # included in the NDK.
    ${log-lib}
)

add_custom_command(TARGET app-lib POST_BUILD
        COMMAND ${CMAKE_STRIP} --remove-section=.comment $<TARGET_FILE:app-lib>
        COMMENT "Stripping .comment section from app-lib"
)
