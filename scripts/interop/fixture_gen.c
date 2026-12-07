/*
 * POPOPX PECS interop fixture generator.
 *
 * Emits canonical binary PECS artifacts from the Embedded C Core so the iOS
 * (and later Android) codecs can be checked byte-for-byte:
 *
 *   credential/   'PC' wire form from popopx_credential_issue()
 *   crl/          'PR' wire form from popopx_crl_sign()
 *   crl-fragment/ B/K/E frame sequences per write capacity, sliced with the
 *                 Mobile Profile v0.3 sender rule (BEGIN part = capacity-3,
 *                 CHUNK data = capacity-6, whole payload when it fits)
 *   auth-status/  state|reason|UTF-8 status reads
 *
 * Every input is deterministic (fixed seeds and timestamps), so Ed25519
 * signatures are reproducible and the manifest SHA-256s are stable.
 *
 * Build:  cc -O2 -I <embedded>/include -I <embedded>/examples/interop \
 *            fixture_gen.c <embedded>/build-local/libpecs.a
 * Run:    fixture_gen <out-dir> <embedded-commit>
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
#include "popopx/pecs_revocation.h"
#include "popopx/secure_storage.h"

static const char *g_out;
static const char *g_commit;

/* ---- tiny JSON writer -------------------------------------------------- */

typedef struct {
    FILE *f;
    int first;
} json_t;

static void json_open(const char *path, json_t *j)
{
    j->f = fopen(path, "w");
    if (!j->f) {
        fprintf(stderr, "fopen %s: %s\n", path, strerror(errno));
        exit(1);
    }
    j->first = 1;
}

static void json_close(json_t *j)
{
    if (fclose(j->f) != 0) {
        fprintf(stderr, "fclose: %s\n", strerror(errno));
        exit(1);
    }
}

static void json_key(json_t *j, const char *key)
{
    fprintf(j->f, "%s\"%s\": ", j->first ? "" : ", ", key);
    j->first = 0;
}

static void json_str(json_t *j, const char *key, const char *val)
{
    const unsigned char *p = (const unsigned char *)val;
    json_key(j, key);
    fputc('"', j->f);
    for (; *p; p++) {
        if (*p == '"' || *p == '\\')
            fprintf(j->f, "\\%c", *p);
        else if (*p < 0x20)
            fprintf(j->f, "\\u%04x", *p);
        else
            fputc(*p, j->f);
    }
    fputc('"', j->f);
}

static void json_num(json_t *j, const char *key, long long val)
{
    json_key(j, key);
    fprintf(j->f, "%lld", val);
}

static void json_hex(json_t *j, const char *key, const uint8_t *buf, size_t len)
{
    size_t i;
    json_key(j, key);
    fputc('"', j->f);
    for (i = 0; i < len; i++)
        fprintf(j->f, "%02x", buf[i]);
    fputc('"', j->f);
}

/* ---- artifact table for the top-level manifest ------------------------ */

typedef struct {
    const char *path;
    const char *kind;
    const char *notes;
} artifact_t;

static artifact_t g_artifacts[256];
static size_t g_artifact_count;

static void mkdir_p(const char *path)
{
    char partial[512];
    size_t i, len = strlen(path);

    if (len >= sizeof(partial)) {
        fprintf(stderr, "path too long: %s\n", path);
        exit(1);
    }
    memcpy(partial, path, len + 1);
    for (i = 1; i < len; i++) {
        if (partial[i] == '/') {
            partial[i] = 0;
            if (mkdir(partial, 0755) != 0 && errno != EEXIST) {
                fprintf(stderr, "mkdir %s: %s\n", partial, strerror(errno));
                exit(1);
            }
            partial[i] = '/';
        }
    }
    if (mkdir(partial, 0755) != 0 && errno != EEXIST) {
        fprintf(stderr, "mkdir %s: %s\n", partial, strerror(errno));
        exit(1);
    }
}

static void write_file(const char *category, const char *name,
                       const uint8_t *buf, size_t len, const char *kind,
                       const char *notes)
{
    char rel[256];
    char full[512];
    char dir[512];
    FILE *f;

    snprintf(dir, sizeof(dir), "%s/%s", g_out, category);
    mkdir_p(dir);
    snprintf(rel, sizeof(rel), "%s/%s", category, name);
    snprintf(full, sizeof(full), "%s/%s", g_out, rel);
    f = fopen(full, "wb");
    if (!f) {
        fprintf(stderr, "fopen %s: %s\n", full, strerror(errno));
        exit(1);
    }
    if (len && fwrite(buf, 1, len, f) != len) {
        fprintf(stderr, "fwrite %s: %s\n", full, strerror(errno));
        exit(1);
    }
    if (fclose(f) != 0) {
        fprintf(stderr, "fclose %s: %s\n", full, strerror(errno));
        exit(1);
    }
    if (g_artifact_count >= sizeof(g_artifacts) / sizeof(g_artifacts[0])) {
        fprintf(stderr, "artifact table full\n");
        exit(1);
    }
    g_artifacts[g_artifact_count].path = strdup(rel);
    g_artifacts[g_artifact_count].kind = kind;
    g_artifacts[g_artifact_count].notes = notes;
    g_artifact_count++;
}

