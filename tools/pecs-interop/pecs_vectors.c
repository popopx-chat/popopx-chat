/*
 * Generates the shared Kotlin <-> C interop vectors for the Mobile Profile
 * v0.3 CRL fragmentation lane (characteristic 5ec50006).
 *
 * The encoding direction is phone -> device, so the frames below are built
 * here and then FED BACK through the C core's own pecs_ble_crl_write: a vector
 * is only recorded when the core accepts every frame (POPOPX_OK), the mailbox
 * delivers the exact CRL bytes, and no frame exceeds the declared write
 * capacity. The committed file is the single source both sides read; the
 * Kotlin desktop test (PopopxPecsInteropVectorTest) must reproduce these
 * frames byte for byte from PopopxPecsCrlFragmenter.
 *
 * Build + run (needs a built C core, e.g. ~/popopx-chat/popopx-embedded/build-v11):
 *   tools/pecs-interop/run.sh
 *
 * SPDX-License-Identifier: AGPL-3.0-only
 */
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "pecs_ble_profile.h"

#define MAX_FRAMES 64 /* 760 B at 14 B chunks = 3 BEGIN + 55 CHUNK + 1 COMPLETE */

struct vector_spec {
    int capacity;   /* negotiated ATT MTU - 3 */
    uint32_t epoch; /* CRL epoch carried in the BEGIN payload */
    uint8_t tx_id;
    size_t crl_len;
};

static const struct vector_spec SPECS[] = {
    /* MTU 23 -> capacity 20: the fragmentation worst case. */
    { 20, 1760000000u, 7, 120 },
    { 20, 1760000000u, 7, 760 },
    /* MTU 41 -> capacity 38: matches the profile's worked example width. */
    { 38, 1760000001u, 9, 200 },
    /* MTU 247 -> capacity 244. */
    { 244, 1760000002u, 3, 760 },
    /* MTU 517 -> capacity 514. */
    { 514, 1760000003u, 5, 300 },
    /* Legacy whole-CRL writes: document <= capacity, first byte 'P'. */
    { 514, 1760000004u, 1, 120 },
    { 244, 1760000005u, 2, 200 },
};

static void print_hex(const uint8_t *data, size_t len)
{
    size_t i;

    for (i = 0; i < len; i++)
        printf("%02x", data[i]);
}

/* A deterministic body shaped like a signed CRL: 'P' first (the legacy magic),
 * then filler. Content is irrelevant to fragmentation; determinism is not. */
static void build_crl(uint8_t *crl, size_t len)
{
    size_t i;

    crl[0] = (uint8_t)PECS_CRL_MAGIC0;
    for (i = 1; i < len; i++)
        crl[i] = (uint8_t)((i * 37u + 11u) & 0xFFu);
}

/* The reference encoder, mirroring docs/en/mobile-profile.md exactly:
 *   BEGIN  'B' | tx | part | payload slice  (payload: total u16 LE | epoch u32 LE | SHA-256)
 *   CHUNK  'K' | tx | seq u16 LE | offset u16 LE | data
 *   COMPLETE 'E' | tx
 * Its output is validated by the C decoder below, never trusted by itself. */
static size_t encode_frames(const struct vector_spec *s, const uint8_t *crl,
                            uint8_t frames[MAX_FRAMES][PECS_BLE_ATT_VALUE_MAX],
                            size_t lens[MAX_FRAMES])
{
    size_t count = 0;

    if (s->crl_len <= (size_t)s->capacity) {
        memcpy(frames[0], crl, s->crl_len);
        lens[0] = s->crl_len;
        return 1;
    }

    uint8_t begin[PECS_BLE_CRL_BEGIN_LEN];
    size_t slice = (size_t)s->capacity - PECS_BLE_CRL_BEGIN_HDR;
    size_t data = (size_t)s->capacity - PECS_BLE_CRL_CHUNK_HDR;
    size_t off;
    size_t part;

    begin[0] = (uint8_t)(s->crl_len & 0xFFu);
    begin[1] = (uint8_t)((s->crl_len >> 8) & 0xFFu);
    begin[2] = (uint8_t)(s->epoch & 0xFFu);
    begin[3] = (uint8_t)((s->epoch >> 8) & 0xFFu);
    begin[4] = (uint8_t)((s->epoch >> 16) & 0xFFu);
    begin[5] = (uint8_t)((s->epoch >> 24) & 0xFFu);
    popopx_sha256(begin + 6, crl, s->crl_len);

    for (off = 0, part = 0; off < sizeof(begin); part++) {
        size_t n = sizeof(begin) - off < slice ? sizeof(begin) - off : slice;

        frames[count][0] = (uint8_t)PECS_BLE_CRL_OP_BEGIN;
        frames[count][1] = s->tx_id;
        frames[count][2] = (uint8_t)part;
        memcpy(frames[count] + PECS_BLE_CRL_BEGIN_HDR, begin + off, n);
        lens[count] = PECS_BLE_CRL_BEGIN_HDR + n;
        off += n;
        count++;
    }

    for (off = 0, part = 0; off < s->crl_len; part++) {
        size_t n = s->crl_len - off < data ? s->crl_len - off : data;

        frames[count][0] = (uint8_t)PECS_BLE_CRL_OP_CHUNK;
        frames[count][1] = s->tx_id;
        frames[count][2] = (uint8_t)(part & 0xFFu);
        frames[count][3] = (uint8_t)((part >> 8) & 0xFFu);
        frames[count][4] = (uint8_t)(off & 0xFFu);
        frames[count][5] = (uint8_t)((off >> 8) & 0xFFu);
        memcpy(frames[count] + PECS_BLE_CRL_CHUNK_HDR, crl + off, n);
        lens[count] = PECS_BLE_CRL_CHUNK_HDR + n;
        off += n;
        count++;
    }

    frames[count][0] = (uint8_t)PECS_BLE_CRL_OP_COMPLETE;
    frames[count][1] = s->tx_id;
    lens[count] = PECS_BLE_CRL_COMPLETE_LEN;
    count++;
    return count;
}

