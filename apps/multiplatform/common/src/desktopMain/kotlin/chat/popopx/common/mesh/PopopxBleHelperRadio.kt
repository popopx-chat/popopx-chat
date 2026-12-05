package chat.popopx.common.mesh

import chat.popopx.common.platform.Log
import chat.popopx.common.platform.TAG
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.BufferedReader
import java.io.File
import java.util.Base64

/**
 * The desktop radio, spoken to a Swift CoreBluetooth helper over JSON lines.
 *
 * `apps/multiplatform/desktop/src/macos/BleHelper/main.swift` owns the two CB managers and the
 * threading rules AppKit/IOBluetooth impose; this class owns what the JVM side owns on iOS'
 * `PopopxBLETransport.swift`: the [PopopxBLELinkTable], the send/drain/backpressure path, and the
 * translation of radio facts into [PopopxBLETransportDelegate] calls.
 *
 * The split is deliberate. CoreBluetooth is not callable from the JVM, so the helper is a process
 * rather than a library; everything decision-shaped (queueing, MTU arithmetic, admission) stays here
 * because it is already covered by desktopTests and must behave identically to iOS.
 *
 * Threading: the helper's stdout reader thread is the only source of inbound events, and the link
 * table is internally synchronized, so events and sends may interleave the way the engine's calls and
 * a radio callback interleave on iOS' serial queue. Delegate calls therefore arrive off the engine's
 * dispatcher; [PopopxMeshEngine] already answers them with `scope.launch`, which is what iOS' delegate
 * hopping buys it.
 */