static void sha256_file(const char *rel, char hex[65])
{
    char full[512];
    uint8_t buf[4096];
    size_t n, total = 0;
    /* popopx_sha256 is one-shot; artifacts here are <= 760 bytes. */
    static uint8_t whole[1024];
    FILE *f;

    snprintf(full, sizeof(full), "%s/%s", g_out, rel);
    f = fopen(full, "rb");
    if (!f) {
        fprintf(stderr, "fopen %s: %s\n", full, strerror(errno));
        exit(1);
    }
    while ((n = fread(buf, 1, sizeof(buf), f)) > 0) {
        if (total + n > sizeof(whole)) {
            fprintf(stderr, "%s exceeds one-shot hash buffer\n", full);
            exit(1);
        }
        memcpy(whole + total, buf, n);
        total += n;
    }
    fclose(f);
    {
        uint8_t digest[32];
        int i;
        popopx_sha256(digest, whole, total);
        for (i = 0; i < 32; i++)
            sprintf(hex + i * 2, "%02x", digest[i]);
        hex[64] = 0;
    }
}

static void write_manifest(size_t credential_len, size_t crl_len,
                           size_t crl120_len, size_t crl760_len)
{
    char path[512];
    json_t j;
    size_t i;

    snprintf(path, sizeof(path), "%s/manifest.json", g_out);
    json_open(path, &j);
    fputc('{', j.f);
    j.first = 1;
    json_str(&j, "schema", "popopx-pecs-interop/1");
    json_str(&j, "profile", "Mobile Profile v0.3");
    json_str(&j, "generator", "scripts/interop/fixture_gen.c");
    json_key(&j, "embedded");
    fputc('{', j.f);
    j.first = 1;
    json_str(&j, "repo", "popopx-embedded");
    json_str(&j, "commit", g_commit);
    json_str(&j, "archive", "build-local/libpecs.a");
    fputc('}', j.f);
    json_key(&j, "fixtures");
    fputc('[', j.f);
    j.first = 1;
    for (i = 0; i < g_artifact_count; i++) {
        char hex[65];
        char full[512];
        struct stat st;
        sha256_file(g_artifacts[i].path, hex);
        snprintf(full, sizeof(full), "%s/%s", g_out, g_artifacts[i].path);
        if (stat(full, &st) != 0) {
            fprintf(stderr, "stat %s: %s\n", full, strerror(errno));
            exit(1);
        }
        fputc('{', j.f);
        j.first = 1;
        json_str(&j, "path", g_artifacts[i].path);
        json_str(&j, "sha256", hex);
        json_num(&j, "bytes", (long long)st.st_size);
        json_str(&j, "kind", g_artifacts[i].kind);
        json_str(&j, "notes", g_artifacts[i].notes);
        fputc('}', j.f);
        fprintf(j.f, "%s", i + 1 < g_artifact_count ? ", " : "");
    }
    fputc(']', j.f);
    json_key(&j, "expected_lengths");
    fputc('{', j.f);
    j.first = 1;
    json_num(&j, "credential_valid", (long long)credential_len);
    json_num(&j, "crl_valid", (long long)crl_len);
    json_num(&j, "crl_valid_120", (long long)crl120_len);
    json_num(&j, "crl_valid_760", (long long)crl760_len);
    fputc('}', j.f);
    fputc('}', j.f);
    fputc('\n', j.f);
    json_close(&j);
}

/* ---- identities ------------------------------------------------------- */

static void derive(popopx_identity *id, uint8_t base)
{
    uint8_t seed[32];
    int i;
    for (i = 0; i < 32; i++)
        seed[i] = (uint8_t)(base + i);
    if (popopx_identity_from_seed(id, seed) != POPOPX_OK) {
        fprintf(stderr, "identity_from_seed failed\n");
        exit(1);
    }
}

/* ---- credential fixtures ---------------------------------------------- */

static size_t gen_credential(const popopx_identity *issuer,
                             const popopx_identity *subject)
{
    popopx_credential cred;
    uint8_t buf[PECS_CRED_MAX_SIZE];
    size_t len = 0, max_len = 0;
    uint8_t tmp[PECS_CRED_MAX_SIZE];
    static const char max_label[] = "0123456789abcdef0123456789abcdef";

    memset(&cred, 0, sizeof(cred));
    memcpy(cred.subject, subject->pub, 32);
    cred.flags = 0;
    cred.capabilities = PECS_CAP_MESSAGE | PECS_CAP_ROUTE | PECS_CAP_RELAY;
    cred.serial = 42;
    cred.not_before = 0;
    cred.not_after = 1893456000; /* 2030-01-01T00:00:00Z */
    cred.label_len = 6;
    memcpy(cred.label, "device", 6);
    if (popopx_credential_issue(issuer, &cred, buf, sizeof(buf), &len) !=
        POPOPX_OK) {
        fprintf(stderr, "credential_issue failed\n");
        exit(1);
    }
    write_file("credential", "valid.bin", buf, len, "credential-valid",
               "issuer seed 01..20, subject seed 21..40, caps 7, serial 42, "
               "not_after 1893456000, label device");
    {
        char path[512];
        json_t j;
        snprintf(path, sizeof(path), "%s/credential/expected.json", g_out);
        json_open(path, &j);
        fputc('{', j.f);
        j.first = 1;
        json_str(&j, "type", "credential");
        json_str(&j, "wire", "PC");
        json_num(&j, "version", 1);
        json_num(&j, "flags", 0);
        json_num(&j, "capabilities", 7);
        json_num(&j, "serial", 42);
        json_num(&j, "not_before", 0);
        json_num(&j, "not_after", 1893456000LL);
        json_hex(&j, "issuer_public_key", issuer->pub, 32);
        json_hex(&j, "subject_public_key", subject->pub, 32);
        json_str(&j, "label", "device");
        json_num(&j, "length", (long long)len);
        json_str(&j, "signature_covers", "bytes [0, 97+label_len)");
        fputc('}', j.f);
        fputc('\n', j.f);
        json_close(&j);
    }

    write_file("credential", "invalid_length.bin", buf, len - 3,
               "credential-negative",
               "valid.bin truncated by 3 bytes; decode must reject");
    memcpy(tmp, buf, len);
    tmp[len - 1] ^= 0x01;
    write_file("credential", "invalid_signature.bin", tmp, len,
               "credential-negative",
               "last signature byte flipped; Ed25519 verify must reject");
    memcpy(tmp, buf, len);
    tmp[0] = 'X';
    write_file("credential", "invalid_magic.bin", tmp, len,
               "credential-negative", "magic 'PC' -> 'XC'; decode must reject");
    memcpy(tmp, buf, len);
    tmp[96] = 33;
    write_file("credential", "invalid_label_len.bin", tmp, len,
               "credential-negative",
               "label_len 33 > 32; decode must reject");

    /* Maximum-size credential: 97 + 32 + 64 = 193 bytes. */
    memset(&cred, 0, sizeof(cred));
    memcpy(cred.subject, subject->pub, 32);
    cred.capabilities = PECS_CAP_MESSAGE;
    cred.serial = 43;
    cred.not_before = 0;
    cred.not_after = 0;
    cred.label_len = 32;
    memcpy(cred.label, max_label, 32);
    if (popopx_credential_issue(issuer, &cred, tmp, sizeof(tmp), &max_len) !=
        POPOPX_OK) {
        fprintf(stderr, "credential_issue (max label) failed\n");
        exit(1);
    }
    if (max_len != 193) {
        fprintf(stderr, "max credential length %zu != 193\n", max_len);
        exit(1);
    }
    write_file("credential", "valid_maxlabel.bin", tmp, max_len,
               "credential-valid",
               "193-byte maximum: label_len 32, caps 1, serial 43, no expiry");
    return len;
}

