package chat.popopx.common.mesh

object PopopxCrossCarrierWire {
  const val PREFIX: String = "PPXMTRX1:"

  fun isCarrier(text: String): Boolean = text.trim().startsWith(PREFIX)
}

interface PopopxCrossCarrierEngineListener {
  suspend fun onCrossCarrier(
    senderMeshPublicKeyHex: String,
    envelopeId: String,
    carrierText: String,
    hopCount: Int,
  ): Boolean
}
