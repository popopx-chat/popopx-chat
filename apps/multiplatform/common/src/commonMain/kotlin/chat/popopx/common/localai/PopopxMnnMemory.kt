package chat.popopx.common.localai

/**
 * What the device can carry, read through one seam so the desktop tests can drive the circuit
 * breaker with synthetic hardware (the real Android actual goes through ActivityManager).
 *
 * `totalRamBytes == 0` means "this host cannot tell" — every gate below then answers "yes",
 * because refusing to load on an unmeasurable host would disable the engine on every emulator
 * rather than protect the phones the gate exists for.
 */
data class PopopxMemorySnapshot(
  val totalRamBytes: Long,
  val availableRamBytes: Long,
  val isLowRamDevice: Boolean,
) {
  val known: Boolean get() = totalRamBytes > 0
  val totalRamGigabytes: Double get() = totalRamBytes.toDouble() / GIB.toDouble()

  companion object {
    const val GIB = 1024L * 1024 * 1024
    val unknown = PopopxMemorySnapshot(0, 0, false)
  }
}

expect fun popopxMemorySnapshot(): PopopxMemorySnapshot

/**
 * The OOM circuit breaker the brief asks for, in two separate answers because they answer two
 * different questions:
 *
 *  - [isRecommended] is ADVICE for the download page: on a phone whose total RAM is below 4 GiB
 *    (or that the OS itself calls low-RAM) the 4B-class weights are called out as not
 *    recommended; the user may still install them.
 *  - [allowsLoad] is the ENFORCED gate at load time: the model comes into memory only when the
 *    currently available RAM covers the weights plus [LOAD_HEADROOM_BYTES] of runtime overhead.
 *    This is what turns "the process died with OOM" into "the engine reported LOW_MEMORY and the
 *    rules tier answered" — a refusal is recoverable, an OOM kill is not.
 */
object PopopxMnnMemory {
  const val LOW_RAM_THRESHOLD_BYTES = 4L * PopopxMemorySnapshot.GIB
  const val LARGE_MODEL_THRESHOLD_BYTES = 2L * PopopxMemorySnapshot.GIB

  /** KV cache, activations and the tokenizer's working set, on top of the mapped weights. */
  const val LOAD_HEADROOM_BYTES = 768L * 1024 * 1024

  fun isRecommended(modelBytes: Long, snapshot: PopopxMemorySnapshot = popopxMemorySnapshot()): Boolean {
    if (snapshot.isLowRamDevice) return modelBytes <= LARGE_MODEL_THRESHOLD_BYTES
    if (!snapshot.known) return true
    return snapshot.totalRamBytes >= LOW_RAM_THRESHOLD_BYTES || modelBytes <= LARGE_MODEL_THRESHOLD_BYTES
  }

  fun allowsLoad(modelBytes: Long, snapshot: PopopxMemorySnapshot = popopxMemorySnapshot()): Boolean {
    if (!snapshot.known || snapshot.availableRamBytes <= 0) return true
    return snapshot.availableRamBytes >= modelBytes + LOAD_HEADROOM_BYTES
  }

  /**
   * True when the engine page should point at the light tier first: the OS calls the device
   * low-RAM, or the measured total sits below [LOW_RAM_THRESHOLD_BYTES]. An unmeasurable host
   * answers false — the hint is advice, and an emulator has no reason to pin the 0.3B model.
   */
  fun prefersLightModel(snapshot: PopopxMemorySnapshot = popopxMemorySnapshot()): Boolean =
    snapshot.isLowRamDevice || (snapshot.known && snapshot.totalRamBytes < LOW_RAM_THRESHOLD_BYTES)
}
