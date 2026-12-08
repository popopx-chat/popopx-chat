#ifndef POPOPX_PRESET_NODES_H
#define POPOPX_PRESET_NODES_H

#include <stddef.h>

#ifdef __cplusplus
extern "C" {
#endif

#define POPOPX_PRESET_NODES_SMP 0
#define POPOPX_PRESET_NODES_XFTP 1

/*
 * Provenance markers carried by the generated table: 1 only when that kind's
 * payload came from the build-time env file, 0 for the compiled placeholder.
 * Consumers that substitute their own lists read these per kind.
 */
extern const int popopx_preset_nodes_smp_injected;
extern const int popopx_preset_nodes_xftp_injected;

/*
 * Decodes a build-time obfuscated preset node list -- kind 0 = SMP, kind 1 = XFTP.
 * On success returns 0 and NUL-terminates buf with the "\n"-separated bare host list.
 * Returns -1 for an unknown kind, -2 when buf is NULL or cap < length + 1 (grow the
 * buffer and retry), -3 for a malformed generated table and -4 when the scratch
 * allocation fails. Shared contract with iOS (apps/ios/POPOPXChat/POPOPX.h); the
 * tables come from scripts/preset-nodes/generate.py and carry no crypto code here.
 */
int popopx_preset_nodes_copy(int kind, char *buf, size_t cap);

#ifdef __cplusplus
}
#endif

#endif
