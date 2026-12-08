package chat.popopx.common.cfgsec

/**
 * Preset node lists (bare hostnames) from the isomorphic build-time obfuscation contract.
 *
 * `scripts/preset-nodes/generate.py` is the cross-platform contract shared with iOS / macOS: the build
 * generates `PopopxPresetNodesData.generated.c` from the git-ignored `preset-nodes.env` and restores the
 * committed fallback afterwards. The committed fallback decodes to exactly the 13 SMP + 5 XFTP
 * `example.invalid` placeholders that mirror `src/Popopx/Chat/Operators/Presets.hs`.
 *
 * These are bare hostnames, not dialable `smp://` URIs (the URI-shaped operator entries live in
 * [PopopxPresetUris]). Any decode failure yields an empty list; the native side wipes its scratch
 * buffers with volatile stores before freeing them.
 */
object PopopxPresetNodes {
  /** Table kinds; must match the decoder's kind argument (0 = SMP, 1 = XFTP). */
  enum class Kind(val raw: Int) {
    SMP(0),
    XFTP(1),
  }

  private const val FIRST_CAPACITY = 8192
  private const val LAST_CAPACITY = 1 shl 20
  private const val GROWTH = 8

  fun hosts(kind: Kind): List<String> =
    hosts(kind.raw) { raw, capacity -> popopxGluePresetNodes(raw, capacity) }

  /**
   * The grow-on-probe loop, mirroring the iOS Swift accessor: the JNI bridge answers `null` for the
   * decoder's -2 "buffer too small" result, `""` for any decode failure, and the `"\n"`-joined payload
   * on success.
   */
  internal fun hosts(raw: Int, decode: (kind: Int, capacity: Int) -> String?): List<String> {
    var capacity = FIRST_CAPACITY
    while (capacity <= LAST_CAPACITY) {
      val joined = try {
        decode(raw, capacity)
      } catch (_: Throwable) {
        return emptyList()
      }
      when {
        joined == null -> capacity *= GROWTH
        joined.isEmpty() -> return emptyList()
        else -> return joined.split('\n').filter { it.isNotEmpty() }
      }
    }
    return emptyList()
  }
}

/** JNI bridge (`cpp/presets/popopx_preset_nodes_jni.c`): decoded payload, `null` to grow, `""` on failure. */
external fun popopxGluePresetNodes(kind: Int, capacity: Int): String?
