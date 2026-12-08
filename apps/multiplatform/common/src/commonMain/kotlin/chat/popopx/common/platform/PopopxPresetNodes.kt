package chat.popopx.common.platform

/**
 * The SMP / XFTP bootstrap nodes compiled into the platform native library (`app-lib`), decoded on
 * demand from the obfuscated per-build blob by `cpp/popopx_presets.c`. This is the Phase 1 seam:
 * the lists are exposed and tested, but nothing injects them into the core yet — the Haskell
 * startup still reads `Presets.hs`, and wiring these into it is the Phase 2 FFI change.
 *
 * Both lists are empty when the native library is unavailable or the blob fails its shape checks;
 * callers must treat an empty list as "no compiled presets", never as an error to retry.
 */
expect object PopopxPresetNodes {
  /** Bootstrap SMP relays as `smp://…` URIs, in compiled order. */
  fun smp(): List<String>

  /** Bootstrap XFTP relays as `xftp://…` URIs, in compiled order. */
  fun xftp(): List<String>
}

/**
 * Splits the decoded newline-separated payload; blank lines and stray `\r` never become nodes.
 * The JNI byte array is the native copy of the plaintext, so it is zeroed as soon as the string
 * has been built.
 */
internal fun popopxPresetNodeLines(bytes: ByteArray?): List<String> {
  if (bytes == null) return emptyList()
  val text = bytes.decodeToString()
  bytes.fill(0)
  return text.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
}

/**
 * The one place a missing/unloaded native library turns into an empty list instead of a crash:
 * preset nodes are a bootstrap convenience, never something the app cannot start without.
 */
internal fun popopxPresetNodesRead(kind: String, native: () -> ByteArray?): List<String> =
  try {
    popopxPresetNodeLines(native())
  } catch (t: Throwable) {
    Log.w(TAG, "preset nodes ($kind) unavailable: $t")
    emptyList()
  }
