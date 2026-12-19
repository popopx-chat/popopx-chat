/*
 * Weak fallbacks for consumers that link the Haskell core without the
 * app-layer preset-node data (CLI, macOS, Android core). The iOS framework
 * links strong definitions instead: PopopxPresetNodes.c defines
 * popopx_preset_nodes_copy and the generated table file defines the
 * popopx_preset_nodes_<kind>_injected markers; a strong definition overrides
 * these weak ones within a single link, so the markers the Haskell seam reads
 * are always the ones actually compiled for the shipping app.
 *
 * The wipe helper is strong on purpose: the Haskell seam uses it to zero the
 * decoder's output buffer before freeing it, and it must behave identically in
 * every consumer.
 */

#include <stddef.h>

__attribute__((weak)) int popopx_preset_nodes_copy(int kind, char *buf, size_t cap) {
    (void)kind;
    (void)buf;
    (void)cap;
    return -1;
}

__attribute__((weak)) const int popopx_preset_nodes_smp_injected = 0;
__attribute__((weak)) const int popopx_preset_nodes_xftp_injected = 0;

void popopx_preset_nodes_wipe_mem(void *p, size_t n) {
    volatile unsigned char *v = (volatile unsigned char *)p;
    while (n--) *v++ = 0;
}
