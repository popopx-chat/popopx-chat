/*
 * Negative-path coverage for the Mobile Profile v0.3 CRL reassembly on
 * characteristic 5ec50006:
 *
 *   1. begin_part_skip            a BEGIN part arrives out of order
 *   2. duplicate_chunk            the same CHUNK sequence number again
 *   3. stale_tx_chunk             a CHUNK from a superseded transaction
 *
 * Every case drives the real C core (pecs_ble_crl_write from
 * pecs_ble_profile.h, linked from the built libpecs.a) and asserts the
 * return code, the reassembly state, the mailbox and recovery with a fresh
 * transaction. The semantics asserted are the documented ones: any protocol
 * violation drops the whole reassembly and nothing reaches the mailbox, so a
 * mismatched fragment chain can never overwrite the stored CRL. A wrong-tx
 * CHUNK drops the current reassembly too — docs/en/mobile-profile.md says
 * "a gap, a duplicate, a wrong tx_id or data past total drops the
 * reassembly", and pecs_ble_crl_write implements exactly that.
 *
 * Read-only with respect to the Embedded repo: run-negative-tests.sh compiles
 * this file from tools/pecs-interop and writes only /tmp binaries.
 */

#include <stdint.h>
#include <stdio.h>
#include <string.h>

#include <popopx/pecs.h>
#include <popopx/pecs_crypto.h>

#include "pecs_ble_profile.h"

static int checks;
static int failures;

