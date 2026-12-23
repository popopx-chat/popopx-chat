package chat.popopx.common.mesh

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelUuid
import android.os.SystemClock
import chat.popopx.common.platform.AppContextProvider
import chat.popopx.common.platform.Log
import java.lang.ref.WeakReference
import java.util.TreeMap
import java.util.UUID

/**
 * The Android dual-role radio — `apps/ios/PopopxMeshKit/Sources/PopopxMeshKit/BLE/PopopxBLETransport.swift`,
 * on `BluetoothLeScanner` + `BluetoothLeAdvertiser` + `BluetoothGattServer`.
 *
 * Isolation follows iOS: apart from the immutable fields, every piece of state here is read and written
 * under [lock] only. Android delivers both roles' callbacks on the main thread while our callers are the
 * engine's thread and the maintenance handler's, so that lock is what makes them one owner. The handler
 * exists to keep the delayed work (duty cycle, maintenance, connect deadline) off the main thread and to
 * make each of them cancellable by reference, which is what iOS' `DispatchWorkItem` does there.
 *
 * Where Android genuinely differs, this file says so rather than pretending otherwise:
 * - One radio state, not two managers' combined. Both roles here *are* the same adapter, so the single
 *   `STATE_*` read is the same fact iOS derives, including its `.poweredOn`-only-when-both-are-up rule.
 * - No state restoration: `centralRestoreIdentifier` has no Android equivalent (plan deviation 7). A
 *   process kill drops every bearer; a pending-intent scan restores discoveries, never connections.
 * - `connect(linkID:)` is fire-and-forget because the contract returns Unit; iOS' continuation existed
 *   only for its `async` signature. The table's pending-handshake flag still records the attempt.
 * - No `canSendWriteWithoutResponse`: Android API < 33 accepts a legacy write before the vendor stack
 *   actually transmits it, so an accepted write keeps the gate shut until `onCharacteristicWrite`
 *   settles it, while a refusal backs off exponentially and then redials instead of retrying forever
 *   at a fixed delay (see [writeAsCentral] and [PopopxBLEWriteGatePolicy]).
 */
