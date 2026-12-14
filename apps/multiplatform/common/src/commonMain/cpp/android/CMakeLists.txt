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

# The operator preset table: the generated one (written by scripts/android/build-local-prod-apks.sh from the
# git-ignored operator config) when present, else the tracked example.invalid default. Public clones, CI and
# F-Droid never see the generated file, so they keep the default. See cpp/presets/popopx_presets.h.
set(POPOPX_PRESETS_GEN "${CMAKE_SOURCE_DIR}/../../../../build/presets/popopx_presets_gen.c")
if(EXISTS "${POPOPX_PRESETS_GEN}")
  set(POPOPX_PRESETS_TABLE "${POPOPX_PRESETS_GEN}")
  message(STATUS "popopx presets: generated table (operator build)")
else()
  set(POPOPX_PRESETS_TABLE "../presets/popopx_presets_default.c")
  message(STATUS "popopx presets: placeholder default table")
endif()

add_library( # Sets the name of the library.
    app-lib

    # Sets the library as a shared library.
    SHARED

    # Provides a relative path to your source file(s).
    popopx-api.c
    ../presets/popopx_presets.c
    ../presets/popopx_presets_jni.c
    ../presets/PopopxPresetNodes.c
    ../presets/popopx_preset_nodes_jni.c
    ../presets/PopopxPresetNodesData.generated.c
    ../presets/PopopxIceServers.c
    ../presets/popopx_ice_servers_jni.c
    ../presets/PopopxIceServersData.generated.c
    ${POPOPX_PRESETS_TABLE})

# The generated table lives outside this directory (common/build/presets), so its `#include
# "popopx_presets.h"` needs the presets directory on the include path; the tracked default table sits
# next to the header and did not expose the gap.
target_include_directories(app-lib PRIVATE ../presets)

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

# The MNN inference shim (cactus-style dormancy): when a machine has built
# libpopopx-mnn.so, link it so gradle packages it; a tree without the artifact
# keeps the rules-only build and the Kotlin probe reports DORMANT_BRIDGE.
if(EXISTS ${CMAKE_SOURCE_DIR}/libs/${ANDROID_ABI}/libpopopx-mnn.so)
  add_subdirectory(mnn)
endif()

add_custom_command(TARGET app-lib POST_BUILD
        COMMAND ${CMAKE_STRIP} --remove-section=.comment $<TARGET_FILE:app-lib>
        COMMENT "Stripping .comment section from app-lib"
)

# Shared PECS C core identity predicate (Round I-B1). Built from source per ABI;
# dormant (no .so) when the popopx-embedded checkout is absent, in which case the
# Kotlin probe reports UNAVAILABLE and production identity gates fail closed.
add_subdirectory(pecs-identity)
