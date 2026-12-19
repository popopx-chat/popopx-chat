#ifndef POPOPX_PRESETS_H
#define POPOPX_PRESETS_H

#include <stddef.h>

/*
 * The operator preset table, decoded on demand at runtime.
 *
 * A production build replaces the tracked default table (example.invalid placeholders) with one generated
 * from the git-ignored operator config: five entries (channel, bot, team, SMP list, XFTP list), each
 * XOR-obfuscated with a keystream derived from a seed over the plaintext itself, and the segments stored
 * out of order. The same private input always yields the same table, so the artifact stays reproducible.
 * The SMP/XFTP list kinds (3, 4) are retired and always empty: NODE_SMP_SERVERS / NODE_XFTP_SERVERS
 * belong to the canonical preset-nodes contract (scripts/preset-nodes/generate.py, bare hostnames).
 *
 * Threat model: this defeats plain `strings` extraction from the library and the APK. It is obfuscation,
 * not encryption - the keystream ships beside the ciphertext, so a reverse engineer who decodes the arrays
 * recovers the values. The roster the app actually dials is delivered at runtime by the signed
 * configuration channel either way; this table is the offline bootstrap.
 */

enum {
  POPOPX_PRESET_CHANNEL = 0,
  POPOPX_PRESET_BOT = 1,
  POPOPX_PRESET_TEAM = 2,
  POPOPX_PRESET_SMP = 3,
  POPOPX_PRESET_XFTP = 4,
  POPOPX_PRESET_KIND_COUNT = 5
};

/* Decodes one entry into a freshly allocated, NUL-terminated buffer. Returns 0 on success, -1 for an
 * unknown kind or an allocation failure. Release the buffer with popopx_preset_free. */
int popopx_preset_decode(int kind, char **out, size_t *out_len);

/* Wipes the decoded plaintext and releases it. */
void popopx_preset_free(char *buffer, size_t len);

/* Bitmap of the kinds whose plaintext is non-empty: bit (1 << kind). Every table reports at least
 * channel|bot|team; the retired list kinds 3/4 stay clear. Leaks nothing about values. */
unsigned int popopx_preset_mask(void);

/* Both tables (default and generated) provide these four arrays. The table is the concatenation of the
 * segments in an order the generator shuffled; popopx_presets_seg_off[kind] + seg_len[kind] slices the
 * kind's ciphertext and the matching keystream, whose XOR is the plaintext. */
extern const unsigned char popopx_presets_cipher[];
extern const unsigned char popopx_presets_keystream[];
extern const unsigned short popopx_presets_seg_len[POPOPX_PRESET_KIND_COUNT];
extern const unsigned short popopx_presets_seg_off[POPOPX_PRESET_KIND_COUNT];

#endif