/* ---- CRL fixtures ----------------------------------------------------- */

static size_t gen_crl(const popopx_identity *issuer,
                      const popopx_identity *victim_a,
                      const popopx_identity *victim_b)
{
    popopx_crl crl;
    popopx_signer signer;
    uint8_t buf[PECS_CRL_MAX_SIZE];
    size_t len = 0;
    uint8_t tmp[PECS_CRL_MAX_SIZE];

    memset(&crl, 0, sizeof(crl));
    crl.epoch = 7;
    crl.issued_at = 1767225600; /* 2026-01-01T00:00:00Z */
    crl.ttl_s = 0;
    crl.count = 2;
    memcpy(crl.entries[0].subject, victim_a->pub, 32);
    crl.entries[0].serial = 42;
    memcpy(crl.entries[1].subject, victim_b->pub, 32);
    crl.entries[1].serial = 0; /* wildcard: revoke every serial */
    popopx_signer_software(&signer, issuer);
    if (popopx_crl_sign(&crl, &signer, buf, sizeof(buf), &len) != POPOPX_OK) {
        fprintf(stderr, "crl_sign failed\n");
        exit(1);
    }
    if (len != 200) {
        fprintf(stderr, "crl length %zu != 200\n", len);
        exit(1);
    }
    write_file("crl", "valid.bin", buf, len, "crl-valid",
               "epoch 7, issued_at 1767225600, ttl 0, entries (A,42) and "
               "(B,0 wildcard)");
    {
        char path[512];
        json_t j;
        snprintf(path, sizeof(path), "%s/crl/expected.json", g_out);
        json_open(path, &j);
        fputc('{', j.f);
        j.first = 1;
        json_str(&j, "type", "crl");
        json_str(&j, "wire", "PR");
        json_num(&j, "version", 1);
        json_num(&j, "flags", 0);
        json_num(&j, "epoch", 7);
        json_num(&j, "issued_at", 1767225600LL);
        json_num(&j, "ttl_s", 0);
        json_num(&j, "count", 2);
        json_hex(&j, "issuer_public_key", issuer->pub, 32);
        json_key(&j, "entries");
        fputc('[', j.f);
        j.first = 1;
        fputc('{', j.f);
        j.first = 1;
        json_hex(&j, "subject_public_key", victim_a->pub, 32);
        json_num(&j, "serial", 42);
        fputc('}', j.f);
        fprintf(j.f, ", ");
        fputc('{', j.f);
        j.first = 1;
        json_hex(&j, "subject_public_key", victim_b->pub, 32);
        json_num(&j, "serial", 0);
        fputc('}', j.f);
        fputc(']', j.f);
        json_num(&j, "length", (long long)len);
        json_str(&j, "signature_covers", "bytes [0, 56+40*count)");
        fputc('}', j.f);
        fputc('\n', j.f);
        json_close(&j);
    }

    memcpy(tmp, buf, len);
    tmp[len - 1] ^= 0x01;
    write_file("crl", "invalid_signature.bin", tmp, len, "crl-negative",
               "last signature byte flipped; verify must reject");
    memcpy(tmp, buf, len);
    tmp[0] = 'Q';
    write_file("crl", "invalid_magic.bin", tmp, len, "crl-negative",
               "magic 'PR' -> 'QR'; decode must reject");
    memcpy(tmp, buf, len);
    tmp[20] = 17; /* count low byte; header says 17 but file holds 2 */
    write_file("crl", "invalid_count.bin", tmp, len, "crl-negative",
               "count 17 vs 2 encoded entries; length mismatch must reject");
    write_file("crl", "undersize_119.bin", buf, 119, "crl-negative",
               "119-byte torn legacy form; below the 120-byte ATT minimum");

    /* Zero-entry CRL: 56 + 64 = 120 bytes, the legacy minimum. */
    memset(&crl, 0, sizeof(crl));
    crl.epoch = 8;
    crl.issued_at = 1767225600;
    crl.count = 0;
    popopx_signer_software(&signer, issuer);
    {
        size_t n = 0;
        if (popopx_crl_sign(&crl, &signer, tmp, sizeof(tmp), &n) != POPOPX_OK ||
            n != 120) {
            fprintf(stderr, "crl120 failed (len %zu)\n", n);
            exit(1);
        }
        write_file("crl", "valid_120.bin", tmp, n, "crl-valid",
                   "zero-entry list, exactly 120 bytes (epoch 8)");
    }

    /* Sixteen-entry CRL: 56 + 16*40 + 64 = 760 bytes, the maximum. */
    memset(&crl, 0, sizeof(crl));
    crl.epoch = 9;
    crl.issued_at = 1767225600;
    crl.count = PECS_CRL_MAX_ENTRIES;
    {
        int i;
        for (i = 0; i < PECS_CRL_MAX_ENTRIES; i++) {
            memcpy(crl.entries[i].subject, victim_a->pub, 32);
            crl.entries[i].serial = (uint64_t)(i + 1);
        }
    }
    popopx_signer_software(&signer, issuer);
    {
        size_t n = 0;
        if (popopx_crl_sign(&crl, &signer, tmp, sizeof(tmp), &n) != POPOPX_OK ||
            n != 760) {
            fprintf(stderr, "crl760 failed (len %zu)\n", n);
            exit(1);
        }
        write_file("crl", "valid_760.bin", tmp, n, "crl-valid",
                   "sixteen entries, exactly 760 bytes (epoch 9)");
    }
    return len;
}

