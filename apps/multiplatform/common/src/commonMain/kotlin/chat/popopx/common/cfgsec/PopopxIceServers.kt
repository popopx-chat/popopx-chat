package chat.popopx.common.cfgsec

/**
 * ICE (STUN/TURN) server records from the isomorphic build-time obfuscation contract.
 *
 * `scripts/preset-nodes/generate_ice.py` is the cross-platform contract shared with iOS / macOS: the
 * build generates `PopopxIceServersData.generated.c` from the git-ignored iOS `Local.xcconfig`
 * (POPOPX_STUN_URI / POPOPX_TURN_URI / POPOPX_TURN_USERNAME / POPOPX_TURN_CREDENTIAL) and restores
 * the committed fallback afterwards. The committed fallback decodes to a single `"\n"` - no records,
 * no addresses - so a build without operator configuration has no ICE servers at all instead of a
 * silently substituted placeholder (2026-12-13 cross-end defect D2); call.js refuses to start a call
 * on an empty list.
 *
 * The payload is a `"\n"`-separated record list, one record per line:
 * `<username>\t<credential>\t<url> <url> ...` (STUN records leave the credential fields empty).
 * Any decode failure yields the empty string; the native side wipes its scratch buffers with
 * volatile stores before freeing them.
 */
object PopopxIceServers {
  private const val FIRST_CAPACITY = 4096
  private const val LAST_CAPACITY = 1 shl 18
  private const val GROWTH = 8

  fun payload(): String = payload { capacity -> popopxGlueIceServers(capacity) }

  /**
   * The grow-on-probe loop, mirroring [PopopxPresetNodes] and the iOS Swift accessor: the JNI bridge
   * answers `null` for the decoder's -2 "buffer too small" result, `""` for any decode failure, and
   * the `"\n"`-joined payload on success.
   */
  internal fun payload(decode: (capacity: Int) -> String?): String {
    var capacity = FIRST_CAPACITY
    while (capacity <= LAST_CAPACITY) {
      val joined = try {
        decode(capacity)
      } catch (_: Throwable) {
        return ""
      }
      when {
        joined == null -> capacity *= GROWTH
        else -> return joined
      }
    }
    return ""
  }
}

/** JNI bridge (`cpp/presets/popopx_ice_servers_jni.c`): decoded payload, `null` to grow, `""` on failure. */
external fun popopxGlueIceServers(capacity: Int): String?
