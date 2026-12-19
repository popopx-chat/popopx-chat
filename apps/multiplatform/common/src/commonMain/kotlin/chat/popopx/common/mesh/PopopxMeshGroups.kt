package chat.popopx.common.mesh

import chat.popopx.common.crypto.AEAD_TAG_BYTES
import chat.popopx.common.crypto.ed25519KeyPair
import chat.popopx.common.crypto.ed25519PublicKey
import chat.popopx.common.crypto.ed25519Sign
import chat.popopx.common.crypto.ed25519Verify
import chat.popopx.common.crypto.chacha20Poly1305Open
import chat.popopx.common.crypto.chacha20Poly1305Seal
import chat.popopx.common.crypto.randomBytes
import chat.popopx.common.crypto.sha256
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.channels.Channel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Offline encrypted groups for Cabin — the Kotlin side of
 * `apps/ios/PopopxMeshKit/Sources/PopopxMeshKit/Groups/`. The wire formats match iOS byte for byte:
 * a signed roster state (TLV), and group messages sealed with ChaCha20-Poly1305 under the epoch key
 * and signed by the sender's Ed25519 group key.
 */
class PopopxMeshGroupMember(
  val meshPublicKeyHex: String,
  val signingPublicKeyHex: String,
  val nickname: String,
) {
  val fingerprint: String get() = meshPublicKeyHex.take(12)

  override fun equals(other: Any?): Boolean =
    other is PopopxMeshGroupMember &&
      meshPublicKeyHex == other.meshPublicKeyHex &&
      signingPublicKeyHex == other.signingPublicKeyHex &&
      nickname == other.nickname

  override fun hashCode(): Int = arrayOf(meshPublicKeyHex, signingPublicKeyHex, nickname).hashCode()

  override fun toString(): String = "Member(${meshPublicKeyHex.take(8)}, $nickname)"
}

class PopopxMeshGroup(
  val id: ByteArray,
  val name: String,
  val epoch: Long,
  val creatorMeshPublicKeyHex: String,
  val members: List<PopopxMeshGroupMember>,
  /** The last creator-signed state blob, used to hand out an offline credential. */
  val signedState: ByteArray? = null,
) {
  val idHex: String get() = id.meshHex()
  val memberCount: Int get() = members.size

  fun member(meshHex: String): PopopxMeshGroupMember? =
    members.firstOrNull { it.meshPublicKeyHex == meshHex.lowercase() }

  fun isCreator(meshHex: String): Boolean = creatorMeshPublicKeyHex == meshHex.lowercase()

  override fun equals(other: Any?): Boolean =
    other is PopopxMeshGroup &&
      id.contentEquals(other.id) &&
      name == other.name &&
      epoch == other.epoch &&
      creatorMeshPublicKeyHex == other.creatorMeshPublicKeyHex &&
      members == other.members &&
      ((signedState == null && other.signedState == null) ||
        (signedState != null && other.signedState != null && signedState.contentEquals(other.signedState)))

  override fun hashCode(): Int {
    var result = id.contentHashCode()
    result = 31 * result + name.hashCode()
    result = 31 * result + epoch.hashCode()
    result = 31 * result + creatorMeshPublicKeyHex.hashCode()
    result = 31 * result + members.hashCode()
    result = 31 * result + (signedState?.contentHashCode() ?: 0)
    return result
  }
}

class PopopxMeshGroupMessage(
  val id: String,
  val groupIDHex: String,
  val senderMeshPublicKeyHex: String,
  val senderNickname: String,
  val text: String,
  val sentAtMillis: Long,
  val hopCount: Int,
  val isLocal: Boolean,
)

sealed class PopopxMeshGroupEvent {
  class Changed(val group: PopopxMeshGroup) : PopopxMeshGroupEvent()
  class Removed(val groupIDHex: String) : PopopxMeshGroupEvent()
  class Message(val message: PopopxMeshGroupMessage) : PopopxMeshGroupEvent()
  class StateRefused(val groupIDHex: String, val reason: String) : PopopxMeshGroupEvent()
}

class PopopxMeshGroupEventHub {
  private val lock = Any()
  private var nextID = 0L
  private val subscriptions = HashMap<Long, Channel<PopopxMeshGroupEvent>>()

  fun subscribe(): Channel<PopopxMeshGroupEvent> {
    val channel = Channel<PopopxMeshGroupEvent>(Channel.UNLIMITED)
    val id: Long
    synchronized(lock) {
      id = nextID++
      subscriptions[id] = channel
    }
    channel.invokeOnClose {
      val removed = synchronized(lock) { subscriptions.remove(id) }
      removed?.close()
    }
    return channel
  }

  fun publish(event: PopopxMeshGroupEvent) {
    for (channel in synchronized(lock) { subscriptions.values.toList() }) channel.trySend(event)
  }

  companion object {
    val shared: PopopxMeshGroupEventHub = PopopxMeshGroupEventHub()
  }
}

