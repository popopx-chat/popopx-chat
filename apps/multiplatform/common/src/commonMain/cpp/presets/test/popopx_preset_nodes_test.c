/* Host-side tests for the canonical preset-node decoder contract.
 *
 * Runs against the committed fallback table (PopopxPresetNodesData.generated.c,
 * byte-identical to the iOS lane's committed table). Covers the acceptance
 * items: fallback decode of the 13 SMP + 5 XFTP placeholders, the -2 capacity
 * probe (buffer untouched, then success at length+1), and unknown-kind
 * tolerance.
 */

#include <stdint.h>
#include <stdio.h>
#include <string.h>

#include "PopopxPresetNodes.h"

static int failures = 0;

static void check(int condition, const char *what) {
    if (!condition) {
        fprintf(stderr, "FAIL: %s\n", what);
        failures++;
    }
}

static int count_lines(const char *s) {
    int lines = 1;
    for (; *s; s++) {
        if (*s == '\n') lines++;
    }
    return lines;
}

static int hosts_are_bare_and_invalid(const char *joined, const char *suffix) {
    const size_t suffix_len = strlen(suffix);
    const char *line = joined;
    while (*line) {
        const char *end = strchr(line, '\n');
        const size_t len = end ? (size_t)(end - line) : strlen(line);
        if (len < suffix_len + 2) return 0;
        if (memcmp(line + len - suffix_len, suffix, suffix_len) != 0) return 0;
        if (memchr(line, ':', len) != NULL) return 0; /* no scheme, no port */
        if (!end) break;
        line = end + 1;
    }
    return 1;
}

static const char *kSmpPayload =
    "smp1.example.invalid\nsmp2.example.invalid\nsmp3.example.invalid\n"
    "smp4.example.invalid\nsmp5.example.invalid\nsmp6.example.invalid\n"
    "smp7.example.invalid\nsmp8.example.invalid\n"
    "s1.example.invalid\ns2.example.invalid\ns3.example.invalid\n"
    "s4.example.invalid\ns5.example.invalid";

static const char *kXftpPayload =
    "xftp1.example.invalid\nxftp6.example.invalid\nxftp8.example.invalid\n"
    "x1.example.invalid\nx2.example.invalid";

int main(void) {
    char buf[1024];

    /* Fallback decode: 13 SMP hosts, exact payload. */
    memset(buf, 0, sizeof buf);
    check(popopx_preset_nodes_copy(0, buf, sizeof buf) == 0, "smp decode rc");
    check(strlen(buf) == 262, "smp payload length is 262");
    check(strcmp(buf, kSmpPayload) == 0, "smp payload is the 13 placeholders");
    check(count_lines(buf) == 13, "smp has 13 hosts");
    check(hosts_are_bare_and_invalid(buf, ".example.invalid"), "smp hosts are bare *.example.invalid");

    /* Fallback decode: 5 XFTP hosts, exact payload. */
    memset(buf, 0, sizeof buf);
    check(popopx_preset_nodes_copy(1, buf, sizeof buf) == 0, "xftp decode rc");
    check(strlen(buf) == 103, "xftp payload length is 103");
    check(strcmp(buf, kXftpPayload) == 0, "xftp payload is the 5 placeholders");
    check(count_lines(buf) == 5, "xftp has 5 hosts");
    check(hosts_are_bare_and_invalid(buf, ".example.invalid"), "xftp hosts are bare *.example.invalid");

    /* Determinism: repeated decodes are byte-equal. */
    char again[1024];
    check(popopx_preset_nodes_copy(0, again, sizeof again) == 0, "second smp decode rc");
    check(memcmp(again, kSmpPayload, strlen(kSmpPayload) + 1) == 0, "repeated decode is byte-equal");

    /* Capacity probe: one byte short -> -2 and the buffer is untouched. */
    memset(buf, 0xAA, sizeof buf);
    check(popopx_preset_nodes_copy(0, buf, 262) == -2, "cap=length -> -2");
    check((unsigned char)buf[0] == 0xAA && (unsigned char)buf[261] == 0xAA,
          "buffer untouched on -2");
    check(popopx_preset_nodes_copy(0, buf, 263) == 0, "cap=length+1 -> 0");
    check(strcmp(buf, kSmpPayload) == 0, "grow then decode matches");

    /* NULL / zero-cap buffers report -2, not a crash. */
    check(popopx_preset_nodes_copy(0, NULL, 1024) == -2, "NULL buffer -> -2");
    check(popopx_preset_nodes_copy(0, buf, 0) == -2, "cap=0 -> -2");

    /* Unknown kinds are rejected without touching the buffer or crashing. */
    memset(buf, 0xBB, sizeof buf);
    check(popopx_preset_nodes_copy(2, buf, sizeof buf) == -1, "kind 2 -> -1");
    check(popopx_preset_nodes_copy(-1, buf, sizeof buf) == -1, "kind -1 -> -1");
    check(popopx_preset_nodes_copy(99, buf, sizeof buf) == -1, "kind 99 -> -1");
    check((unsigned char)buf[0] == 0xBB, "buffer untouched on unknown kind");

    /* Provenance markers: the committed table is the fallback for both kinds,
     * exported under the names the Haskell seam binds to. */
    check(popopx_preset_nodes_injected(0) == 0, "smp marker is fallback (0)");
    check(popopx_preset_nodes_injected(1) == 0, "xftp marker is fallback (0)");
    check(popopx_preset_nodes_smp_injected == 0, "smp marker symbol exports 0");
    check(popopx_preset_nodes_xftp_injected == 0, "xftp marker symbol exports 0");
    check(popopx_preset_nodes_injected(2) == -1, "marker query kind 2 -> -1");
    check(popopx_preset_nodes_injected(-1) == -1, "marker query kind -1 -> -1");
    check(popopx_preset_nodes_injected(99) == -1, "marker query kind 99 -> -1");

    if (failures == 0) {
        printf("popopx_preset_nodes_test: all checks passed\n");
        return 0;
    }
    fprintf(stderr, "popopx_preset_nodes_test: %d failure(s)\n", failures);
    return 1;
}