/* ---- B/K/E fragment sequences ----------------------------------------- */

static void emit_fragments(const uint8_t *payload, size_t payload_len,
                           uint32_t epoch, uint8_t tx_id, int capacity,
                           const char *dir_name)
{
    char category[128];
    char name[64];
    uint8_t begin_payload[38];
    uint8_t sha[32];
    uint8_t frame[600];
    size_t begin_offset = 0, part = 0, offset = 0;
    uint16_t seq = 0;
    size_t index = 0;
    size_t i;

    if (payload_len < 120 || payload_len > 760) {
        fprintf(stderr, "fragment payload size %zu outside 120..760\n",
                payload_len);
        exit(1);
    }
    if (capacity < 8 || (size_t)capacity > payload_len) {
        fprintf(stderr, "capacity %d invalid for payload %zu\n", capacity,
                payload_len);
        exit(1);
    }

    popopx_sha256(sha, payload, payload_len);
    begin_payload[0] = (uint8_t)(payload_len & 0xFF);
    begin_payload[1] = (uint8_t)(payload_len >> 8);
    begin_payload[2] = (uint8_t)(epoch & 0xFF);
    begin_payload[3] = (uint8_t)((epoch >> 8) & 0xFF);
    begin_payload[4] = (uint8_t)((epoch >> 16) & 0xFF);
    begin_payload[5] = (uint8_t)((epoch >> 24) & 0xFF);
    memcpy(begin_payload + 6, sha, 32);

    snprintf(category, sizeof(category), "crl-fragment/%s", dir_name);

    /* BEGIN: 'B' | tx_id | part | slice, part width = capacity - 3. */
    {
        size_t part_width = (size_t)capacity - 3;
        while (begin_offset < sizeof(begin_payload)) {
            size_t end = begin_offset + part_width;
            size_t slice;
            if (end > sizeof(begin_payload))
                end = sizeof(begin_payload);
            slice = end - begin_offset;
            frame[0] = 'B';
            frame[1] = tx_id;
            frame[2] = (uint8_t)part;
            memcpy(frame + 3, begin_payload + begin_offset, slice);
            snprintf(name, sizeof(name), "frame_%02zu_begin_%zu.bin", index,
                     part);
            write_file(category, name, frame, 3 + slice, "crl-fragment-begin",
                       "BEGIN: 'B' | tx_id | part | slice of total|epoch|sha256");
            index++;
            part++;
            begin_offset = end;
        }
    }

    /* CHUNK: 'K' | tx_id | seq u16 LE | offset u16 LE | data. */
    {
        size_t data_width = (size_t)capacity - 6;
        while (offset < payload_len) {
            size_t end = offset + data_width;
            size_t slice;
            if (end > payload_len)
                end = payload_len;
            slice = end - offset;
            frame[0] = 'K';
            frame[1] = tx_id;
            frame[2] = (uint8_t)(seq & 0xFF);
            frame[3] = (uint8_t)(seq >> 8);
            frame[4] = (uint8_t)(offset & 0xFF);
            frame[5] = (uint8_t)((offset >> 8) & 0xFF);
            memcpy(frame + 6, payload + offset, slice);
            snprintf(name, sizeof(name), "frame_%02zu_chunk_%03u.bin", index,
                     (unsigned)seq);
            write_file(category, name, frame, 6 + slice, "crl-fragment-chunk",
                       "CHUNK: 'K' | tx_id | seq | absolute offset | data");
            index++;
            seq++;
            offset = end;
        }
    }

    /* COMPLETE: 'E' | tx_id, exactly 2 bytes. */
    frame[0] = 'E';
    frame[1] = tx_id;
    snprintf(name, sizeof(name), "frame_%02zu_complete.bin", index);
    write_file(category, name, frame, 2, "crl-fragment-complete",
               "COMPLETE: 'E' | tx_id");
    index++;

    {
        char path[512];
        json_t j;
        size_t emitted = index;
        snprintf(path, sizeof(path), "%s/%s/frames.json", g_out, category);
        json_open(path, &j);
        fputc('{', j.f);
        j.first = 1;
        json_num(&j, "write_capacity", capacity);
        json_num(&j, "mtu", (long long)capacity + 3);
        json_num(&j, "tx_id", tx_id);
        json_num(&j, "payload_bytes", (long long)payload_len);
        json_num(&j, "epoch", (long long)epoch);
        json_hex(&j, "payload_sha256", sha, 32);
        json_num(&j, "begin_parts", (long long)part);
        json_num(&j, "chunks", (long long)seq);
        json_num(&j, "frames", (long long)emitted);
        json_key(&j, "order");
        fputc('[', j.f);
        for (i = 0; i < emitted; i++) {
            fprintf(j.f, "%s\"frame_%02zu", i ? ", " : "", i);
            if (i < part)
                fprintf(j.f, "_begin_%zu.bin\"", i);
            else if (i < part + seq)
                fprintf(j.f, "_chunk_%03zu.bin\"", i - part);
            else
                fprintf(j.f, "_complete.bin\"");
        }
        fputc(']', j.f);
        fputc('}', j.f);
        fputc('\n', j.f);
        json_close(&j);
    }
}