object PopopxMeshGroupProtocol {
  const val SIGNING_SERVICE: String = "chat.popopx.mesh.groups"
  const val SIGNING_ACCOUNT: String = "group-signing-key"
  const val KEY_ACCOUNT_PREFIX: String = "groupKey-"
  const val CREDENTIAL_PREFIX: String = "popopx-group:v1:"
  const val MAX_ROSTER: Int = 16
  const val MAX_NAME_CODE_POINTS: Int = 40
  const val MAX_NICKNAME_LENGTH: Int = 64
  const val MAX_MESSAGE_CODE_POINTS: Int = 512
  const val MAX_TIMELINE: Int = 500
  const val SIGNING_DOMAIN: String = "popopx-group-v1"
  const val MESSAGE_SIGNING_DOMAIN: String = "popopx-group-msg-v1"
  const val GROUP_ID_BYTES: Int = 16
  const val GROUP_KEY_BYTES: Int = 32
  const val SIGNATURE_BYTES: Int = 64

  fun codePoints(text: String): Int = text.codePointCount(0, text.length)

  fun trimName(name: String): String {
    val trimmed = name.trim()
    require(trimmed.isNotEmpty()) { "group name is empty" }
    require(codePoints(trimmed) <= MAX_NAME_CODE_POINTS) { "group name too long" }
    return trimmed
  }

  fun trimNickname(nickname: String): String {
    val trimmed = nickname.trim()
    if (trimmed.isEmpty()) return ""
    require(codePoints(trimmed) <= MAX_NICKNAME_LENGTH && trimmed.encodeToByteArray().size <= 255) {
      "group nickname too long"
    }
    return trimmed
  }

  fun encodeTlv(fields: List<Pair<Int, ByteArray>>): ByteArray {
    val out = ByteArrayOutputStream()
    for ((type, value) in fields) {
      require(type in 0..255 && value.size <= 0xFFFF) { "TLV field out of range" }
      out.write(type)
      out.write((value.size ushr 8) and 0xFF)
      out.write(value.size and 0xFF)
      out.write(value)
    }
    return out.toByteArray()
  }

  fun decodeTlv(data: ByteArray): List<Pair<Int, ByteArray>>? {
    val fields = ArrayList<Pair<Int, ByteArray>>()
    var index = 0
    while (index < data.size) {
      if (index + 3 > data.size) return null
      val type = data[index].toInt() and 0xFF
      val length = ((data[index + 1].toInt() and 0xFF) shl 8) or (data[index + 2].toInt() and 0xFF)
      index += 3
      if (index + length > data.size) return null
      fields += type to data.copyOfRange(index, index + length)
      index += length
    }
    return fields
  }

  fun u32(value: Long): ByteArray = byteArrayOf(
    ((value ushr 24) and 0xFF).toByte(),
    ((value ushr 16) and 0xFF).toByte(),
    ((value ushr 8) and 0xFF).toByte(),
    (value and 0xFF).toByte(),
  )

  fun u64(value: Long): ByteArray {
    val out = ByteArray(8)
    var remaining = value
    for (i in 7 downTo 0) {
      out[i] = (remaining and 0xFF).toByte()
      remaining = remaining ushr 8
    }
    return out
  }

  fun readU32(bytes: ByteArray, offset: Int = 0): Long {
    var value = 0L
    for (i in 0 until 4) value = (value shl 8) or (bytes[offset + i].toLong() and 0xFF)
    return value
  }

  fun readU64(bytes: ByteArray, offset: Int = 0): Long {
    var value = 0L
    for (i in 0 until 8) value = (value shl 8) or (bytes[offset + i].toLong() and 0xFF)
    return value
  }

  fun rosterBlob(members: List<PopopxMeshGroupMember>): ByteArray {
    val out = ByteArrayOutputStream()
    out.write(members.size and 0xFF)
    for (member in members) {
      val mesh = member.meshPublicKeyHex.meshHexToBytes() ?: error("bad mesh key in roster")
      val signing = member.signingPublicKeyHex.meshHexToBytes() ?: error("bad signing key in roster")
      val nickname = member.nickname.encodeToByteArray()
      require(mesh.size == 32 && signing.size == 32 && nickname.size <= 255) { "bad roster member" }
      out.write(mesh)
      out.write(signing)
      out.write(nickname.size and 0xFF)
      out.write(nickname)
    }
    return out.toByteArray()
  }

  fun decodeRoster(blob: ByteArray): List<PopopxMeshGroupMember>? {
    if (blob.isEmpty()) return null
    val count = blob[0].toInt() and 0xFF
    if (count == 0 || count > MAX_ROSTER) return null
    var index = 1
    val members = ArrayList<PopopxMeshGroupMember>()
    repeat(count) {
      if (index + 65 > blob.size) return null
      val mesh = blob.copyOfRange(index, index + 32)
      val signing = blob.copyOfRange(index + 32, index + 64)
      val nicknameLength = blob[index + 64].toInt() and 0xFF
      index += 65
      if (index + nicknameLength > blob.size) return null
      val nickname = blob.copyOfRange(index, index + nicknameLength).decodeToString()
      index += nicknameLength
      members += PopopxMeshGroupMember(mesh.meshHex(), signing.meshHex(), nickname)
    }
    if (index != blob.size) return null
    return members
  }

