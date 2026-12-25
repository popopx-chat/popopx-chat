package chat.popopx.common.embedded

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.content.Context
import android.os.Build
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Native BLE GATT client for PECS devices, implementing the Mobile Profile v0.3 attribute layout:
 *
 * ```
 * Service 5ec50001-706f-4f70-8a2b-706f706f7821
 *   RX    5ec50002…  Write      phone -> device units (u16 LE length | D2D frame)
 *   TX    5ec50003…  Notify     device -> phone units
 *   Offer 5ec50004…  Read       the canonical `popopx://pair?v=1&d=…` URI bytes (182 B, no NUL)
 *   Auth  5ec50005…  Read+Write the binary PC credential; reads state | reason | text
 *   CRL   5ec50006…  Write      the binary PR revocation list ('P' whole, or 'B'/'K'/'E' fragments)
 * ```
 *
 * Permission gate: every call runs behind `PopopxMeshRadioGate.ensureReady()` at the UI layer —
 * `BLUETOOTH_SCAN` + `BLUETOOTH_CONNECT` + `ACCESS_FINE_LOCATION` from API 31 (the manifest does not
 * claim `neverForLocation`), `ACCESS_FINE_LOCATION` alone at or below 30 — and every stack call the
 * platform gates with a permission is wrapped so a stale grant surfaces as a [PopopxPecsBleException],
 * never a crash.
 */
class PopopxPecsBleException(message: String) : Exception(message)

@SuppressLint("MissingPermission")
class PopopxPecsBleClient(
  private val context: Context,
  private val events: PopopxPecsBleEventSink? = null,
) {
  companion object {
    val SERVICE_UUID: UUID = UUID.fromString("5ec50001-706f-4f70-8a2b-706f706f7821")
    val RX_UUID: UUID = UUID.fromString("5ec50002-706f-4f70-8a2b-706f706f7821")
    val TX_UUID: UUID = UUID.fromString("5ec50003-706f-4f70-8a2b-706f706f7821")
    val OFFER_UUID: UUID = UUID.fromString("5ec50004-706f-4f70-8a2b-706f706f7821")
    val AUTHORIZATION_UUID: UUID = UUID.fromString("5ec50005-706f-4f70-8a2b-706f706f7821")
    val CRL_UUID: UUID = UUID.fromString("5ec50006-706f-4f70-8a2b-706f706f7821")
    val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    /** Requested ATT MTU: the profile asks for at least 247; 517 is the platform maximum. */
    const val REQUESTED_MTU = 517

    val SESSION_TIMEOUT_MS = POPOPX_PECS_BLE_SESSION_TIMEOUT_MS

    /**
     * Monotonic connection generation. Every connect gets the next number and every bridge tags its
     * events with it, so a callback that outlives its link is visibly older than the live one; the
     * old bridge object itself is dropped, so a stale callback can never complete a new link's
     * operation.
     */
    private val connectionGeneration = AtomicInteger(0)
  }

  /** The address of the last successful connection, to mark a reconnect in the event stream. */
  private var lastConnectedAddress: String? = null

  private fun adapter() =
    (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

  /**
   * One bounded scan filtered on the profile service UUID. Results are deduplicated by address and
   * ranked by the freshest RSSI; the radar list is whatever the device advertises, while the full
   * identity (chip, device id) only becomes known after reading the Offer characteristic.
   */
  suspend fun scan(timeoutMs: Long = 8_000): List<PopopxPecsNearbyPeripheral> = withContext(Dispatchers.IO) {
    val adapter = adapter() ?: throw PopopxPecsBleException("bluetooth unavailable")
    if (!adapter.isEnabled) throw PopopxPecsBleException("bluetooth off")
    val scanner = adapter.bluetoothLeScanner ?: throw PopopxPecsBleException("scanner unavailable")
    val found = LinkedHashMap<String, PopopxPecsNearbyPeripheral>()
    val lock = Any()
    val failure = CompletableDeferred<Int>()
    val callback = object : android.bluetooth.le.ScanCallback() {
      override fun onScanResult(callbackType: Int, result: android.bluetooth.le.ScanResult) {
        accept(result)
      }

      override fun onBatchScanResults(results: MutableList<android.bluetooth.le.ScanResult>) {
        results.forEach(::accept)
      }

      override fun onScanFailed(errorCode: Int) {
        failure.complete(errorCode)
      }

      private fun accept(result: android.bluetooth.le.ScanResult) {
        val device = result.device ?: return
        val name = try {
          result.scanRecord?.deviceName ?: device.name
        } catch (e: SecurityException) {
          null
        }
        synchronized(lock) {
          found[device.address] = PopopxPecsNearbyPeripheral(device.address, name, result.rssi)
        }
      }
    }
    val settings = android.bluetooth.le.ScanSettings.Builder()
      .setScanMode(android.bluetooth.le.ScanSettings.SCAN_MODE_LOW_LATENCY)
      .build()
    val filters = listOf(
      android.bluetooth.le.ScanFilter.Builder()
        .setServiceUuid(android.os.ParcelUuid(SERVICE_UUID))
        .build(),
    )
    try {
      scanner.startScan(filters, settings, callback)
    } catch (e: SecurityException) {
      throw PopopxPecsBleException("scan permission denied")
    }
    try {
      withTimeoutOrNull(timeoutMs) { failure.await() }?.let { code ->
        throw PopopxPecsBleException("scan failed ($code)")
      }
    } finally {
      try {
        scanner.stopScan(callback)
      } catch (e: SecurityException) {
        // A revoked grant also revokes the stop; the scan dies with the process at worst.
      }
    }
    synchronized(lock) { found.values.sortedByDescending { it.rssi } }
  }

  /**
   * Connect, discover, raise the MTU to [REQUESTED_MTU] and switch on TX notifications. The offer
   * is read separately with [PopopxPecsBleConnection.readOfferValue] and verified by
   * `popopxPecsOfferValidate` so the pairing sheet only appears once a verified offer exists.
   */
  suspend fun connect(address: String): PopopxPecsBleConnection = withContext(Dispatchers.IO) {
    val adapter = adapter() ?: throw PopopxPecsBleException("bluetooth unavailable")
    if (!adapter.isEnabled) throw PopopxPecsBleException("bluetooth off")
    val device = try {
      adapter.getRemoteDevice(address)
    } catch (e: IllegalArgumentException) {
      throw PopopxPecsBleException("invalid address")
    }
    val generation = connectionGeneration.incrementAndGet()
    val reconnect = address == lastConnectedAddress
    if (reconnect) events?.onEvent(PopopxPecsBleEvent(PopopxPecsBleEventKind.RECONNECT_STARTED, generation))
    val bridge = PopopxPecsGattBridge(generation, events)
    val gatt = try {
      device.connectGatt(context, false, bridge, BluetoothDevice.TRANSPORT_LE)
    } catch (e: SecurityException) {
      throw PopopxPecsBleException("connect permission denied")
    } ?: throw PopopxPecsBleException("connect failed")
    try {
      val status = withTimeoutOrNull(12_000) { bridge.connected.await() }
        ?: throw PopopxPecsBleException("connect timed out")
      if (status != BluetoothGatt.GATT_SUCCESS) throw PopopxPecsBleException("connect refused ($status)")
      val discovered = gatt.discoverServices()
      if (!discovered) throw PopopxPecsBleException("service discovery refused")
      val servicesOk = withTimeoutOrNull(12_000) { bridge.servicesDiscovered.await() }
        ?: throw PopopxPecsBleException("service discovery timed out")
      if (!servicesOk) throw PopopxPecsBleException("service discovery failed")
      if (gatt.requestMtu(REQUESTED_MTU)) {
        // Bounded wait for the negotiation result; the write capacity is derived from the bridge's
        // latest reported MTU at every operation, so a later renegotiation never leaves a stale one.
        withTimeoutOrNull(3_000) { bridge.mtuChanged.await() }
      }
      val service = gatt.getService(SERVICE_UUID)
        ?: throw PopopxPecsBleException("profile service missing")
      fun requireCharacteristic(uuid: UUID, label: String): BluetoothGattCharacteristic =
        service.getCharacteristic(uuid) ?: throw PopopxPecsBleException("$label characteristic missing")
      val rx = requireCharacteristic(RX_UUID, "RX")
      val tx = requireCharacteristic(TX_UUID, "TX")
      val offer = requireCharacteristic(OFFER_UUID, "Offer")
      val authorization = requireCharacteristic(AUTHORIZATION_UUID, "Authorization")
      val crl = requireCharacteristic(CRL_UUID, "CRL")
      if (!gatt.setCharacteristicNotification(tx, true)) {
        throw PopopxPecsBleException("notification subscription refused")
      }
      val cccd = tx.getDescriptor(CCCD_UUID)
        ?: throw PopopxPecsBleException("TX CCCD missing")
      val armed = PopopxPecsBle.writeDescriptorValue(gatt, cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
      if (!armed) throw PopopxPecsBleException("notification subscription refused")
      val cccdStatus = withTimeoutOrNull(5_000) { bridge.cccdWritten.await() }
        ?: throw PopopxPecsBleException("notification subscription timed out")
      if (cccdStatus != BluetoothGatt.GATT_SUCCESS) {
        throw PopopxPecsBleException("notification subscription failed ($cccdStatus)")
      }
      lastConnectedAddress = address
      if (reconnect) events?.onEvent(PopopxPecsBleEvent(PopopxPecsBleEventKind.RECONNECT_COMPLETED, generation))
      PopopxPecsBleConnection(gatt, bridge, rx, offer, authorization, crl)
    } catch (t: Throwable) {
      bridge.retire()
      try {
        gatt.disconnect()
      } catch (_: SecurityException) {
      }
      gatt.close()
      throw t
    }
  }
}

/** Small shims around the deprecated per-SDK descriptor write shapes. */
internal object PopopxPecsBle {
  fun writeDescriptorValue(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, value: ByteArray): Boolean {
    return if (Build.VERSION.SDK_INT >= 33) {
      gatt.writeDescriptor(descriptor, value) == android.bluetooth.BluetoothStatusCodes.SUCCESS
    } else {
      @Suppress("DEPRECATION")
      descriptor.value = value
      @Suppress("DEPRECATION")
      gatt.writeDescriptor(descriptor)
    }
  }
}

/**
 * The GATT callback surface as channels: one awaitable per operation, a frame channel fed by the
 * profile reassembler, and a single disconnect signal. Operations are serialised by the connection,
 * so one channel per kind is enough. Each bridge belongs to exactly one connection and carries its
 * [generation]; once [retire]d, late stack callbacks are counted as stale instead of being allowed
 * to look like live traffic.
 */
/** One `onCharacteristicRead` delivery, tagged with the characteristic it belongs to. */
internal class PopopxPecsGattReply(
  val characteristicUuid: String,
  val status: Int,
  val value: ByteArray,
)

/** What a pending read can observe: a tagged callback or the link dropping under it. */
internal sealed class PopopxPecsReadEvent {
  class Reply(val reply: PopopxPecsGattReply) : PopopxPecsReadEvent()
  object Disconnected : PopopxPecsReadEvent()
}

internal class PopopxPecsGattBridge(
  val generation: Int,
  internal val events: PopopxPecsBleEventSink? = null,
) : BluetoothGattCallback() {
  val connected = CompletableDeferred<Int>()
  val servicesDiscovered = CompletableDeferred<Boolean>()
  val mtuChanged = CompletableDeferred<Int>()
  val cccdWritten = CompletableDeferred<Int>()
  val writes = Channel<Int>(Channel.UNLIMITED)
  val reads = Channel<PopopxPecsGattReply>(Channel.UNLIMITED)
  val disconnects = CompletableDeferred<Int>()
  val disconnected = CompletableDeferred<Int>()
  val frames = Channel<ByteArray>(Channel.UNLIMITED)
  private val reassembler = PopopxPecsBleFraming.Reassembler()

  @Volatile
  private var retired = false

  /**
   * Drop a partial TX unit and mark the link retired. The Auth status survives on the device, but a
   * half-received notify frame cannot — the spec clears reassembly on every disconnect.
   */
  fun retire() {
    if (retired) return
    retired = true
    if (reassembler.hasPartialUnit()) {
      reassembler.reset()
      events?.onEvent(PopopxPecsBleEvent(PopopxPecsBleEventKind.RX_REASSEMBLY_FAILED, generation, "link retired mid-unit"))
    }
  }

  private fun live(): Boolean {
    if (!retired) return true
    events?.onEvent(PopopxPecsBleEvent(PopopxPecsBleEventKind.STALE_CALLBACK_IGNORED, generation))
    return false
  }

  override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
    if (!live()) return
    if (newState == android.bluetooth.BluetoothProfile.STATE_CONNECTED) {
      connected.complete(status)
    } else {
      retire()
      disconnects.complete(status)
      disconnected.complete(status)
    }
  }

  override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
    if (!live()) return
    servicesDiscovered.complete(status == BluetoothGatt.GATT_SUCCESS)
  }

  /** The latest MTU the stack reported for this link; null until the first negotiation callback. */
  @Volatile
  var latestMtu: Int? = null
    private set

  override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
    if (!live()) return
    latestMtu = mtu
    mtuChanged.complete(mtu)
  }

  override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
    if (!live()) return
    writes.trySend(status)
  }

  override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
    if (!live()) return
    cccdWritten.complete(status)
  }

  override fun onCharacteristicRead(
    gatt: BluetoothGatt,
    characteristic: BluetoothGattCharacteristic,
    status: Int,
  ) {
    if (!live()) return
    @Suppress("DEPRECATION")
    reads.trySend(PopopxPecsGattReply(characteristic.uuid.toString(), status, characteristic.value?.copyOf() ?: ByteArray(0)))
  }

  override fun onCharacteristicRead(
    gatt: BluetoothGatt,
    characteristic: BluetoothGattCharacteristic,
    value: ByteArray,
    status: Int,
  ) {
    if (!live()) return
    reads.trySend(PopopxPecsGattReply(characteristic.uuid.toString(), status, value.copyOf()))
  }

  override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
    if (!live()) return
    @Suppress("DEPRECATION")
    onNotify(characteristic.value?.copyOf() ?: return)
  }

  override fun onCharacteristicChanged(
    gatt: BluetoothGatt,
    characteristic: BluetoothGattCharacteristic,
    value: ByteArray,
  ) {
    if (!live()) return
    onNotify(value.copyOf())
  }

  private fun onNotify(chunk: ByteArray) {
    events?.onEvent(PopopxPecsBleEvent(PopopxPecsBleEventKind.RX_FRAGMENT_RECEIVED, generation, "${chunk.size}B"))
    val resets = reassembler.invalidPrefixResets
    val completed = reassembler.offer(chunk)
    if (reassembler.invalidPrefixResets != resets) {
      events?.onEvent(PopopxPecsBleEvent(PopopxPecsBleEventKind.RX_REASSEMBLY_FAILED, generation, "bad length prefix"))
    }
    for (frame in completed) {
      events?.onEvent(PopopxPecsBleEvent(PopopxPecsBleEventKind.RX_REASSEMBLY_COMPLETED, generation, "${frame.size}B"))
      frames.trySend(frame)
    }
  }
}

/**
 * One open GATT link. Writes are serialised by an internal channel: [PopopxPecsGattBridge] delivers
 * one write completion per request, so no request may overtake another.
 */
@SuppressLint("MissingPermission")
class PopopxPecsBleConnection internal constructor(
  private val gatt: BluetoothGatt,
  internal val bridge: PopopxPecsGattBridge,
  private val rxCharacteristic: BluetoothGattCharacteristic,
  private val offerCharacteristic: BluetoothGattCharacteristic,
  private val authorizationCharacteristic: BluetoothGattCharacteristic,
  private val crlCharacteristic: BluetoothGattCharacteristic,
) : PopopxPecsBleLink {
  override val address: String get() = gatt.device.address

  /**
   * The most one plain write may carry right now: `min(ATT MTU − 3, 512)` over the latest MTU the
   * stack reported. Reading it per operation (rather than latching it at connect) means a link
   * whose MTU is renegotiated never keeps a stale capacity.
   */
  private val writeCapacity: Int
    get() = popopxPecsBleWriteCapacity(bridge.latestMtu)

  private var closed = false
  private val writeQueue = Mutex()

  /** One GATT read at a time; the profile's callbacks are correlated by characteristic UUID. */
  private val readQueue = Mutex()
  private val readCorrelator = PopopxPecsGattReadCorrelator()

  /**
   * Set once a write or read times out. A timed-out GATT operation can still complete later, and the
   * late completion would be consumed by the NEXT operation on this link; the honest state of such
   * a link is "unusable until reconnect", so every later call fails fast instead of reading a stale
   * reply.
   */
  private var unusable: String? = null

  private fun emit(kind: PopopxPecsBleEventKind, detail: String = "") {
    bridge.events?.onEvent(PopopxPecsBleEvent(kind, bridge.generation, detail))
  }

  /**
   * One read of a characteristic value, with the shared refusal/timeout/poison handling. Reads are
   * serialised per link, callbacks are correlated by characteristic UUID (a sibling's reply or a
   * duplicated delivery is discarded, never consumed as this read's data), and a disconnect ends
   * the wait immediately instead of surfacing as a timeout. A timed-out read still poisons the
   * link: the late completion would otherwise be consumed by the next operation on it.
   */
  private suspend fun readValue(characteristic: BluetoothGattCharacteristic, label: String): ByteArray =
    withContext(Dispatchers.IO) {
      readQueue.withLock {
        unusable?.let { throw PopopxPecsBleException("link unusable: $it") }
        val uuid = characteristic.uuid.toString()
        // Anything already queued predates this request and cannot be its reply.
        while (true) {
          val stale = bridge.reads.tryReceive().getOrNull() ?: break
          emit(PopopxPecsBleEventKind.STALE_CALLBACK_IGNORED, "$label pre-queued ${stale.characteristicUuid.take(8)}")
        }
        if (!readCorrelator.begin(uuid)) throw PopopxPecsBleException("$label read already in flight")
        val value = try {
          if (!gatt.readCharacteristic(characteristic)) {
            throw PopopxPecsBleException("$label read refused")
          }
          withTimeoutOrNull(5_000) {
            while (true) {
              val event = select<PopopxPecsReadEvent> {
                bridge.reads.onReceive { PopopxPecsReadEvent.Reply(it) }
                bridge.disconnected.onAwait { PopopxPecsReadEvent.Disconnected }
              }
              when (event) {
                is PopopxPecsReadEvent.Disconnected -> {
                  unusable = "link disconnected"
                  throw PopopxPecsBleException("$label read interrupted by disconnect")
                }

                is PopopxPecsReadEvent.Reply -> when (readCorrelator.classify(event.reply.characteristicUuid)) {
                  PopopxPecsGattReadCorrelator.Verdict.ACCEPT -> {
                    if (event.reply.status != BluetoothGatt.GATT_SUCCESS) {
                      throw PopopxPecsBleException("$label read failed (${event.reply.status})")
                    }
                    return@withTimeoutOrNull event.reply.value
                  }

                  PopopxPecsGattReadCorrelator.Verdict.DUPLICATE,
                  PopopxPecsGattReadCorrelator.Verdict.FOREIGN,
                  PopopxPecsGattReadCorrelator.Verdict.IDLE,
                  -> emit(PopopxPecsBleEventKind.STALE_CALLBACK_IGNORED, "$label ${event.reply.characteristicUuid.take(8)}")
                }
              }
            }
            @Suppress("UNREACHABLE_CODE")
            ByteArray(0)
          }
        } finally {
          readCorrelator.finish()
        }
        if (value == null) {
          unusable = "$label read timed out"
          emit(PopopxPecsBleEventKind.READ_TIMEOUT, label)
          throw PopopxPecsBleException("$label read timed out")
        }
        value
      }
    }

  /**
   * Reads characteristic 5ec50004 once and returns the value exactly as the stack delivered it:
   * the canonical `popopx://pair?v=1&d=…` URI bytes, no terminator, never trimmed. An empty value
   * means the device bridge has not published an offer yet ("not ready"). Parsing, decoding and
   * signature verification belong to `popopxPecsOfferValidate`, never to this transport call.
   */
  override suspend fun readOfferValue(): ByteArray = readValue(offerCharacteristic, "offer")

  /**
   * Writes the binary PC credential to characteristic 5ec50005. The profile defines one complete
   * attribute write (no length prefix, so no split exists); at a write capacity below the credential
   * that is undeliverable, and the platform's Prepare/Execute fallback is something the profile
   * tells phones not to depend on — so this refuses with the reason instead.
   */
  override suspend fun writeAuthorization(credential: PopopxPecsCredential) {
    val encoded = credential.encoded
    popopxPecsCredentialWriteError(encoded.size, writeCapacity)?.let { throw PopopxPecsBleException(it) }
    writeValue(authorizationCharacteristic, encoded)
  }

  /** Reads the v0.3 status header from 5ec50005: `state | reason | UTF-8 text`, no terminator. */
  override suspend fun readAuthorizationStatus(): PopopxPecsAuthStatus {
    val value = readValue(authorizationCharacteristic, "authorization status")
    return PopopxPecsAuthStatus.decode(value)
      ?: throw PopopxPecsBleException("authorization status has ${value.size} bytes")
  }

  /**
   * Writes the binary PR revocation list to characteristic 5ec50006. A list that fits one write goes
   * out as the legacy `'P'`-leading whole-CRL form; a longer one is fragmented per Mobile Profile
   * v0.3 (BEGIN/CHUNK/COMPLETE under one random tx_id), each frame sized to the negotiated write
   * capacity so the adapter never sees the non-zero offsets of a GATT long write.
   */
  override suspend fun writeRevocationList(list: PopopxPecsRevocationList) {
    val encoded = list.encoded
    val frames = PopopxPecsCrlFragmenter.frames(encoded, list.epoch, Random.nextInt(256).toByte(), writeCapacity)
      ?: throw PopopxPecsBleException(
        "CRL of ${encoded.size} bytes cannot be framed into $writeCapacity-byte writes",
      )
    for (frame in frames) writeValue(crlCharacteristic, frame)
  }

  /** Writes one D2D frame to RX as one profile unit, split to the negotiated write capacity. */
  internal suspend fun writeFrame(frame: ByteArray) {
    val unit = PopopxPecsBleFraming.encode(frame) ?: throw PopopxPecsBleException("frame out of profile bounds")
    // The profile rules out GATT long writes on the RX characteristic: a unit that exceeds
    // ATT MTU - 3 goes out as several consecutive writes and the adapter concatenates the stream.
    val chunks = PopopxPecsBleFraming.split(unit, writeCapacity)
      ?: throw PopopxPecsBleException("unit of ${unit.size} bytes cannot be split")
    for (chunk in chunks) writeValue(rxCharacteristic, chunk)
  }

  private suspend fun writeValue(characteristic: BluetoothGattCharacteristic, value: ByteArray) {
    writeQueue.withLock {
      unusable?.let { throw PopopxPecsBleException("link unusable: $it") }
      val label = characteristic.uuid.toString().take(8) + " ${value.size}B"
      emit(PopopxPecsBleEventKind.TX_QUEUED, label)
      val immediate = if (Build.VERSION.SDK_INT >= 33) {
        gatt.writeCharacteristic(characteristic, value, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
      } else {
        @Suppress("DEPRECATION")
        characteristic.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        @Suppress("DEPRECATION")
        characteristic.value = value
        @Suppress("DEPRECATION")
        if (gatt.writeCharacteristic(characteristic)) 0 else -1
      }
      if (immediate != 0) {
        // The stack never took the value (Android: no buffer / controller busy, or the new
        // BluetoothStatusCodes that are not GATT_SUCCESS). Distinct from TX_SUBMIT_FAILED,
        // which is the asynchronous verdict of a submit the stack did accept.
        emit(PopopxPecsBleEventKind.TX_QUEUE_FULL, "$label refused code=$immediate")
        throw PopopxPecsBleException("write refused ($immediate)")
      }
      val status = withTimeoutOrNull(5_000) { bridge.writes.receive() }
      if (status == null) {
        unusable = "write timed out"
        emit(PopopxPecsBleEventKind.TX_TIMEOUT, label)
        throw PopopxPecsBleException("write timed out")
      }
      if (status != BluetoothGatt.GATT_SUCCESS) {
        emit(PopopxPecsBleEventKind.TX_SUBMIT_FAILED, "$label status=$status")
        throw PopopxPecsBleException("write failed ($status)")
      }
      emit(PopopxPecsBleEventKind.TX_COMPLETED, label)
    }
  }

  /** Release the link; safe to call twice and from a UI `DisposableEffect`. */
  override fun close() {
    if (closed) return
    closed = true
    try {
      gatt.disconnect()
    } catch (e: SecurityException) {
    }
    gatt.close()
    bridge.retire()
    bridge.disconnects.complete(-1)
    bridge.disconnected.complete(-1)
  }

  override fun openSession(
    scope: CoroutineScope,
    session: PopopxPecsBleSession,
    timeoutMs: Long,
    onActive: () -> Unit,
    onMessage: (PopopxPecsMessage) -> Unit,
    onEnded: (Throwable?) -> Unit,
  ): PopopxPecsSessionHandle = openBleSession(scope, session, timeoutMs, onActive, onMessage, onEnded)
}