/* ---- auth status reads ------------------------------------------------ */

static void emit_status(const char *name, uint8_t state, int8_t reason,
                        const char *text, const char *notes)
{
    uint8_t buf[256];
    size_t text_len = strlen(text);

    buf[0] = state;
    buf[1] = (uint8_t)reason;
    memcpy(buf + 2, text, text_len);
    write_file("auth-status", name, buf, 2 + text_len, "auth-status", notes);
}

static void gen_status(void)
{
    emit_status("00_idle.bin", 0, 0, "awaiting credential",
                "state 0 IDLE, reason 0");
    emit_status("01_received.bin", 1, 0, "",
                "state 1 RECEIVED, reason 0, empty text");
    emit_status("02_verifying.bin", 2, 0, "",
                "state 2 VERIFYING, reason 0, empty text");
    emit_status("03_stored.bin", 3, 0, "credential stored",
                "state 3 STORED, reason 0");
    emit_status("04_applied.bin", 4, 0, "credential stored",
                "state 4 APPLIED, reason 0");
    emit_status("05_failed.bin", 5, -5, "credential rejected (5)",
                "state 5 FAILED, signed reason -5");
    {
        uint8_t buf[1] = {4};
        write_file("auth-status", "malformed_short.bin", buf, 1, "auth-status",
                   "one byte only; decode must reject");
    }
    emit_status("unknown_state.bin", 9, 0, "future status",
                "state 9 undefined; UI must not map to APPLIED");
    {
        uint8_t buf[16];
        buf[0] = 4;
        buf[1] = 0;
        buf[2] = 0xFF;
        buf[3] = 0xFE;
        write_file("auth-status", "invalid_utf8.bin", buf, 4, "auth-status",
                   "state 4 with invalid UTF-8 text; text must degrade");
    }
    emit_status("cjk_text.bin", 4, 0, "\xe5\x87\xad\xe8\xaf\x81\xe5\xb7\xb2\xe5\xba\x94\xe7\x94\xa8",
                "state 4 with UTF-8 text 3-char CJK 'credential applied'");
    {
        char path[512];
        json_t j;
        snprintf(path, sizeof(path), "%s/auth-status/expected.json", g_out);
        json_open(path, &j);
        fputc('{', j.f);
        j.first = 1;
        json_str(&j, "type", "auth-status");
        json_str(&j, "layout", "state(1) | reason(1 signed int8) | UTF-8 text");
        json_str(&j, "states",
                 "0 IDLE, 1 RECEIVED, 2 VERIFYING, 3 STORED, 4 APPLIED, 5 FAILED");
        json_key(&j, "decode_rules");
        fputc('[', j.f);
        fprintf(j.f, "%s", "\"unknown state keeps raw byte and is presented as failure\", ");
        fprintf(j.f, "%s", "\"invalid UTF-8 degrades text to empty\", ");
        fprintf(j.f, "%s", "\"reason is the low 8 bits of the signed error code\"");
        fputc(']', j.f);
        fputc('}', j.f);
        fputc('\n', j.f);
        json_close(&j);
    }
}

/* ---- PECS D2D session transcript ---------------------------------------
 *
 * The phone is the Noise initiator and the device the responder; both
 * ephemerals are pinned so the whole transcript is deterministic. The C
 * session (`popopx_session_init_ex`) produces every handshake message, the
 * identity bind and the two transport records; the Swift client must
 * reproduce the initiator frames byte-for-byte and open the responder ones.
 */

static void put_le64(uint8_t *out, uint64_t v)
{
    int i;
    for (i = 0; i < 8; i++)
        out[i] = (uint8_t)(v >> (8 * i));
}

static void derive_ephemeral(uint8_t e[32], uint8_t base)
{
    int i;
    for (i = 0; i < 32; i++)
        e[i] = (uint8_t)(base + i);
}

static void d2d_header(uint8_t h[34], uint8_t type, uint8_t flags,
                       uint64_t src, uint64_t dst, uint64_t seq,
                       size_t payload_len)
{
    memset(h, 0, 34);
    h[0] = 'P';
    h[1] = 'X';
    h[2] = 1; /* version */
    h[3] = type;
    h[4] = flags;
    h[5] = 16; /* TTL */
    put_le64(h + 8, src);
    put_le64(h + 16, dst);
    put_le64(h + 24, seq);
    h[32] = (uint8_t)(payload_len & 0xff);
    h[33] = (uint8_t)((payload_len >> 8) & 0xff);
}

