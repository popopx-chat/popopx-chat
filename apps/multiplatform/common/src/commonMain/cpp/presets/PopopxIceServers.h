#ifndef POPOPX_ICE_SERVERS_H
#define POPOPX_ICE_SERVERS_H

#include <stddef.h>

#ifdef __cplusplus
extern "C" {
#endif

/* Build-time obfuscated ICE (STUN/TURN) server records. scripts/preset-nodes/generate_ice.py
 * is the cross-platform contract (iOS / macOS / Android share the exact wire format); this
 * decoder only reorders and XORs the generated tables.
 *
 * The decoded value is a "\n"-separated record list, one record per line:
 * `<username>\t<credential>\t<url> <url> ...` (STUN records leave the credential fields
 * empty). The committed fallback decodes to a single "\n" - no records - so a build without
 * operator configuration has no ICE servers at all. Return codes:
 *    0  success, buf is NUL-terminated (capacity must be >= length + 1)
 *   -2  buffer too small or null buffer (probe the needed size by retrying
 *       with a bigger buffer; buf is left untouched)
 *   -3  malformed generated data (zero length)
 *   -4  scratch allocation failed
 */
int popopx_ice_servers_copy(char *buf, size_t cap);

/* Provenance marker emitted by scripts/preset-nodes/generate_ice.py next to the tables:
 * 1 when the payload was generated from the operator's git-ignored Local.xcconfig at build
 * time, 0 for the committed fallback. */
extern const int popopx_ice_servers_injected;

/* Query form of the marker. Never touches any table. */
int popopx_ice_servers_was_injected(void);

#ifdef __cplusplus
}
#endif

#endif