  fun signedStateContent(
    groupID: ByteArray,
    name: String,
    groupKey: ByteArray,
    epoch: Long,
    rosterBlob: ByteArray,
  ): ByteArray {
    val out = ByteArrayOutputStream()
    out.write(SIGNING_DOMAIN.encodeToByteArray())
    out.write(groupID)
    out.write(u32(epoch))
    out.write(sha256(groupKey))
    out.write(sha256(rosterBlob))
    out.write(sha256(name.encodeToByteArray()))
    return out.toByteArray()
  }
}

class PopopxMeshGroupStatePayload(
  val groupID: ByteArray,
  val name: String,
  val groupKey: ByteArray,
  val epoch: Long,
  val members: List<PopopxMeshGroupMember>,
  val creatorMeshPublicKeyHex: String,
  val signature: ByteArray,
) {
  val groupIDHex: String get() = groupID.meshHex()

  fun encoded(): ByteArray {
    val roster = PopopxMeshGroupProtocol.rosterBlob(members)
    return PopopxMeshGroupProtocol.encodeTlv(
      listOf(
        1 to groupID,
        2 to name.encodeToByteArray(),
        3 to groupKey,
        4 to PopopxMeshGroupProtocol.u32(epoch),
        5 to roster,
        6 to (creatorMeshPublicKeyHex.meshHexToBytes() ?: error("bad creator key")),
        7 to signature,
      )
    )
  }

  fun verify(): Boolean {
    if (groupID.size != PopopxMeshGroupProtocol.GROUP_ID_BYTES) return false
    if (groupKey.size != PopopxMeshGroupProtocol.GROUP_KEY_BYTES) return false
    if (signature.size != PopopxMeshGroupProtocol.SIGNATURE_BYTES) return false
    if (PopopxMeshGroupProtocol.codePoints(name) !in 1..PopopxMeshGroupProtocol.MAX_NAME_CODE_POINTS) return false
    if (members.isEmpty() || members.size > PopopxMeshGroupProtocol.MAX_ROSTER) return false
    if (members.any { it.meshPublicKeyHex.length != 64 || it.signingPublicKeyHex.length != 64 }) return false
    val creator = members.firstOrNull { it.meshPublicKeyHex == creatorMeshPublicKeyHex } ?: return false
    val creatorKey = creator.signingPublicKeyHex.meshHexToBytes() ?: return false
    val content = PopopxMeshGroupProtocol.signedStateContent(
      groupID, name, groupKey, epoch, PopopxMeshGroupProtocol.rosterBlob(members),
    )
    return ed25519Verify(creatorKey, content, signature)
  }

  companion object {
    fun decode(blob: ByteArray): PopopxMeshGroupStatePayload? {
      val tlv = PopopxMeshGroupProtocol.decodeTlv(blob) ?: return null
      var groupID: ByteArray? = null
      var name: String? = null
      var key: ByteArray? = null
      var epoch: Long? = null
      var roster: List<PopopxMeshGroupMember>? = null
      var creator: ByteArray? = null
      var signature: ByteArray? = null
      for ((type, value) in tlv) {
        when (type) {
          1 -> if (groupID == null && value.size == PopopxMeshGroupProtocol.GROUP_ID_BYTES) groupID = value
          2 -> if (name == null) name = value.decodeToString()
          3 -> if (key == null && value.size == PopopxMeshGroupProtocol.GROUP_KEY_BYTES) key = value
          4 -> if (epoch == null && value.size == 4) epoch = PopopxMeshGroupProtocol.readU32(value)
          5 -> if (roster == null) roster = PopopxMeshGroupProtocol.decodeRoster(value)
          6 -> if (creator == null && value.size == 32) creator = value
          7 -> if (signature == null && value.size == PopopxMeshGroupProtocol.SIGNATURE_BYTES) signature = value
        }
      }
      if (groupID == null || name == null || key == null || epoch == null || roster == null || creator == null || signature == null) {
        return null
      }
      return PopopxMeshGroupStatePayload(groupID, name!!, key!!, epoch!!, roster!!, creator!!.meshHex(), signature!!)
    }

    fun makeSigned(
      groupID: ByteArray,
      name: String,
      groupKey: ByteArray,
      epoch: Long,
      members: List<PopopxMeshGroupMember>,
      creatorMeshPublicKeyHex: String,
      signerPrivateKey: ByteArray,
    ): PopopxMeshGroupStatePayload? {
      val content = PopopxMeshGroupProtocol.signedStateContent(
        groupID, name, groupKey, epoch, PopopxMeshGroupProtocol.rosterBlob(members),
      )
      val signature = ed25519Sign(signerPrivateKey, content) ?: return null
      return PopopxMeshGroupStatePayload(groupID, name, groupKey, epoch, members, creatorMeshPublicKeyHex, signature)
    }
  }
}