static size_t wrap_control(uint8_t *out, uint64_t src, uint64_t dst,
                           uint8_t kind, const uint8_t *body, size_t body_len)
{
    d2d_header(out, 2 /* CONTROL */, 0, src, dst, 0, 1 + body_len);
    out[34] = kind;
    memcpy(out + 35, body, body_len);
    return 35 + body_len;
}

static size_t seal_record(popopx_session *s, uint64_t src, uint64_t dst,
                          const uint8_t *topic, size_t topic_len,
                          const uint8_t *payload, size_t payload_len,
                          uint8_t *out)
{
    uint8_t pt[512];
    uint8_t aad[34];
    size_t pt_len = 0, ct_len = 0;
    uint64_t seq = popopx_session_next_tx_seq(s);

    pt[pt_len++] = (uint8_t)topic_len;
    memcpy(pt + pt_len, topic, topic_len);
    pt_len += topic_len;
    memcpy(pt + pt_len, payload, payload_len);
    pt_len += payload_len;

    d2d_header(out, 1 /* DATA */, 1 /* ENCRYPTED */, src, dst, seq,
               pt_len + 16);
    memcpy(aad, out, 34);
    aad[5] = 0; /* TTL byte zeroed before it becomes AAD */
    if (popopx_session_seal(s, aad, sizeof(aad), pt, pt_len, out + 34,
                            1024 - 34, &ct_len) != POPOPX_OK) {
        fprintf(stderr, "session_seal failed\n");
        exit(1);
    }
    return 34 + ct_len;
}

static void make_bind(const popopx_identity *id, const uint8_t h[32],
                      uint8_t out[97])
{
    static const char label[] = "POPOPX-PECS-BIND-v1";
    uint8_t msg[96];

    memset(msg, 0, sizeof(msg));
    memcpy(msg, label, sizeof(label) - 1);
    memcpy(msg + 32, h, 32);
    memcpy(msg + 64, id->pub, 32);
    out[0] = 0xB7;
    memcpy(out + 1, id->pub, 32);
    if (popopx_ed25519_sign(out + 33, id->seed, msg, sizeof(msg)) !=
        POPOPX_OK) {
        fprintf(stderr, "bind sign failed\n");
        exit(1);
    }
}

