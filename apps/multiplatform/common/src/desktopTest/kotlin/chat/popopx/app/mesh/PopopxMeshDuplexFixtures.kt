package chat.popopx.app.mesh

import chat.popopx.common.mesh.PopopxBLELink
import chat.popopx.common.mesh.PopopxBLETransportDelegate
import chat.popopx.common.mesh.PopopxBLETransporting
import chat.popopx.common.mesh.PopopxBluetoothState
import chat.popopx.common.mesh.PopopxMeshBody
import chat.popopx.common.mesh.PopopxMeshControlFrame
import chat.popopx.common.mesh.PopopxMeshEvent
import chat.popopx.common.mesh.PopopxMeshPacket
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.withTimeout

/** In-memory symmetric BLE link used by the multi-engine mesh tests. */
internal class DuplexMeshWire(
  private val linkID: String = "wire",
  mtu: Int = 512,
) : PopopxBLETransporting {
  var peer: DuplexMeshWire? = null
  private val links = mutableListOf(meshLink(linkID, mtu = mtu))
  private var delegate: PopopxBLETransportDelegate? = null
  val sent: MutableList<Pair<ByteArray, String>> = CopyOnWriteArrayList()

  override fun state(): PopopxBluetoothState = PopopxBluetoothState.POWERED_ON
  override fun links(): List<PopopxBLELink> = links.toList()
  override fun setDelegate(delegate: PopopxBLETransportDelegate?) {
    this.delegate = delegate
  }

  override fun start() = Unit
  override fun stop() = Unit

  override fun send(data: ByteArray, linkID: String): Boolean {
    sent += data.copyOf() to linkID
    peer?.delegate?.didReceive(data.copyOf(), linkID)
    return true
  }

  override fun notifySubscribers(data: ByteArray) {
    peer?.delegate?.didReceive(data.copyOf(), linkID)
  }

  override fun connect(linkID: String) = Unit
  override fun disconnect(linkID: String) = Unit

  fun packets(): List<PopopxMeshPacket> = sent.mapNotNull { PopopxMeshPacket.decode(it.first) }
}

internal suspend fun awaitMeshText(events: EventLog, text: String): PopopxMeshEvent.Inbound =
  withTimeout(5_000) {
    while (true) {
      val event = events.channel.receive()
      if (event is PopopxMeshEvent.Inbound && (event.inbound.body as? PopopxMeshBody.Text)?.text == text) {
        return@withTimeout event
      }
    }
    error("unreachable")
  }

internal suspend fun awaitMeshControl(
  events: EventLog,
  predicate: (PopopxMeshControlFrame) -> Boolean,
): PopopxMeshControlFrame = withTimeout(5_000) {
  while (true) {
    val event = events.channel.receive()
    if (event is PopopxMeshEvent.Inbound) {
      val frame = (event.inbound.body as? PopopxMeshBody.Control)?.frame
      if (frame != null && predicate(frame)) return@withTimeout frame
    }
  }
  error("unreachable")
}
