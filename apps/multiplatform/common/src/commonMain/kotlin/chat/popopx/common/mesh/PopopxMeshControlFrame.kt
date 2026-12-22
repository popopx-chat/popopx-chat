package chat.popopx.common.mesh

/**
 * Single-token text frames — `PopopxMeshControlFrame` (PopopxMeshProtocol.swift:82-135). The prefix
 * is the whole protocol: everything after the first colon is the argument, and the argument may
 * itself contain colons, because an invite link does.
 */
sealed class PopopxMeshControlFrame(val text: String) {
  class PairingRequest(val inviteLink: String) : PopopxMeshControlFrame(PAIRING_REQUEST_PREFIX + inviteLink)

  class PairingAck(meshPublicKey: String) : PopopxMeshControlFrame(PAIRING_ACK_PREFIX + meshPublicKey)

  class DeliveryAck(val messageId: String) : PopopxMeshControlFrame(DELIVERY_ACK_PREFIX + messageId)

  /** Receipt from an online neighbour that already handed the sealed envelope to the SMP relay. */
  class BridgedAck(val messageId: String) : PopopxMeshControlFrame(BRIDGED_ACK_PREFIX + messageId)

  /** Anonymous blind-relay beacon registration (`PPXREV1_REG:`), carried Noise-encrypted. */
  class ReverseBeaconRegistration(val registrationPayload: String) :
    PopopxMeshControlFrame(REVERSE_BEACON_REGISTRATION_PREFIX + registrationPayload)

  /** Bridge answer carrying its one-time return delivery header (`PPXREV1_REG_ACK:`). */
  class ReverseBeaconGrant(val grantPayload: String) :
    PopopxMeshControlFrame(REVERSE_BEACON_GRANT_PREFIX + grantPayload)

  /** Bridge refusal of an anonymous registration (`PPXREV1_REG_NACK:`). */
  class ReverseBeaconNack(val nackPayload: String) :
    PopopxMeshControlFrame(REVERSE_BEACON_NACK_PREFIX + nackPayload)

  /** Canonical full mesh public key exchange (`PPXID1:`), wire key-only and lowercase. */
  class MeshIdentity(meshPublicKey: String) :
    PopopxMeshControlFrame(MESH_IDENTITY_PREFIX + meshPublicKey.trim().lowercase()) {
    val meshPublicKey: String = text.removePrefix(MESH_IDENTITY_PREFIX)
  }

  val messageType: PopopxMeshMessageType
    get() = when (this) {
      is PairingRequest -> PopopxMeshMessageType.PAIRING_REQUEST
      is PairingAck -> PopopxMeshMessageType.PAIRING_ACK
      is DeliveryAck -> PopopxMeshMessageType.DELIVERY_ACK
      is BridgedAck -> PopopxMeshMessageType.BRIDGED_ACK
      is ReverseBeaconRegistration -> PopopxMeshMessageType.REVERSE_BEACON_REGISTRATION
      is ReverseBeaconGrant -> PopopxMeshMessageType.REVERSE_BEACON_GRANT
      is ReverseBeaconNack -> PopopxMeshMessageType.REVERSE_BEACON_NACK
      is MeshIdentity -> PopopxMeshMessageType.MESH_IDENTITY
    }

  val payload: ByteArray get() = text.encodeToByteArray()

  // iOS' enum is Hashable, and the text carries both the case and its argument, so text alone is
  // the identity. Without this, two equal frames from two parses would compare unequal.
  override fun equals(other: Any?): Boolean = other is PopopxMeshControlFrame && text == other.text

  override fun hashCode(): Int = text.hashCode()

  override fun toString(): String = text