static void gen_session(const popopx_identity *owner,
                        const popopx_identity *device,
                        const popopx_identity *device_b)
{
    static const uint8_t topic[] = "pecs.selftest";
    static const uint8_t payload[] = {0x01, 0x02, 0x03, 0x04, 0x05,
                                      0x00, 0xFF, 0x10, 0x20, 0x30};
    popopx_session ini, res;
    uint8_t eph_i[32], eph_r[32];
    uint8_t msg1[128], msg2[128], msg3[128], bind_i[128], bind_r[128];
    uint8_t bad_bind[128];
    uint8_t hash_i[32], hash_r[32];
    uint8_t owner_sk[32], owner_xpk[32], device_sk[32], device_xpk[32];
    uint8_t frame[1024], tampered[1024];
    uint8_t owner_cred[PECS_CRED_MAX_SIZE];
    uint8_t device_cred[PECS_CRED_MAX_SIZE];
    size_t n1 = 0, n2 = 0, n3 = 0, nbi = 0, nbr = 0, pl = 0;
    size_t owner_cred_len = 0, device_cred_len = 0;
    size_t frame_len;
    uint64_t owner_node, device_node;
    popopx_credential cred;

    derive_ephemeral(eph_i, 0xA0);
    derive_ephemeral(eph_r, 0xC0);
    memset(&ini, 0, sizeof(ini));
    memset(&res, 0, sizeof(res));
    if (popopx_session_init_ex(&ini, POPOPX_ROLE_INITIATOR, owner, eph_i) !=
            POPOPX_OK ||
        popopx_session_init_ex(&res, POPOPX_ROLE_RESPONDER, device, eph_r) !=
            POPOPX_OK) {
        fprintf(stderr, "session_init_ex failed\n");
        exit(1);
    }
    if (popopx_session_write(&ini, msg1, sizeof(msg1), NULL, 0, &n1) !=
            POPOPX_OK ||
        popopx_session_read(&res, msg1, n1, NULL, 0, &pl) != POPOPX_OK ||
        pl != 0) {
        fprintf(stderr, "msg1 exchange failed\n");
        exit(1);
    }
    if (popopx_session_write(&res, msg2, sizeof(msg2), NULL, 0, &n2) !=
            POPOPX_OK ||
        popopx_session_read(&ini, msg2, n2, NULL, 0, &pl) != POPOPX_OK ||
        pl != 0) {
        fprintf(stderr, "msg2 exchange failed\n");
        exit(1);
    }
    if (popopx_session_write(&ini, msg3, sizeof(msg3), NULL, 0, &n3) !=
            POPOPX_OK ||
        popopx_session_read(&res, msg3, n3, NULL, 0, &pl) != POPOPX_OK ||
        pl != 0) {
        fprintf(stderr, "msg3 exchange failed\n");
        exit(1);
    }
    if (popopx_session_write(&ini, bind_i, sizeof(bind_i), NULL, 0, &nbi) !=
            POPOPX_OK ||
        popopx_session_read(&res, bind_i, nbi, NULL, 0, &pl) != POPOPX_OK) {
        fprintf(stderr, "initiator bind exchange failed\n");
        exit(1);
    }
    if (popopx_session_write(&res, bind_r, sizeof(bind_r), NULL, 0, &nbr) !=
            POPOPX_OK ||
        popopx_session_read(&ini, bind_r, nbr, NULL, 0, &pl) != POPOPX_OK) {
        fprintf(stderr, "responder bind exchange failed\n");
        exit(1);
    }
    if (!popopx_session_established(&ini) || !popopx_session_established(&res)) {
        fprintf(stderr, "sessions did not establish\n");
        exit(1);
    }
    if (popopx_session_handshake_hash(&ini, hash_i) != POPOPX_OK ||
        popopx_session_handshake_hash(&res, hash_r) != POPOPX_OK ||
        memcmp(hash_i, hash_r, 32) != 0) {
        fprintf(stderr, "handshake hashes disagree\n");
        exit(1);
    }

    write_file("session", "msg1_initiator.bin", msg1, n1, "session-handshake",
               "initiator -> e, no payload field (embedded dialect)");
    write_file("session", "msg2_responder.bin", msg2, n2, "session-handshake",
               "responder <- e, ee, s, es, no payload field");
    write_file("session", "msg3_initiator.bin", msg3, n3, "session-handshake",
               "initiator -> s, se, no payload field");
    write_file("session", "bind_initiator.bin", bind_i, nbi, "session-bind",
               "0xB7 | owner ed_pub | sig over label32||h||ed_pub");
    write_file("session", "bind_responder.bin", bind_r, nbr, "session-bind",
               "0xB7 | device ed_pub | sig over label32||h||ed_pub");
    write_file("session", "handshake_hash.bin", hash_i, 32, "session-hash",
               "h after msg3; both sessions agree");

    if (popopx_identity_to_x25519(owner, owner_sk, owner_xpk) != POPOPX_OK ||
        popopx_identity_to_x25519(device, device_sk, device_xpk) != POPOPX_OK) {
        fprintf(stderr, "identity_to_x25519 failed\n");
        exit(1);
    }
    write_file("session", "owner_x25519_pub.bin", owner_xpk, 32,
               "session-static", "px_ed_to_mont_pub(owner ed_pub)");
    write_file("session", "device_x25519_pub.bin", device_xpk, 32,
               "session-static", "px_ed_to_mont_pub(device ed_pub)");

    owner_node = popopx_node_id(owner->pub);
    device_node = popopx_node_id(device->pub);

    /* Owner credential the phone must present (self-issued, MESSAGE). */
    memset(&cred, 0, sizeof(cred));
    memcpy(cred.subject, owner->pub, 32);
    cred.capabilities = PECS_CAP_MESSAGE;
    cred.label_len = 5;
    memcpy(cred.label, "owner", 5);
    if (popopx_credential_issue(owner, &cred, owner_cred,
                                sizeof(owner_cred), &owner_cred_len) !=
        POPOPX_OK) {
        fprintf(stderr, "owner credential issue failed\n");
        exit(1);
    }
    write_file("session", "owner_credential.bin", owner_cred, owner_cred_len,
               "session-credential",
               "owner self-credential: subject=owner, caps MESSAGE, label owner");

    /* Device credential the responder presents. */
    memset(&cred, 0, sizeof(cred));
    memcpy(cred.subject, device->pub, 32);
    cred.capabilities = PECS_CAP_MESSAGE;
    cred.label_len = 6;
    memcpy(cred.label, "device", 6);
    if (popopx_credential_issue(owner, &cred, device_cred,
                                sizeof(device_cred), &device_cred_len) !=
        POPOPX_OK) {
        fprintf(stderr, "device credential issue failed\n");
        exit(1);
    }
    write_file("session", "device_credential.bin", device_cred,
               device_cred_len, "session-credential",
               "owner-anchored: issuer=owner anchor, subject=device, caps MESSAGE");

    /* Frames, owner = phone (initiator), device = responder. */
    frame_len = wrap_control(frame, owner_node, device_node, 1, msg1, n1);
    write_file("session/frames", "01_initiator_msg1.bin", frame, frame_len,
               "session-frame", "CONTROL kind 1, msg1");
    frame_len = wrap_control(frame, device_node, owner_node, 1, msg2, n2);
    write_file("session/frames", "02_responder_msg2.bin", frame, frame_len,
               "session-frame", "CONTROL kind 1, msg2");
    frame_len = wrap_control(frame, owner_node, device_node, 1, msg3, n3);
    write_file("session/frames", "03_initiator_msg3.bin", frame, frame_len,
               "session-frame", "CONTROL kind 1, msg3");
    frame_len = wrap_control(frame, owner_node, device_node, 1, bind_i, nbi);
    write_file("session/frames", "04_initiator_bind.bin", frame, frame_len,
               "session-frame", "CONTROL kind 1, owner bind");
    frame_len = wrap_control(frame, device_node, owner_node, 1, bind_r, nbr);
    write_file("session/frames", "05_responder_bind.bin", frame, frame_len,
               "session-frame", "CONTROL kind 1, device bind");
    frame_len = wrap_control(frame, device_node, owner_node, 2, device_cred,
                             device_cred_len);
    write_file("session/frames", "06_device_credential.bin", frame, frame_len,
               "session-frame", "CONTROL kind 2, owner-anchored PC credential");

    frame_len = seal_record(&res, device_node, owner_node, topic,
                            sizeof(topic) - 1, payload, sizeof(payload), frame);
    write_file("session/frames", "07_device_record.bin", frame, frame_len,
               "session-frame",
               "DATA seq 0 under responder tx key; topic pecs.selftest");
    frame_len = seal_record(&ini, owner_node, device_node, topic,
                            sizeof(topic) - 1, payload, sizeof(payload), frame);
    write_file("session/frames", "08_initiator_record.bin", frame, frame_len,
               "session-frame",
               "DATA seq 0 under initiator tx key; same plaintext");

    /* Negatives. */
    memcpy(tampered, msg2, n2);
    tampered[40] ^= 0x01; /* inside the encrypted static-key field */
    frame_len = wrap_control(frame, device_node, owner_node, 1, tampered, n2);
    write_file("session/frames", "09_msg2_tampered.bin", frame, frame_len,
               "session-negative",
               "one ciphertext byte flipped; transcript must be rejected");

    make_bind(device_b, hash_i, bad_bind);
    frame_len = wrap_control(frame, device_node, owner_node, 1, bad_bind, 97);
    write_file("session/frames", "10_bind_wrong_identity.bin", frame,
               frame_len, "session-negative",
               "bind signed by seed 41..60, not the offered device key");

    {
        char full[512];
        FILE *rf;
        size_t got;
        snprintf(full, sizeof(full), "%s/session/frames/07_device_record.bin",
                 g_out);
        rf = fopen(full, "rb");
        if (!rf || (got = fread(tampered, 1, sizeof(tampered), rf)) == 0) {
            fprintf(stderr, "re-read device record failed\n");
            exit(1);
        }
        fclose(rf);
        tampered[6] ^= 0x01; /* reserved header byte: covered by the AAD */
        write_file("session/frames", "11_aad_tampered_record.bin", tampered,
                   got, "session-negative",
                   "reserved header byte flipped; AEAD AAD must fail");
    }

    {
        char path[512];
        json_t j;
        snprintf(path, sizeof(path), "%s/session/expected.json", g_out);
        json_open(path, &j);
        fputc('{', j.f);
        j.first = 1;
        json_str(&j, "type", "session");
        json_str(&j, "protocol", "Noise_XX_25519_ChaChaPoly_SHA256 rev 34");
        json_str(&j, "dialect",
                 "h = SHA-256(protocol_name); empty payload fields omitted");
        json_str(&j, "roles", "owner seed 01..20 = initiator (phone), device "
                              "seed 21..40 = responder");
        json_hex(&j, "initiator_ephemeral_seed", eph_i, 32);
        json_hex(&j, "responder_ephemeral_seed", eph_r, 32);
        json_hex(&j, "owner_public_key", owner->pub, 32);
        json_hex(&j, "device_public_key", device->pub, 32);
        json_hex(&j, "owner_x25519_public_key", owner_xpk, 32);
        json_hex(&j, "device_x25519_public_key", device_xpk, 32);
        {
            uint8_t le[8];
            put_le64(le, owner_node);
            json_hex(&j, "owner_node_id", le, 8);
            put_le64(le, device_node);
            json_hex(&j, "device_node_id", le, 8);
        }
        json_hex(&j, "handshake_hash", hash_i, 32);
        json_num(&j, "msg1_bytes", (long long)n1);
        json_num(&j, "msg2_bytes", (long long)n2);
        json_num(&j, "msg3_bytes", (long long)n3);
        json_num(&j, "bind_bytes", (long long)nbi);
        json_str(&j, "record_topic", (const char *)topic);
        json_hex(&j, "record_payload", payload, sizeof(payload));
        json_num(&j, "record_seq", 0);
        json_num(&j, "owner_credential_bytes", (long long)owner_cred_len);
        json_num(&j, "device_credential_bytes", (long long)device_cred_len);
        json_str(&j, "notes",
                 "nonce = 4 zero bytes || u64 LE seq; AAD = header with TTL "
                 "byte zeroed; bind signature is Ed25519 over "
                 "label32('POPOPX-PECS-BIND-v1') || h || ed_pub");
        fputc('}', j.f);
        fputc('\n', j.f);
        json_close(&j);
    }
}

