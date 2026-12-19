/* Host-side tests for the canonical ICE server record decoder contract.
 *
 * Runs against the committed fallback table (PopopxIceServersData.generated.c), which
 * must decode to a single "\n" - no records - so a build without operator configuration
 * has no ICE servers at all (calls then fail explicitly instead of gathering host
 * candidates against a placeholder STUN server). Covers the fallback decode, the -2
 * capacity probe (buffer untouched, then success at length+1), and the provenance marker.
 */

#include <stdint.h>
#include <stdio.h>
#include <string.h>

#include "PopopxIceServers.h"

static int failures = 0;

static void check(int condition, const char *what) {
    if (!condition) {
        fprintf(stderr, "FAIL: %s\n", what);
        failures++;
    }
}

int main(void) {
    char buf[1024];

    /* Fallback decode: exactly one newline, i.e. zero records. */
    memset(buf, 0, sizeof buf);
    check(popopx_ice_servers_copy(buf, sizeof buf) == 0, "fallback decode rc");
    check(strlen(buf) == 1, "fallback payload length is 1");
    check(strcmp(buf, "\n") == 0, "fallback payload is a single newline");

    /* Determinism: repeated decodes are byte-equal. */
    char again[1024];
    check(popopx_ice_servers_copy(again, sizeof again) == 0, "second decode rc");
    check(memcmp(again, buf, 2) == 0, "repeated decode is byte-equal");

    /* Capacity probe: one byte short -> -2 and the buffer is untouched. */
    memset(buf, 0xAA, sizeof buf);
    check(popopx_ice_servers_copy(buf, 1) == -2, "cap=length -> -2");
    check((unsigned char)buf[0] == 0xAA, "buffer untouched on -2");
    check(popopx_ice_servers_copy(buf, 2) == 0, "cap=length+1 -> 0");
    check(strcmp(buf, "\n") == 0, "grow then decode matches");

    /* NULL / zero-cap buffers report -2, not a crash. */
    check(popopx_ice_servers_copy(NULL, 1024) == -2, "NULL buffer -> -2");
    check(popopx_ice_servers_copy(buf, 0) == -2, "cap=0 -> -2");

    /* Provenance marker: the committed table is the fallback. */
    check(popopx_ice_servers_injected == 0, "marker symbol exports 0");
    check(popopx_ice_servers_was_injected() == 0, "marker query is fallback (0)");

    if (failures == 0) {
        printf("popopx_ice_servers_test: all checks passed\n");
        return 0;
    }
    fprintf(stderr, "popopx_ice_servers_test: %d failure(s)\n", failures);
    return 1;
}
