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
 *   Offer 5ec50004…  Read       the raw 121-byte binary pairing offer
 *   Auth  5ec50005…  Read+Write the binary PC credential; reads state | reason | text
 *   CRL   5ec50006…  Write      the binary PR revocation list ('P' whole, or 'B'/'K'/'E' fragments)
 * ```
 *
 * Permission gate: every call runs behind `PopopxMeshRadioGate.ensureReady()` at the UI layer —
 * `BLUETOOTH_SCAN` + `BLUETOOTH_CONNECT` from API 31, `ACCESS_FINE_LOCATION` at or below 30 — and
 * every stack call the platform gates with a permission is wrapped so a stale grant surfaces as a
 * [PopopxPecsBleException], never a crash.
 */
class PopopxPecsBleException(message: String) : Exception(message)

@SuppressLint("MissingPermission")
class PopopxPecsBleClient(private val context: Context) {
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

    /**
     * The largest value one characteristic write can carry (Bluetooth attribute value limit).
     * A CRL larger than the negotiated write capacity is fragmented per Mobile Profile v0.3.
     */
    const val MAX_CHARACTERISTIC_VALUE = POPOPX_PECS_BLE_MAX_CHARACTERISTIC_VALUE

    val SESSION_TIMEOUT_MS = POPOPX_PECS_BLE_SESSION_TIMEOUT_MS
  }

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
   * is read separately with [PopopxPecsBleConnection.readOffer] so the pairing sheet only appears
   * once a verified offer exists.
   */
  suspend fun connect(address: String): PopopxPecsBleConnection = withContext(Dispatchers.IO) {
    val adapter = adapter() ?: throw PopopxPecsBleException("bluetooth unavailable")
    if (!adapter.isEnabled) throw PopopxPecsBleException("bluetooth off")
    val device = try {
      adapter.getRemoteDevice(address)
    } catch (e: IllegalArgumentException) {
      throw PopopxPecsBleException("invalid address")
    }
    val bridge = PopopxPecsGattBridge()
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
      val negotiatedMtu = if (gatt.requestMtu(REQUESTED_MTU)) {
        withTimeoutOrNull(3_000) { bridge.mtuChanged.await() }
      } else null
      // ATT MTU - 3 is the most one plain write may carry; without a negotiated MTU the link stays
      // at the BLE floor of 23. The attribute value limit caps the rest.
      val writeCapacity = ((negotiatedMtu ?: 23) - 3).coerceIn(20, MAX_CHARACTERISTIC_VALUE)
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
      PopopxPecsBleConnection(gatt, bridge, rx, offer, authorization, crl, writeCapacity)
    } catch (t: Throwable) {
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
 * so one channel per kind is enough.
 */
internal class PopopxPecsGattBridge : BluetoothGattCallback() {
  val connected = CompletableDeferred<Int>()
  val servicesDiscovered = CompletableDeferred<Boolean>()
  val mtuChanged = CompletableDeferred<Int>()
  val cccdWritten = CompletableDeferred<Int>()
  val writes = Channel<Int>(Channel.UNLIMITED)
  val reads = Channel<Pair<Int, ByteArray>>(Channel.UNLIMITED)
  val disconnects = CompletableDeferred<Int>()
  val disconnected = CompletableDeferred<Int>()
  val frames = Channel<ByteArray>(Channel.UNLIMITED)
  private val reassembler = PopopxPecsBleFraming.Reassembler()

  override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
    if (newState == android.bluetooth.BluetoothProfile.STATE_CONNECTED) {
      connected.complete(status)
    } else {
      disconnects.complete(status)
      disconnected.complete(status)
    }
  }

  override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
    servicesDiscovered.complete(status == BluetoothGatt.GATT_SUCCESS)
  }

  override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
    mtuChanged.complete(mtu)
  }

  override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
    writes.trySend(status)
  }

  override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
    cccdWritten.complete(status)
  }

  override fun onCharacteristicRead(
    gatt: BluetoothGatt,
    characteristic: BluetoothGattCharacteristic,
    status: Int,
  ) {
    @Suppress("DEPRECATION")
    reads.trySend(status to (characteristic.value?.copyOf() ?: ByteArray(0)))
  }

  override fun onCharacteristicRead(
    gatt: BluetoothGatt,
    characteristic: BluetoothGattCharacteristic,
    value: ByteArray,
    status: Int,
  ) {
    reads.trySend(status to value.copyOf())
  }

  override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
    @Suppress("DEPRECATION")
    onNotify(characteristic.value?.copyOf() ?: return)
  }

  override fun onCharacteristicChanged(
    gatt: BluetoothGatt,
    characteristic: BluetoothGattCharacteristic,
    value: ByteArray,
  ) {
    onNotify(value.copyOf())
  }

  private fun onNotify(chunk: ByteArray) {
    for (frame in reassembler.offer(chunk)) frames.trySend(frame)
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
  private val writeCapacity: Int,
) : PopopxPecsBleLink {
  override val address: String get() = gatt.device.address

  private var closed = false
  private val writeQueue = Mutex()

  /** Reads and verifies the 121-byte offer behind characteristic 5ec50004. */
  override suspend fun readOffer(): PopopxPecsPairOffer = withContext(Dispatchers.IO) {
    if (!gatt.readCharacteristic(offerCharacteristic)) {
      throw PopopxPecsBleException("offer read refused")
    }
    val (status, value) = withTimeoutOrNull(5_000) { bridge.reads.receive() }
      ?: throw PopopxPecsBleException("offer read timed out")
    if (status != BluetoothGatt.GATT_SUCCESS) throw PopopxPecsBleException("offer read failed ($status)")
    if (value.size != POPOPX_PECS_PAIR_OFFER_BYTES) {
      throw PopopxPecsBleException("offer has ${value.size} bytes")
    }
    PopopxPecsPairOffer.decode(value) ?: throw PopopxPecsBleException("offer signature invalid")
  }

  /** Writes the binary PC credential to characteristic 5ec50005. */
  override suspend fun writeAuthorization(credential: PopopxPecsCredential) {
    writeValue(authorizationCharacteristic, credential.encoded)
  }

  /** Reads the v0.3 status header from 5ec50005: `state | reason | UTF-8 text`, no terminator. */
  override suspend fun readAuthorizationStatus(): PopopxPecsAuthStatus = withContext(Dispatchers.IO) {
    if (!gatt.readCharacteristic(authorizationCharacteristic)) {
      throw PopopxPecsBleException("authorization status read refused")
    }
    val (status, value) = withTimeoutOrNull(5_000) { bridge.reads.receive() }
      ?: throw PopopxPecsBleException("authorization status read timed out")
    if (status != BluetoothGatt.GATT_SUCCESS) {
      throw PopopxPecsBleException("authorization status read failed ($status)")
    }
    PopopxPecsAuthStatus.decode(value)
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

  /** Writes one D2D frame to RX, profile-framed. */
  internal suspend fun writeFrame(frame: ByteArray) {
    val unit = PopopxPecsBleFraming.encode(frame) ?: throw PopopxPecsBleException("frame out of profile bounds")
    if (unit.size > POPOPX_PECS_BLE_MAX_CHARACTERISTIC_VALUE) {
      throw PopopxPecsBleException("unit of ${unit.size} bytes exceeds one GATT value")
    }
    writeValue(rxCharacteristic, unit)
  }

  private suspend fun writeValue(characteristic: BluetoothGattCharacteristic, value: ByteArray) {
    writeQueue.withLock {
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
      if (immediate != 0) throw PopopxPecsBleException("write refused ($immediate)")
      val status = withTimeoutOrNull(5_000) { bridge.writes.receive() }
        ?: throw PopopxPecsBleException("write timed out")
      if (status != BluetoothGatt.GATT_SUCCESS) throw PopopxPecsBleException("write failed ($status)")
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
    bridge.disconnects.complete(-1)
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