/* ---- main ------------------------------------------------------------- */

int main(int argc, char **argv)
{
    popopx_identity issuer, device_a, device_b;
    uint8_t crl[PECS_CRL_MAX_SIZE];
    size_t crl_len;
    FILE *f;
    size_t credential_len;

    if (argc != 3) {
        fprintf(stderr, "usage: %s <out-dir> <embedded-commit>\n", argv[0]);
        return 2;
    }
    g_out = argv[1];
    g_commit = argv[2];
    if (mkdir(g_out, 0755) != 0 && errno != EEXIST) {
        fprintf(stderr, "mkdir %s: %s\n", g_out, strerror(errno));
        return 1;
    }

    derive(&issuer, 0x01);
    derive(&device_a, 0x21);
    derive(&device_b, 0x41);

    credential_len = gen_credential(&issuer, &device_a);
    crl_len = gen_crl(&issuer, &device_a, &device_b);

    /* Re-read crl/valid.bin so the fragment inputs are the shipped bytes. */
    {
        char full[512];
        snprintf(full, sizeof(full), "%s/crl/valid.bin", g_out);
        f = fopen(full, "rb");
        if (!f || fread(crl, 1, sizeof(crl), f) != crl_len) {
            fprintf(stderr, "re-read crl/valid.bin failed\n");
            return 1;
        }
        fclose(f);
    }

    /* Three write capacities: minimum MTU 20, default MTU 23, MTU 41. */
    emit_fragments(crl, crl_len, 7, 0x5A, 17, "cap17_mtu20");
    emit_fragments(crl, crl_len, 7, 0x5A, 20, "cap20_mtu23");
    emit_fragments(crl, crl_len, 7, 0x5A, 38, "cap38_mtu41");

    gen_status();
    gen_session(&issuer, &device_a, &device_b);
    write_manifest(credential_len, crl_len, 120, 760);

    printf("fixtures written to %s (%zu artifacts)\n", g_out,
           g_artifact_count);
    return 0;
}
