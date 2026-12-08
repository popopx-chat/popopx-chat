package chat.popopx.common.cfgsec

import chat.popopx.common.platform.popopxGluePresetUri

/**
 * The five operator values this installation carries, decoded on demand from the native preset table.
 *
 * Production builds embed the operator's addresses in `libapp-lib.so` as an obfuscated table
 * (`scripts/android/popopx-presets-gen.py`, see `cpp/presets/popopx_presets.h` for the threat model: this
 * keeps them out of `strings` output, it is not encryption). Clones, CI, F-Droid and the desktop builds
 * compile the tracked placeholder default, which decodes to exactly the fallbacks below - so on every build
 * that carries no private config this object answers the sanitized values, and the Kotlin fallbacks only
 * matter where the native library is absent altogether (desktop JVM tests).
 *
 * Decoding happens once per process per entry; the native side wipes its plaintext buffer before freeing it.
 */
object PopopxPresetUris {
  /** Table kinds; must match POPOPX_PRESET_* in cpp/presets/popopx_presets.h. */
  private const val KIND_CHANNEL = 0
  private const val KIND_BOT = 1
  private const val KIND_TEAM = 2
  private const val KIND_SMP = 3
  private const val KIND_XFTP = 4

  /** The sanitized support contact: what a build without the operator's table falls back to. */
  const val TEAM_PLACEHOLDER =
    "https://smp1.example.invalid/a#SsLIdDvTvQtPg4_956_5FngpRhnvmlo1cDvm6NPpcOg?c=zOIk60-dMJuscX-njppYeszOxpHOtqMt7m8EUF2d4OY"

  /** Read-only configuration channel; the server pins the member role to `observer`. */
  val channelUri: String by lazy { load(KIND_CHANNEL, PopopxOfficialConfigLinks.DEFAULT_CHANNEL_URI) }

  /** One-to-one service account: silent delivery, and where a receipt for an applied generation goes. */
  val botUri: String by lazy { load(KIND_BOT, PopopxOfficialConfigLinks.DEFAULT_BOT_URI) }

  /** The POPOPX support contact, the same address iOS carries as `popopxTeamURL`. */
  val teamUri: String by lazy { load(KIND_TEAM, TEAM_PLACEHOLDER) }

  /** Offline bootstrap roster (`NODE_SMP_SERVERS` in the private preset-nodes env). Empty when absent. */
  val smpServers: List<String> by lazy { split(load(KIND_SMP, "")) }

  /** Offline bootstrap transfer servers (`NODE_XFTP_SERVERS`). Empty when absent. */
  val xftpServers: List<String> by lazy { split(load(KIND_XFTP, "")) }

  private fun load(kind: Int, fallback: String): String =
    try {
      popopxGluePresetUri(kind)?.takeIf { it.isNotEmpty() } ?: fallback
    } catch (t: Throwable) {
      // No native library (desktop JVM tests) or no JNI binding: the tracked placeholder is the answer.
      fallback
    }

  private fun split(raw: String): List<String> =
    raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }
}