class PopopxBleHelperRadio(
  private val helperPath: String,
  config: PopopxMeshConfig = PopopxMeshConfig.default,
) : PopopxBLETransporting, PopopxBLEQueueReporting {
  private val table = PopopxBLELinkTable(
    maxCentralLinks = config.maxCentralLinks,
    maxMTU = config.maxMTU,
  )

  @Volatile private var delegate: PopopxBLETransportDelegate? = null
  @Volatile private var radioState: PopopxBluetoothState = PopopxBluetoothState.UNKNOWN
  @Volatile private var reportedState: PopopxBluetoothState = PopopxBluetoothState.UNKNOWN
  @Volatile private var wantsToRun = false

  private val lifecycle = Any()
  private val writerLock = Any()
  private val json = Json { ignoreUnknownKeys = true }
  private var process: Process? = null
  private var readerThread: Thread? = null

  override fun state(): PopopxBluetoothState = radioState

  override fun queuedFrameCount(): Int = table.queueDepth

  override fun inFlightFrameCount(): Int = table.framesInFlight

  override fun links(): List<PopopxBLELink> = table.links

  override fun setDelegate(delegate: PopopxBLETransportDelegate?) {
    this.delegate = delegate
  }

  override fun start() {
    synchronized(lifecycle) {
      if (wantsToRun) return
      wantsToRun = true
      if (process != null) return
      if (!File(helperPath).canExecute()) {
        radioState = PopopxBluetoothState.UNSUPPORTED
        publishState()
        return
      }
      val started = runCatching {
        ProcessBuilder(helperPath).redirectErrorStream(false).start()
      }.getOrElse {
        Log.e(TAG, "PopopxBleHelperRadio: cannot launch helper: ${it.message}")
        null
      }
      if (started == null) {
        radioState = PopopxBluetoothState.POWERED_OFF
        publishState()
        return
      }
      process = started
      startStderrReader(started)
      readerThread = Thread({ readLoop(started) }, "popopx-ble-helper").apply {
        isDaemon = true
        start()
      }
      writeCommand(buildJsonObject { put("cmd", "start") })
    }
  }

  override fun stop() {
    synchronized(lifecycle) {
      if (!wantsToRun && process == null) return
      wantsToRun = false
      val running = process
      if (running != null) {
        writeCommand(buildJsonObject { put("cmd", "quit") })
        runCatching { running.waitFor(1, java.util.concurrent.TimeUnit.SECONDS) }
          .onFailure { running.destroy() }
        if (running.isAlive) running.destroy()
        runCatching { running.inputStream.close() }
        runCatching { running.outputStream.close() }
        process = null
      }
      // iOS' shutDown reports every held link with a nil error: the stop itself is the attribution.
      dropAllLinks(error = null)
    }
  }

  override fun send(data: ByteArray, linkID: String): Boolean {
    if (!wantsToRun) {
      fail(data, linkID, PopopxBLETransportError.RadioOff)
      return false
    }
    return when (val decision = table.requestSend(data, linkID)) {
      is PopopxBLELinkTable.SendDecision.Rejected -> {
        fail(data, linkID, decision.error)
        false
      }
      PopopxBLELinkTable.SendDecision.Queued -> true
      is PopopxBLELinkTable.SendDecision.Transmit -> putOnRadio(decision.frame, linkID)
    }
  }

  override fun notifySubscribers(data: ByteArray) {
    if (!wantsToRun) return
    // Delivered link by link, as iOS does, so one slow subscriber parks its own frame instead of
    // letting a single radio call decide that the whole flood was sent.
    for (link in table.links) {
      if (!link.isCentralRole) send(data, link.linkID)
    }
  }

  override fun connect(linkID: String) {
    if (!wantsToRun) return
    if (table.link(linkID)?.canSend == true) return
    writeCommand(buildJsonObject {
      put("cmd", "connect")
      put("link", linkID)
    })
  }

  override fun disconnect(linkID: String) {
    if (table.link(linkID) == null) return
    if (!wantsToRun || process == null) {
      closeLocally(linkID, null)
      return
    }
    // The helper answers with its own close event for either role; reporting a close here as well
    // would double-close a bearer the radio has not released yet.
    writeCommand(buildJsonObject {
      put("cmd", "disconnect")
      put("link", linkID)
    })
  }

  // MARK: - Process plumbing

  private fun startStderrReader(running: Process) {
    Thread({
      runCatching {
        BufferedReader(running.errorStream.reader()).useLines { lines ->
          lines.forEach { Log.d(TAG, "BleHelper: $it") }
        }
      }
    }, "popopx-ble-helper-err").apply {
      isDaemon = true
      start()
    }
  }

  private fun readLoop(running: Process) {
    val reader = BufferedReader(running.inputStream.reader())
    try {
      while (true) {
        val line = reader.readLine() ?: break
        if (line.isBlank()) continue
        runCatching { handleEvent(line) }
          .onFailure { Log.e(TAG, "PopopxBleHelperRadio: bad event: ${it.message}") }
      }
    } catch (e: Exception) {
      // Stream closed by stop(); nothing to report on top of the teardown that closed it.
    } finally {
      onHelperExited(running)
    }
  }

  /** A helper that died mid-run takes its links with it, exactly as a radio that powered down. */
  private fun onHelperExited(running: Process) {
    synchronized(lifecycle) {
      if (process !== running) return
      process = null
      readerThread = null
      if (!wantsToRun) return
      wantsToRun = false
      Log.e(TAG, "PopopxBleHelperRadio: helper exited while running")
      radioState = PopopxBluetoothState.POWERED_OFF
      publishState()
      dropAllLinks(PopopxBLETransportError.RadioOff)
    }
  }

  private fun writeCommand(command: kotlinx.serialization.json.JsonObject): Boolean {
    synchronized(writerLock) {
      val running = process ?: return false
      return runCatching {
        running.outputStream.write((command.toString() + "\n").toByteArray())
        running.outputStream.flush()
        true
      }.getOrElse {
        Log.e(TAG, "PopopxBleHelperRadio: write failed: ${it.message}")
        false
      }
    }
  }

  // MARK: - Inbound events

  private fun handleEvent(line: String) {
    val event = json.parseToJsonElement(line).jsonObject
    val kind = event["ev"]?.jsonPrimitive?.contentOrNull ?: return
    if (!wantsToRun) return
    when (kind) {
      "state" -> onState(event["state"]?.jsonPrimitive?.contentOrNull)
      "open" -> {
        val linkID = event["link"]?.jsonPrimitive?.contentOrNull ?: return
        val central = event["central"]?.jsonPrimitive?.contentOrNull.toBoolean()
        val rssi = event["rssi"]?.jsonPrimitive?.intOrNull?.toByte()
        val link = table.open(linkID, isCentralRole = central, rssi = rssi)
        table.markHandshakePending(linkID)
        delegate?.didOpen(link)
      }
      "writable" -> {
        val linkID = event["link"]?.jsonPrimitive?.contentOrNull ?: return
        val budget = event["budget"]?.jsonPrimitive?.intOrNull
        if (budget != null && budget > 0) table.recordWriteBudget(budget, linkID)
        table.completeHandshake(linkID)
        table.setCanSend(true, linkID)?.let { delegate?.didBecomeWritable(it) }
        drain(linkID)
      }
      "notWritable" -> {
        val linkID = event["link"]?.jsonPrimitive?.contentOrNull ?: return
        table.setCanSend(false, linkID)
      }
      "busy" -> {
        val linkID = event["link"]?.jsonPrimitive?.contentOrNull ?: return
        val frame = decodeFrame(event["data"]?.jsonPrimitive?.contentOrNull) ?: return
        if (!table.returnFrame(frame, linkID)) {
          delegate?.didFailToSend(frame, linkID, PopopxBLETransportError.WriteQueueFull(linkID))
        }
        table.setCanSend(false, linkID)
      }
      "close" -> {
        val linkID = event["link"]?.jsonPrimitive?.contentOrNull ?: return
        closeLocally(linkID, errorFor(event["error"]?.jsonPrimitive?.contentOrNull, linkID))
      }
      "recv" -> {
        val linkID = event["link"]?.jsonPrimitive?.contentOrNull ?: return
        val data = decodeFrame(event["data"]?.jsonPrimitive?.contentOrNull) ?: return
        if (data.isEmpty() || table.link(linkID) == null) return
        delegate?.didReceive(data, linkID)
      }
      "sendfail" -> {
        val linkID = event["link"]?.jsonPrimitive?.contentOrNull ?: return
        val frame = decodeFrame(event["data"]?.jsonPrimitive?.contentOrNull) ?: return
        table.abandonFrame(linkID)
        delegate?.didFailToSend(frame, linkID, errorFor(event["error"]?.jsonPrimitive?.contentOrNull, linkID))
      }
    }
  }

  private fun onState(name: String?) {
    val state = when (name) {
      "poweredOn" -> PopopxBluetoothState.POWERED_ON
      "poweredOff" -> PopopxBluetoothState.POWERED_OFF
      "unauthorized" -> PopopxBluetoothState.UNAUTHORIZED
      "resetting" -> PopopxBluetoothState.RESETTING
      "unsupported" -> PopopxBluetoothState.UNSUPPORTED
      else -> PopopxBluetoothState.UNKNOWN
    }
    radioState = state
    publishState()
    // Same four states iOS tears down on; `.unknown` says nothing about the links either way.
    if (state == PopopxBluetoothState.POWERED_OFF ||
      state == PopopxBluetoothState.UNAUTHORIZED ||
      state == PopopxBluetoothState.RESETTING ||
      state == PopopxBluetoothState.UNSUPPORTED
    ) {
      dropAllLinks(PopopxBLETransportError.RadioOff)
    }
  }

  private fun publishState() {
    val state = radioState
    if (state == reportedState) return
    reportedState = state
    delegate?.didUpdateState(state)
  }

  // MARK: - Sending

  private fun putOnRadio(frame: ByteArray, linkID: String): Boolean {
    val link = table.link(linkID)
    if (link == null) {
      table.abandonFrame(linkID)
      fail(frame, linkID, PopopxBLETransportError.LinkNotFound(linkID))
      return false
    }
    val sent = writeCommand(buildJsonObject {
      put("cmd", "send")
      put("link", linkID)
      put("data", Base64.getEncoder().encodeToString(frame))
    })
    if (!sent) {
      // Connected but the helper is gone: fail the frame instead of parking it where nothing drains.
      table.abandonFrame(linkID)
      fail(frame, linkID, PopopxBLETransportError.RadioOff)
      return false
    }
    return true
  }

  /**
   * Empties a link's queue while the gate is open. Stops by itself three ways: the queue runs dry, a
   * write reports the gate shut, or the link goes away underneath us.
   */
  private fun drain(linkID: String) {
    while (wantsToRun) {
      val frame = table.nextPendingFrame(linkID) ?: return
      if (!putOnRadio(frame, linkID)) return
      if (table.link(linkID)?.canSend != true) return
    }
  }

  private fun fail(data: ByteArray, linkID: String, error: Exception?) {
    delegate?.didFailToSend(data, linkID, error)
  }

  // MARK: - Teardown

  private fun closeLocally(linkID: String, error: Exception?) {
    val outcome = table.close(linkID) ?: return
    for (frame in outcome.droppedQueuedFrames) {
      delegate?.didFailToSend(frame, linkID, error)
    }
    delegate?.didClose(linkID, error)
  }

  private fun dropAllLinks(error: Exception?) {
    for (outcome in table.closeAll()) {
      for (frame in outcome.droppedQueuedFrames) {
        delegate?.didFailToSend(frame, outcome.link.linkID, error)
      }
      delegate?.didClose(outcome.link.linkID, error)
    }
  }

  // MARK: - Decoding

  private fun decodeFrame(text: String?): ByteArray? = try {
    if (text == null) null else Base64.getDecoder().decode(text)
  } catch (e: IllegalArgumentException) {
    null
  }

  private fun errorFor(name: String?, linkID: String): Exception? = when (name) {
    null, "" -> null
    "radioOff" -> PopopxBLETransportError.RadioOff
    "unauthorized" -> PopopxBLETransportError.Unauthorized
    else -> PopopxBLETransportError.LinkNotFound(linkID)
  }
}