#define CHECK(cond)                                                          \
    do {                                                                     \
        checks++;                                                            \
        if (!(cond)) {                                                       \
            failures++;                                                      \
            fprintf(stderr, "FAIL %s:%d: %s\n", __FILE__, __LINE__, #cond); \
        }                                                                    \
    } while (0)

static void make_crl(uint8_t *buf, size_t len)
{
    size_t i;

    for (i = 0; i < len; i++)
        buf[i] = (uint8_t)(3 + i * 7);
    buf[0] = PECS_CRL_MAGIC0;
}

static void begin_payload(uint8_t out[PECS_BLE_CRL_BEGIN_LEN],
                          const uint8_t *crl, size_t total, uint32_t epoch)
{
    uint8_t digest[32];

    popopx_sha256(digest, crl, total);
    out[0] = (uint8_t)(total & 0xff);
    out[1] = (uint8_t)(total >> 8);
    out[2] = (uint8_t)(epoch & 0xff);
    out[3] = (uint8_t)((epoch >> 8) & 0xff);
    out[4] = (uint8_t)((epoch >> 16) & 0xff);
    out[5] = (uint8_t)((epoch >> 24) & 0xff);
    memcpy(out + 6, digest, 32);
}

static int w_begin(pecs_ble_profile *p, uint8_t tx, uint8_t part,
                   const uint8_t *slice, size_t n, uint32_t now)
{
    uint8_t f[PECS_BLE_CRL_BEGIN_HDR + PECS_BLE_CRL_BEGIN_LEN];

    f[0] = PECS_BLE_CRL_OP_BEGIN;
    f[1] = tx;
    f[2] = part;
    memcpy(f + PECS_BLE_CRL_BEGIN_HDR, slice, n);
    return pecs_ble_crl_write(p, f, PECS_BLE_CRL_BEGIN_HDR + n, now);
}

static int w_chunk(pecs_ble_profile *p, uint8_t tx, uint16_t seq,
                   uint16_t off, const uint8_t *data, size_t n, uint32_t now)
{
    uint8_t f[PECS_BLE_CRL_CHUNK_HDR + PECS_CRL_MAX_SIZE];

    f[0] = PECS_BLE_CRL_OP_CHUNK;
    f[1] = tx;
    f[2] = (uint8_t)(seq & 0xff);
    f[3] = (uint8_t)(seq >> 8);
    f[4] = (uint8_t)(off & 0xff);
    f[5] = (uint8_t)(off >> 8);
    memcpy(f + PECS_BLE_CRL_CHUNK_HDR, data, n);
    return pecs_ble_crl_write(p, f, PECS_BLE_CRL_CHUNK_HDR + n, now);
}

static int w_complete(pecs_ble_profile *p, uint8_t tx, uint32_t now)
{
    uint8_t f[PECS_BLE_CRL_COMPLETE_LEN];

    f[0] = PECS_BLE_CRL_OP_COMPLETE;
    f[1] = tx;
    return pecs_ble_crl_write(p, f, sizeof(f), now);
}

/* One correct in-order transaction; returns the COMPLETE return code. */
static int complete_transaction(pecs_ble_profile *p, uint8_t tx,
                                const uint8_t *crl, size_t len,
                                size_t chunk_max, uint32_t now)
{
    uint8_t begin[PECS_BLE_CRL_BEGIN_LEN];
    size_t off = 0;
    uint16_t seq = 0;
    int rc;

    begin_payload(begin, crl, len, 2);
    rc = w_begin(p, tx, 0, begin, sizeof(begin), now++);
    if (rc != POPOPX_OK)
        return rc;
    while (off < len) {
        size_t n = len - off < chunk_max ? len - off : chunk_max;

        rc = w_chunk(p, tx, seq, (uint16_t)off, crl + off, n, now++);
        if (rc != POPOPX_OK)
            return rc;
        off += n;
        seq++;
    }
    return w_complete(p, tx, now);
}

static void check_mailbox_has_crl(pecs_ble_profile *p, const uint8_t *crl,
                                  size_t len)
{
    pecs_ble_mailbox_msg m;
    int rc = pecs_ble_mailbox_pop(p, &m);

    CHECK(rc == POPOPX_OK);
    if (rc == POPOPX_OK) {
        CHECK(m.kind == PECS_BLE_MSG_CRL);
        CHECK(m.len == len);
        CHECK(memcmp(m.data.crl, crl, len) == 0);
    }
    CHECK(p->mb.count == 0);
}

static void test_begin_part_skip(void)
{
    pecs_ble_profile p;
    uint8_t crl[200];
    uint8_t begin[PECS_BLE_CRL_BEGIN_LEN];
    pecs_ble_mailbox_msg m;

    pecs_ble_profile_init(&p, NULL, NULL, NULL);
    make_crl(crl, sizeof(crl));
    begin_payload(begin, crl, sizeof(crl), 1);

    /* Part 0 is accepted and opens the sequence. */
    CHECK(w_begin(&p, 0x21, 0, begin, 17, 1000) == POPOPX_OK);
    CHECK(p.frag.active == 1);
    CHECK(p.frag.begin_fill == 17);
    CHECK(p.frag.begin_part == 1);

    /* Part 1 skipped; part 2 is out of order -> rejected, reassembly dropped. */
    CHECK(w_begin(&p, 0x21, 2, begin + 34, 4, 1001) == POPOPX_ERR_STATE);
    CHECK(p.frag.active == 0);
    CHECK(p.frag.begin_fill == 0);
    CHECK(p.frag.begin_part == 0);
    CHECK(p.mb.count == 0);

    /* Nothing half-open shelters the rest of the stream. */
    CHECK(w_chunk(&p, 0x21, 0, 0, crl, 20, 1002) == POPOPX_ERR_ARG);
    CHECK(w_complete(&p, 0x21, 1003) == POPOPX_ERR_ARG);
    CHECK(pecs_ble_mailbox_pop(&p, &m) == POPOPX_ERR_EMPTY);

    /* A fresh complete transaction still applies byte-for-byte. */
    CHECK(complete_transaction(&p, 0x22, crl, sizeof(crl), 20, 2000) ==
          POPOPX_OK);
    check_mailbox_has_crl(&p, crl, sizeof(crl));
}

static void test_duplicate_chunk(void)
{
    pecs_ble_profile p;
    uint8_t crl[200];
    uint8_t begin[PECS_BLE_CRL_BEGIN_LEN];
    pecs_ble_mailbox_msg m;

    pecs_ble_profile_init(&p, NULL, NULL, NULL);
    make_crl(crl, sizeof(crl));
    begin_payload(begin, crl, sizeof(crl), 3);

    /* Whole BEGIN payload in one part, then one good chunk. */
    CHECK(w_begin(&p, 0x31, 0, begin, sizeof(begin), 1000) == POPOPX_OK);
    CHECK(p.frag.active == 1);
    CHECK(p.frag.begin_fill == PECS_BLE_CRL_BEGIN_LEN);
    CHECK(p.frag.total == sizeof(crl));
    CHECK(w_chunk(&p, 0x31, 0, 0, crl, 20, 1001) == POPOPX_OK);
    CHECK(p.frag.fill == 20);
    CHECK(p.frag.next_seq == 1);

    /* The same seq/offset again is a duplicate -> rejected, dropped. */
    CHECK(w_chunk(&p, 0x31, 0, 0, crl, 20, 1002) == POPOPX_ERR_STATE);
    CHECK(p.frag.active == 0);
    CHECK(p.frag.fill == 0);
    CHECK(p.frag.next_seq == 0);
    CHECK(p.mb.count == 0);

    /* The duplicate never reaches the mailbox, and COMPLETE finds nothing. */
    CHECK(w_complete(&p, 0x31, 1003) == POPOPX_ERR_ARG);
    CHECK(pecs_ble_mailbox_pop(&p, &m) == POPOPX_ERR_EMPTY);

    CHECK(complete_transaction(&p, 0x32, crl, sizeof(crl), 20, 2000) ==
          POPOPX_OK);
    check_mailbox_has_crl(&p, crl, sizeof(crl));
}

static void test_stale_tx_chunk(void)
{
    pecs_ble_profile p;
    uint8_t crl[200];
    uint8_t begin[PECS_BLE_CRL_BEGIN_LEN];
    pecs_ble_mailbox_msg m;

    pecs_ble_profile_init(&p, NULL, NULL, NULL);
    make_crl(crl, sizeof(crl));
    begin_payload(begin, crl, sizeof(crl), 4);

    /* tx 5 opens and gets one chunk. */
    CHECK(w_begin(&p, 0x05, 0, begin, sizeof(begin), 1000) == POPOPX_OK);
    CHECK(w_chunk(&p, 0x05, 0, 0, crl, 20, 1001) == POPOPX_OK);

    /* tx 9 supersedes it: new BEGIN part 0, then its own first chunk. */
    CHECK(w_begin(&p, 0x09, 0, begin, sizeof(begin), 1002) == POPOPX_OK);
    CHECK(p.frag.tx_id == 0x09);
    CHECK(p.frag.fill == 0);
    CHECK(w_chunk(&p, 0x09, 0, 0, crl, 20, 1003) == POPOPX_OK);

    /* A late CHUNK from superseded tx 5 is rejected with STATE and — per the
     * profile's documented rule ("a wrong tx_id … drops the reassembly") —
     * the current tx 9 reassembly is dropped as well. */
    CHECK(w_chunk(&p, 0x05, 1, 20, crl + 20, 20, 1004) == POPOPX_ERR_STATE);
    CHECK(p.frag.active == 0);
    CHECK(p.frag.fill == 0);
    CHECK(p.mb.count == 0);

    /* tx 9's COMPLETE can no longer finish, and the stale stream never applies. */
    CHECK(w_complete(&p, 0x09, 1005) == POPOPX_ERR_ARG);
    CHECK(pecs_ble_mailbox_pop(&p, &m) == POPOPX_ERR_EMPTY);

    /* Recovery: reopening tx 9 from BEGIN part 0 completes and applies. */
    CHECK(complete_transaction(&p, 0x09, crl, sizeof(crl), 20, 2000) ==
          POPOPX_OK);
    check_mailbox_has_crl(&p, crl, sizeof(crl));
}

int main(void)
{
    test_begin_part_skip();
    test_duplicate_chunk();
    test_stale_tx_chunk();

    printf("crl negative branches: %d checks, %d failures\n", checks,
           failures);
    return failures ? 1 : 0;
}
