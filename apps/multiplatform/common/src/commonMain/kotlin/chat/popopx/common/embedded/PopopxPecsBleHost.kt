package chat.popopx.common.embedded

import androidx.compose.runtime.Composable
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel

/**
 * The common half of the native BLE GATT lane. Android implements [PopopxPecsBle] with
 * `PopopxPecsBleClient` (androidMain); the desktop build has no radio and the remembered host is
 * null, so every nearby entry simply stays hidden there.
 */

/** One advertisement as the scan surfaced it; chip and device id arrive with the Offer read. */
class PopopxPecsNearbyPeripheral(
  val address: String,
  val name: String?,
  val rssi: Int,
)

/** The largest value one GATT attribute write can carry. */
const val POPOPX_PECS_BLE_MAX_CHARACTERISTIC_VALUE = 512

/**
 * The most one plain GATT write may carry at [negotiatedMtu]: `min(ATT MTU − 3, 512)`, with the
 * BLE floor of 23 when the platform never reported a negotiation result. The requested MTU is
 * never used as a stand-in — a 517-byte request that negotiated 247 yields 244, and even a
 * negotiated 517 yields **512**, because one attribute value cannot exceed 512 bytes. A capacity of
 * 514 (`517 − 3`) is decoder-only arithmetic; no phone link can produce it.
 */
fun popopxPecsBleWriteCapacity(negotiatedMtu: Int?): Int =
  ((negotiatedMtu ?: 23) - 3).coerceIn(20, POPOPX_PECS_BLE_MAX_CHARACTERISTIC_VALUE)

/**
 * The refusal message when a credential does not fit one complete `5ec50005` write, or null when
 * it does. The profile defines no split for the credential: callers must refuse with both sizes
 * instead of borrowing the CRL fragmenter.
 */
fun popopxPecsCredentialWriteError(encodedSize: Int, writeCapacity: Int): String? =
  if (encodedSize > writeCapacity) {
    "credential of $encodedSize bytes exceeds the $writeCapacity-byte write capacity; " +
      "the profile defines no split for 5ec50005"
  } else {
    null
  }

/**
 * The session-arming MTU rule: null when the link negotiated a real ATT window, or the refusal
 * message when it sits at the BLE floor (`MTU 23`, or never reported). The packet-time session's
 * opening unit is 69 bytes (2-byte framing prefix + 34-byte header + kind byte + 32-byte
 * ephemeral key), so a 20-byte floor window cannot carry it; the profile expects a negotiated
 * window for the handshake, and this lane refuses to arm the session rather than start it in
 * floor-sized pieces. The credential and CRL characteristics are unaffected — the profile's CRL
 * slicing explicitly works at the 20-byte floor.
 */
fun popopxPecsBleSessionMtuError(negotiatedMtu: Int?): String? =
  if (popopxPecsBleWriteCapacity(negotiatedMtu) > 20) {
    null
  } else {
    "PECS session not armed at MTU 23 (or an unnegotiated MTU): the 20-byte floor write " +
      "cannot carry the 69-byte first handshake unit; negotiate a larger ATT MTU first"
  }

/** The Mobile Profile's `session_timeout` for the phone-initiated handshake, in milliseconds. */
const val POPOPX_PECS_BLE_SESSION_TIMEOUT_MS = 30_000L

/**
 * One open GATT link to a PECS node: the profile's five operations. Every call is behind the
 * radio permission gate at the UI layer; implementations surface a blocked stack call as an
 * exception, never a crash.
 */
interface PopopxPecsBleLink {
  val address: String

  /**
   * Reads the Offer characteristic (5ec50004) once and returns the exact value bytes: the
   * canonical `popopx://pair?v=1&d=…` URI, no terminator, never trimmed or normalized. Empty
   * means the device bridge has not published an offer yet. Verification is the caller's job —
   * `popopxPecsOfferValidate` — and never happens inside the transport call.
   */
  suspend fun readOfferValue(): ByteArray

  /** Writes the binary PC credential behind the Authorization characteristic. */
  suspend fun writeAuthorization(credential: PopopxPecsCredential)

  /** Reads the binary status header behind the Authorization characteristic (profile v0.3). */
  suspend fun readAuthorizationStatus(): PopopxPecsAuthStatus

  /** Writes the binary PR revocation list behind the CRL characteristic, fragmenting past one write. */
  suspend fun writeRevocationList(list: PopopxPecsRevocationList)

  /** Arms the initiator session and pumps it until ACTIVE, a link drop, or [PopopxPecsSessionHandle.close]. */
  fun openSession(
    scope: CoroutineScope,
    session: PopopxPecsBleSession,
    timeoutMs: Long = POPOPX_PECS_BLE_SESSION_TIMEOUT_MS,
    onActive: () -> Unit = {},
    onMessage: (PopopxPecsMessage) -> Unit = {},
    onEnded: (Throwable?) -> Unit = {},
  ): PopopxPecsSessionHandle

  fun close()
}

/** Scan + connect, both suspending; null from [rememberPopopxPecsBle] on builds without GATT. */
interface PopopxPecsBleHost {
  suspend fun scan(timeoutMs: Long = 8_000): List<PopopxPecsNearbyPeripheral>
  suspend fun connect(address: String): PopopxPecsBleLink
}

@Composable
expect fun rememberPopopxPecsBle(): PopopxPecsBleHost?

/** The user-visible half of a running session: [send] queues one encrypted DATA frame. */
class PopopxPecsSessionHandle internal constructor(
  private val requests: Channel<OutboundRequest>,
  val job: Job,
) {
  suspend fun send(topic: String, payload: ByteArray) {
    val ack = CompletableDeferred<Unit>()
    requests.send(OutboundRequest.Send(topic, payload, ack))
    ack.await()
  }

  fun close() {
    requests.close()
    job.cancel()
  }
}

internal sealed class OutboundRequest {
  class Send(val topic: String, val payload: ByteArray, val ack: CompletableDeferred<Unit>) : OutboundRequest()
}
