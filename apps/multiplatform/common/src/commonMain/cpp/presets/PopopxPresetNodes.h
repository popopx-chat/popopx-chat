#ifndef POPOPX_PRESET_NODES_H
#define POPOPX_PRESET_NODES_H

#include <stddef.h>

#ifdef __cplusplus
extern "C" {
#endif

/* Build-time obfuscated preset node lists. scripts/preset-nodes/generate.py is
 * the cross-platform contract (iOS / macOS / Android share the exact wire
 * format); this decoder only reorders and XORs the generated tables.
 *
 * kind: 0 = SMP hosts, 1 = XFTP hosts. The decoded value is a "\n"-separated
 * bare-hostname list. Return codes:
 *    0  success, buf is NUL-terminated (capacity must be >= length + 1)
 *   -1  unknown kind
 *   -2  buffer too small or null buffer (probe the needed size by retrying
 *       with a bigger buffer; buf is left untouched)
 *   -3  malformed generated data (zero length)
 *   -4  scratch allocation failed
 */
int popopx_preset_nodes_copy(int kind, char *buf, size_t cap);

#ifdef __cplusplus
}
#endif

#endif
