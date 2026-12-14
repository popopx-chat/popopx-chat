cmake_minimum_required(VERSION 3.16)
project(popopx_presets_test C)

enable_testing()

# Test the tracked default table, or a generated one passed in.
#   cmake -S . -B <build>                    -> default placeholder table
#   cmake -S . -B <build> -DPOPOPX_PRESETS_GEN=<gen.c> -DPOPOPX_PRESETS_EXPECT=<expect file>
# The fixture run is driven by scripts/android/presets-gen-selftest.sh.
set(POPOPX_PRESETS_GEN "" CACHE FILEPATH "generated popopx_presets_gen.c to compile instead of the default")
set(POPOPX_PRESETS_EXPECT "" CACHE FILEPATH "EXPECT_* file for the generated table")

if(POPOPX_PRESETS_GEN)
  set(POPOPX_PRESETS_TABLE ${POPOPX_PRESETS_GEN})
else()
  get_filename_component(POPOPX_PRESETS_TABLE ../popopx_presets_default.c ABSOLUTE)
endif()

add_executable(popopx_presets_test
  popopx_presets_test.c
  ../popopx_presets.c
  ${POPOPX_PRESETS_TABLE})
target_include_directories(popopx_presets_test PRIVATE ..)

if(POPOPX_PRESETS_GEN)
  if(NOT POPOPX_PRESETS_EXPECT)
    message(FATAL_ERROR "POPOPX_PRESETS_EXPECT is required with POPOPX_PRESETS_GEN")
  endif()
  add_test(NAME presets_roundtrip COMMAND popopx_presets_test --fixture ${POPOPX_PRESETS_EXPECT})
else()
  add_test(NAME presets_roundtrip COMMAND popopx_presets_test)
endif()

# The isomorphic preset-node contract (shared byte format with iOS / macOS):
# fallback decode, -2 capacity probe, unknown-kind tolerance. Always runs
# against the committed generated table.
add_executable(popopx_preset_nodes_test
  popopx_preset_nodes_test.c
  ../PopopxPresetNodes.c
  ../PopopxPresetNodesData.generated.c)
target_include_directories(popopx_preset_nodes_test PRIVATE ..)

add_test(NAME preset_nodes_roundtrip COMMAND popopx_preset_nodes_test)

# The ICE (STUN/TURN) record contract: the committed fallback decodes to zero records
# (single "\n"), the -2 probe leaves the buffer untouched, and the provenance marker is
# 0. Always runs against the committed generated table.
add_executable(popopx_ice_servers_test
  popopx_ice_servers_test.c
  ../PopopxIceServers.c
  ../PopopxIceServersData.generated.c)
target_include_directories(popopx_ice_servers_test PRIVATE ..)

add_test(NAME ice_servers_roundtrip COMMAND popopx_ice_servers_test)
