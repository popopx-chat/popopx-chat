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

# Obfuscated preset-node blob (scripts/presets/gen_preset_blob.py). The generator runs at CMake
# configure time, and Gradle re-runs configure on every build, so a local/private-servers/
# preset-nodes.env edit (or its deletion) is picked up without cleaning; a private build gets a
# fresh random key per configure by design. Without python3 the committed placeholder
# (popopx_presets_default.c) is compiled instead — the golden test keeps the two identical.
get_filename_component(POPOPX_REPO_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/../../../../../../.." ABSOLUTE)
set(POPOPX_PRESETS_DIR "${CMAKE_CURRENT_SOURCE_DIR}/..")
set(POPOPX_GUARD_SRC "${POPOPX_PRESETS_DIR}/popopx_guard.c")
set(POPOPX_PRESETS_SRC "${POPOPX_PRESETS_DIR}/popopx_presets.c")
find_program(POPOPX_PYTHON3 NAMES python3 python py)
if(POPOPX_PYTHON3)
    set(POPOPX_PRESET_BLOB "${CMAKE_CURRENT_BINARY_DIR}/generated/popopx_presets_blob.c")
    execute_process(
        COMMAND ${POPOPX_PYTHON3} "${POPOPX_REPO_ROOT}/scripts/presets/gen_preset_blob.py"
                --out "${POPOPX_PRESET_BLOB}.tmp"
        RESULT_VARIABLE POPOPX_PRESET_RC)
    if(NOT POPOPX_PRESET_RC EQUAL 0)
        message(FATAL_ERROR "gen_preset_blob.py failed (rc=${POPOPX_PRESET_RC})")
    endif()
    execute_process(
        COMMAND ${CMAKE_COMMAND} -E copy_if_different "${POPOPX_PRESET_BLOB}.tmp" "${POPOPX_PRESET_BLOB}")
    list(APPEND POPOPX_PRESETS_SRC "${POPOPX_PRESET_BLOB}")
else()
    message(STATUS "python3 not found: compiling the committed placeholder preset blob")
    list(APPEND POPOPX_PRESETS_SRC "${POPOPX_PRESETS_DIR}/popopx_presets_default.c")
endif()

add_library( # Sets the name of the library.
    app-lib

    # Sets the library as a shared library.
    SHARED

    # Provides a relative path to your source file(s).
    popopx-api.c

    ${POPOPX_GUARD_SRC}
    ${POPOPX_PRESETS_SRC})

if(POPOPX_PYTHON3)
    # Re-runs on every build so an env-key or config edit is picked up without a clean; the
    # placeholder is mtime-stable, and copy_if_different keeps unchanged blobs from rebuilding.
    add_custom_target(popopx_presets_refresh
        COMMAND ${POPOPX_PYTHON3} "${POPOPX_REPO_ROOT}/scripts/presets/gen_preset_blob.py"
                --out "${POPOPX_PRESET_BLOB}.tmp"
        COMMAND ${CMAKE_COMMAND} -E copy_if_different "${POPOPX_PRESET_BLOB}.tmp" "${POPOPX_PRESET_BLOB}"
        COMMENT "Refreshing the obfuscated preset-node blob"
        VERBATIM)
    add_dependencies(app-lib popopx_presets_refresh)
endif()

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
