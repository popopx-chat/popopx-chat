package chat.popopx.common.embedded

/**
 * BLE transport diagnostics, one event per observable step of the provisioning lane.
 *
 * Privacy rule: an event never carries credential bytes, CRL payload, keys, session material or
 * token text — [detail] is a fixed shape (UUID, size, stack status, generation) chosen at the emit
 * site. Authorization success is decided by the device's own status header, never by these events.
 */
enum class PopopxPecsBleEventKind {
  TX_QUEUED,
  TX_COMPLETED,
  TX_QUEUE_FULL,
  TX_SUBMIT_FAILED,
  TX_TIMEOUT,
  READ_TIMEOUT,
  RX_FRAGMENT_RECEIVED,
  RX_REASSEMBLY_COMPLETED,
  RX_REASSEMBLY_FAILED,
  RECONNECT_STARTED,
  RECONNECT_COMPLETED,
  STALE_CALLBACK_IGNORED,
  AUTH_POLL_TIMEOUT,
}

/**
 * One diagnostic event: [kind], the connection [generation] it belongs to (monotonic per client, so
 * a late callback from an older link is visibly older), and a short non-secret [detail].
 */
class PopopxPecsBleEvent(
  val kind: PopopxPecsBleEventKind,
  val generation: Int,
  val detail: String = "",
) {
  override fun toString(): String = buildString {
    append("ble#").append(generation).append(' ').append(kind)
    if (detail.isNotEmpty()) append(' ').append(detail)
  }
}

fun interface PopopxPecsBleEventSink {
  fun onEvent(event: PopopxPecsBleEvent)
}