/**
 * Drive a session to ACTIVE and keep it alive: every incoming frame runs through
 * [PopopxPecsBleSession.receive], the replies are written back, and decrypted DATA frames are
 * handed to [onMessage]. The handshake has [timeoutMs] in total; after activation the pump runs
 * until the link drops, the job is cancelled, or [PopopxPecsSessionHandle.close] is called.
 *
 * Session state is touched only inside this coroutine — user sends are queued through the handle's
 * channel — so the tx sequence and replay window need no lock.
 */
internal fun PopopxPecsBleConnection.openBleSession(
  scope: CoroutineScope,
  session: PopopxPecsBleSession,
  timeoutMs: Long = PopopxPecsBleClient.SESSION_TIMEOUT_MS,
  onActive: () -> Unit = {},
  onMessage: (PopopxPecsMessage) -> Unit = {},
  onEnded: (Throwable?) -> Unit = {},
): PopopxPecsSessionHandle {
  // The session never arms at the BLE floor: the opening handshake unit needs a negotiated ATT
  // window, and the refusal happens before any frame reaches the link.
  popopxPecsBleSessionMtuError(bridge.latestMtu)?.let { throw PopopxPecsBleException(it) }
  val requests = Channel<OutboundRequest>(Channel.UNLIMITED)
  val job = scope.launch(Dispatchers.IO) {
    var ended: Throwable? = null
    try {
      writeFrame(session.start())
      var deadline = System.nanoTime() + timeoutMs * 1_000_000L
      var activeAnnounced = false
      while (true) {
        val input = if (!session.isActive) {
          val remainingMs = (deadline - System.nanoTime()) / 1_000_000L
          if (remainingMs <= 0) throw PopopxPecsBleException("session timed out")
          withTimeoutOrNull(remainingMs) { awaitInput(bridge, requests) }
            ?: throw PopopxPecsBleException("session timed out")
        } else {
          awaitInput(bridge, requests)
        }
        when (input) {
          is SessionInput.Incoming -> {
            val outbound = try {
              session.receive(input.frame)
            } catch (e: PopopxPecsSessionError) {
              throw PopopxPecsBleException("session refused: ${e.message}")
            }
            for (frame in outbound) writeFrame(frame)
            while (true) {
              val message = session.pollMessage() ?: break
              onMessage(message)
            }
            if (session.isActive && !activeAnnounced) {
              activeAnnounced = true
              onActive()
            }
          }

          is SessionInput.Send -> {
            if (!session.isActive) {
              input.request.ack.completeExceptionally(PopopxPecsBleException("session not active"))
            } else {
              try {
                writeFrame(session.sealMessage(input.request.topic, input.request.payload))
                input.request.ack.complete(Unit)
              } catch (t: Throwable) {
                input.request.ack.completeExceptionally(t)
              }
            }
          }

          SessionInput.Disconnected -> throw PopopxPecsBleException("device disconnected")
        }
      }
    } catch (c: kotlinx.coroutines.CancellationException) {
      throw c
    } catch (t: Throwable) {
      ended = t
    } finally {
      onEnded(ended)
    }
  }
  return PopopxPecsSessionHandle(requests, job)
}

private sealed class SessionInput {
  class Incoming(val frame: ByteArray) : SessionInput()
  class Send(val request: OutboundRequest.Send) : SessionInput()
  object Disconnected : SessionInput()
}

private suspend fun awaitInput(
  bridge: PopopxPecsGattBridge,
  requests: Channel<OutboundRequest>,
): SessionInput = select {
  bridge.frames.onReceive { SessionInput.Incoming(it) }
  requests.onReceive { SessionInput.Send(it as OutboundRequest.Send) }
  bridge.disconnected.onAwait { SessionInput.Disconnected }
}
