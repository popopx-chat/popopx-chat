/*
 * POPOPX PECS credential-URI vector generator (Round I-C2-B).
 *
 * Emits tests/interop/credential-uri/ from the Embedded C Core so the iOS
 * strict pipeline (PopopxPECSCredentialURI) is checked against the same
 * bytes the firmware compiles:
 *
 *   popopx_pair_cred_uri        generation  (encode stage verdicts)
 *   popopx_pair_cred_from_uri   parsing     (strict base64url + decode rc)
 *   popopx_credential_verify    verification (anchor, flags, Strategy 2
 *                               eligibility, Ed25519, validity window)
 *
 * The canonical record reuses the deterministic identity and field set of
 * tests/interop/credential/valid.bin (issuer seed 01..20, subject seed
 * 21..40, caps 7, serial 42, not_after 1893456000, label "device"), so the
 * iOS tests can assert the URI corpus and the credential corpus carry the
 * same 167 bytes.
 *
 * Every verdict is measured, never predicted: each row records the rc the C
 * core actually returned for that exact input.
 *
 * Build:  cc -std=gnu99 -O2 -I <embedded>/include \
 *            cred_uri_gen.c <libpecs.a> -o cred_uri_gen
 * Run:    cred_uri_gen <out-dir> <embedded-commit> <oracle-sha256>
 *
 * SPDX-License-Identifier: MIT
 * Copyright (c) 2026 POPOPX
 */
#include <errno.h>
#include <inttypes.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>

#include "popopx/pecs.h"
#include "popopx/pecs_crypto.h"
#include "popopx/pecs_credential.h"
#include "popopx/pecs_identity.h"
#include "popopx/pecs_pairing.h"

#define VECTOR_FILE "credential-uri-vectors.json"
#define MANIFEST_FILE "manifest.json"
#define URI_CAP 512
#define MAX_ROWS 64

/* ---- small helpers ---------------------------------------------------- */

static void die(const char *what)
{
    fprintf(stderr, "%s\n", what);
    exit(1);
}

static const char B64URL[] =
    "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";

/* Unpadded base64url, the same tail rule as core/pairing.c. */
static size_t b64url_encode(const uint8_t *in, size_t len, char *out)
{
    size_t i = 0, o = 0;

    while (i + 3 <= len) {
        uint32_t v = ((uint32_t)in[i] << 16) | ((uint32_t)in[i + 1] << 8) |
                     in[i + 2];
        out[o++] = B64URL[(v >> 18) & 0x3f];
        out[o++] = B64URL[(v >> 12) & 0x3f];
        out[o++] = B64URL[(v >> 6) & 0x3f];
        out[o++] = B64URL[v & 0x3f];
        i += 3;
    }
    if (len - i == 1) {
        uint32_t v = (uint32_t)in[i] << 16;
        out[o++] = B64URL[(v >> 18) & 0x3f];
        out[o++] = B64URL[(v >> 12) & 0x3f];
    } else if (len - i == 2) {
        uint32_t v = ((uint32_t)in[i] << 16) | ((uint32_t)in[i + 1] << 8);
        out[o++] = B64URL[(v >> 18) & 0x3f];
        out[o++] = B64URL[(v >> 12) & 0x3f];
        out[o++] = B64URL[(v >> 6) & 0x3f];
    }
    out[o] = '\0';
    return o;
}

static const char *rc_name(int rc)
{
    switch (rc) {
    case POPOPX_OK: return "POPOPX_OK";
    case POPOPX_ERR_ARG: return "POPOPX_ERR_ARG";
    case POPOPX_ERR_BUFFER: return "POPOPX_ERR_BUFFER";
    case POPOPX_ERR_TIME: return "POPOPX_ERR_TIME";
    case POPOPX_ERR_CREDENTIAL: return "POPOPX_ERR_CREDENTIAL";
    default: return "POPOPX_ERR_OTHER";
    }
}

static void derive(popopx_identity *id, uint8_t base)
{
    uint8_t seed[32];
    int i;
    for (i = 0; i < 32; i++)
        seed[i] = (uint8_t)(base + i);
    if (popopx_identity_from_seed(id, seed) != POPOPX_OK)
        die("identity_from_seed failed");
}

/* ---- row table -------------------------------------------------------- */

typedef struct {
    const char *id;
    const char *category;
    const char *description;
    const char *input_layer;
    int executable_in_core;
    long long now_s;
    int has_now;
    uint8_t anchor[32];
    int has_anchor;
    uint8_t input[URI_CAP];
    size_t input_len;
    char expected_uri[URI_CAP];
    int has_uri;
    int encode_rc;   /* -1000 = not an encode row */
    int parse_rc;    /* -1000 = not a URI row */
    int verify_rc;   /* -1000 = verify not attempted */
    int core_rc;
} row_t;

static row_t g_rows[MAX_ROWS];
static size_t g_row_count;

static row_t *add_row(const char *id, const char *category,
                      const char *description, const char *layer)
{
    row_t *r;
    if (g_row_count >= MAX_ROWS)
        die("row table overflow");
    r = &g_rows[g_row_count++];
    memset(r, 0, sizeof(*r));
    r->id = id;
    r->category = category;
    r->description = description;
    r->input_layer = layer;
    r->executable_in_core = 1;
    r->encode_rc = -1000;
    r->parse_rc = -1000;
    r->verify_rc = -1000;
    return r;
}