  companion object {
    const val PAIRING_REQUEST_PREFIX: String = "SYS_POPOPX_REQ:"
    const val PAIRING_ACK_PREFIX: String = "SYS_POPOPX_ACK:"
    const val DELIVERY_ACK_PREFIX: String = "BLE_ACK:"
    const val BRIDGED_ACK_PREFIX: String = "BRIDGED_ACK:"
    const val MESH_IDENTITY_PREFIX: String = "PPXID1:"
    const val REVERSE_BEACON_REGISTRATION_PREFIX: String =
      PopopxReverseMeshBridgeWire.REGISTRATION_PREFIX
    const val REVERSE_BEACON_GRANT_PREFIX: String =
      PopopxReverseMeshBridgeWire.GRANT_PREFIX
    const val REVERSE_BEACON_NACK_PREFIX: String =
      PopopxReverseMeshBridgeWire.NACK_PREFIX

    /**
     * An ACK id is ours (`PopopxMessageID`) and never longer, so this caps an attacker's string
     * before it reaches a dictionary key.
     */
    const val MAX_ARGUMENT_LENGTH: Int = 128
    const val MAX_REVERSE_REGISTRATION_ARGUMENT_LENGTH: Int =
      PopopxReverseMeshBridgeLimits.MAX_REGISTRATION_TEXT_BYTES
    const val MAX_REVERSE_GRANT_ARGUMENT_LENGTH: Int =
      PopopxReverseMeshBridgeLimits.MAX_GRANT_TEXT_BYTES
    const val MAX_REVERSE_NACK_ARGUMENT_LENGTH: Int =
      PopopxReverseMeshBridgeLimits.MAX_NACK_TEXT_BYTES

    /** nil for anything that is not one of the three frames, or whose argument is unusable. */
    fun of(text: String): PopopxMeshControlFrame? = when {
      text.startsWith(PAIRING_REQUEST_PREFIX) -> {
        val link = text.substring(PAIRING_REQUEST_PREFIX.length)
        if (link.isEmpty()) null else PairingRequest(link)
      }

      text.startsWith(PAIRING_ACK_PREFIX) -> {
        val key = text.substring(PAIRING_ACK_PREFIX.length)
        if (key.isMeshPublicKey()) PairingAck(key) else null
      }

      text.startsWith(DELIVERY_ACK_PREFIX) -> {
        val id = text.substring(DELIVERY_ACK_PREFIX.length)
        if (id.isEmpty() || id.length > MAX_ARGUMENT_LENGTH) null else DeliveryAck(id)
      }

      text.startsWith(BRIDGED_ACK_PREFIX) -> {
        val id = text.substring(BRIDGED_ACK_PREFIX.length)
        if (id.isEmpty() || id.length > MAX_ARGUMENT_LENGTH) null else BridgedAck(id)
      }

      text.startsWith(MESH_IDENTITY_PREFIX) -> {
        val key = text.substring(MESH_IDENTITY_PREFIX.length)
        if (key.isMeshPublicKey()) MeshIdentity(key) else null
      }

      text.startsWith(REVERSE_BEACON_REGISTRATION_PREFIX) -> {
        val payload = text.substring(REVERSE_BEACON_REGISTRATION_PREFIX.length)
        if (payload.isEmpty() ||
          payload.encodeToByteArray().size > MAX_REVERSE_REGISTRATION_ARGUMENT_LENGTH
        ) null else ReverseBeaconRegistration(payload)
      }

      text.startsWith(REVERSE_BEACON_GRANT_PREFIX) -> {
        val payload = text.substring(REVERSE_BEACON_GRANT_PREFIX.length)
        if (payload.isEmpty() ||
          payload.encodeToByteArray().size > MAX_REVERSE_GRANT_ARGUMENT_LENGTH
        ) null else ReverseBeaconGrant(payload)
      }

      text.startsWith(REVERSE_BEACON_NACK_PREFIX) -> {
        val payload = text.substring(REVERSE_BEACON_NACK_PREFIX.length)
        if (payload.isEmpty() ||
          payload.encodeToByteArray().size > MAX_REVERSE_NACK_ARGUMENT_LENGTH
        ) null else ReverseBeaconNack(payload)
      }

      else -> null
    }
  }
}
