package chat.popopx.common.meshtastic

import chat.popopx.common.mesh.PopopxMeshSecretStoring
import chat.popopx.meshtastic.BleToLoRaBridgeState
import chat.popopx.meshtastic.CrossTransportEnvelope
import chat.popopx.meshtastic.CrossTransportLimits
import chat.popopx.meshtastic.CrossTransportReceiptStage
import chat.popopx.meshtastic.CrossTransportReceiptTracker
import chat.popopx.meshtastic.CrossTransportRouteStorage
import chat.popopx.meshtastic.CrossTransportSmpDownlinkSource
import chat.popopx.meshtastic.CrossTransportSmpDownlinkItem
import chat.popopx.meshtastic.MeshtasticBytes
import chat.popopx.meshtastic.MeshtasticLimits
import chat.popopx.meshtastic.SmpGatewayBridgeState

object PopopxCrossTransportReceipts {
  val tracker: CrossTransportReceiptTracker = CrossTransportReceiptTracker()

  fun mark(
    msgUuid: ByteArray,
    messageId: String? = null,
    stage: CrossTransportReceiptStage,
  ): Boolean = tracker.mark(msgUuid, messageId, stage)

  fun mark(
    msgUuidOrMessageId: String,
    stage: CrossTransportReceiptStage,
    extraAliases: List<String> = emptyList(),
  ): Boolean = tracker.mark(msgUuidOrMessageId, stage, extraAliases)

  fun stageFor(key: String): CrossTransportReceiptStage? = tracker.stageFor(key)

  fun snapshot(): Map<String, CrossTransportReceiptStage> = tracker.snapshot()

  fun clear() = tracker.clear()
}

object PopopxCrossRouteSecretKeys {
  const val SERVICE: String = "chat.popopx.meshtastic.crossroutes"
  const val ACCOUNT_PREFIX: String = "routes.v1"
}

class PopopxSecretCrossTransportRouteStorage(
  private val secrets: PopopxMeshSecretStoring,
) : CrossTransportRouteStorage {
  override fun read(name: String): ByteArray? {
    if (name.isBlank()) return null
    return secrets.data(PopopxCrossRouteSecretKeys.SERVICE, accountFor(name))
  }

  override fun write(name: String, data: ByteArray): Boolean {
    if (name.isBlank()) return false
    return secrets.set(data, PopopxCrossRouteSecretKeys.SERVICE, accountFor(name))
  }

  private fun accountFor(name: String): String =
    PopopxCrossRouteSecretKeys.ACCOUNT_PREFIX + "." + name.trim().lowercase()
}

object EmptyCrossTransportSmpDownlinkSource : CrossTransportSmpDownlinkSource {
  override suspend fun pollDownlink(
    registeredRoutes: Set<String>,
    nowMs: Long,
  ): List<CrossTransportSmpDownlinkItem> = emptyList()
}

data class PopopxCrossTransportState(
  val bridgeEnabled: Boolean = false,
  val bleBridge: BleToLoRaBridgeState = BleToLoRaBridgeState(),
  val smpGateway: SmpGatewayBridgeState = SmpGatewayBridgeState(),
  val nearbyBridgeAvailable: Boolean = false,
  val nearbyBridgeMeshKeyHex: String? = null,
  val directOfflineBridgeActive: Boolean = false,
  val byteLimit: Int = MeshtasticLimits.MAX_TEXT_UTF8_BYTES,
  val lastPresenceBeaconAtMs: Long = 0L,
) {
  val byteLimitIsCrossBridge: Boolean
    get() = byteLimit == CrossTransportLimits.MAX_BRIDGE_TEXT_UTF8_BYTES

  val needsCrossHint: Boolean
    get() = directOfflineBridgeActive
}

data class PopopxCrossUplink(
  val messageId: String,
  val msgUuid: ByteArray,
  val aEphemeralTag: ByteArray,
  val targetRouteHash: ByteArray,
  val rawEnvelope: ByteArray,
  val carrierText: String,
  val targetBridgeMeshKeyHex: String,
) {
  val msgUuidHex: String get() = MeshtasticBytes.bytesToHex(msgUuid)
  val aEphemeralTagHex: String get() = MeshtasticBytes.bytesToHex(aEphemeralTag)
  val targetRouteHashHex: String get() = MeshtasticBytes.bytesToHex(targetRouteHash)
}

internal fun PopopxCrossUplink.asEnvelope(): CrossTransportEnvelope? =
  chat.popopx.meshtastic.CrossTransportEnvelopeCodec.decode(rawEnvelope)