static void set_input(row_t *r, const uint8_t *buf, size_t len)
{
    if (len > sizeof(r->input))
        die("input too large for row buffer");
    memcpy(r->input, buf, len);
    r->input_len = len;
}

/* ---- deterministic artifacts ------------------------------------------ */

static size_t build_credential(const popopx_identity *issuer,
                               const popopx_identity *subject,
                               const char *label,
                               uint16_t caps, uint64_t serial,
                               int64_t not_before, int64_t not_after,
                               uint8_t *out, size_t cap)
{
    popopx_credential cred;
    size_t len = 0, label_len = strlen(label);

    if (label_len > PECS_CRED_MAX_LABEL)
        die("label too long");
    memset(&cred, 0, sizeof(cred));
    memcpy(cred.subject, subject->pub, 32);
    cred.capabilities = caps;
    cred.serial = serial;
    cred.not_before = not_before;
    cred.not_after = not_after;
    cred.label_len = (uint8_t)label_len;
    memcpy(cred.label, label, label_len);
    if (popopx_credential_issue(issuer, &cred, out, cap, &len) != POPOPX_OK)
        die("credential_issue failed");
    return len;
}

/* The corpus's base record: byte-identical to credential/valid.bin. */
static size_t build_base_credential(const popopx_identity *issuer,
                                    const popopx_identity *subject,
                                    uint8_t *out, size_t cap)
{
    return build_credential(issuer, subject, "device",
                            PECS_CAP_MESSAGE | PECS_CAP_ROUTE | PECS_CAP_RELAY,
                            42, 0, 1893456000, out, cap);
}

/* Manual layout + explicit flags, signed with a real seed. Used where
 * popopx_credential_issue would normalize the field under test. */
static size_t build_manual(const popopx_identity *issuer,
                           const uint8_t subject[32], uint8_t flags,
                           const char *label, uint8_t *out)
{
    size_t label_len = strlen(label);
    size_t prefix = 97 + label_len;
    uint8_t record[PECS_CRED_MAX_SIZE];

    memset(record, 0, sizeof(record));
    record[0] = 0x50;
    record[1] = 0x43;
    record[2] = PECS_CRED_VERSION;
    record[3] = flags;
    record[4] = 0x07;
    record[5] = 0x00;
    record[8] = 42; /* serial */
    /* not_before / not_after stay 0 */
    memcpy(record + 32, issuer->pub, 32);
    memcpy(record + 64, subject, 32);
    record[96] = (uint8_t)label_len;
    memcpy(record + 97, label, label_len);
    if (popopx_ed25519_sign(record + prefix, issuer->seed, record, prefix) !=
        POPOPX_OK)
        die("ed25519_sign failed");
    memcpy(out, record, prefix + 64);
    return prefix + 64;
}

/* ---- JSON writer ------------------------------------------------------ */

static void json_hex(FILE *f, const uint8_t *buf, size_t len)
{
    size_t i;
    fputc('"', f);
    for (i = 0; i < len; i++)
        fprintf(f, "%02x", buf[i]);
    fputc('"', f);
}

/* ---- rows ------------------------------------------------------------- */

