#include "popopx_presets.h"

/*
 * The tracked placeholder table: what a clone, CI, F-Droid or a desktop development build compiles.
 *
 * Decoding is XOR against the keystream and the default keystream is all zeros, so the "ciphertext" here is
 * the plaintext itself - these are the public example.invalid placeholders. A production build swaps this
 * file for the generated table (scripts/android/popopx-presets-gen.py); see popopx_presets.h for the threat
 * model. The five values must stay byte-identical to the Kotlin fallbacks in
 * PopopxPresetUris.kt / PopopxOfficialConfigLinks.DEFAULT_*, which is what desktopTest pins.
 */

#define POPOPX_DEFAULT_CHANNEL_TEXT \
  "https://smp2.example.invalid/g#GmCDvbPE90WY_KZxXhN0Bo-CBvEceji7i3KCZyX4sg0?c=tSUX1_K10TEvTdFEIeaWIcwzkmduDBxbWZ6Wu6xagG0"
#define POPOPX_DEFAULT_BOT_TEXT \
  "https://smp6.example.invalid/a#BLThX4F_pNo91hHeslnkxxoRvgCWFNLLakoZYGAaH4M?c=YS1wNI3JLDo2bDtGHCeQr1mqvJ2TWKipfg2x-e8k15k"
#define POPOPX_DEFAULT_TEAM_TEXT \
  "https://smp1.example.invalid/a#SsLIdDvTvQtPg4_956_5FngpRhnvmlo1cDvm6NPpcOg?c=zOIk60-dMJuscX-njppYeszOxpHOtqMt7m8EUF2d4OY"
#define POPOPX_DEFAULT_SMP_TEXT ""
#define POPOPX_DEFAULT_XFTP_TEXT ""

const unsigned char popopx_presets_cipher[] =
  POPOPX_DEFAULT_CHANNEL_TEXT POPOPX_DEFAULT_BOT_TEXT POPOPX_DEFAULT_TEAM_TEXT POPOPX_DEFAULT_SMP_TEXT POPOPX_DEFAULT_XFTP_TEXT;

/* Same length as the ciphertext, all zeros: identity decode. `= {0}` zero-fills the remainder. */
const unsigned char popopx_presets_keystream[sizeof(popopx_presets_cipher)] = {0};

const unsigned short popopx_presets_seg_len[POPOPX_PRESET_KIND_COUNT] = {
  sizeof(POPOPX_DEFAULT_CHANNEL_TEXT) - 1,
  sizeof(POPOPX_DEFAULT_BOT_TEXT) - 1,
  sizeof(POPOPX_DEFAULT_TEAM_TEXT) - 1,
  sizeof(POPOPX_DEFAULT_SMP_TEXT) - 1,
  sizeof(POPOPX_DEFAULT_XFTP_TEXT) - 1,
};

const unsigned short popopx_presets_seg_off[POPOPX_PRESET_KIND_COUNT] = {
  0,
  sizeof(POPOPX_DEFAULT_CHANNEL_TEXT) - 1,
  sizeof(POPOPX_DEFAULT_CHANNEL_TEXT) + sizeof(POPOPX_DEFAULT_BOT_TEXT) - 2,
  sizeof(POPOPX_DEFAULT_CHANNEL_TEXT) + sizeof(POPOPX_DEFAULT_BOT_TEXT) + sizeof(POPOPX_DEFAULT_TEAM_TEXT) - 3,
  sizeof(POPOPX_DEFAULT_CHANNEL_TEXT) + sizeof(POPOPX_DEFAULT_BOT_TEXT) + sizeof(POPOPX_DEFAULT_TEAM_TEXT) +
    sizeof(POPOPX_DEFAULT_SMP_TEXT) - 4,
};