int main(void)
{
    static uint8_t frames[MAX_FRAMES][PECS_BLE_ATT_VALUE_MAX];
    size_t lens[MAX_FRAMES];
    uint8_t crl[PECS_CRL_MAX_SIZE];
    uint8_t digest[32];
    int failures = 0;
    size_t v;

    _Static_assert(PECS_CRL_MAX_SIZE == 760, "vector file is regenerated against the profile ceiling");
    _Static_assert(PECS_BLE_CRL_BEGIN_LEN == 38, "BEGIN payload is total u16 | epoch u32 | SHA-256");
    _Static_assert(PECS_BLE_AUTH_IDLE == 0 && PECS_BLE_AUTH_RECEIVED == 1 &&
                   PECS_BLE_AUTH_VERIFYING == 2 && PECS_BLE_AUTH_STORED == 3 &&
                   PECS_BLE_AUTH_APPLIED == 4 && PECS_BLE_AUTH_FAILED == 5,
                   "auth state wires");

    printf("# popopx-pecs-ble-vectors v1\n");
    printf("# generated by tools/pecs-interop/pecs_vectors.c; every frame below was accepted by pecs_ble_crl_write.\n");
    printf("# do not edit by hand; regenerate with tools/pecs-interop/run.sh.\n");
    printf("auth_states=%d,%d,%d,%d,%d,%d\n",
           PECS_BLE_AUTH_IDLE, PECS_BLE_AUTH_RECEIVED, PECS_BLE_AUTH_VERIFYING,
           PECS_BLE_AUTH_STORED, PECS_BLE_AUTH_APPLIED, PECS_BLE_AUTH_FAILED);

    for (v = 0; v < sizeof(SPECS) / sizeof(SPECS[0]); v++) {
        const struct vector_spec *s = &SPECS[v];
        pecs_ble_profile profile;
        pecs_ble_mailbox_msg popped;
        uint32_t now_ms = 1000;
        size_t count;
        size_t i;
        int rc = POPOPX_OK;

        build_crl(crl, s->crl_len);
        popopx_sha256(digest, crl, s->crl_len);
        count = encode_frames(s, crl, frames, lens);

        pecs_ble_profile_init(&profile, NULL, NULL, NULL);
        for (i = 0; i < count; i++) {
            if (lens[i] > (size_t)s->capacity) {
                fprintf(stderr, "vector %zu frame %zu is %zu B over the %d B capacity\n",
                        v, i, lens[i], s->capacity);
                failures++;
            }
            now_ms += 100;
            rc = pecs_ble_crl_write(&profile, frames[i], lens[i], now_ms);
            if (rc != POPOPX_OK) {
                fprintf(stderr, "vector %zu frame %zu rejected rc=%d\n", v, i, rc);
                failures++;
                break;
            }
        }
        if (rc == POPOPX_OK) {
            rc = pecs_ble_mailbox_pop(&profile, &popped);
            if (rc != POPOPX_OK || popped.kind != PECS_BLE_MSG_CRL ||
                popped.len != s->crl_len ||
                memcmp(popped.data.crl, crl, s->crl_len) != 0) {
                fprintf(stderr, "vector %zu mailbox mismatch rc=%d\n", v, rc);
                failures++;
            }
        }

        printf("vector capacity=%d epoch=%u tx_id=%u crl_len=%zu legacy=%d crl_sha256=",
               s->capacity, s->epoch, (unsigned)s->tx_id, s->crl_len,
               s->crl_len <= (size_t)s->capacity ? 1 : 0);
        print_hex(digest, sizeof(digest));
        printf("\ncrl=");
        print_hex(crl, s->crl_len);
        printf("\n");
        for (i = 0; i < count; i++) {
            printf("frame=");
            print_hex(frames[i], lens[i]);
            printf("\n");
        }
        printf("end\n");
    }

    if (failures != 0) {
        fprintf(stderr, "%d vector(s) failed validation; file NOT written\n", failures);
        return 1;
    }
    return 0;
}
