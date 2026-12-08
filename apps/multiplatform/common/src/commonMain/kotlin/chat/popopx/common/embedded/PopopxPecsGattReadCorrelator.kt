package chat.popopx.common.embedded

/**
 * Correlates GATT read callbacks with the one outstanding read request. The Android stack
 * delivers `onCharacteristicRead` for whatever read it completes — a late reply from a retired
 * operation, a duplicated callback, or the sibling characteristic's reply can all arrive while an
 * offer read is waiting. Only the callback for the characteristic UUID this gate is currently
 * waiting on may be consumed; everything else is classified and discarded, never treated as data.
 *
 * One instance guards one link: [begin] refuses a second request until [finish], which is how "no
 * concurrent GATT reads" is enforced even if two coroutines race. Two links own two instances, so
 * a callback can never cross from one link's read into another's.
 */
class PopopxPecsGattReadCorrelator {
  enum class Verdict {
    /** The awaited reply for the outstanding request; the gate marks it delivered. */
    ACCEPT,

    /** A second callback for the outstanding characteristic: the platform owed exactly one. */
    DUPLICATE,

    /** A reply for a different characteristic while another read is outstanding. */
    FOREIGN,

    /** A callback with no outstanding request at all (pre-issue or post-completion). */
    IDLE,
  }

  private var pendingUuid: String? = null
  private var delivered = false

  /** Open the gate for [uuid]; false when a read is already outstanding. */
  @Synchronized
  fun begin(uuid: String): Boolean {
    if (pendingUuid != null) return false
    pendingUuid = uuid
    delivered = false
    return true
  }

  /** Classify one arriving callback; [Verdict.ACCEPT] is handed out exactly once per [begin]. */
  @Synchronized
  fun classify(uuid: String): Verdict {
    val pending = pendingUuid ?: return Verdict.IDLE
    if (uuid != pending) return Verdict.FOREIGN
    if (delivered) return Verdict.DUPLICATE
    delivered = true
    return Verdict.ACCEPT
  }

  /** Close the gate; safe when nothing is outstanding. */
  @Synchronized
  fun finish() {
    pendingUuid = null
    delivered = false
  }

  @Synchronized
  fun isBusy(): Boolean = pendingUuid != null
}
