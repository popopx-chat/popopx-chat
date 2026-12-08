#include "popopx_presets.h"

#include <stdint.h>
#include <stdlib.h>
#include <string.h>

#include "popopx_guard.h"

/* Emitted by cpp/{desktop,android}/CMakeLists.txt: the generated blob, or the committed
 * placeholder (cpp/popopx_presets_default.c) when CMake cannot find python3. */
extern const unsigned char popopx_presets_smp_blob[];
extern const size_t popopx_presets_smp_blob_len;
extern const unsigned char popopx_presets_smp_key[];
extern const unsigned char popopx_presets_smp_order[];
extern const size_t popopx_presets_smp_order_len;
extern const unsigned char popopx_presets_xftp_blob[];
extern const size_t popopx_presets_xftp_blob_len;
extern const unsigned char popopx_presets_xftp_key[];
extern const unsigned char popopx_presets_xftp_order[];
extern const size_t popopx_presets_xftp_order_len;

/* Decoy arrays (popopx_presets_<kind>_decoy_N, generated) live beside the blob with external
 * linkage so the real blob is not the only high-entropy array in the image. The decoder never
 * reads them, so they need no declarations here. */

#define POPOPX_PRESETS_HEADER_SIZE 8u
#define POPOPX_PRESETS_KEY_SIZE 32u
#define POPOPX_PRESETS_MAX_SEGMENTS 16u

typedef struct {
    const unsigned char *blob;
    size_t blob_len;
    const unsigned char *key;
    const unsigned char *order;
    size_t order_len;
} popopx_preset_set;

static int popopx_preset_lookup(int kind, popopx_preset_set *set) {
    switch (kind) {
        case POPOPX_PRESET_SMP:
            set->blob = popopx_presets_smp_blob;
            set->blob_len = popopx_presets_smp_blob_len;
            set->key = popopx_presets_smp_key;
            set->order = popopx_presets_smp_order;
            set->order_len = popopx_presets_smp_order_len;
            return 1;
        case POPOPX_PRESET_XFTP:
            set->blob = popopx_presets_xftp_blob;
            set->blob_len = popopx_presets_xftp_blob_len;
            set->key = popopx_presets_xftp_key;
            set->order = popopx_presets_xftp_order;
            set->order_len = popopx_presets_xftp_order_len;
            return 1;
        default:
            return 0;
    }
}

static uint32_t popopx_le32(const unsigned char *bytes) {
    return (uint32_t)bytes[0] | ((uint32_t)bytes[1] << 8) | ((uint32_t)bytes[2] << 16) |
           ((uint32_t)bytes[3] << 24);
}

char *popopx_preset_nodes(int kind) {
    if (!popopx_guard_environment_ok()) return NULL;
    popopx_preset_set set;
    if (!popopx_preset_lookup(kind, &set)) return NULL;
    const unsigned char *blob = set.blob;
    size_t blob_len = set.blob_len;
    if (blob == NULL || blob_len < POPOPX_PRESETS_HEADER_SIZE) return NULL;
    if (memcmp(blob, "PPX1", 4) != 0) return NULL;
    if (blob[4] != 1) return NULL;
    size_t segments = blob[5];
    if (segments == 0 || segments > POPOPX_PRESETS_MAX_SEGMENTS) return NULL;
    if ((int)blob[6] != kind) return NULL;
    if (set.order_len != segments) return NULL;

    size_t stored_len[POPOPX_PRESETS_MAX_SEGMENTS];
    size_t stored_off[POPOPX_PRESETS_MAX_SEGMENTS];
    size_t logical_len[POPOPX_PRESETS_MAX_SEGMENTS];
    size_t logical_off[POPOPX_PRESETS_MAX_SEGMENTS];
    unsigned char seen[POPOPX_PRESETS_MAX_SEGMENTS];
    size_t index;

    size_t pos = POPOPX_PRESETS_HEADER_SIZE;
    for (index = 0; index < segments; index++) {
        if (blob_len - pos < 4) return NULL;
        uint32_t length = popopx_le32(blob + pos);
        pos += 4;
        if ((size_t)length > blob_len - pos) return NULL;
        stored_off[index] = pos;
        stored_len[index] = (size_t)length;
        pos += (size_t)length;
    }
    if (pos != blob_len) return NULL;

    memset(seen, 0, sizeof(seen));
    for (index = 0; index < segments; index++) {
        size_t logical = set.order[index];
        if (logical >= segments || seen[logical]) return NULL;
        seen[logical] = 1;
        logical_len[logical] = stored_len[index];
    }
    size_t total = 0;
    for (index = 0; index < segments; index++) {
        logical_off[index] = total;
        total += logical_len[index];
    }
    if (total == 0) return NULL;

    char *out = (char *)malloc(total + 1);
    if (out == NULL) return NULL;
    for (index = 0; index < segments; index++) {
        size_t logical = set.order[index];
        size_t byte;
        for (byte = 0; byte < stored_len[index]; byte++) {
            size_t logical_index = logical_off[logical] + byte;
            out[logical_index] = (char)(blob[stored_off[index] + byte] ^
                                        set.key[logical_index & (POPOPX_PRESETS_KEY_SIZE - 1u)]);
        }
    }
    out[total] = '\0';
    return out;
}

void popopx_preset_nodes_free(char *nodes) {
    if (nodes == NULL) return;
    popopx_secure_wipe(nodes, strlen(nodes));
    free(nodes);
}