class PopopxMeshGroupMessageEnvelope(
  val groupID: ByteArray,
  val epoch: Long,
  val nonce: ByteArray,
  val ciphertext: ByteArray,
) {
  fun encoded(): ByteArray = PopopxMeshGroupProtocol.encodeTlv(
    listOf(
      1 to groupID,
      2 to PopopxMeshGroupProtocol.u32(epoch),
      3 to nonce,
      4 to ciphertext,
    )
  )

  companion object {
    fun decode(blob: ByteArray): PopopxMeshGroupMessageEnvelope? {
      val tlv = PopopxMeshGroupProtocol.decodeTlv(blob) ?: return null
      var groupID: ByteArray? = null
      var epoch: Long? = null
      var nonce: ByteArray? = null
      var ciphertext: ByteArray? = null
      for ((type, value) in tlv) {
        when (type) {
          1 -> if (groupID == null && value.size == PopopxMeshGroupProtocol.GROUP_ID_BYTES) groupID = value
          2 -> if (epoch == null && value.size == 4) epoch = PopopxMeshGroupProtocol.readU32(value)
          3 -> if (nonce == null && value.size == 12) nonce = value
          4 -> if (ciphertext == null && value.size > AEAD_TAG_BYTES) ciphertext = value
        }
      }
      if (groupID == null || epoch == null || nonce == null || ciphertext == null) return null
      return PopopxMeshGroupMessageEnvelope(groupID, epoch!!, nonce!!, ciphertext!!)
    }
  }
}

