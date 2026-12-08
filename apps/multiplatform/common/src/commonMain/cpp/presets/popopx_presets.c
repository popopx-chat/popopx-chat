#include "popopx_presets.h"

#include <stdlib.h>
#include <string.h>

unsigned int popopx_preset_mask(void) {
  unsigned int mask = 0;
  for (int kind = 0; kind < POPOPX_PRESET_KIND_COUNT; kind++) {
    if (popopx_presets_seg_len[kind] > 0) mask |= 1u << kind;
  }
  return mask;
}

int popopx_preset_decode(int kind, char **out, size_t *out_len) {
  if (kind < 0 || kind >= POPOPX_PRESET_KIND_COUNT) return -1;
  size_t len = (size_t)popopx_presets_seg_len[kind];
  size_t off = (size_t)popopx_presets_seg_off[kind];
  char *buffer = (char *)malloc(len + 1);
  if (buffer == NULL) return -1;
  for (size_t i = 0; i < len; i++) {
    buffer[i] = (char)(popopx_presets_cipher[off + i] ^ popopx_presets_keystream[off + i]);
  }
  buffer[len] = '\0';
  *out = buffer;
  if (out_len != NULL) *out_len = len;
  return 0;
}

void popopx_preset_free(char *buffer, size_t len) {
  if (buffer == NULL) return;
  volatile char *wipe = (volatile char *)buffer;
  for (size_t i = 0; i < len; i++) wipe[i] = 0;
  free(buffer);
}
