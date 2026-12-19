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

/* Per-kind provenance markers emitted by scripts/preset-nodes/generate.py next
 * to the tables: 1 when that kind's payload was generated from the operator's
 * env file at build time, 0 for the committed example.invalid fallback. The
 * Haskell core (src/Popopx/Chat/Operators/PresetNodes.hs) gates substitution on
 * these, and cbits/preset_nodes_stub.c supplies weak zero definitions for
 * consumers that link the core without the app-layer data. */
extern const int popopx_preset_nodes_smp_injected;
extern const int popopx_preset_nodes_xftp_injected;

/* Query form of the markers: the marker for the kind (0 or 1), or -1 for an
 * unknown kind. Never touches any table. */
int popopx_preset_nodes_injected(int kind);

#ifdef __cplusplus
}
#endif

#endif