int main(int argc, char **argv)
{
    const char *out_dir, *commit, *oracle_sha;
    popopx_identity issuer, subject, other;
    uint8_t base[PECS_CRED_MAX_SIZE];
    size_t base_len;
    char base_uri[URI_CAP];
    char payload[URI_CAP], mutated[URI_CAP];
    uint8_t buf[PECS_CRED_MAX_SIZE + 8];
    size_t len;
    row_t *r;
    popopx_credential scratch;
    char path[1024];
    FILE *f;
    uint8_t digest[32];
    uint8_t file_bytes[65536];
    size_t file_len;
    size_t i;
    size_t positive = 0, negative = 0;
    uint8_t identity_point[32];

    if (argc != 4) {
        fprintf(stderr,
                "usage: %s <out-dir> <embedded-commit> <oracle-sha256>\n",
                argv[0]);
        return 2;
    }
    out_dir = argv[1];
    commit = argv[2];
    oracle_sha = argv[3];

    derive(&issuer, 0x01); /* seed 01..20 */
    derive(&subject, 0x21); /* seed 21..40 */
    derive(&other, 0x41);   /* seed 41..60, used only as a wrong anchor */
    base_len = build_base_credential(&issuer, &subject, base, sizeof(base));
    if (base_len != 167)
        die("base credential is not 167 bytes");
    if (popopx_pair_cred_uri(base, base_len, base_uri, sizeof(base_uri)) !=
        POPOPX_OK)
        die("pair_cred_uri failed");

    memset(identity_point, 0, sizeof(identity_point));
    identity_point[0] = 0x01; /* (0,1): small order, Strategy 2 rejects */

    /* ---- encode stage ------------------------------------------------ */

    r = add_row("encode_canonical", "positive",
                "canonical 167-byte record encodes to the published URI",
                "CREDENTIAL_BYTES");
    set_input(r, base, base_len);
    r->encode_rc = popopx_pair_cred_uri(base, base_len, r->expected_uri,
                                        sizeof(r->expected_uri));
    r->has_uri = r->encode_rc == POPOPX_OK;
    r->core_rc = r->encode_rc;

    {
        static const char max_label[] = "0123456789abcdef0123456789abcdef";
        uint8_t maxbuf[PECS_CRED_MAX_SIZE];
        size_t max_len = build_credential(&issuer, &subject, max_label, 7, 43,
                                          0, 0, maxbuf, sizeof(maxbuf));
        r = add_row("encode_maxlabel", "positive",
                    "193-byte maximum record encodes to a 278-byte URI",
                    "CREDENTIAL_BYTES");
        if (max_len != 193)
            die("max-label credential is not 193 bytes");
        set_input(r, maxbuf, max_len);
        r->encode_rc = popopx_pair_cred_uri(maxbuf, max_len, r->expected_uri,
                                            sizeof(r->expected_uri));
        r->has_uri = r->encode_rc == POPOPX_OK;
        r->core_rc = r->encode_rc;
    }

    {
        uint8_t oversize[PECS_CRED_MAX_SIZE + 1];
        memset(oversize, 0x41, sizeof(oversize));
        r = add_row("encode_oversized", "negative",
                    "194 bytes exceeds PECS_CRED_MAX_SIZE: ARG, not BUFFER",
                    "CREDENTIAL_BYTES");
        set_input(r, oversize, sizeof(oversize));
        r->encode_rc = popopx_pair_cred_uri(oversize, sizeof(oversize),
                                            r->expected_uri,
                                            sizeof(r->expected_uri));
        r->core_rc = r->encode_rc;
    }

    /* ---- parse stage ------------------------------------------------- */

    r = add_row("positive_canonical_uri", "positive",
                "canonical URI parses and verifies inside the window",
                "URI_BYTES");
    set_input(r, (const uint8_t *)base_uri, strlen(base_uri));
    r->parse_rc = popopx_pair_cred_from_uri(&scratch, base_uri);
    r->has_anchor = 1;
    memcpy(r->anchor, issuer.pub, 32);
    r->has_now = 1;
    r->now_s = 1790000000;
    r->verify_rc = popopx_credential_verify(&scratch, base, base_len, r->anchor,
                                            r->now_s);
    r->core_rc = r->parse_rc != POPOPX_OK ? r->parse_rc : r->verify_rc;

    {
        static const char max_label[] = "0123456789abcdef0123456789abcdef";
        uint8_t maxbuf[PECS_CRED_MAX_SIZE];
        char max_uri[URI_CAP];
        size_t max_len = build_credential(&issuer, &subject, max_label, 7, 43,
                                          0, 0, maxbuf, sizeof(maxbuf));
        r = add_row("positive_maxlabel_uri", "positive",
                    "193-byte record round-trips through the URI form",
                    "URI_BYTES");
        if (popopx_pair_cred_uri(maxbuf, max_len, max_uri, sizeof(max_uri)) !=
            POPOPX_OK)
            die("max-label uri failed");
        set_input(r, (const uint8_t *)max_uri, strlen(max_uri));
        r->parse_rc = popopx_pair_cred_from_uri(&scratch, max_uri);
        r->has_anchor = 1;
        memcpy(r->anchor, issuer.pub, 32);
        r->has_now = 1;
        r->now_s = 1790000000;
        r->verify_rc = popopx_credential_verify(&scratch, maxbuf, max_len,
                                                r->anchor, r->now_s);
        r->core_rc = r->parse_rc != POPOPX_OK ? r->parse_rc : r->verify_rc;
    }

    /* prefix variants */
    r = add_row("negative_prefix_version", "negative",
                "v=2 is not the literal prefix: ARG", "URI_BYTES");
    snprintf(payload, sizeof(payload), "popopx://cred?v=2&c=%s",
             base_uri + strlen(PECS_PAIR_CRED_PREFIX));
    set_input(r, (const uint8_t *)payload, strlen(payload));
    r->parse_rc = popopx_pair_cred_from_uri(&scratch, payload);
    r->core_rc = r->parse_rc;

    r = add_row("negative_prefix_case", "negative",
                "uppercase scheme never matches: ARG", "URI_BYTES");
    snprintf(payload, sizeof(payload), "POPOPX://cred?v=1&c=%s",
             base_uri + strlen(PECS_PAIR_CRED_PREFIX));
    set_input(r, (const uint8_t *)payload, strlen(payload));
    r->parse_rc = popopx_pair_cred_from_uri(&scratch, payload);
    r->core_rc = r->parse_rc;

    r = add_row("negative_prefix_missing", "negative",
                "a bare payload without the prefix is ARG", "URI_BYTES");
    snprintf(payload, sizeof(payload), "%s",
             base_uri + strlen(PECS_PAIR_CRED_PREFIX));
    set_input(r, (const uint8_t *)payload, strlen(payload));
    r->parse_rc = popopx_pair_cred_from_uri(&scratch, payload);
    r->core_rc = r->parse_rc;

    /* base64url shape */
    r = add_row("negative_mod4_1", "negative",
                "payload length 1 mod 4 is an ARG, checked first",
                "URI_BYTES");
    snprintf(payload, sizeof(payload), "%sA", PECS_PAIR_CRED_PREFIX);
    set_input(r, (const uint8_t *)payload, strlen(payload));
    r->parse_rc = popopx_pair_cred_from_uri(&scratch, payload);
    r->core_rc = r->parse_rc;

    {
        char chars[262];
        memset(chars, 'A', 261);
        chars[261] = '\0';
        r = add_row("negative_mod4_1_long", "negative",
                    "261 chars is still 1 mod 4: ARG outranks BUFFER",
                    "URI_BYTES");
        len = (size_t)snprintf(payload, sizeof(payload), "%s%s",
                               PECS_PAIR_CRED_PREFIX, chars);
        set_input(r, (const uint8_t *)payload, len);
        r->parse_rc = popopx_pair_cred_from_uri(&scratch, payload);
        r->core_rc = r->parse_rc;
    }

    {
        char chars[262];
        memset(chars, 'A', 260);
        chars[260] = '\0';
        r = add_row("negative_buffer_overflow", "negative",
                    "260 chars decode to 195 > 193: BUFFER", "URI_BYTES");
        len = (size_t)snprintf(payload, sizeof(payload), "%s%s",
                               PECS_PAIR_CRED_PREFIX, chars);
        set_input(r, (const uint8_t *)payload, len);
        r->parse_rc = popopx_pair_cred_from_uri(&scratch, payload);
        r->core_rc = r->parse_rc;
    }

    {
        char chars[262];
        memset(chars, 'A', 259);
        chars[259] = '+'; /* invalid alphabet AND over the cap */
        chars[260] = '\0';
        r = add_row("negative_buffer_before_alphabet", "negative",
                    "cap overflow with a '+' present: BUFFER fires before the "
                    "alphabet scan", "URI_BYTES");
        len = (size_t)snprintf(payload, sizeof(payload), "%s%s",
                               PECS_PAIR_CRED_PREFIX, chars);
        set_input(r, (const uint8_t *)payload, len);
        r->parse_rc = popopx_pair_cred_from_uri(&scratch, payload);
        r->core_rc = r->parse_rc;
    }

    {
        memset(mutated, 0, sizeof(mutated));
        snprintf(mutated, sizeof(mutated), "%s",
                 base_uri + strlen(PECS_PAIR_CRED_PREFIX));
        mutated[10] = '+';
        snprintf(payload, sizeof(payload), "%s%s", PECS_PAIR_CRED_PREFIX,
                 mutated);
        r = add_row("negative_alphabet_plus", "negative",
                    "'+' is not in the base64url alphabet: ARG", "URI_BYTES");
        set_input(r, (const uint8_t *)payload, strlen(payload));
        r->parse_rc = popopx_pair_cred_from_uri(&scratch, payload);
        r->core_rc = r->parse_rc;
    }

    {
        memset(mutated, 0, sizeof(mutated));
        snprintf(mutated, sizeof(mutated), "%s=",
                 base_uri + strlen(PECS_PAIR_CRED_PREFIX));
        snprintf(payload, sizeof(payload), "%s%s", PECS_PAIR_CRED_PREFIX,
                 mutated);
        r = add_row("negative_alphabet_pad", "negative",
                    "'=' padding is never emitted or accepted: ARG",
                    "URI_BYTES");
        set_input(r, (const uint8_t *)payload, strlen(payload));
        r->parse_rc = popopx_pair_cred_from_uri(&scratch, payload);
        r->core_rc = r->parse_rc;
    }

    /* decoded-record shape */
    r = add_row("negative_empty_payload", "negative",
                "empty payload decodes to 0 bytes: CREDENTIAL",
                "URI_BYTES");
    snprintf(payload, sizeof(payload), "%s", PECS_PAIR_CRED_PREFIX);
    set_input(r, (const uint8_t *)payload, strlen(payload));
    r->parse_rc = popopx_pair_cred_from_uri(&scratch, payload);
    r->core_rc = r->parse_rc;

    r = add_row("negative_tail_one_byte", "negative",
                "a 2-char tail decodes to 1 byte: CREDENTIAL", "URI_BYTES");
    snprintf(payload, sizeof(payload), "%sAA", PECS_PAIR_CRED_PREFIX);
    set_input(r, (const uint8_t *)payload, strlen(payload));
    r->parse_rc = popopx_pair_cred_from_uri(&scratch, payload);
    r->core_rc = r->parse_rc;

    {
        uint8_t shortrec[160];
        char enc[URI_CAP];
        memset(shortrec, 0x41, sizeof(shortrec));
        b64url_encode(shortrec, sizeof(shortrec), enc);
        r = add_row("negative_short_record", "negative",
                    "160 decoded bytes is below the 161-byte minimum: "
                    "CREDENTIAL", "URI_BYTES");
        len = (size_t)snprintf(payload, sizeof(payload), "%s%s",
                               PECS_PAIR_CRED_PREFIX, enc);
        set_input(r, (const uint8_t *)payload, len);
        r->parse_rc = popopx_pair_cred_from_uri(&scratch, payload);
        r->core_rc = r->parse_rc;
    }

    {
        memcpy(buf, base, base_len);
        buf[0] = 0xB9;
        b64url_encode(buf, base_len, mutated);
        r = add_row("negative_magic", "negative",
                    "record magic must be 'PC': CREDENTIAL", "URI_BYTES");
        len = (size_t)snprintf(payload, sizeof(payload), "%s%s",
                               PECS_PAIR_CRED_PREFIX, mutated);
        set_input(r, (const uint8_t *)payload, len);
        r->parse_rc = popopx_pair_cred_from_uri(&scratch, payload);
        r->core_rc = r->parse_rc;
    }

    {
        memcpy(buf, base, base_len);
        buf[2] = 2;
        b64url_encode(buf, base_len, mutated);
        r = add_row("negative_version", "negative",
                    "credential version must be 1: CREDENTIAL", "URI_BYTES");
        len = (size_t)snprintf(payload, sizeof(payload), "%s%s",
                               PECS_PAIR_CRED_PREFIX, mutated);
        set_input(r, (const uint8_t *)payload, len);
        r->parse_rc = popopx_pair_cred_from_uri(&scratch, payload);
        r->core_rc = r->parse_rc;
    }

    {
        memcpy(buf, base, base_len);
        buf[96] = 33;
        b64url_encode(buf, base_len, mutated);
        r = add_row("negative_label_too_long", "negative",
                    "label_len 33 exceeds PECS_CRED_MAX_LABEL: CREDENTIAL",
                    "URI_BYTES");
        len = (size_t)snprintf(payload, sizeof(payload), "%s%s",
                               PECS_PAIR_CRED_PREFIX, mutated);
        set_input(r, (const uint8_t *)payload, len);
        r->parse_rc = popopx_pair_cred_from_uri(&scratch, payload);
        r->core_rc = r->parse_rc;
    }

    {
        uint8_t rec[192];
        memset(rec, 0, sizeof(rec));
        memcpy(rec, base, base_len);
        rec[96] = 30; /* prefix 127+64 = 191 != 192 */
        b64url_encode(rec, sizeof(rec), mutated);
        r = add_row("negative_length_mismatch", "negative",
                    "declared label length disagrees with the byte count: "
                    "CREDENTIAL", "URI_BYTES");
        len = (size_t)snprintf(payload, sizeof(payload), "%s%s",
                               PECS_PAIR_CRED_PREFIX, mutated);
        set_input(r, (const uint8_t *)payload, len);
        r->parse_rc = popopx_pair_cred_from_uri(&scratch, payload);
        r->core_rc = r->parse_rc;
    }

    {
        /* Same record, last tail char's low two bits set: RFC 4648 §3.5
         * permissive decode still yields the canonical bytes. */
        size_t tail = strlen(base_uri) - strlen(PECS_PAIR_CRED_PREFIX);
        const char *last = strchr(B64URL, base_uri[strlen(base_uri) - 1]);
        long v;
        if (!last || tail % 4 != 3)
            die("unexpected canonical tail shape");
        v = (long)(last - B64URL);
        snprintf(mutated, sizeof(mutated), "%s",
                 base_uri + strlen(PECS_PAIR_CRED_PREFIX));
        mutated[tail - 1] = B64URL[v | 3];
        snprintf(payload, sizeof(payload), "%s%s", PECS_PAIR_CRED_PREFIX,
                 mutated);
        r = add_row("positive_permissive_pad_bits", "positive",
                    "nonzero pad bits in the 3-char tail are discarded, not "
                    "rejected", "URI_BYTES");
        set_input(r, (const uint8_t *)payload, strlen(payload));
        r->parse_rc = popopx_pair_cred_from_uri(&scratch, payload);
        r->has_anchor = 1;
        memcpy(r->anchor, issuer.pub, 32);
        r->has_now = 1;
        r->now_s = 1790000000;
        r->verify_rc = popopx_credential_verify(&scratch, base, base_len,
                                                r->anchor, r->now_s);
        r->core_rc = r->parse_rc != POPOPX_OK ? r->parse_rc : r->verify_rc;
    }

    /* ---- verify stage ------------------------------------------------ */

    r = add_row("verify_ok", "positive",
                "anchor == issuer, signature valid, now inside the window",
                "SIGNED_CREDENTIAL_BYTES");
    set_input(r, base, base_len);
    r->has_anchor = 1;
    memcpy(r->anchor, issuer.pub, 32);
    r->has_now = 1;
    r->now_s = 1790000000;
    r->verify_rc = popopx_credential_verify(&scratch, base, base_len, r->anchor,
                                            r->now_s);
    r->core_rc = r->verify_rc;

    r = add_row("verify_now_equals_not_after", "positive",
                "now == not_after is still valid (strict '>' in the core)",
                "SIGNED_CREDENTIAL_BYTES");
    set_input(r, base, base_len);
    r->has_anchor = 1;
    memcpy(r->anchor, issuer.pub, 32);
    r->has_now = 1;
    r->now_s = 1893456000;
    r->verify_rc = popopx_credential_verify(&scratch, base, base_len, r->anchor,
                                            r->now_s);
    r->core_rc = r->verify_rc;

    r = add_row("verify_expired", "negative",
                "now == not_after + 1 is TIME", "SIGNED_CREDENTIAL_BYTES");
    set_input(r, base, base_len);
    r->has_anchor = 1;
    memcpy(r->anchor, issuer.pub, 32);
    r->has_now = 1;
    r->now_s = 1893456001;
    r->verify_rc = popopx_credential_verify(&scratch, base, base_len, r->anchor,
                                            r->now_s);
    r->core_rc = r->verify_rc;

    r = add_row("verify_wrong_anchor", "negative",
                "issuer != trust anchor: CREDENTIAL", "SIGNED_CREDENTIAL_BYTES");
    set_input(r, base, base_len);
    r->has_anchor = 1;
    memcpy(r->anchor, other.pub, 32);
    r->has_now = 1;
    r->now_s = 1790000000;
    r->verify_rc = popopx_credential_verify(&scratch, base, base_len, r->anchor,
                                            r->now_s);
    r->core_rc = r->verify_rc;

    {
        uint8_t rec[PECS_CRED_MAX_SIZE];
        size_t rec_len = build_credential(&issuer, &subject, "never", 7, 44,
                                          0, 0, rec, sizeof(rec));
        r = add_row("verify_not_after_zero", "positive",
                    "not_after 0 means no expiry", "SIGNED_CREDENTIAL_BYTES");
        set_input(r, rec, rec_len);
        r->has_anchor = 1;
        memcpy(r->anchor, issuer.pub, 32);
        r->has_now = 1;
        r->now_s = 4000000000LL;
        r->verify_rc = popopx_credential_verify(&scratch, rec, rec_len, r->anchor,
                                                r->now_s);
        r->core_rc = r->verify_rc;
    }

    {
        uint8_t rec[PECS_CRED_MAX_SIZE];
        size_t rec_len = build_credential(&issuer, &subject, "future", 7, 45,
                                          1800000000, 0, rec, sizeof(rec));
        r = add_row("verify_not_before_boundary", "positive",
                    "now == not_before is valid", "SIGNED_CREDENTIAL_BYTES");
        set_input(r, rec, rec_len);
        r->has_anchor = 1;
        memcpy(r->anchor, issuer.pub, 32);
        r->has_now = 1;
        r->now_s = 1800000000;
        r->verify_rc = popopx_credential_verify(&scratch, rec, rec_len, r->anchor,
                                                r->now_s);
        r->core_rc = r->verify_rc;

        r = add_row("verify_before_not_before", "negative",
                    "now == not_before - 1 is TIME", "SIGNED_CREDENTIAL_BYTES");
        set_input(r, rec, rec_len);
        r->has_anchor = 1;
        memcpy(r->anchor, issuer.pub, 32);
        r->has_now = 1;
        r->now_s = 1799999999;
        r->verify_rc = popopx_credential_verify(&scratch, rec, rec_len, r->anchor,
                                                r->now_s);
        r->core_rc = r->verify_rc;
    }

    {
        uint8_t rec[PECS_CRED_MAX_SIZE];
        size_t rec_len = build_credential(&issuer, &issuer, "self", 1, 46, 0,
                                          0, rec, sizeof(rec));
        r = add_row("verify_self_issued_ok", "positive",
                    "issuer == subject == anchor with the SELF_ISSUED flag",
                    "SIGNED_CREDENTIAL_BYTES");
        set_input(r, rec, rec_len);
        r->has_anchor = 1;
        memcpy(r->anchor, issuer.pub, 32);
        r->has_now = 1;
        r->now_s = 0;
        r->verify_rc = popopx_credential_verify(&scratch, rec, rec_len, r->anchor,
                                                r->now_s);
        r->core_rc = r->verify_rc;
    }

    {
        uint8_t rec[PECS_CRED_MAX_SIZE];
        size_t rec_len = build_manual(&issuer, issuer.pub, 0, "self", rec);
        r = add_row("verify_self_issued_flag_cleared", "negative",
                    "issuer == subject but SELF_ISSUED clear: CREDENTIAL "
                    "even though the signature is valid",
                    "SIGNED_CREDENTIAL_BYTES");
        set_input(r, rec, rec_len);
        r->has_anchor = 1;
        memcpy(r->anchor, issuer.pub, 32);
        r->has_now = 1;
        r->now_s = 0;
        r->verify_rc = popopx_credential_verify(&scratch, rec, rec_len, r->anchor,
                                                r->now_s);
        r->core_rc = r->verify_rc;
    }

    {
        uint8_t rec[PECS_CRED_MAX_SIZE];
        size_t rec_len = build_manual(&issuer, subject.pub, 0x01, "self", rec);
        r = add_row("verify_self_issued_flag_set_nonself", "negative",
                    "SELF_ISSUED set while issuer != subject: CREDENTIAL "
                    "even though the signature is valid",
                    "SIGNED_CREDENTIAL_BYTES");
        set_input(r, rec, rec_len);
        r->has_anchor = 1;
        memcpy(r->anchor, issuer.pub, 32);
        r->has_now = 1;
        r->now_s = 0;
        r->verify_rc = popopx_credential_verify(&scratch, rec, rec_len, r->anchor,
                                                r->now_s);
        r->core_rc = r->verify_rc;
    }

    {
        uint8_t rec[PECS_CRED_MAX_SIZE];
        size_t rec_len;
        /* Build with the identity-point subject; issue signs normally and
         * does not gate the subject, so the signature is valid. */
        {
            popopx_credential crafted;
            size_t out_len = 0;
            memset(&crafted, 0, sizeof(crafted));
            memcpy(crafted.subject, identity_point, 32);
            crafted.capabilities = 7;
            crafted.serial = 47;
            crafted.label_len = 6;
            memcpy(crafted.label, "device", 6);
            if (popopx_credential_issue(&issuer, &crafted, rec,
                                        PECS_CRED_MAX_SIZE, &out_len) !=
                POPOPX_OK)
                die("identity-subject issue failed");
            rec_len = out_len;
        }
        r = add_row("verify_ineligible_subject", "negative",
                    "identity-point subject with a valid signature: Strategy 2 "
                    "rejects before the signature is consulted",
                    "SIGNED_CREDENTIAL_BYTES");
        set_input(r, rec, rec_len);
        r->has_anchor = 1;
        memcpy(r->anchor, issuer.pub, 32);
        r->has_now = 1;
        r->now_s = 0;
        r->verify_rc = popopx_credential_verify(&scratch, rec, rec_len, r->anchor,
                                                r->now_s);
        r->core_rc = r->verify_rc;
    }

    {
        uint8_t rec[PECS_CRED_MAX_SIZE];
        size_t prefix = 97 + 6;
        memset(rec, 0, sizeof(rec));
        rec[0] = 0x50;
        rec[1] = 0x43;
        rec[2] = PECS_CRED_VERSION;
        rec[3] = 0;
        memcpy(rec + 32, identity_point, 32);
        memcpy(rec + 64, subject.pub, 32);
        rec[96] = 6;
        memcpy(rec + 97, "device", 6);
        /* Deliberately no signature: eligibility must fire first anyway. */
        r = add_row("verify_ineligible_issuer", "negative",
                    "identity-point issuer equals the anchor but fails "
                    "Strategy 2 before the (absent) signature is consulted",
                    "SIGNED_CREDENTIAL_BYTES");
        set_input(r, rec, prefix + 64);
        r->has_anchor = 1;
        memcpy(r->anchor, identity_point, 32);
        r->has_now = 1;
        r->now_s = 0;
        r->verify_rc = popopx_credential_verify(&scratch, rec, prefix + 64,
                                                r->anchor, r->now_s);
        r->core_rc = r->verify_rc;
    }

    {
        memcpy(buf, base, base_len);
        buf[base_len - 10] ^= 0x40;
        r = add_row("verify_signature_invalid", "negative",
                    "one flipped signature byte: CREDENTIAL",
                    "SIGNED_CREDENTIAL_BYTES");
        set_input(r, buf, base_len);
        r->has_anchor = 1;
        memcpy(r->anchor, issuer.pub, 32);
        r->has_now = 1;
        r->now_s = 1790000000;
        r->verify_rc = popopx_credential_verify(&scratch, buf, base_len, r->anchor,
                                                r->now_s);
        r->core_rc = r->verify_rc;
    }

    {
        uint8_t rec[PECS_CRED_MAX_SIZE];
        size_t rec_len = build_credential(&issuer, &subject, "early", 7, 48,
                                          1000, 0, rec, sizeof(rec));
        r = add_row("verify_now_zero_before_not_before", "negative",
                    "now 0 (no clock) is still < not_before 1000: TIME",
                    "SIGNED_CREDENTIAL_BYTES");
        set_input(r, rec, rec_len);
        r->has_anchor = 1;
        memcpy(r->anchor, issuer.pub, 32);
        r->has_now = 1;
        r->now_s = 0;
        r->verify_rc = popopx_credential_verify(&scratch, rec, rec_len, r->anchor,
                                                r->now_s);
        r->core_rc = r->verify_rc;
    }

    /* ---- transport-declared rows ------------------------------------- */

    r = add_row("negative_trailing_nul", "negative",
                "GATT reads are length-bounded: an embedded NUL is rejected "
                "at the transport seam and never reaches the C parser",
                "URI_BYTES_WITH_NUL");
    set_input(r, (const uint8_t *)base_uri, strlen(base_uri));
    buf[0] = 0; /* marker only; the row is not executed in core */
    r->input[r->input_len] = 0;
    r->input_len += 1;
    r->executable_in_core = 0;

    /* ---- write vectors JSON ------------------------------------------ */

    snprintf(path, sizeof(path), "%s/%s", out_dir, VECTOR_FILE);
    f = fopen(path, "w");
    if (!f)
        die("cannot open vectors file");
    fputc('{', f);
    fprintf(f, "\"schema_version\": 1, ");
    fprintf(f, "\"profile\": \"POPOPX_MOBILE_PROFILE_V0_3\", ");
    fprintf(f, "\"contract\": \"CREDENTIAL_URI\", ");
    fprintf(f, "\"embedded_commit\": \"%s\", ", commit);
    fprintf(f, "\"oracle_archive_sha256\": \"%s\", ", oracle_sha);
    fprintf(f, "\"generator\": {\"name\": \"ios-cred-uri-vector-generator\", "
               "\"version\": \"1.0.0\"}, ");
    fprintf(f, "\"keys\": {\"issuer_public_key_hex\": ");
    json_hex(f, issuer.pub, 32);
    fprintf(f, ", \"subject_public_key_hex\": ");
    json_hex(f, subject.pub, 32);
    fprintf(f, ", \"wrong_anchor_public_key_hex\": ");
    json_hex(f, other.pub, 32);
    fprintf(f, "}, ");
    fprintf(f, "\"vectors\": [");

    for (i = 0; i < g_row_count; i++) {
        r = &g_rows[i];
        if (i)
            fprintf(f, ", ");
        fputc('{', f);
        fprintf(f, "\"id\": \"%s\", ", r->id);
        fprintf(f, "\"category\": \"%s\", ", r->category);
        fprintf(f, "\"description\": \"%s\", ", r->description);
        fprintf(f, "\"input_layer\": \"%s\", ", r->input_layer);
        fprintf(f, "\"executable_in_core\": %s",
                r->executable_in_core ? "true" : "false");
        if (r->has_now)
            fprintf(f, ", \"now_s\": %lld", r->now_s);
        if (r->has_anchor) {
            fprintf(f, ", \"trust_anchor_hex\": ");
            json_hex(f, r->anchor, 32);
        }
        fprintf(f, ", \"raw_input_hex\": ");
        json_hex(f, r->input, r->input_len);
        fprintf(f, ", \"raw_input_len\": %zu", r->input_len);
        popopx_sha256(digest, r->input, r->input_len);
        fprintf(f, ", \"raw_input_sha256\": ");
        json_hex(f, digest, 32);
        if (!r->executable_in_core) {
            /* Transport-declared: the C parser would strlen-truncate at the
             * NUL and never see it, so no core rc is claimed. */
            fprintf(f, ", \"expected_swift_error\": \"valueInvalid\"");
            fprintf(f, ", \"expected_final_result\": \"REJECT\"");
        } else {
            if (r->encode_rc != -1000) {
                fprintf(f, ", \"expected_encode_rc\": %d", r->encode_rc);
                if (r->has_uri)
                    fprintf(f, ", \"expected_uri\": \"%s\"",
                            r->expected_uri);
            }
            if (r->parse_rc != -1000)
                fprintf(f, ", \"expected_parse_rc\": %d", r->parse_rc);
            if (r->verify_rc != -1000)
                fprintf(f, ", \"expected_verify_rc\": %d", r->verify_rc);
            fprintf(f, ", \"expected_core_rc\": %d", r->core_rc);
            fprintf(f, ", \"expected_core_rc_name\": \"%s\"",
                    rc_name(r->core_rc));
            fprintf(f, ", \"expected_final_result\": \"%s\"",
                    r->core_rc == POPOPX_OK ? "ACCEPT" : "REJECT");
        }
        fputc('}', f);
        if (strcmp(r->category, "positive") == 0)
            positive++;
        else
            negative++;
    }
    fprintf(f, "]}");
    fclose(f);

    /* ---- digest + manifest ------------------------------------------- */

    snprintf(path, sizeof(path), "%s/%s", out_dir, VECTOR_FILE);
    f = fopen(path, "rb");
    if (!f)
        die("cannot reopen vectors file");
    file_len = fread(file_bytes, 1, sizeof(file_bytes), f);
    if (ferror(f))
        die("cannot read vectors file");
    fclose(f);
    popopx_sha256(digest, file_bytes, file_len);

    snprintf(path, sizeof(path), "%s/%s", out_dir, MANIFEST_FILE);
    f = fopen(path, "w");
    if (!f)
        die("cannot open manifest");
    fputc('{', f);
    fprintf(f, "\"schema_version\": 1, ");
    fprintf(f, "\"profile\": \"POPOPX_MOBILE_PROFILE_V0_3\", ");
    fprintf(f, "\"contract\": \"CREDENTIAL_URI\", ");
    fprintf(f, "\"embedded_commit\": \"%s\", ", commit);
    fprintf(f, "\"oracle_archive_sha256\": \"%s\", ", oracle_sha);
    fprintf(f, "\"generator\": {\"name\": \"ios-cred-uri-vector-generator\", "
               "\"version\": \"1.0.0\"}, ");
    fprintf(f, "\"digest\": {\"algorithm\": \"SHA-256\", "
               "\"vectors_file\": \"%s\", \"vectors_sha256\": ",
            VECTOR_FILE);
    json_hex(f, digest, 32);
    fprintf(f, "}, ");
    fprintf(f, "\"vector_count\": %zu, \"positive_count\": %zu, "
               "\"negative_count\": %zu, ",
            g_row_count, positive, negative);
    fprintf(f, "\"keys\": {\"issuer_public_key_hex\": ");
    json_hex(f, issuer.pub, 32);
    fprintf(f, ", \"subject_public_key_hex\": ");
    json_hex(f, subject.pub, 32);
    fprintf(f, "}}");
    fclose(f);

    printf("wrote %zu vectors (%zu positive, %zu negative)\n", g_row_count,
           positive, negative);
    printf("vectors sha256: ");
    for (i = 0; i < 32; i++)
        printf("%02x", digest[i]);
    printf("\n");
    return 0;
}
