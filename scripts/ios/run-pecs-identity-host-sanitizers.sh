#!/bin/bash
# Host-side ASan/UBSan execution of the canonical identity corpus against the
# vendored sources. Supplementary evidence; the iOS XCTest suite is the
# authoritative execution.
set -euo pipefail

REPO="$(cd "$(dirname "$0")/../.." && pwd)"
VENDOR="$REPO/apps/ios/Vendor/PopopxPECSCore"
CORPUS="$REPO/tests/interop/ed25519-identity-eligibility/vectors.tsv"
WORK="$(mktemp -d "${TMPDIR:-/tmp}/pecs-identity-sanitizers.XXXXXX")"
trap 'rm -rf "$WORK"' EXIT

cat > "$WORK/harness.c" <<'EOF'
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include "popopx/pecs.h"

static const char *reason_names[] = {
    "OK", "INVALID_ARGUMENT", "INVALID_LENGTH", "NON_CANONICAL", "INVALID_POINT",
    "IDENTITY", "SMALL_ORDER", "NOT_PRIME_ORDER", "INTERNAL",
};

static int hex_val(char c) {
    if (c >= '0' && c <= '9') return c - '0';
    if (c >= 'a' && c <= 'f') return c - 'a' + 10;
    if (c >= 'A' && c <= 'F') return c - 'A' + 10;
    return -1;
}

static int split(char *line, char **fields, int max) {
    int n = 0;
    fields[n++] = line;
    for (char *p = line; *p && n < max; p++) {
        if (*p == '\t') { *p = '\0'; fields[n++] = p + 1; }
    }
    return n;
}

int main(int argc, char **argv) {
    if (argc != 2) { fprintf(stderr, "usage: harness <vectors.tsv>\n"); return 2; }
    FILE *f = fopen(argv[1], "rb");
    if (!f) { perror("open"); return 2; }
    static char line[65536];
    int rows = 0, failures = 0;
    if (!fgets(line, sizeof line, f)) { fclose(f); return 2; } /* header */
    while (fgets(line, sizeof line, f)) {
        char *fields[11];
        line[strcspn(line, "\r\n")] = '\0';
        if (split(line, fields, 11) != 11) { fprintf(stderr, "bad row: %s\n", line); failures++; continue; }
        int pk_len = atoi(fields[2]);
        unsigned char pk[64];
        for (int i = 0; i < pk_len; i++) {
            pk[i] = (unsigned char)(hex_val(fields[3][2 * i]) * 16 + hex_val(fields[3][2 * i + 1]));
        }
        int expected_ok = strcmp(fields[5], "eligible") == 0;
        int expected_reason = -1;
        for (int i = 0; i < 9; i++) if (strcmp(fields[6], reason_names[i]) == 0) expected_reason = i;
        popopx_ed25519_key_reason_t reason = (popopx_ed25519_key_reason_t)255;
        /* Always pass a non-NULL buffer: the corpus's zero-length row is a
           zero-byte key, not a NULL argument (NULL means INVALID_ARGUMENT). */
        int rc = popopx_ed25519_public_key_eligible(pk, (size_t)pk_len, &reason);
        int ok = 1;
        if (pk_len != 32) ok = (rc == POPOPX_ERR_ARG);
        else ok = expected_ok ? (rc == POPOPX_OK) : (rc == POPOPX_ERR_AUTH);
        ok = ok && expected_reason >= 0 && (int)reason == expected_reason;
        if (!ok) {
            fprintf(stderr, "row %s: rc=%d reason=%d expected rc-ok=%d reason=%d\n",
                    fields[0], rc, (int)reason, expected_ok, expected_reason);
            failures++;
        }
        rows++;
    }
    fclose(f);
    printf("SANITIZER_ROWS=%d\n", rows);
    if (rows != 22) { fprintf(stderr, "expected 22 rows\n"); return 1; }
    if (failures) { fprintf(stderr, "failures=%d\n", failures); return 1; }
    printf("SANITIZER_RESULT=PASS\n");
    return 0;
}
EOF

clang -std=c11 -Wall -Wextra -Wpedantic -Werror -O1 -g -fno-omit-frame-pointer \
  -fsanitize=address,undefined -I"$VENDOR/include" -I"$VENDOR/sources/core" \
  "$VENDOR"/sources/core/{ed25519,curve25519,sha256,sha512,hmac,pal}.c "$WORK/harness.c" \
  -o "$WORK/harness"

UBSAN_OPTIONS=halt_on_error=1:print_stacktrace=1 \
  "$WORK/harness" "$CORPUS"
