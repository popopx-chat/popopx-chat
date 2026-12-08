# Manually downloaded headers because `find_package(JNI REQUIRED)` doesn't work while cross-compiling:

# https://raw.githubusercontent.com/openjdk/jdk/master/src/java.base/share/native/include/jni.h
include_directories(${CMAKE_SOURCE_DIR}/include)
if(UNIX)
    # https://raw.githubusercontent.com/openjdk/jdk/master/src/java.base/unix/native/include/jni_md.h
    include_directories(${CMAKE_SOURCE_DIR}/include/unix)
elseif(WIN32)
    # https://raw.githubusercontent.com/openjdk/jdk/master/src/java.base/windows/native/include/jni_md.h
    include_directories(${CMAKE_SOURCE_DIR}/include/windows)
endif()

# Sets the minimum version of CMake required to build the native library.
cmake_minimum_required(VERSION 3.10.2)

# Declares and names the project.
project("app")

if(UNIX AND NOT APPLE)
    set(OS_LIB_PATH "linux")
    set(OS_LIB_EXT "so")
    # Makes ld search libs in the same dir as libapp-lib, not in system dirs
    set(CMAKE_BUILD_RPATH "$ORIGIN")
elseif(WIN32)
    set(OS_LIB_PATH "windows")
    set(OS_LIB_EXT "dll")
else()
    set(OS_LIB_PATH "mac")
    set(OS_LIB_EXT "dylib")
    set(CMAKE_MACOSX_RPATH 1)
    set(CMAKE_BUILD_RPATH "@loader_path")
endif()

if(${CMAKE_SYSTEM_PROCESSOR} MATCHES "amd64" OR ${CMAKE_SYSTEM_PROCESSOR} MATCHES "AMD64")
    set(OS_LIB_ARCH "x86_64")
elseif(${CMAKE_SYSTEM_PROCESSOR} MATCHES "arm64" OR ${CMAKE_SYSTEM_PROCESSOR} MATCHES "ARM64")
    set(OS_LIB_ARCH "aarch64")
else()
    set(OS_LIB_ARCH "${CMAKE_SYSTEM_PROCESSOR}")
endif()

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

add_library( popopx SHARED IMPORTED )
FILE(GLOB POPOPXLIB ${CMAKE_SOURCE_DIR}/libs/${OS_LIB_PATH}-${OS_LIB_ARCH}/libpopopx.${OS_LIB_EXT})
if(WIN32)
    set_target_properties( popopx PROPERTIES IMPORTED_IMPLIB ${POPOPXLIB})
else()
    set_target_properties( popopx PROPERTIES IMPORTED_LOCATION ${POPOPXLIB})
endif()


# Specifies libraries CMake should link to your target library. You
# can link multiple libraries, such as libraries you define in this
# build script, prebuilt third-party libraries, or system libraries.
if(NOT APPLE)
	target_link_libraries(app-lib popopx)
else()
	# Without direct linking it can't find hs_init in linking step
	add_library( rts SHARED IMPORTED )
	FILE(GLOB RTSLIB ${CMAKE_SOURCE_DIR}/libs/${OS_LIB_PATH}-${OS_LIB_ARCH}/libHSrts-*_thr-*.${OS_LIB_EXT})
	set_target_properties( rts PROPERTIES IMPORTED_LOCATION ${RTSLIB})

	target_link_libraries(app-lib rts popopx)
endif()

if(APPLE)
    add_custom_command(TARGET app-lib POST_BUILD
        COMMAND  ${CMAKE_CURRENT_SOURCE_DIR}/patch-libapp-mac.sh
)
endif()


# Trying to copy resulting files into needed directory, but none of these work for some reason. This could allow to
# remove gradle's copy hooks
#add_custom_target(lalal)
#MACRO(POST_BUILD_COPY src_files dest_path)
#    ADD_CUSTOM_COMMAND(TARGET lalal POST_BUILD
#        COMMAND ${CMAKE_COMMAND} -E copy ${src_files} ${dest_path})
#ENDMACRO(POST_BUILD_COPY src_files dest_path)

#file(COPY "${CMAKE_SOURCE_DIR}/libs/${OS_LIB_PATH}-${OS_LIB_ARCH}/libpopopx.${OS_LIB_EXT}" DESTINATION "../../resources/libs/${OS_LIB_PATH}-${OS_LIB_ARCH}/libpopopx.${OS_LIB_EXT}")
#POST_BUILD_COPY("${CMAKE_BINARY_DIR}/libapp-lib.${OS_LIB_EXT}" "../resources/libs/${OS_LIB_PATH}-${OS_LIB_ARCH}/")

#add_custom_command(TARGET lalal POST_BUILD
#    COMMAND ${CMAKE_COMMAND} -E copy ${CMAKE_BINARY_DIR}/libapp-lib.${OS_LIB_EXT} "../../resources/libs/${OS_LIB_PATH}-${OS_LIB_ARCH}/libapp-lib.${OS_LIB_EXT}"
#)