/** Durable group roster metadata and epoch keys; keys stay in the encrypted secret store. */
class PopopxMeshGroupStore(
  private val secrets: PopopxMeshSecretStoring,
  val directory: File,
) {
  private val groupsFile: File get() = File(directory, "groups.json")
  private val json = Json { ignoreUnknownKeys = true }

  fun loadGroups(): MutableMap<String, PopopxMeshGroup> {
    val result = LinkedHashMap<String, PopopxMeshGroup>()
    val file = groupsFile
    if (!file.isFile) return result
    val root = runCatching { json.parseToJsonElement(file.readText()).jsonObject }.getOrNull() ?: return result
    val array = root["groups"] as? JsonArray ?: return result
    for (element in array) {
      val obj = element as? JsonObject ?: continue
      val idHex = obj["id"]?.jsonPrimitive?.contentOrNull ?: continue
      val id = idHex.meshHexToBytes() ?: continue
      if (id.size != PopopxMeshGroupProtocol.GROUP_ID_BYTES) continue
      val name = obj["name"]?.jsonPrimitive?.contentOrNull ?: continue
      val epoch = obj["epoch"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: continue
      val creator = obj["creator"]?.jsonPrimitive?.contentOrNull ?: continue
      val membersArray = obj["members"] as? JsonArray ?: continue
      val members = ArrayList<PopopxMeshGroupMember>()
      for (entry in membersArray) {
        val member = entry as? JsonObject ?: continue
        val mesh = member["mesh"]?.jsonPrimitive?.contentOrNull ?: continue
        val signing = member["signing"]?.jsonPrimitive?.contentOrNull ?: continue
        val nickname = member["nickname"]?.jsonPrimitive?.contentOrNull ?: ""
        members += PopopxMeshGroupMember(mesh, signing, nickname)
      }
      if (members.isEmpty()) continue
      val state = obj["state"]?.jsonPrimitive?.contentOrNull
        ?.let { runCatching { Base64.getUrlDecoder().decode(it) }.getOrNull() }
      result[idHex] = PopopxMeshGroup(id, name, epoch, creator, members, state)
    }
    return result
  }

  fun saveGroups(groups: Collection<PopopxMeshGroup>) {
    directory.mkdirs()
    val root = buildJsonObject {
      put("schema", 1)
      put(
        "groups",
        buildJsonArray {
          for (group in groups.sortedBy { it.idHex }) {
            add(
              buildJsonObject {
                put("id", group.idHex)
                put("name", group.name)
                put("epoch", group.epoch)
                put("creator", group.creatorMeshPublicKeyHex)
                group.signedState?.let { put("state", Base64.getUrlEncoder().withoutPadding().encodeToString(it)) }
                put(
                  "members",
                  buildJsonArray {
                    for (member in group.members) {
                      add(
                        buildJsonObject {
                          put("mesh", member.meshPublicKeyHex)
                          put("signing", member.signingPublicKeyHex)
                          put("nickname", member.nickname)
                        }
                      )
                    }
                  },
                )
              }
            )
          }
        },
      )
    }
    groupsFile.writeText(root.toString())
  }

  fun loadKey(groupIDHex: String): ByteArray? {
    val key = secrets.data(PopopxMeshGroupProtocol.SIGNING_SERVICE, PopopxMeshGroupProtocol.KEY_ACCOUNT_PREFIX + groupIDHex)
    return key?.takeIf { it.size == PopopxMeshGroupProtocol.GROUP_KEY_BYTES }
  }

  fun saveKey(groupIDHex: String, key: ByteArray): Boolean =
    secrets.set(key, PopopxMeshGroupProtocol.SIGNING_SERVICE, PopopxMeshGroupProtocol.KEY_ACCOUNT_PREFIX + groupIDHex)

  fun removeKey(groupIDHex: String): Boolean =
    secrets.remove(PopopxMeshGroupProtocol.SIGNING_SERVICE, PopopxMeshGroupProtocol.KEY_ACCOUNT_PREFIX + groupIDHex)

  fun wipe() {
    val groups = loadGroups()
    for (id in groups.keys) removeKey(id)
    groupsFile.delete()
  }
}

/**
 * Roster state machine and outbound/inbound group crypto. One instance belongs to a mounted engine;
 * all calls happen on the engine's single thread so no extra lock is needed.
 */
class PopopxMeshGroupCoordinator(
  private val secrets: PopopxMeshSecretStoring,
  directory: File,
  private val hub: PopopxMeshGroupEventHub,
  private val nowMillis: () -> Long,
  private val localMeshPublicKeyHex: () -> String,
  private val localNickname: () -> String?,
  /** Sends one signed state blob to one member over a Noise session. */
  private val sendState: suspend (payload: ByteArray, targetMeshPublicKeyHex: String, messageId: String) -> Unit,
) {
  val store: PopopxMeshGroupStore = PopopxMeshGroupStore(secrets, directory)
  private val groups = store.loadGroups()
  private val peerSigningKeys = LinkedHashMap<String, String>()
  private val peerNicknames = LinkedHashMap<String, String>()
  private val seenMessages = LinkedHashMap<String, Long>()
  private var signingPrivateKeyValue: ByteArray = loadOrMakeSigningKey()
  private var signingPublicKeyHexValue: String = ed25519PublicKey(signingPrivateKeyValue)?.meshHex() ?: error("bad group signing key")

  private fun loadOrMakeSigningKey(): ByteArray {
    val stored = secrets.data(PopopxMeshGroupProtocol.SIGNING_SERVICE, PopopxMeshGroupProtocol.SIGNING_ACCOUNT)
    if (stored != null && stored.size == 32 && ed25519PublicKey(stored) != null) return stored
    val (private, _) = ed25519KeyPair()
    check(secrets.set(private, PopopxMeshGroupProtocol.SIGNING_SERVICE, PopopxMeshGroupProtocol.SIGNING_ACCOUNT)) {
      "group signing key could not be persisted"
    }
    return private
  }

  val localSigningPublicKeyHex: String get() = signingPublicKeyHexValue

  /** Latest keys heard from announces, used to offer nearby invite candidates. */
  fun recordPeer(meshHex: String, signingKeyHex: String?, nickname: String?) {
    val mesh = meshHex.lowercase()
    if (!nickname.isNullOrBlank()) peerNicknames[mesh] = nickname!!.trim().take(64)
    val signing = signingKeyHex?.lowercase()
    if (signing != null && signing.isMeshPublicKey()) peerSigningKeys[mesh] = signing
  }

  fun signingKeyFor(meshHex: String): String? = peerSigningKeys[meshHex.lowercase()]

  fun nicknameFor(meshHex: String): String? = peerNicknames[meshHex.lowercase()]

  fun groups(): List<PopopxMeshGroup> = groups.values.sortedBy { it.name.lowercase() }

  fun group(idHex: String): PopopxMeshGroup? = groups[idHex.lowercase()]

  fun keyFor(idHex: String): ByteArray? = store.loadKey(idHex.lowercase())

  fun memberNameFallback(meshHex: String): String = peerNicknames[meshHex.lowercase()] ?: meshHex.take(8)

  fun invitablePeers(groupIDHex: String): List<PopopxMeshGroupMember> {
    val group = groups[groupIDHex.lowercase()] ?: return emptyList()
    val local = localMeshPublicKeyHex()
    if (!group.isCreator(local)) return emptyList()
    val members = group.members.map { it.meshPublicKeyHex }.toSet()
    return peerSigningKeys.entries
      .filter { (mesh, _) -> mesh != local && mesh !in members }
      .map { (mesh, signing) ->
        PopopxMeshGroupMember(mesh, signing, memberNameFallback(mesh))
      }
      .sortedBy { it.nickname.lowercase() }
  }

  fun createGroup(rawName: String): PopopxMeshGroup {
    val name = PopopxMeshGroupProtocol.trimName(rawName)
    val local = localMeshPublicKeyHex()
    val id = randomBytes(PopopxMeshGroupProtocol.GROUP_ID_BYTES)
    val key = randomBytes(PopopxMeshGroupProtocol.GROUP_KEY_BYTES)
    val nickname = PopopxMeshGroupProtocol.trimNickname(localNickname() ?: local.take(8))
    val self = PopopxMeshGroupMember(local, localSigningPublicKeyHex, nickname)
    val state = PopopxMeshGroupStatePayload.makeSigned(
      id, name, key, 1, listOf(self), local, signingPrivateKeyValue,
    ) ?: error("could not sign group state")
    val group = PopopxMeshGroup(id, name, 1, local, listOf(self), state.encoded())
    check(store.saveKey(group.idHex, key)) { "group key could not be persisted" }
    groups[group.idHex] = group
    store.saveGroups(groups.values)
    hub.publish(PopopxMeshGroupEvent.Changed(group))
    return group
  }

  suspend fun invite(groupIDHex: String, peerMeshPublicKeyHex: String): PopopxMeshGroup {
    val id = groupIDHex.lowercase()
    val group = groups[id] ?: error("group not found")
    val local = localMeshPublicKeyHex()
    require(group.isCreator(local)) { "only the creator can invite" }
    require(group.members.size < PopopxMeshGroupProtocol.MAX_ROSTER) { "group roster is full" }
    val peer = peerMeshPublicKeyHex.lowercase()
    require(group.member(peer) == null) { "already a member" }
    val signing = peerSigningKeys[peer] ?: error("peer signing key not heard yet")
    val member = PopopxMeshGroupMember(peer, signing, PopopxMeshGroupProtocol.trimNickname(memberNameFallback(peer)))
    val updatedMembers = group.members + member
    val updated = rotateAndPersist(group.copyMembers(updatedMembers), group.name)
    distributeState(updated)
    return updated
  }

  suspend fun removeMember(groupIDHex: String, memberMeshPublicKeyHex: String): PopopxMeshGroup {
    val id = groupIDHex.lowercase()
    val group = groups[id] ?: error("group not found")
    val local = localMeshPublicKeyHex()
    require(group.isCreator(local)) { "only the creator can remove members" }
    val target = memberMeshPublicKeyHex.lowercase()
    require(target != local) { "the creator cannot remove themselves" }
    require(group.member(target) != null) { "not a member" }
    val updatedMembers = group.members.filter { it.meshPublicKeyHex != target }
    val updated = rotateAndPersist(group.copyMembers(updatedMembers), group.name)
    // Everyone from the old roster, including the removed member, receives the fresh signed state:
    // the removed node verifies it, sees it is absent, and drops the group and its key.
    val recipients = (group.members.map { it.meshPublicKeyHex } + updatedMembers.map { it.meshPublicKeyHex })
      .filter { it != local }.distinct()
    for (recipient in recipients) {
      if (recipient == target && !recipient.isMeshPublicKey()) continue
      val messageId = "groupstate:${updated.idHex}:${recipient.take(8)}"
      runCatching { sendState(updated.signedState!!, recipient, messageId) }
    }
    return updated
  }

  private fun rotateAndPersist(group: PopopxMeshGroup, name: String): PopopxMeshGroup {
    val key = randomBytes(PopopxMeshGroupProtocol.GROUP_KEY_BYTES)
    val epoch = group.epoch + 1
    val state = PopopxMeshGroupStatePayload.makeSigned(
      group.id, name, key, epoch, group.members, group.creatorMeshPublicKeyHex, signingPrivateKeyValue,
    ) ?: error("could not sign group state")
    val updated = PopopxMeshGroup(group.id, name, epoch, group.creatorMeshPublicKeyHex, group.members, state.encoded())
    check(store.saveKey(updated.idHex, key)) { "group key could not be persisted" }
    groups[updated.idHex] = updated
    store.saveGroups(groups.values)
    hub.publish(PopopxMeshGroupEvent.Changed(updated))
    return updated
  }

  private suspend fun distributeState(group: PopopxMeshGroup) {
    val local = localMeshPublicKeyHex()
    val blob = group.signedState ?: return
    for (member in group.members) {
      if (member.meshPublicKeyHex == local) continue
      val messageId = "groupstate:${group.idHex}:${member.meshPublicKeyHex.take(8)}"
      runCatching { sendState(blob, member.meshPublicKeyHex, messageId) }
    }
  }

  /**
   * Applies a roster state blob received over a Noise `GROUP_STATE` frame. Returns true only when the
   * blob was authentic and accepted (including the self-removal case).
   */
  fun applyState(blob: ByteArray, fromMeshPublicKeyHex: String): Boolean {
    val state = PopopxMeshGroupStatePayload.decode(blob)
    if (state == null) {
      hub.publish(PopopxMeshGroupEvent.StateRefused("", "malformed"))
      return false
    }
    if (!state.verify()) {
      hub.publish(PopopxMeshGroupEvent.StateRefused(state.groupIDHex, "badSignature"))
      return false
    }
    if (state.creatorMeshPublicKeyHex != fromMeshPublicKeyHex.lowercase()) {
      hub.publish(PopopxMeshGroupEvent.StateRefused(state.groupIDHex, "senderNotCreator"))
      return false
    }
    val existing = groups[state.groupIDHex]
    if (existing != null && existing.creatorMeshPublicKeyHex != state.creatorMeshPublicKeyHex) {
      hub.publish(PopopxMeshGroupEvent.StateRefused(state.groupIDHex, "creatorChanged"))
      return false
    }
    if (existing != null && state.epoch < existing.epoch) {
      hub.publish(PopopxMeshGroupEvent.StateRefused(state.groupIDHex, "staleEpoch"))
      return false
    }
    val local = localMeshPublicKeyHex()
    if (state.members.none { it.meshPublicKeyHex == local }) {
      if (existing != null) {
        groups.remove(existing.idHex)
        store.removeKey(existing.idHex)
        store.saveGroups(groups.values)
        hub.publish(PopopxMeshGroupEvent.Removed(existing.idHex))
        return true
      }
      hub.publish(PopopxMeshGroupEvent.StateRefused(state.groupIDHex, "notInRoster"))
      return false
    }
    if (!store.saveKey(state.groupIDHex, state.groupKey)) {
      hub.publish(PopopxMeshGroupEvent.StateRefused(state.groupIDHex, "keyStoreFailed"))
      return false
    }
    val group = PopopxMeshGroup(
      state.groupID,
      state.name,
      state.epoch,
      state.creatorMeshPublicKeyHex,
      state.members,
      blob,
    )
    groups[state.groupIDHex] = group
    store.saveGroups(groups.values)
    hub.publish(PopopxMeshGroupEvent.Changed(group))
    return true
  }

  /** Seals a group message and returns the envelope bytes to flood as `GROUP_MESSAGE`. */
  fun sealMessage(text: String, groupIDHex: String): Pair<PopopxMeshGroupMessage, ByteArray> {
    val trimmed = text.trim()
    require(trimmed.isNotEmpty()) { "message is empty" }
    require(PopopxMeshGroupProtocol.codePoints(trimmed) <= PopopxMeshGroupProtocol.MAX_MESSAGE_CODE_POINTS) {
      "message too long"
    }
    val id = groupIDHex.lowercase()
    val group = groups[id] ?: error("group not found")
    val key = store.loadKey(id) ?: error("group key missing")
    val local = localMeshPublicKeyHex()
    val self = group.member(local) ?: error("not a member")
    val messageId = UUID.randomUUID().toString().lowercase()
    val timestamp = nowMillis()
    val signingContent = messageSigningContent(group.id, group.epoch, messageId, timestamp, trimmed)
    val signature = ed25519Sign(signingPrivateKeyValue, signingContent) ?: error("could not sign message")
    val inner = PopopxMeshGroupProtocol.encodeTlv(
      listOf(
        1 to messageId.encodeToByteArray(),
        2 to (self.signingPublicKeyHex.meshHexToBytes() ?: error("bad signing key")),
        3 to self.nickname.encodeToByteArray(),
        4 to PopopxMeshGroupProtocol.u64(timestamp),
        5 to trimmed.encodeToByteArray(),
        6 to signature,
      )
    )
    val nonce = randomBytes(12)
    val aad = group.id + PopopxMeshGroupProtocol.u32(group.epoch)
    val ciphertext = chacha20Poly1305Seal(key, nonce, inner, aad) ?: error("seal failed")
    val envelope = PopopxMeshGroupMessageEnvelope(group.id, group.epoch, nonce, ciphertext)
    val message = PopopxMeshGroupMessage(
      id = messageId,
      groupIDHex = group.idHex,
      senderMeshPublicKeyHex = local,
      senderNickname = self.nickname,
      text = trimmed,
      sentAtMillis = timestamp,
      hopCount = 0,
      isLocal = true,
    )
    noteSeen(messageId, timestamp)
    hub.publish(PopopxMeshGroupEvent.Message(message))
    return message to envelope.encoded()
  }

  /** Verifies, decrypts and deduplicates an inbound `GROUP_MESSAGE` payload. */
  fun receiveMessage(payload: ByteArray, hopCount: Int): PopopxMeshGroupMessage? {
    val envelope = PopopxMeshGroupMessageEnvelope.decode(payload) ?: return null
    val id = envelope.groupID.meshHex()
    val group = groups[id] ?: return null
    if (group.epoch != envelope.epoch) return null
    val key = store.loadKey(id) ?: return null
    val aad = group.id + PopopxMeshGroupProtocol.u32(group.epoch)
    val inner = chacha20Poly1305Open(key, envelope.nonce, envelope.ciphertext, aad) ?: return null
    val tlv = PopopxMeshGroupProtocol.decodeTlv(inner) ?: return null
    var messageID: String? = null
    var senderSigning: ByteArray? = null
    var nickname: String? = null
    var timestamp: Long? = null
    var content: String? = null
    var signature: ByteArray? = null
    for ((type, value) in tlv) {
      when (type) {
        1 -> if (messageID == null) messageID = value.decodeToString()
        2 -> if (senderSigning == null && value.size == 32) senderSigning = value
        3 -> if (nickname == null) nickname = value.decodeToString()
        4 -> if (timestamp == null && value.size == 8) timestamp = PopopxMeshGroupProtocol.readU64(value)
        5 -> if (content == null) content = value.decodeToString()
        6 -> if (signature == null && value.size == PopopxMeshGroupProtocol.SIGNATURE_BYTES) signature = value
      }
    }
    if (messageID == null || senderSigning == null || nickname == null || timestamp == null || content == null || signature == null) {
      return null
    }
    val senderSigningHex = senderSigning.meshHex()
    val member = group.members.firstOrNull { it.signingPublicKeyHex == senderSigningHex } ?: return null
    if (PopopxMeshGroupProtocol.codePoints(content).let { it < 1 || it > PopopxMeshGroupProtocol.MAX_MESSAGE_CODE_POINTS }) return null
    val signingContent = messageSigningContent(group.id, group.epoch, messageID, timestamp, content)
    if (!ed25519Verify(senderSigning, signingContent, signature)) return null
    val local = localMeshPublicKeyHex()
    if (member.meshPublicKeyHex == local) return null
    if (seenMessages.containsKey(messageID)) return null
    val sentAt = minOf(timestamp, nowMillis())
    noteSeen(messageID, sentAt)
    val message = PopopxMeshGroupMessage(
      id = messageID,
      groupIDHex = id,
      senderMeshPublicKeyHex = member.meshPublicKeyHex,
      senderNickname = member.nickname,
      text = content,
      sentAtMillis = sentAt,
      hopCount = hopCount,
      isLocal = false,
    )
    hub.publish(PopopxMeshGroupEvent.Message(message))
    return message
  }

  private fun messageSigningContent(
    groupID: ByteArray,
    epoch: Long,
    messageID: String,
    timestamp: Long,
    content: String,
  ): ByteArray = ByteArrayOutputStream().apply {
    write(PopopxMeshGroupProtocol.MESSAGE_SIGNING_DOMAIN.encodeToByteArray())
    write(groupID)
    write(PopopxMeshGroupProtocol.u32(epoch))
    write(messageID.encodeToByteArray())
    write(PopopxMeshGroupProtocol.u64(timestamp))
    write(content.encodeToByteArray())
  }.toByteArray()

  private fun noteSeen(messageID: String, now: Long) {
    seenMessages[messageID] = now
    while (seenMessages.size > 1000) {
      val first = seenMessages.keys.firstOrNull() ?: break
      seenMessages.remove(first)
    }
  }

  fun credential(groupIDHex: String): String? {
    val id = groupIDHex.lowercase()
    val group = groups[id] ?: return null
    val blob = group.signedState ?: if (group.isCreator(localMeshPublicKeyHex())) {
      val key = store.loadKey(id) ?: return null
      PopopxMeshGroupStatePayload.makeSigned(
        group.id, group.name, key, group.epoch, group.members, group.creatorMeshPublicKeyHex, signingPrivateKeyValue,
      )?.encoded()
    } else null
    if (blob == null) return null
    return PopopxMeshGroupProtocol.CREDENTIAL_PREFIX +
      Base64.getUrlEncoder().withoutPadding().encodeToString(blob)
  }

  /**
   * Imports a shared group credential. Acceptance requires the signature be from the creator and the
   * local node already be on that signed roster; anything else is refused, so a QR code cannot add a
   * stranger to a group.
   */
  fun importCredential(text: String): Boolean {
    val raw = text.trim()
    if (!raw.startsWith(PopopxMeshGroupProtocol.CREDENTIAL_PREFIX)) return false
    val encoded = raw.removePrefix(PopopxMeshGroupProtocol.CREDENTIAL_PREFIX)
    val blob = runCatching { Base64.getUrlDecoder().decode(encoded) }.getOrNull() ?: return false
    val state = PopopxMeshGroupStatePayload.decode(blob) ?: return false
    if (!state.verify()) return false
    val local = localMeshPublicKeyHex()
    if (state.members.none { it.meshPublicKeyHex == local }) {
      hub.publish(PopopxMeshGroupEvent.StateRefused(state.groupIDHex, "notInRoster"))
      return false
    }
    return applyState(blob, state.creatorMeshPublicKeyHex)
  }

  fun clearTransient() {
    seenMessages.clear()
  }

  fun wipe() {
    val old = groups.keys.toList()
    store.wipe()
    groups.clear()
    seenMessages.clear()
    for (id in old) hub.publish(PopopxMeshGroupEvent.Removed(id))
  }

  fun destroyAll() {
    val old = groups.keys.toList()
    secrets.removeAll(PopopxMeshGroupProtocol.SIGNING_SERVICE)
    store.directory.mkdirs()
    File(store.directory, "groups.json").delete()
    groups.clear()
    seenMessages.clear()
    // A fresh persisted signing identity keeps future group signatures independent from the old ones.
    val (private, _) = ed25519KeyPair()
    signingPrivateKeyValue = private
    signingPublicKeyHexValue = ed25519PublicKey(private)?.meshHex() ?: error("bad group signing key")
    secrets.set(private, PopopxMeshGroupProtocol.SIGNING_SERVICE, PopopxMeshGroupProtocol.SIGNING_ACCOUNT)
    for (id in old) hub.publish(PopopxMeshGroupEvent.Removed(id))
  }

  private fun PopopxMeshGroup.copyMembers(newMembers: List<PopopxMeshGroupMember>): PopopxMeshGroup =
    PopopxMeshGroup(id, name, epoch, creatorMeshPublicKeyHex, newMembers, signedState)
}