private class PopopxBLETransportAndroid(
  private val context: Context?,
  private val manager: BluetoothManager?,
  private val config: PopopxMeshConfig,
) : PopopxBLETransporting {

  private val lock = Any()
  private val adapter: BluetoothAdapter? = manager?.adapter
  private val serviceUuid: UUID? = uuidOf(config.serviceUUID)
  private val characteristicUuid: UUID? = uuidOf(config.characteristicUUID)

  private val links = PopopxBLELinkTable(
    maxQueuedFrames = PopopxBLELinkTable.QUEUED_FRAMES_PER_LINK,
    maxCentralLinks = config.maxCentralLinks,
    maxMTU = config.maxMTU,
  )

  /** Held as iOS holds it — a transport must not keep its delegate alive. */
  private var delegateRef: WeakReference<PopopxBLETransportDelegate>? = null

  /** Handles we dialed (central role), and the characteristic of each; without the latter a link is connected but mute. */
  private val clientHandles = HashMap<String, BluetoothGatt>()
  private val writeTargets = HashMap<String, BluetoothGattCharacteristic>()

  /** Centrals that subscribed to our characteristic — iOS' `centrals`, which `registerSubscriber` fills. */
  private val subscribers = HashMap<String, BluetoothDevice>()
  private var server: BluetoothGattServer? = null
  private var servicePublished = false

  private var wantsToRun = false
  private var reportedState = PopopxBluetoothState.UNKNOWN
  private enum class ScanPhase { SCANNING, PAUSED }

  private var scanPhase = ScanPhase.PAUSED
  private var scanRunning = false
  private var advertisingRequested = false

  /** When the current advertising run was started, so [tickMaintenance] can re-arm a suspended one. */
  private var advertisingSinceMillis = 0L

  /**
   * Degradation ladders. Vendor stacks (EMUI in particular) reject the aggressive settings this transport
   * prefers — `ADVERTISE_FAILED_FEATURE_UNSUPPORTED`, or an `IllegalArgumentException` out of
   * `startAdvertising` — and on iOS the same parameters are always accepted. A switch that throws is a
   * broken feature, so each refusal drops one rung instead: slower radio, still connected neighbours.
   */
  private val scanModes = listOf(ScanSettings.SCAN_MODE_LOW_LATENCY, ScanSettings.SCAN_MODE_BALANCED)
  private var scanModeIndex = 0
  private val advertiseProfiles =
    listOf(
      // The iOS-parity first choice: lowest latency, lowest TX.
      AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY to AdvertiseSettings.ADVERTISE_TX_POWER_LOW,
      AdvertiseSettings.ADVERTISE_MODE_BALANCED to AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM,
      AdvertiseSettings.ADVERTISE_MODE_LOW_POWER to AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM,
    )
  private var advertiseProfileIndex = 0

  /** Set by `ADVERTISE_FAILED_FEATURE_UNSUPPORTED`: no rung left, and retrying would just log noise. */
  private var advertisingUnsupported = false
  private val connectDeadlines = HashMap<String, Runnable>()
  /**
   * The wait between a completed subscription and handing the link over. The ATT MTU is requested at
   * that moment, and frames flushed into a link still at the 23-byte default would be sized against
   * a budget it is about to lose; the deadline covers a stack that never answers the request.
   */
  private val mtuSettleDeadlines = HashMap<String, Runnable>()
  /**
   * Server-side MTU reported before the central's first write or CCCD opened the link. The stack
   * delivers it once, right after connecting; without keeping it a later `links.open` starts at the
   * 23-byte default and skips every frame that would have fit the negotiated budget.
   */
  private val pendingServerMtu = HashMap<String, Int>()
  /**
   * Accepted legacy writes whose `onCharacteristicWrite` has not arrived yet. One frame per link is kept
   * here so a late callback with a non-success status can requeue exactly the frame the stack took.
   */
  private val writeWatchdog = PopopxBLEWriteWatchdog(millisOf(config.bleAckTimeout))
  private val writeGate =
    PopopxBLEWriteGatePolicy(
      initialBackoffMillis = WRITE_REFUSED_RETRY_MS,
      maxBackoffMillis = WRITE_RETRY_MAX_BACKOFF_MS,
      maxAttempts = WRITE_RETRY_MAX_ATTEMPTS,
    )
  private val retryDeadlines = HashMap<String, Long>()
  private val awaitingCentralWrite = HashMap<String, ByteArray>()
  private val preparedWrites = HashMap<String, TreeMap<Int, ByteArray>>()
  private val discoveryPolicy =
    PopopxBLEServiceDiscoveryPolicy(
      discoveryDelayMillis = SERVICE_DISCOVERY_DELAY_MS,
      timeoutMillis = SERVICE_DISCOVERY_TIMEOUT_MS,
      initialBackoffMillis = WRITE_REFUSED_RETRY_MS,
      maxBackoffMillis = WRITE_RETRY_MAX_BACKOFF_MS,
    )
  private val discoveryDelays = HashMap<String, Runnable>()
  private val discoveryWatchdogs = HashMap<String, Runnable>()
  private val discoveryReconnects = HashMap<String, Runnable>()

  private var radioThread: HandlerThread? = null
  private var radioHandler: Handler? = null
  private var scanDuty: Runnable? = null
  private var maintenance: Runnable? = null
  private var writeTick: Runnable? = null
  private var adapterReceiver: BroadcastReceiver? = null

  private val delegate: PopopxBLETransportDelegate? get() = delegateRef?.get()

  // MARK: - PopopxBLETransporting

  override fun state(): PopopxBluetoothState = synchronized(lock) { reportedState }

  override fun links(): List<PopopxBLELink> = synchronized(lock) { links.links }

  override fun setDelegate(delegate: PopopxBLETransportDelegate?) {
    synchronized(lock) { delegateRef = delegate?.let { WeakReference(it) } }
  }

  override fun start() {
    synchronized(lock) {
      if (wantsToRun) return
      wantsToRun = true
      if (context == null || adapter == null || serviceUuid == null || characteristicUuid == null) {
        publish(PopopxBluetoothState.UNSUPPORTED)
        return
      }
      if (missingPermissions() != null) {
        // Reported once and never asked for twice: requesting belongs to the UI, and a transport that
        // re-checked on every duty tick would be a permission prompt on a timer.
        publish(PopopxBluetoothState.UNAUTHORIZED)
        return
      }
      registerAdapterReceiver()
      publish(adapterState())
      if (reportedState != PopopxBluetoothState.POWERED_ON) return
      bringRadioUp()
    }
  }

  override fun stop() {
    synchronized(lock) {
      wantsToRun = false
      cancelTimers()
      unregisterAdapterReceiver()
      guarded { scanner()?.stopScan(scanCallback) }
      guarded { advertiser()?.stopAdvertising(advertiseCallback) }
      scanRunning = false
      advertisingRequested = false
      // A fresh session earns a fresh first rung: the refusal may have belonged to the previous adapter state.
      scanModeIndex = 0
      advertiseProfileIndex = 0
      advertisingUnsupported = false
      dropAllLinks(null)
      for (handle in clientHandles.values) guarded { handle.close() }
      clientHandles.clear()
      writeTargets.clear()
      subscribers.clear()
      preparedWrites.clear()
      closeServer()
      servicePublished = false
    }
  }

  override fun send(data: ByteArray, linkID: String): Boolean = synchronized(lock) {
    if (!wantsToRun) {
      fail(data, linkID, PopopxBLETransportError.RadioOff)
      return@synchronized false
    }
    when (val decision = links.requestSend(data, linkID)) {
      is PopopxBLELinkTable.SendDecision.Rejected -> {
        // `.frameTooLarge` lands here, and the frame is refused whole rather than truncated: splitting a
        // message into MTU-sized pieces is the engine's job, and it owns fragment lifetimes and relay TTLs.
        fail(data, linkID, decision.error)
        false
      }
      PopopxBLELinkTable.SendDecision.Queued -> true
      is PopopxBLELinkTable.SendDecision.Transmit -> putOnRadio(decision.frame, linkID)
    }
  }

  /**
   * Peripheral-side flood, delivered link by link rather than in one call, as iOS does it: one slow
   * subscriber then parks the frame in its own queue instead of making a single call decide the whole
   * flood was sent when half the neighbourhood never got it.
   */
  override fun notifySubscribers(data: ByteArray) {
    synchronized(lock) {
      if (!wantsToRun) return
      for (linkID in subscribers.keys.toList()) send(data, linkID)
    }
  }

  override fun connect(linkID: String) {
    synchronized(lock) {
      if (!wantsToRun || !radioIsUsable() || !isCentralLink(linkID)) return
      val device = remoteDevice(linkID) ?: return
      beginDial(linkID, device)
    }
  }

  override fun disconnect(linkID: String) {
    synchronized(lock) {
      val link = links.link(linkID) ?: return
      val handle = clientHandles[linkID]
      if (link.isCentralRole && handle != null) {
        // `onConnectionStateChange` closes the link; closing it here too would report a bearer the radio
        // has not released yet.
        guarded { handle.disconnect() }
        return
      }
      // A server cannot evict a central that dialed it — the same limit iOS' `CBPeripheralManager` has, and
      // the same answer: retire our side, and a peer that keeps writing reopens it.
      closeLink(linkID, null)
    }
  }

  // MARK: - Radio up / down

  private fun bringRadioUp() {
    startScanCycle()
    publishOurService()
    startMaintenance()
  }

  private fun dropAllLinks(error: Exception?) {
    for (outcome in links.closeAll()) reportDropped(outcome, error)
    // Every link above was reported as closed, so nothing is owed to a timer anymore.
    writeWatchdog.clear()
    writeGate.clear()
    retryDeadlines.clear()
    awaitingCentralWrite.clear()
    clearDiscoveryWorkLocked()
    armWriteTick()
    preparedWrites.clear()
  }

  private fun clearDiscoveryWorkLocked() {
    val handler = radioHandler
    for (timer in discoveryDelays.values) handler?.removeCallbacks(timer)
    for (timer in discoveryWatchdogs.values) handler?.removeCallbacks(timer)
    for (timer in discoveryReconnects.values) handler?.removeCallbacks(timer)
    discoveryDelays.clear()
    discoveryWatchdogs.clear()
    discoveryReconnects.clear()
    discoveryPolicy.clear()
  }

  private fun cancelDiscoveryTimers(linkID: String) {
    discoveryDelays.remove(linkID)?.let { radioHandler?.removeCallbacks(it) }
    discoveryWatchdogs.remove(linkID)?.let { radioHandler?.removeCallbacks(it) }
    discoveryReconnects.remove(linkID)?.let { radioHandler?.removeCallbacks(it) }
  }

  private fun reportDropped(outcome: PopopxBLELinkTable.CloseOutcome, error: Exception?) {
    for (frame in outcome.droppedQueuedFrames) fail(frame, outcome.link.linkID, error)
    delegate?.didClose(outcome.link.linkID, error)
  }

  private fun closeServer() {
    val closing = server ?: return
    server = null
    servicePublished = false
    advertisingRequested = false
    guarded { closing.close() }
  }

  private fun handler(): Handler {
    radioHandler?.let { return it }
    val thread = HandlerThread("popopx-mesh-ble").apply { start() }
    val created = Handler(thread.looper)
    radioThread = thread
    radioHandler = created
    return created
  }

  private fun cancelTimers() {
    val handler = radioHandler
    scanDuty?.let { handler?.removeCallbacks(it) }
    scanDuty = null
    scanRunning = false
    scanPhase = ScanPhase.PAUSED
    maintenance?.let { handler?.removeCallbacks(it) }
    maintenance = null
    for (deadline in connectDeadlines.values) handler?.removeCallbacks(deadline)
    connectDeadlines.clear()
    for (deadline in mtuSettleDeadlines.values) handler?.removeCallbacks(deadline)
    mtuSettleDeadlines.clear()
    pendingServerMtu.clear()
    writeTick?.let { handler?.removeCallbacks(it) }
    writeTick = null
    writeWatchdog.clear()
    writeGate.clear()
    retryDeadlines.clear()
    awaitingCentralWrite.clear()
    clearDiscoveryWorkLocked()
  }

  // MARK: - Duty cycle and maintenance

  /**
   * Scan for `scanOnDuration`, rest for `scanOffDuration`, advertising left running through the rest —
   * the same split iOS makes, so neighbours dialing us are not the ones paying for our duty cycle.
   */
  private fun startScanCycle() {
    if (!wantsToRun || !radioIsUsable()) return
    scanDuty?.let { radioHandler?.removeCallbacks(it) }
    scanPhase = ScanPhase.PAUSED
    handler().post(stepScan)
  }

  private val stepScan = Runnable { synchronized(lock) { stepScanDuty() } }

  private fun stepScanDuty() {
    if (!wantsToRun || !radioIsUsable()) return
    val scanner = scanner() ?: return
    val policy = PopopxBlePowerMode.policy(config, nowMillis())
    when (scanPhase) {
      ScanPhase.SCANNING -> {
        if (scanRunning) {
          guarded { scanner.stopScan(scanCallback) }
          scanRunning = false
        }
        scanPhase = ScanPhase.PAUSED
        armScanDuty(policy.scanOffMillis)
      }
      ScanPhase.PAUSED -> {
        val started = guarded { runCatching { scanner.startScan(scanFilters(), scanSettings(policy), scanCallback) }.isSuccess } ?: false
        scanRunning = started
        // A start that threw on this rung (some stacks reject LOW_LATENCY outright) drops to the next one
        // before the duty cycle is armed, so the retry after the rest period is on gentler settings.
        if (!started && scanModeIndex < scanModes.lastIndex) scanModeIndex++
        scanPhase = ScanPhase.SCANNING
        armScanDuty(policy.scanOnMillis)
      }
    }
  }

  /**
   * A POPOPX neighbour was just heard while the slow background duty cycle was resting. Drop the
   * remaining rest immediately and switch to the high-speed window so the link handoff is not
   * delayed by a 30-second sleep. Posted to the radio thread so it cannot re-enter the scan callback.
   */
  private fun wakeHighSpeedRadio() {
    if (!wantsToRun || !radioIsUsable()) return
    scanDuty?.let { radioHandler?.removeCallbacks(it) }
    scanDuty = null
    if (scanRunning) {
      guarded { scanner()?.stopScan(scanCallback) }
      scanRunning = false
    }
    scanPhase = ScanPhase.PAUSED
    scanModeIndex = 0
    startScanCycle()
    if (servicePublished && advertisingRequested) restartAdvertising()
  }

  private fun armScanDuty(delayMillis: Long) {
    scanDuty?.let { radioHandler?.removeCallbacks(it) }
    handler().postDelayed(stepScan, delayMillis)
    scanDuty = stepScan
  }

  /**
   * A liveness pass every `maintenanceInterval`. Android drops advertising when the app is backgrounded
   * without a companion foreground service, and a scan can be lost across an adapter reset; those are the
   * failures this transport can notice from the outside, so they are the only ones it tries to repair.
   */
  private fun startMaintenance() {
    val interval = millisOf(config.maintenanceInterval)
    if (interval <= 0L) return
    maintenance?.let { radioHandler?.removeCallbacks(it) }
    handler().postDelayed(stepMaintenance, interval)
    maintenance = stepMaintenance
  }

  private val stepMaintenance = Runnable { synchronized(lock) { tickMaintenance() } }

  private fun tickMaintenance() {
    if (!wantsToRun) return
    if (radioIsUsable()) {
      if (!scanRunning) startScanCycle()
      retireSilentLinks()
      if (servicePublished) {
        if (!advertisingRequested) {
          startAdvertising()
        } else if (nowMillis() - advertisingSinceMillis > ADVERTISE_REFRESH_MS) {
          // A liveness re-arm, not a policy change: OEM managers (EMUI above all) stop advertising
          // silently when the app leaves the foreground, with no callback and no error. Nothing else in
          // this transport can notice that from the outside, and a neighbour that cannot hear us cannot
          // reconnect. The blink of stop/start is cheaper than a node nobody can dial.
          restartAdvertising()
        }
      }
    }
    startMaintenance()
  }

  /** Stops and re-starts the advertiser, so a silently-suspended one is actually running again. */
  private fun restartAdvertising() {
    advertisingRequested = false
    guarded { advertiser()?.stopAdvertising(advertiseCallback) }
    startAdvertising()
  }

  /**
   * Retires central links that have gone inbound-silent while the stack still calls them up.
   *
   * This is the one failure CoreBluetooth reports and Android does not. When a peer rebuilds its GATT
   * database — iOS does exactly that when Cabin's nickname is saved, because the switch restarts the
   * whole engine and the peripheral re-publishes its service with a new characteristic object — the
   * existing ATT bearer survives. Our subscription dies with the old characteristic: the peer can no
   * longer notify us, nothing disconnects, nothing errors, and our own writes may still land, so the
   * link reads as healthy and is a black hole in one direction. The peer's heartbeat (an announce every
   * maintenance tick) is the only evidence the radio still gives, and its absence for
   * [LINK_SILENCE_TIMEOUT_MS] is acted on here: the link is closed and the peer dialed afresh, which
   * re-discovers the service and re-subscribes to the characteristic that exists now.
   */
  private fun retireSilentLinks() {
    for (silent in links.silentCentralLinks(nowMillis(), LINK_SILENCE_TIMEOUT_MS)) {
      val device = remoteDevice(silent.linkID)
      closeLink(silent.linkID, PopopxBLETransportError.LinkNotFound(silent.linkID))
      // Dial at once rather than waiting for the next discovery: the scan may be in its rest phase for
      // `scanOffDuration`, and this peer is the one we just decided to keep. Without a resolvable device
      // token the next scan result opens the link instead.
      if (device != null && links.admitsCentralLink()) beginDial(silent.linkID, device)
    }
  }

  private fun scanFilters(): List<ScanFilter> {
    val uuid = serviceUuid ?: return emptyList()
    return listOf(ScanFilter.Builder().setServiceUuid(ParcelUuid(uuid)).build())
  }

  private fun scanSettings(policy: PopopxBleDutyCyclePolicy): ScanSettings {
    val mode = if (policy.scanMode == PopopxBleScanMode.LOW_LATENCY) {
      scanModes[scanModeIndex.coerceIn(0, scanModes.lastIndex)]
    } else {
      when (policy.scanMode) {
        PopopxBleScanMode.LOW_POWER -> ScanSettings.SCAN_MODE_LOW_POWER
        PopopxBleScanMode.BALANCED -> ScanSettings.SCAN_MODE_BALANCED
        PopopxBleScanMode.LOW_LATENCY -> ScanSettings.SCAN_MODE_LOW_LATENCY
      }
    }
    return ScanSettings.Builder().setScanMode(mode).build()
  }

  // MARK: - Peripheral role: the GATT database

  private fun publishOurService() {
    if (server == null) {
      val opened = guarded { manager?.openGattServer(context, serverCallback) }
      if (opened == null) {
        publish(PopopxBluetoothState.UNSUPPORTED)
        return
      }
      server = opened
    }
    if (servicePublished) {
      if (!advertisingRequested) startAdvertising()
      return
    }
    val uuid = serviceUuid ?: return
    val characteristicUuid = characteristicUuid ?: return
    val plan = PopopxBLEGattContract.servicePlan(uuid.toString(), characteristicUuid.toString())
    val service = BluetoothGattService(uuid, BluetoothGattService.SERVICE_TYPE_PRIMARY)
    for (characteristicPlan in plan.characteristics) {
      val characteristic =
        BluetoothGattCharacteristic(
          UUID.fromString(characteristicPlan.uuid),
          characteristicPlan.properties,
          characteristicPlan.permissions,
        )
      // A central (iOS CoreBluetooth included) subscribes by writing the CCCD. A characteristic that
      // advertises NOTIFY without 0x2902 attached answers that write with ATT "attribute not found".
      for (descriptorPlan in characteristicPlan.descriptors) {
        val attached =
          characteristic.addDescriptor(
            BluetoothGattDescriptor(UUID.fromString(descriptorPlan.uuid), descriptorPlan.permissions),
          )
        if (!attached) {
          Log.w("POPOPX_MESH", "ble_cccd_attach_failed characteristic=${characteristicUuid}")
          return
        }
      }
      service.addCharacteristic(characteristic)
    }
    val added = guarded { server?.addService(service) } ?: false
    Log.i("POPOPX_MESH", "ble_service_add cccd=${plan.characteristics.sumOf { it.descriptors.size }} added=$added")
  }

  private fun startAdvertising() {
    if (advertisingUnsupported) return
    val advertiser = advertiser() ?: return
    val uuid = serviceUuid ?: return
    // Service UUID and nothing else, as iOS: no device name, because the bytes are needed by the service
    // list and a name would tell every passer-by which app is installed on this phone.
    val data =
      AdvertiseData.Builder()
        .setIncludeDeviceName(false)
        .setIncludeTxPowerLevel(false)
        .addServiceUuid(ParcelUuid(uuid))
        .build()
    // Synchronous refusals (an `IllegalArgumentException` for a settings combination the stack does not
    // implement) walk down the ladder inside this call; asynchronous ones land in `onStartFailure` and
    // the maintenance pass re-enters here on the next rung.
    val lowPowerAdvertising = PopopxBlePowerMode.policy(config, nowMillis()).lowPowerAdvertising
    val started =
      guarded {
        runCatching {
          var attempts = 0
          while (attempts < advertiseProfiles.size) {
            val index = if (lowPowerAdvertising) {
              (advertiseProfiles.lastIndex - attempts).coerceAtLeast(0)
            } else {
              (advertiseProfileIndex + attempts).coerceAtMost(advertiseProfiles.lastIndex)
            }
            val (mode, txPower) = advertiseProfiles[index]
            val settings =
              AdvertiseSettings.Builder()
                .setAdvertiseMode(mode)
                .setTxPowerLevel(txPower)
                .setConnectable(true)
                .setTimeout(0)
                .build()
            if (runCatching { advertiser.startAdvertising(settings, data, advertiseCallback) }.isSuccess) {
              advertiseProfileIndex = index
              return@runCatching true
            }
            attempts++
          }
          false
        }.getOrDefault(false)
      } ?: false
    advertisingRequested = started
    if (started) advertisingSinceMillis = nowMillis()
  }

  private val advertiseCallback =
    object : AdvertiseCallback() {
      override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
        synchronized(lock) {
          advertisingRequested = true
          if (advertisingSinceMillis == 0L) advertisingSinceMillis = nowMillis()
        }
      }

      override fun onStartFailure(errorCode: Int) {
        synchronized(lock) {
          when {
            // We lost track of a tick; the advertiser is running, so the ledger should say so.
            errorCode == AdvertiseCallback.ADVERTISE_FAILED_ALREADY_STARTED -> advertisingRequested = true
            // Not an offload limit and not a transient error: this adapter cannot advertise at all in any
            // mode, and the maintenance pass must stop re-entering the stack every interval.
            errorCode == AdvertiseCallback.ADVERTISE_FAILED_FEATURE_UNSUPPORTED -> {
              advertisingUnsupported = true
              advertisingRequested = false
            }
            // `ADVERTISE_FAILED_TOO_MANY_ADVERTISERS` is the OEM offload limit (plan deviation 8); it and
            // INTERNAL_ERROR walk one rung down. The retry happens on the next maintenance tick rather
            // than inside this binder callback, which can re-enter a stack still unwinding the failure.
            advertiseProfileIndex < advertiseProfiles.lastIndex -> {
              advertiseProfileIndex++
              advertisingRequested = false
            }
            else -> advertisingRequested = false
          }
        }
      }
    }

  // MARK: - Central role: dialing

  private fun beginDial(linkID: String, device: BluetoothDevice): Boolean {
    if (!radioIsUsable()) return false
    if (links.link(linkID) == null) {
      cancelDiscoveryTimers(linkID)
      retryDeadlines.remove(linkID)
      awaitingCentralWrite.remove(linkID)
      writeWatchdog.forget(linkID)
      writeGate.onLinkClosed(linkID)
      links.open(linkID, isCentralRole = true, nowMillis = nowMillis())
    }
    links.markHandshakePending(linkID)
    // The deadline is armed whatever happens next: a bearer that connects but never delivers a
    // characteristic is as stuck as one that never connects, and it holds one of `maxCentralLinks` either way.
    armConnectDeadline(linkID)
    if (clientHandles[linkID] != null) return true
    // The handler is the Android equivalent of iOS handing CoreBluetooth its delegate queue: every callback
    // for this bearer then arrives on the radio thread instead of the main one.
    val handle = guarded {
      runCatching {
        device.connectGatt(context, false, clientCallback, BluetoothDevice.TRANSPORT_LE, BluetoothDevice.ADDRESS_TYPE_UNKNOWN, handler())
      }.getOrNull()
    }
    if (handle == null) {
      closeLink(linkID, PopopxBLETransportError.RadioOff)
      return false
    }
    clientHandles[linkID] = handle
    return true
  }

  private fun armConnectDeadline(linkID: String) {
    connectDeadlines[linkID]?.let { radioHandler?.removeCallbacks(it) }
    val deadline =
      Runnable {
        synchronized(lock) {
          if (!wantsToRun || links.link(linkID) == null) return@synchronized
          // The link is live only once its ATT setup finished — CCCD subscribed, MTU settled. A bearer
          // that connected (and even discovered our characteristic) but whose subscription callback never
          // arrived is mute: writes to it go nowhere and nothing ever arrives from it. Checking
          // `writeTargets` here was wrong in the one way that matters — the target exists as soon as
          // discovery ends, which is *before* the CCCD completes, so the truly stuck case returned early
          // and the discovery path never re-dialed the id. Retire it and let the next scan offer it again.
          if (linkID in links.pendingHandshakeIDs) closeLink(linkID, PopopxBLETransportError.LinkNotFound(linkID))
        }
      }
    connectDeadlines[linkID] = deadline
    handler().postDelayed(deadline, millisOf(config.connectTimeout))
  }

  private fun cancelConnectDeadline(linkID: String) {
    connectDeadlines.remove(linkID)?.let { radioHandler?.removeCallbacks(it) }
  }

  /**
   * Monotonic, because a frame is waited for by elapsed time and an NTP correction would move the
   * deadline without moving the radio. Only the ledger's arithmetic reads it, and `desktopTest` injects
   * its own clock into that arithmetic instead.
   */
  private fun nowMillis(): Long = SystemClock.elapsedRealtime()

  /**
   * One timer for every owed frame, re-armed from the soonest deadline. A stalled write is answered
   * within a tick of its own timeout instead of one `postDelayed` per frame, and a transport with
   * nothing owed holds no timer at all.
   *
   * The reopened gate is what unsticks the frames queued behind the stalled one; the frame itself goes
   * back at the head rather than being failed, because a write the peer never received is only lost once
   * it has been offered again. [PopopxBLEWriteWatchdog] keeps the stall count across the re-`track` the
   * drain below triggers, which is how a frame that is never answered is given up on rather than
   * repeated for as long as the link lasts.
   */
  private fun armWriteTick() {
    val due = nextWriteWakeAt()
    if (due == null) {
      writeTick?.let { radioHandler?.removeCallbacks(it) }
      writeTick = null
      return
    }
    writeTick?.let { radioHandler?.removeCallbacks(it) }
    handler().postDelayed(stepWriteTick, maxOf(0L, due - nowMillis()))
    writeTick = stepWriteTick
  }

  private fun nextWriteWakeAt(): Long? {
    val watchdogDue = writeWatchdog.nextDueAt()
    val retryDue = retryDeadlines.values.minOrNull()
    return when {
      watchdogDue == null -> retryDue
      retryDue == null -> watchdogDue
      else -> minOf(watchdogDue, retryDue)
    }
  }

  private val stepWriteTick = Runnable { synchronized(lock) { tickWriteDeadlines() } }

  private fun tickWriteDeadlines() {
    writeTick = null
    if (!wantsToRun) return
    val now = nowMillis()
    for (linkID in retryDeadlines.filterValues { it <= now }.keys.toList()) {
      retryDeadlines.remove(linkID)
      if (links.link(linkID) == null) continue
      writeGate.onRetryDue(linkID)
      // The backoff window elapsed: reopen the gate and try the head frame again. If the stack still
      // refuses, `writeAsCentral` counts the failure and schedules the next (longer) window.
      makeLinkWritable(linkID)
      drain(linkID)
    }
    for (stalled in writeWatchdog.expired(now)) {
      if (links.link(stalled.linkID) == null) continue
      writeWatchdog.settle(stalled.linkID)
      if (stalled.owed) {
        val pending = awaitingCentralWrite.remove(stalled.linkID)
        if (pending != null && !pending.contentEquals(stalled.frame) && !links.returnFrame(pending, stalled.linkID)) {
          fail(pending, stalled.linkID, PopopxBLETransportError.WriteQueueFull(stalled.linkID))
        }
        if (!links.returnFrame(stalled.frame, stalled.linkID)) {
          fail(stalled.frame, stalled.linkID, PopopxBLETransportError.WriteQueueFull(stalled.linkID))
        }
      }
      links.setCanSend(false, stalled.linkID)
      Log.w("POPOPX_MESH", "ble_write_callback_timeout kind=${linkKind(stalled.linkID)} gave_up=${stalled.gaveUp}")
      val outcome =
        if (stalled.owed) writeGate.onCallbackTimeout(stalled.linkID) else writeGate.onWriteRefused(stalled.linkID)
      applyWriteFailure(stalled.linkID, outcome)
    }
    armWriteTick()
  }

  private fun applyWriteFailure(linkID: String, outcome: PopopxBLEWriteGatePolicy.FailureOutcome) {
    when (outcome) {
      is PopopxBLEWriteGatePolicy.FailureOutcome.Retry -> {
        retryDeadlines[linkID] = nowMillis() + outcome.delayMillis
        Log.i(
          "POPOPX_MESH",
          "ble_write_backoff kind=${linkKind(linkID)} attempt=${outcome.attempt} delay_ms=${outcome.delayMillis}",
        )
        armWriteTick()
      }
      is PopopxBLEWriteGatePolicy.FailureOutcome.Reconnect -> {
        retryDeadlines.remove(linkID)
        val link = links.link(linkID)
        val device = if (link?.isCentralRole == true) remoteDevice(linkID) else null
        Log.w("POPOPX_MESH", "ble_write_reconnect kind=${linkKind(linkID)} attempts=${outcome.attempts}")
        // A refused write on a busy vendor stack can leave its mDeviceBusy flag latched forever. Tearing
        // the bearer down clears that stack state (and reports queued frames through `didClose`), then a
        // fresh dial rebuilds the GATT client instead of looping on the latched handle.
        closeLink(linkID, PopopxBLETransportError.WriteQueueFull(linkID))
        if (device != null && links.admitsCentralLink()) beginDial(linkID, device)
      }
    }
  }

  // MARK: - Link events

  private fun closeLink(linkID: String, error: Exception?, keepDiscoveryBackoff: Boolean = false) {
    cancelConnectDeadline(linkID)
    mtuSettleDeadlines.remove(linkID)?.let { radioHandler?.removeCallbacks(it) }
    pendingServerMtu.remove(linkID)
    cancelDiscoveryTimers(linkID)
    if (!keepDiscoveryBackoff) discoveryPolicy.onLinkClosed(linkID)
    writeWatchdog.forget(linkID)
    retryDeadlines.remove(linkID)
    awaitingCentralWrite.remove(linkID)
    writeGate.onLinkClosed(linkID)
    val handle = clientHandles.remove(linkID)
    if (handle != null) {
      writeTargets.remove(linkID)
      // `close()` alone releases the client handle but can leave the physical link up until supervision
      // timeout; the peer then holds a connection to a node that no longer lists it. Disconnect first.
      guarded { handle.disconnect() }
      guarded { handle.close() }
    }
    subscribers.remove(linkID)
    preparedWrites.remove(linkID)
    val outcome = links.close(linkID) ?: return
    reportDropped(outcome, error)
  }

  /** Answers nil from the table when nothing flipped, so a link already open avoids announcing itself writable again. */
  private fun makeLinkWritable(linkID: String) {
    val link = links.setCanSend(true, linkID) ?: return
    delegate?.didBecomeWritable(link)
  }

  // MARK: - Sending

  private fun putOnRadio(frame: ByteArray, linkID: String): Boolean =
    if (links.link(linkID)?.isCentralRole == true) writeAsCentral(frame, linkID) else notifyAsPeripheral(frame, linkID)

  private fun writeAsCentral(frame: ByteArray, linkID: String): Boolean {
    val handle = clientHandles[linkID]
    val target = writeTargets[linkID]
    if (handle == null || target == null) {
      // Connected but mute: the frame has no destination, so it is failed rather than parked where
      // nothing will ever drain it.
      links.abandonFrame(linkID)
      fail(frame, linkID, PopopxBLETransportError.LinkNotFound(linkID))
      return false
    }
    val accepted = guarded { writeWithoutResponse(handle, target, frame) } ?: false
    if (!accepted) {
      // The vendor stack refused the write (busy queue, detached handle, ...). Keep the frame at the
      // head of the queue, shut the gate, and back off exponentially; repeated refusals eventually
      // redial the link instead of hammering `writeCharacteristic` forever.
      if (!links.returnFrame(frame, linkID)) {
        fail(frame, linkID, PopopxBLETransportError.WriteQueueFull(linkID))
        return false
      }
      links.setCanSend(false, linkID)
      writeWatchdog.settle(linkID)
      val outcome = writeGate.onWriteRefused(linkID)
      applyWriteFailure(linkID, outcome)
      armWriteTick()
      return true
    }
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
      // Pre-33 `writeCharacteristic` only enqueues the request: the framework serializes legacy writes
      // and reports completion through `onCharacteristicWrite`. Keep the frame in flight and the write
      // gate shut until that callback arrives; treating "accepted" as "sent" let bursts pile into
      // EMUI's mDeviceBusy latch and turned every later write into a local refusal loop.
      awaitingCentralWrite[linkID] = frame
      links.setCanSend(false, linkID)
      writeGate.onWriteAccepted(linkID, awaitsCallback = true)
      writeWatchdog.track(linkID, frame, nowMillis(), owedByRadio = true)
      armWriteTick()
      return true
    }
    // API 33+ answers with a status code from the write itself; no response write has no callback.
    links.abandonFrame(linkID)
    writeWatchdog.settle(linkID)
    writeGate.onWriteAccepted(linkID, awaitsCallback = false)
    retryDeadlines.remove(linkID)
    makeLinkWritable(linkID)
    return true
  }

  /**
   * WRITE_TYPE_NO_RESPONSE, because a write that demands a response costs a round trip per frame and the
   * mesh keeps its own ACK above this layer. The two-parameter overload is API 33, and the pre-33 form
   * mutates the characteristic, so the call is the only part that differs.
   */
  @Suppress("DEPRECATION")
  private fun writeWithoutResponse(handle: BluetoothGatt, target: BluetoothGattCharacteristic, frame: ByteArray): Boolean =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      // The API 33 form takes the bytes as an argument and answers with a status code rather than a
      // boolean; 0 is the only accepted answer.
      handle.writeCharacteristic(target, frame, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE) == BluetoothStatusCodes.SUCCESS
    } else {
      target.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
      target.setValue(frame) && handle.writeCharacteristic(target)
    }

  /**
   * One notification to one central. `notifyCharacteristicChanged` returns false on the pre-33 form when
   * the local transmit buffer is full, and `BluetoothStatusCodes.ERROR_GATT_WRITE_REQUEST_BUSY` on the
   * current one; both mean the same thing, which is why the caller keeps the frame at the head of the queue.
   */
  @Suppress("DEPRECATION")
  private fun notifyOne(device: BluetoothDevice, characteristic: BluetoothGattCharacteristic, frame: ByteArray): Boolean =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      server?.notifyCharacteristicChanged(device, characteristic, false, frame) == BluetoothStatusCodes.SUCCESS
    } else {
      characteristic.setValue(frame) && server?.notifyCharacteristicChanged(device, characteristic, false) == true
    }

  private fun notifyAsPeripheral(frame: ByteArray, linkID: String): Boolean {
    val serviceUuid = serviceUuid
    val characteristicUuid = characteristicUuid
    val characteristic =
      if (serviceUuid == null || characteristicUuid == null) null
      else server?.getService(serviceUuid)?.getCharacteristic(characteristicUuid)
    val device = subscribers[linkID]
    if (characteristic == null || device == null) {
      // Either our service is gone or that central never subscribed: a notification to it cannot exist.
      links.abandonFrame(linkID)
      fail(frame, linkID, PopopxBLETransportError.LinkNotFound(linkID))
      return false
    }
    val accepted = guarded { notifyOne(device, characteristic, frame) } ?: false
    if (!accepted) {
      // Refused for a full local transmit queue. The frame keeps its place at the head of this link's
      // queue and the gate shuts; backoff keeps a central that stops reading from spinning at 250ms.
      if (!links.returnFrame(frame, linkID)) {
        fail(frame, linkID, PopopxBLETransportError.WriteQueueFull(linkID))
      }
      links.setCanSend(false, linkID)
      writeWatchdog.settle(linkID)
      val outcome = writeGate.onWriteRefused(linkID)
      applyWriteFailure(linkID, outcome)
      armWriteTick()
    }
    return true
  }

  /** Empties a link's queue while the gate is open; stops when it runs dry or the link goes away. */
  private fun drain(linkID: String) {
    while (wantsToRun) {
      val frame = links.nextPendingFrame(linkID) ?: return
      if (!putOnRadio(frame, linkID)) return
      if (links.link(linkID)?.canSend != true) return
    }
  }

  private fun receive(data: ByteArray, linkID: String) {
    if (!wantsToRun || data.isEmpty() || links.link(linkID) == null) {
      val reason =
        when {
          !wantsToRun -> "not_running"
          data.isEmpty() -> "empty"
          else -> "unknown_link"
        }
      Log.i("POPOPX_MESH", "ble_recv_drop reason=$reason link=$linkID bytes=${data.size}")
      return
    }
    // The inbound clock is what [retireSilentLinks] measures a black hole against; every frame counts,
    // from either role, or a busy link would read as silent.
    links.recordInbound(linkID, nowMillis())
    delegate?.didReceive(data, linkID)
  }

  private fun fail(frame: ByteArray, linkID: String, error: Exception?) {
    delegate?.didFailToSend(frame, linkID, error)
  }

  // MARK: - Radio state

  private fun adapterState(): PopopxBluetoothState {
    val adapter = adapter ?: return PopopxBluetoothState.UNSUPPORTED
    val app = context ?: return PopopxBluetoothState.UNSUPPORTED
    // Android answers "this device has no BLE" with the feature flag, never with the adapter: a switched-off
    // radio is `state == STATE_OFF`, which is poweredOff rather than unsupported, and reporting it as the
    // latter would leave the engine with no way to tell the user to turn Bluetooth on.
    if (guarded { app.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE) } != true) {
      return PopopxBluetoothState.UNSUPPORTED
    }
    if (missingPermissions() != null) return PopopxBluetoothState.UNAUTHORIZED
    // `guarded` yields null here only after a SecurityException; defaulting that to STATE_OFF is how a
    // missing manifest permission used to surface as "Bluetooth off" instead of "not allowed".
    val state = guarded { adapter.state } ?: return PopopxBluetoothState.UNAUTHORIZED
    return when (state) {
      BluetoothAdapter.STATE_ON -> PopopxBluetoothState.POWERED_ON
      BluetoothAdapter.STATE_OFF -> PopopxBluetoothState.POWERED_OFF
      BluetoothAdapter.STATE_TURNING_ON, BluetoothAdapter.STATE_TURNING_OFF -> PopopxBluetoothState.RESETTING
      else -> PopopxBluetoothState.UNKNOWN
    }
  }

  private fun radioIsUsable(): Boolean = adapterState() == PopopxBluetoothState.POWERED_ON

  private fun publish(state: PopopxBluetoothState) {
    if (state == reportedState) return
    reportedState = state
    delegate?.didUpdateState(state)
  }

  /** A radio that went down took our links with it and rejects commands about them; let `.poweredOn` rebuild. */
  private fun handleRadioDown() {
    cancelTimers()
    dropAllLinks(PopopxBLETransportError.RadioOff)
    for (handle in clientHandles.values) guarded { handle.close() }
    clientHandles.clear()
    writeTargets.clear()
    subscribers.clear()
    closeServer()
  }

  private fun registerAdapterReceiver() {
    if (adapterReceiver != null || context == null) return
    val listener =
      object : BroadcastReceiver() {
        override fun onReceive(receiverContext: Context?, intent: Intent?) {
          synchronized(lock) {
            publish(adapterState())
            if (!reportedState.isUsable) handleRadioDown() else if (wantsToRun) bringRadioUp()
          }
        }
      }
    val registered =
      guarded {
        val filter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
          context.registerReceiver(listener, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
          context.registerReceiver(listener, filter)
        }
        listener
      }
    adapterReceiver = registered
  }

  private fun unregisterAdapterReceiver() {
    val listener = adapterReceiver ?: return
    adapterReceiver = null
    guarded { context?.unregisterReceiver(listener) }
  }

  /** Null when the radio may be used. Which permission is missing is the UI's message, not this class's. */
  private fun missingPermissions(): String? {
    val context = context ?: return null
    return PopopxMeshPermissionPolicy.radioRequirements(Build.VERSION.SDK_INT)
      .firstOrNull { guarded { context.checkSelfPermission(it) } != PackageManager.PERMISSION_GRANTED }
  }

  private fun scanner(): BluetoothLeScanner? = guarded { adapter?.bluetoothLeScanner }
  private fun advertiser(): BluetoothLeAdvertiser? = guarded { adapter?.bluetoothLeAdvertiser }

  /** A permission revoked while we run ends the session rather than retrying into another exception. */
  private inline fun <T> guarded(block: () -> T): T? =
    try {
      block()
    } catch (error: SecurityException) {
      publish(PopopxBluetoothState.UNAUTHORIZED)
      null
    }

  // MARK: - Link ids

  /**
   * A peer can hold a link it dialed *and* a link we dialed at once, so the MAC address alone would merge
   * them into one queue and one identity. The prefix never leaves the device (plan deviation 13).
   */
  private fun centralLinkID(address: String): String = "$CENTRAL_PREFIX$address"

  private fun peripheralLinkID(address: String): String = "$PERIPHERAL_PREFIX$address"

  private fun isCentralLink(linkID: String): Boolean = linkID.startsWith(CENTRAL_PREFIX)

  private fun linkKind(linkID: String): String = if (isCentralLink(linkID)) "central" else "peripheral"

  private fun remoteDevice(linkID: String): BluetoothDevice? {
    val address = linkID.removePrefix(CENTRAL_PREFIX).removePrefix(PERIPHERAL_PREFIX)
    return guarded { runCatching { adapter?.getRemoteDevice(address) }.getOrNull() }
  }

  // MARK: - Central-role callbacks

  private val clientCallback =
    object : BluetoothGattCallback() {
      override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
        val linkID = linkIdOf(gatt) ?: return
        synchronized(lock) {
          if (!wantsToRun) return@synchronized
          if (newState == BluetoothProfile.STATE_CONNECTED) {
            val existing = clientHandles[linkID]
            if (existing != null && existing !== gatt) {
              guarded { gatt.disconnect() }
              guarded { gatt.close() }
              return@synchronized
            }
            clientHandles[linkID] = gatt
            if (links.link(linkID) == null) {
              val link = links.open(linkID, isCentralRole = true, nowMillis = nowMillis())
              delegate?.didOpen(link)
            }
            scheduleServiceDiscovery(linkID, gatt)
            return@synchronized
          }
          if (clientHandles[linkID] !== gatt) return@synchronized
          closeLink(linkID, PopopxBLETransportError.LinkNotFound(linkID))
        }
      }

      override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
        val linkID = linkIdOf(gatt) ?: return
        synchronized(lock) {
          if (!wantsToRun) return@synchronized
          if (clientHandles[linkID] !== gatt) return@synchronized
          val serviceUuid = serviceUuid ?: return@synchronized
          val characteristicUuid = characteristicUuid ?: return@synchronized
          val target =
            if (status != BluetoothGatt.GATT_SUCCESS) null
            else gatt.getService(serviceUuid)?.getCharacteristic(characteristicUuid)
          if (target == null) {
            // Our service without our characteristic is not a POPOPX peer we can speak to.
            guarded { gatt.disconnect() }
            closeLink(linkID, null)
            return@synchronized
          }
          discoveryDelays.remove(linkID)?.let { radioHandler?.removeCallbacks(it) }
          discoveryWatchdogs.remove(linkID)?.let { radioHandler?.removeCallbacks(it) }
          discoveryPolicy.onServicesDiscovered(linkID)
          writeTargets[linkID] = target
          subscribe(linkID, gatt, target)
        }
      }

      @Suppress("DEPRECATION")
      private fun subscribe(linkID: String, gatt: BluetoothGatt, target: BluetoothGattCharacteristic) {
        // Android has no subscription-only call: notifications need the CCC descriptor written, and the
        // stack will not deliver anything until it is.
        guarded { gatt.setCharacteristicNotification(target, true) }
        val descriptor = target.getDescriptor(CLIENT_CHARACTERISTIC_CONFIG)
        if (descriptor == null) {
          // A peripheral that advertises NOTIFY without 0x2902 cannot be subscribed. Close immediately
          // instead of holding a mute link until the connect deadline.
          Log.w("POPOPX_MESH", "ble_subscribe_no_cccd")
          guarded { gatt.disconnect() }
          closeLink(linkID, PopopxBLETransportError.LinkNotFound(linkID))
          return
        }
        descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        val requested = guarded { gatt.writeDescriptor(descriptor) } ?: false
        if (!requested) Log.w("POPOPX_MESH", "ble_subscribe_write_refused")
      }

      override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
        val linkID = linkIdOf(gatt) ?: return
        synchronized(lock) {
          if (!wantsToRun) return@synchronized
          if (clientHandles[linkID] !== gatt) return@synchronized
          val pending = awaitingCentralWrite.remove(linkID) ?: return@synchronized
          writeWatchdog.settle(linkID)
          if (status == BluetoothGatt.GATT_SUCCESS) {
            links.abandonFrame(linkID)
            writeGate.onCallback(linkID, success = true)
            retryDeadlines.remove(linkID)
            makeLinkWritable(linkID)
            drain(linkID)
          } else {
            if (!links.returnFrame(pending, linkID)) {
              fail(pending, linkID, PopopxBLETransportError.WriteQueueFull(linkID))
            }
            links.setCanSend(false, linkID)
            Log.w("POPOPX_MESH", "ble_write_callback_failed kind=${linkKind(linkID)} status=$status")
            writeGate.onCallback(linkID, success = false)?.let { applyWriteFailure(linkID, it) }
          }
          armWriteTick()
        }
      }

      override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
        val linkID = linkIdOf(gatt) ?: return
        synchronized(lock) {
          if (!wantsToRun) return@synchronized
          if (clientHandles[linkID] !== gatt) return@synchronized
          if (descriptor.uuid != CLIENT_CHARACTERISTIC_CONFIG || status != BluetoothGatt.GATT_SUCCESS) return@synchronized
          links.completeHandshake(linkID)
          cancelConnectDeadline(linkID)
          // ATT MTU negotiation belongs to the central, and the iOS side never asks: its stack only
          // negotiates when it is the central itself. An Android central that stays silent leaves the
          // link at the 23-byte default, where not even the smallest mesh frame fits and every send
          // dies in the engine's framing gate instead of on the radio. Requested here, right after
          // the CCCD write completed, so no other operation is in flight on this vendor stack.
          val requested = guarded { gatt.requestMtu(config.maxMTU) } ?: false
          if (!requested) {
            makeLinkWritable(linkID)
            drain(linkID)
            return@synchronized
          }
          // The link is handed over only once the budget settles, so whatever the engine flushes into
          // it is sized against the MTU it will actually have. The deadline covers a stack that never
          // answers the request; the link is usable at the old budget either way.
          mtuSettleDeadlines.remove(linkID)?.let { radioHandler?.removeCallbacks(it) }
          val settle =
            Runnable {
              synchronized(lock) {
                mtuSettleDeadlines.remove(linkID)
                if (!wantsToRun) return@synchronized
                makeLinkWritable(linkID)
                drain(linkID)
              }
            }
          mtuSettleDeadlines[linkID] = settle
          handler().postDelayed(settle, MTU_SETTLE_MS)
        }
      }

      override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
        val linkID = linkIdOf(gatt) ?: return
        synchronized(lock) {
          if (!wantsToRun) return@synchronized
          if (clientHandles[linkID] !== gatt) return@synchronized
          if (status == BluetoothGatt.GATT_SUCCESS) links.recordMTU(mtu, linkID)
          // The answer — granted or refused — is what the pending flush was waiting for. A refused
          // request hands the link over at the old budget anyway: a mute link is worse than a small one.
          if (mtuSettleDeadlines.remove(linkID) != null) {
            makeLinkWritable(linkID)
            drain(linkID)
          }
        }
      }

      @Suppress("DEPRECATION")
      override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
        val linkID = linkIdOf(gatt)
        if (linkID == null) {
          Log.i("POPOPX_MESH", "ble_notify_drop reason=no_device_address")
          return
        }
        val value = guarded { characteristic.value }
        if (value == null) {
          Log.i("POPOPX_MESH", "ble_notify_drop reason=no_value link=$linkID")
          return
        }
        synchronized(lock) {
          if (clientHandles[linkID] !== gatt) {
            Log.i("POPOPX_MESH", "ble_notify_drop reason=stale_gatt link=$linkID bytes=${value.size}")
            return@synchronized
          }
          receive(value, linkID)
        }
      }

      // Both forms are overridden on purpose: 33 moved the bytes into the callback and stopped writing them
      // into the characteristic, so a single-argument handler would silently see nothing on a new stack.
      override fun onCharacteristicChanged(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        value: ByteArray,
      ) {
        val linkID = linkIdOf(gatt)
        if (linkID == null) {
          Log.i("POPOPX_MESH", "ble_notify_drop reason=no_device_address bytes=${value.size}")
          return
        }
        if (value.isEmpty()) {
          Log.i("POPOPX_MESH", "ble_notify_drop reason=empty link=$linkID")
          return
        }
        synchronized(lock) {
          if (clientHandles[linkID] !== gatt) {
            Log.i("POPOPX_MESH", "ble_notify_drop reason=stale_gatt link=$linkID bytes=${value.size}")
            return@synchronized
          }
          receive(value, linkID)
        }
      }

      private fun linkIdOf(gatt: BluetoothGatt): String? =
        guarded { runCatching { gatt.device?.address }.getOrNull() }?.let { centralLinkID(it) }
    }

  /**
   * Older Android stacks (EMUI / API 29) can drop `discoverServices()` issued in the `STATE_CONNECTED`
   * callback frame, leaving the link connected but mute forever. Give the stack a short settle delay,
   * then arm a watchdog that tears down the stale GATT handle and re-dials with backoff.
   */
  private fun scheduleServiceDiscovery(linkID: String, gatt: BluetoothGatt) {
    discoveryDelays.remove(linkID)?.let { radioHandler?.removeCallbacks(it) }
    discoveryWatchdogs.remove(linkID)?.let { radioHandler?.removeCallbacks(it) }
    discoveryReconnects.remove(linkID)?.let { radioHandler?.removeCallbacks(it) }
    val delayMillis = discoveryPolicy.onConnected(linkID)
    val delayed =
      Runnable {
        synchronized(lock) {
          discoveryDelays.remove(linkID)
          if (!wantsToRun || clientHandles[linkID] !== gatt || links.link(linkID) == null) return@synchronized
          startServiceDiscovery(linkID, gatt)
        }
      }
    discoveryDelays[linkID] = delayed
    handler().postDelayed(delayed, delayMillis)
  }

  private fun startServiceDiscovery(linkID: String, gatt: BluetoothGatt) {
    val timeoutMillis = discoveryPolicy.onDiscovering(linkID)
    val started = guarded { runCatching { gatt.discoverServices() }.getOrDefault(false) } ?: false
    if (!started) {
      handleServiceDiscoveryTimeout(linkID, gatt, reason = "refused")
      return
    }
    discoveryWatchdogs.remove(linkID)?.let { radioHandler?.removeCallbacks(it) }
    val watchdog =
      Runnable {
        synchronized(lock) {
          discoveryWatchdogs.remove(linkID)
          if (!wantsToRun || clientHandles[linkID] !== gatt || links.link(linkID) == null) return@synchronized
          if (!discoveryPolicy.isAwaitingDiscovery(linkID)) return@synchronized
          handleServiceDiscoveryTimeout(linkID, gatt, reason = "timeout")
        }
      }
    discoveryWatchdogs[linkID] = watchdog
    handler().postDelayed(watchdog, timeoutMillis)
  }

  private fun handleServiceDiscoveryTimeout(linkID: String, gatt: BluetoothGatt, reason: String) {
    if (clientHandles[linkID] !== gatt) return
    discoveryDelays.remove(linkID)?.let { radioHandler?.removeCallbacks(it) }
    discoveryWatchdogs.remove(linkID)?.let { radioHandler?.removeCallbacks(it) }
    val outcome = discoveryPolicy.onDiscoveryTimeout(linkID)
    Log.w(
      "POPOPX_MESH",
      "ble_discover_services_timeout kind=${linkKind(linkID)} timeouts=${outcome.timeouts} " +
        "reconnect_delay_ms=${outcome.delayMillis} reason=$reason",
    )
    val device = remoteDevice(linkID) ?: guarded { runCatching { gatt.device }.getOrNull() }
    // `closeLink` actively calls disconnect() + close() on the stale handle before reporting the drop.
    closeLink(linkID, PopopxBLETransportError.LinkNotFound(linkID), keepDiscoveryBackoff = true)
    if (!outcome.reconnect || device == null) {
      discoveryPolicy.onLinkClosed(linkID)
      return
    }
    val reconnectTask =
      Runnable {
        synchronized(lock) {
          discoveryReconnects.remove(linkID)
          if (!wantsToRun || !radioIsUsable()) return@synchronized
          if (links.link(linkID) != null) return@synchronized
          if (!links.admitsCentralLink()) {
            discoveryPolicy.onLinkClosed(linkID)
            return@synchronized
          }
          val target = remoteDevice(linkID) ?: device
          if (!beginDial(linkID, target)) discoveryPolicy.onLinkClosed(linkID)
        }
      }
    discoveryReconnects[linkID] = reconnectTask
    handler().postDelayed(reconnectTask, outcome.delayMillis)
  }

  // MARK: - Peripheral-role callbacks

  private fun openPeripheralLink(linkID: String): PopopxBLELink {
    val opened = links.open(linkID, isCentralRole = false, canSend = false, nowMillis = nowMillis())
    return pendingServerMtu.remove(linkID)?.let { links.recordMTU(it, linkID) } ?: opened
  }

  private val serverCallback =
    object : BluetoothGattServerCallback() {
      override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
        val linkID = linkIdOf(device) ?: return
        synchronized(lock) {
          if (!wantsToRun) return@synchronized
          if (newState == BluetoothProfile.STATE_CONNECTED) {
            pendingServerMtu.remove(linkID)
            return@synchronized
          }
          // A connection without a subscription is not a link iOS would have opened either; only the
          // CCCD write below or an inbound write makes a peer real. This branch is the teardown of one.
          closeLink(linkID, PopopxBLETransportError.LinkNotFound(linkID))
        }
      }

      override fun onMtuChanged(device: BluetoothDevice, mtu: Int) {
        val linkID = linkIdOf(device) ?: return
        synchronized(lock) {
          if (!wantsToRun) return@synchronized
          if (links.link(linkID) != null) {
            links.recordMTU(mtu, linkID)
          } else {
            // The central negotiates the MTU right after connecting, before its first write or CCCD
            // opens the link; hold it for whichever of the two opens the link below.
            pendingServerMtu[linkID] = mtu
          }
        }
      }

      override fun onCharacteristicReadRequest(
        device: BluetoothDevice,
        requestId: Int,
        offset: Int,
        characteristic: BluetoothGattCharacteristic,
      ) {
        // The service declares nothing readable, so this is a peer probing what we do not offer. Answering
        // is still required, or its ATT request hangs and it calls the link dead.
        guarded { runCatching { server?.sendResponse(device, requestId, BluetoothGatt.GATT_READ_NOT_PERMITTED, offset, null) } }
      }

      override fun onCharacteristicWriteRequest(
        device: BluetoothDevice,
        requestId: Int,
        characteristic: BluetoothGattCharacteristic,
        preparedWrite: Boolean,
        responseNeeded: Boolean,
        offset: Int,
        value: ByteArray?,
      ) {
        val linkID = linkIdOf(device)
        if (linkID == null) {
          Log.i(
            "POPOPX_MESH",
            "ble_write_req_drop reason=no_device_address bytes=${value?.size ?: 0} prepared=$preparedWrite",
          )
          return
        }
        synchronized(lock) {
          // Answer ATT first: a request left hanging for a few milliseconds is a timeout at the peer,
          // whatever we end up doing with the bytes.
          if (responseNeeded) {
            guarded { runCatching { server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value) } }
          }
          if (!wantsToRun || characteristic.uuid != characteristicUuid) {
            Log.i(
              "POPOPX_MESH",
              "ble_write_req_drop reason=${if (!wantsToRun) "not_running" else "wrong_characteristic"} " +
                "link=$linkID bytes=${value?.size ?: 0}",
            )
            return@synchronized
          }

          val frame = if (preparedWrite) accumulatePrepared(linkID, offset, value) else value
          if (frame == null) {
            // A prepared-write chunk is held until the execute request; a final request with no chunks
            // held is a drop.
            if (value == null) {
              Log.i("POPOPX_MESH", "ble_write_req_drop reason=prepared_empty link=$linkID")
            }
            return@synchronized
          }
          if (frame.isEmpty()) {
            Log.i("POPOPX_MESH", "ble_write_req_drop reason=empty_frame link=$linkID")
            return@synchronized
          }

          if (links.link(linkID) == null) {
            // A central can write without ever subscribing. That makes it a live link we must be able to
            // attribute traffic to, but not a writable one: notifications need a subscription.
            delegate?.didOpen(openPeripheralLink(linkID))
          }
          receive(frame, linkID)
        }
      }

      override fun onDescriptorWriteRequest(
        device: BluetoothDevice,
        requestId: Int,
        descriptor: BluetoothGattDescriptor,
        preparedWrite: Boolean,
        responseNeeded: Boolean,
        offset: Int,
        value: ByteArray?,
      ) {
        if (responseNeeded) {
          guarded { runCatching { server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value) } }
        }
        val linkID = linkIdOf(device) ?: return
        synchronized(lock) {
          if (!wantsToRun || descriptor.uuid != CLIENT_CHARACTERISTIC_CONFIG) {
            Log.i(
              "POPOPX_MESH",
              "ble_cccd_drop reason=${if (!wantsToRun) "not_running" else "wrong_descriptor"} link=$linkID",
            )
            return@synchronized
          }
          val enabled = value != null && (value.contentEquals(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) ||
            value.contentEquals(BluetoothGattDescriptor.ENABLE_INDICATION_VALUE))
          if (!enabled) {
            // Giving up a subscription is iOS' `didUnsubscribeFrom`, and it carries the same two
            // consequences: the link is gone, and our own advertisement can quietly have vanished behind it.
            closeLink(linkID, null)
            if (radioIsUsable() && !advertisingRequested) startAdvertising()
            return@synchronized
          }
          if (links.link(linkID) == null) {
            val link = openPeripheralLink(linkID)
            subscribers[linkID] = device
            delegate?.didOpen(link)
          }
          subscribers[linkID] = device
          links.completeHandshake(linkID)
          makeLinkWritable(linkID)
          drain(linkID)
        }
      }

      override fun onExecuteWrite(device: BluetoothDevice, requestId: Int, execute: Boolean) {
        val linkID = linkIdOf(device) ?: return
        synchronized(lock) {
          guarded { runCatching { server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null) } }
          if (!execute) preparedWrites.remove(linkID)
        }
      }

      override fun onNotificationSent(device: BluetoothDevice, status: Int) {
        val linkID = linkIdOf(device) ?: return
        synchronized(lock) {
          if (!wantsToRun) return@synchronized
          // Android reports a status per notification but never says which bytes it belonged to, so a failed
          // one cannot be handed back to its sender the way iOS can refuse a frame up front. The gate opens
          // either way; a peer that stopped reading is closed by its own disconnect.
          writeWatchdog.settle(linkID)
          writeGate.onNotificationSent(linkID)
          retryDeadlines.remove(linkID)
          makeLinkWritable(linkID)
          drain(linkID)
          armWriteTick()
        }
      }

      override fun onServiceAdded(status: Int, service: BluetoothGattService) {
        synchronized(lock) {
          if (status != BluetoothGatt.GATT_SUCCESS || service.uuid != serviceUuid) return@synchronized
          servicePublished = true
          if (wantsToRun) startAdvertising()
        }
      }

      private fun linkIdOf(device: BluetoothDevice): String? =
        guarded { runCatching { device.address }.getOrNull() }?.let { peripheralLinkID(it) }
    }

  /**
   * A prepared (long) write arrives as offset chunks ending in a request that carries no value. Returns the
   * finished frame only at that final request and null until then, because forwarding the first chunk alone
   * would hand the engine half a packet — the same rule iOS' `didReceiveWrite` applies to a batch.
   */
  private fun accumulatePrepared(linkID: String, offset: Int, value: ByteArray?): ByteArray? {
    if (value == null) {
      val chunks = preparedWrites.remove(linkID) ?: return null
      val frame = ByteArray(chunks.values.sumOf { it.size })
      var at = 0
      for (chunk in chunks.values) {
        chunk.copyInto(frame, at)
        at += chunk.size
      }
      return frame
    }
    preparedWrites.getOrPut(linkID) { TreeMap() }[offset] = value
    return null
  }

  private val scanCallback =
    object : ScanCallback() {
      override fun onScanResult(callbackType: Int, result: ScanResult?) {
        if (result == null) return
        synchronized(lock) { didDiscover(result) }
      }

      override fun onBatchScanResults(results: MutableList<ScanResult>?) {
        results ?: return
        synchronized(lock) { results.forEach { didDiscover(it) } }
      }

      override fun onScanFailed(errorCode: Int) {
        synchronized(lock) {
          // A refused scan mode (`INTERNAL_ERROR`, `FEATURE_UNSUPPORTED`) is answered by asking for the
          // gentler rung next cycle. `SCAN_FAILED_OUT_OF_HARDWARE_RESOURCES` is NOT that: it is the
          // platform's 5-scans-per-30-seconds throttle, thrown at a duty cycle that runs two roles at
          // once. Demoting the mode there used to cost reception for no reason; what the throttle asks
          // for is a rest long enough to leave its window. `ALREADY_STARTED` just means a tick
          // overlapped ours.
          when (errorCode) {
            ScanCallback.SCAN_FAILED_INTERNAL_ERROR, ScanCallback.SCAN_FAILED_FEATURE_UNSUPPORTED ->
              if (scanModeIndex < scanModes.lastIndex) scanModeIndex++
          }
          scanRunning = false
          scanPhase = ScanPhase.PAUSED
          if (wantsToRun) {
            val rest =
              if (errorCode == ScanCallback.SCAN_FAILED_OUT_OF_HARDWARE_RESOURCES) {
                millisOf(config.scanOffDuration) * 3
              } else {
                millisOf(config.scanOffDuration)
              }
            armScanDuty(rest)
          }
        }
      }
    }

  private fun didDiscover(result: ScanResult) {
    if (!wantsToRun || !radioIsUsable()) return
    // Re-checked here although the scan is filtered: a scan response can carry only part of a service list,
    // and a dial spent on a stranger is a slot a neighbour did not get.
    val uuid = serviceUuid ?: return
    val advertised = guarded { result.scanRecord?.serviceUuids } ?: return
    if (advertised.none { it.uuid == uuid }) return
    val device = guarded { runCatching { result.device }.getOrNull() } ?: return
    val address = guarded { runCatching { device.address }.getOrNull() } ?: return
    val wakeNeeded = PopopxBlePowerMode.inBackground || PopopxBlePowerMode.screenOff
    val wasHighSpeed = nowMillis() < PopopxBlePowerMode.highSpeedUntilMillis
    PopopxBlePowerMode.noteNeighborDiscovered(nowMillis())
    if (wakeNeeded && !wasHighSpeed) {
      radioHandler?.post { synchronized(lock) { wakeHighSpeedRadio() } }
    }
    val linkID = centralLinkID(address)
    val rssi = result.rssi.coerceIn(Byte.MIN_VALUE.toInt(), Byte.MAX_VALUE.toInt()).toByte()
    if (links.link(linkID) != null) {
      links.recordRssi(rssi, linkID)
      return
    }
    // Over `maxCentralLinks`: keep nothing, spend nothing. The next duty cycle offers it again.
    if (!links.admitsCentralLink()) return
    beginDial(linkID, device)
  }

  companion object {
    private const val CENTRAL_PREFIX = "c:"
    private const val PERIPHERAL_PREFIX = "p:"

    /**
     * How long a link waits for the ATT MTU answer before it is handed over at the default budget.
     * One ATT round trip is milliseconds; this is the bound for a stack that never answers at all.
     */
    private const val MTU_SETTLE_MS = 1_500L

    /**
     * The retry window for a write the stack refused (or a notification it would not take), before the
     * backoff doubles. A full vendor queue drains in about a connection interval.
     */
    private const val WRITE_REFUSED_RETRY_MS = 250L

    /** Ceiling for the exponential write-refusal backoff. */
    private const val WRITE_RETRY_MAX_BACKOFF_MS = 4_000L

    /** Consecutive write failures before the link is torn down and dialed again. */
    private const val WRITE_RETRY_MAX_ATTEMPTS = 4

    /** Settle time before `discoverServices()`, so old vendor stacks no longer see it in the connect callback frame. */
    private const val SERVICE_DISCOVERY_DELAY_MS = 350L

    /** Watchdog for `discoverServices()`; expiry tears down the stale handle and re-dials with backoff. */
    private const val SERVICE_DISCOVERY_TIMEOUT_MS = 4_000L

    /** How long one advertising run is trusted before maintenance re-arms it (see `tickMaintenance`). */
    private const val ADVERTISE_REFRESH_MS = 120_000L

    /**
     * Inbound silence past which a central link is treated as black-holed and re-dialed. The engine
     * announces every `announceInterval` (4 s) from its maintenance tick (5 s), so a healthy link hears
     * from its peer at least that often; three missed heartbeats is well outside any jitter and still
     * well inside a user noticing a dead conversation.
     */
    private const val LINK_SILENCE_TIMEOUT_MS = 15_000L

    /** The Client Characteristic Configuration descriptor — the one a central writes to subscribe. */
    private val CLIENT_CHARACTERISTIC_CONFIG: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    private fun uuidOf(value: String): UUID? = runCatching { UUID.fromString(value) }.getOrNull()

    private fun millisOf(seconds: Double): Long = maxOf(0L, (seconds * 1000).toLong())
  }
}

/**
 * The platform's radio. A process without an application context, without Bluetooth, or without the
 * permissions yet reports its state and takes nothing, so the mesh UI shows a fact rather than throwing.
 */
actual fun popopxBLETransport(config: PopopxMeshConfig): PopopxBLETransporting {
  val context = AppContextProvider.getApplicationContext()
  val manager = context?.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
  return PopopxBLETransportAndroid(context, manager, config)
}
