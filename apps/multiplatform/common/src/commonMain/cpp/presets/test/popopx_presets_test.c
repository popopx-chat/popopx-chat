/* Host-side roundtrip test for the preset table. Two modes:
 *   no arguments      - the tracked default table: exact placeholder expectations, identity decode.
 *   --fixture <file>  - a generated table: every entry must decode to the EXPECT_* line for its kind.
 * Values printed on failure are the public placeholders or fixture values; never operator config. */

#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "popopx_presets.h"

static const char *DEFAULT_EXPECT[POPOPX_PRESET_KIND_COUNT] = {
  "https://smp2.example.invalid/g#GmCDvbPE90WY_KZxXhN0Bo-CBvEceji7i3KCZyX4sg0?c=tSUX1_K10TEvTdFEIeaWIcwzkmduDBxbWZ6Wu6xagG0",
  "https://smp6.example.invalid/a#BLThX4F_pNo91hHeslnkxxoRvgCWFNLLakoZYGAaH4M?c=YS1wNI3JLDo2bDtGHCeQr1mqvJ2TWKipfg2x-e8k15k",
  "https://smp1.example.invalid/a#SsLIdDvTvQtPg4_956_5FngpRhnvmlo1cDvm6NPpcOg?c=zOIk60-dMJuscX-njppYeszOxpHOtqMt7m8EUF2d4OY",
  "",
  "",
};

static int check_kind(int kind, const char *expected) {
  char *plain = NULL;
  size_t len = 0;
  if (popopx_preset_decode(kind, &plain, &len) != 0) {
    fprintf(stderr, "FAIL kind %d: decode returned an error\n", kind);
    return 1;
  }
  size_t expected_len = strlen(expected);
  if (len != expected_len || memcmp(plain, expected, expected_len) != 0) {
    fprintf(stderr, "FAIL kind %d: decoded %.40s%s (%zu bytes), expected %.40s%s (%zu bytes)\n",
            kind, plain, len > 40 ? "..." : "", len, expected, expected_len > 40 ? "..." : "", expected_len);
    popopx_preset_free(plain, len);
    return 1;
  }
  popopx_preset_free(plain, len);
  return 0;
}

static int run_expectations(const char *expect[POPOPX_PRESET_KIND_COUNT]) {
  int failures = 0;
  for (int kind = 0; kind < POPOPX_PRESET_KIND_COUNT; kind++) {
    failures += check_kind(kind, expect[kind]);
  }
  unsigned int expected_mask = 0;
  for (int kind = 0; kind < POPOPX_PRESET_KIND_COUNT; kind++) {
    if (expect[kind][0] != '\0') expected_mask |= 1u << kind;
  }
  if (popopx_preset_mask() != expected_mask) {
    fprintf(stderr, "FAIL mask: 0x%x, expected 0x%x\n", popopx_preset_mask(), expected_mask);
    failures++;
  }
  char *plain = NULL;
  size_t len = 0;
  if (popopx_preset_decode(-1, &plain, &len) != -1 || popopx_preset_decode(POPOPX_PRESET_KIND_COUNT, &plain, &len) != -1) {
    fprintf(stderr, "FAIL: an out-of-range kind decoded\n");
    failures++;
  }
  return failures;
}

/* EXPECT_CHANNEL=... lines, one per kind; blank values allowed. */
static int load_fixture(const char *path, char *expect[POPOPX_PRESET_KIND_COUNT], char *storage, size_t storage_len) {
  static const char *names[POPOPX_PRESET_KIND_COUNT] = {
    "EXPECT_CHANNEL", "EXPECT_BOT", "EXPECT_TEAM", "EXPECT_SMP", "EXPECT_XFTP",
  };
  FILE *file = fopen(path, "rb");
  if (file == NULL) {
    fprintf(stderr, "FAIL: cannot open fixture %s\n", path);
    return -1;
  }
  int seen = 0;
  size_t used = 0;
  char line[70000];
  while (fgets(line, sizeof(line), file) != NULL) {
    size_t line_len = strlen(line);
    while (line_len > 0 && (line[line_len - 1] == '\n' || line[line_len - 1] == '\r')) line[--line_len] = '\0';
    for (int kind = 0; kind < POPOPX_PRESET_KIND_COUNT; kind++) {
      size_t name_len = strlen(names[kind]);
      if (strncmp(line, names[kind], name_len) == 0 && line[name_len] == '=') {
        const char *value = line + name_len + 1;
        size_t value_len = strlen(value);
        if (used + value_len + 1 > storage_len) {
          fprintf(stderr, "FAIL: fixture storage exhausted\n");
          fclose(file);
          return -1;
        }
        memcpy(storage + used, value, value_len + 1);
        expect[kind] = storage + used;
        used += value_len + 1;
        seen |= 1 << kind;
      }
    }
  }
  fclose(file);
  if (seen != (1 << POPOPX_PRESET_KIND_COUNT) - 1) {
    fprintf(stderr, "FAIL: fixture %s is missing EXPECT_* lines (mask 0x%x)\n", path, seen);
    return -1;
  }
  return 0;
}

int main(int argc, char **argv) {
  if (argc == 1) {
    return run_expectations(DEFAULT_EXPECT) == 0 ? 0 : 1;
  }
  if (argc == 3 && strcmp(argv[1], "--fixture") == 0) {
    static char storage[1 << 17];
    const char *expect[POPOPX_PRESET_KIND_COUNT] = {0};
    char *writable[POPOPX_PRESET_KIND_COUNT];
    for (int kind = 0; kind < POPOPX_PRESET_KIND_COUNT; kind++) writable[kind] = storage;
    if (load_fixture(argv[2], writable, storage, sizeof(storage)) != 0) return 1;
    for (int kind = 0; kind < POPOPX_PRESET_KIND_COUNT; kind++) expect[kind] = writable[kind];
    return run_expectations(expect) == 0 ? 0 : 1;
  }
  fprintf(stderr, "usage: %s [--fixture <file>]\n", argv[0]);
  return 2;
}
