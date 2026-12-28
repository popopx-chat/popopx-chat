package chat.popopx.app.hardware

import chat.popopx.common.hardware.PopopxHardwareCodec
import chat.popopx.common.hardware.PopopxHardwareFriendRecord
import chat.popopx.common.hardware.PopopxHardwareStore
import chat.popopx.common.mesh.PopopxMeshSecretStoring
import chat.popopx.meshtastic.hardware.PopopxPairProtocol
import chat.popopx.meshtastic.hardware.PopopxPairQr
import chat.popopx.meshtastic.hardware.PopopxPairRandom
import java.security.SecureRandom
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PopopxHardwareStoreTest {
  private class MemorySecrets : PopopxMeshSecretStoring {
    private val items = LinkedHashMap<Pair<String, String>, ByteArray>()
    var failSet: Boolean = false

    override fun data(service: String, account: String): ByteArray? =
      items[service to account]?.copyOf()

    override fun set(data: ByteArray, service: String, account: String): Boolean {
      if (failSet) return false
      items[service to account] = data.copyOf()
      return true
    }

    override fun remove(service: String, account: String): Boolean {
      items.remove(service to account)
      return true
    }

    override fun removeAll(service: String): Boolean {
      items.keys.removeAll { it.first == service }
      return true
    }

    fun raw(service: String, account: String): ByteArray? = items[service to account]?.copyOf()

    fun putRaw(service: String, account: String, payload: String) {
      items[service to account] = payload.encodeToByteArray()
    }
  }

  private fun keyBytes(seed: Int): ByteArray = ByteArray(32) { index ->
    val value = (index * 31 + seed * 17 + 5) and 0xff
    if (value == 0) 1 else value.toByte()
  }

  private fun random(): PopopxPairRandom = PopopxPairRandom(SecureRandom())

  private fun qr(nodeId: String, seed: Int, caps: Int = 0x07): PopopxPairQr {
    val identity = PopopxPairProtocol.identityInit(nodeId, keyBytes(seed), random())
    return PopopxPairProtocol.qrCreate(identity, caps, 123456, 1_700_000_000_000UL, 600_000UL)
  }

  private fun record(
    nodeId: String,
    seed: Int,
    address: String? = "AA:BB:CC:DD:EE:${seed.toString(16).padStart(2, '0').uppercase()}",
    displayName: String = "Node $seed",
  ): PopopxHardwareFriendRecord =
    PopopxHardwareFriendRecord.fromQr(qr(nodeId, seed), pairedAtMs = 1_700_000_001_000L, peripheralAddress = address, displayName = displayName)

  @Test
  fun identityAndFriendsPersistAcrossStoreInstances() {
    val secrets = MemorySecrets()
    val store = PopopxHardwareStore(secrets = secrets, random = random())
    assertFalse(store.isCorrupt())
    val identity = assertNotNull(store.identity())
    assertTrue(identity.isValid())
    assertTrue(identity.id.startsWith("popopx-android-"))
    val friend = record("node-persist", 2)
    assertTrue(store.upsertFriend(friend))
    val revision = store.revision.value
    assertTrue(revision > 0L)
    assertTrue(secrets.raw(PopopxHardwareStore.SERVICE, PopopxHardwareStore.ACCOUNT) != null)

    val reloaded = PopopxHardwareStore(secrets = secrets, random = random())
    assertFalse(reloaded.isCorrupt())
    val restoredIdentity = assertNotNull(reloaded.identity())
    assertEquals(identity.id, restoredIdentity.id)
    assertContentEquals(identity.x25519Private, restoredIdentity.x25519Private)
    assertContentEquals(identity.x25519Public, restoredIdentity.x25519Public)
    assertContentEquals(identity.ed25519Public, restoredIdentity.ed25519Public)
    val stored = assertNotNull(reloaded.friend("node-persist"))
    assertEquals(friend, stored)
    assertContentEquals(friend.x25519PublicBytes, stored.x25519PublicBytes)

    // A second store instance shares the same stable phone identity rather than generating a new one.
    val identityAgain = assertNotNull(reloaded.identity())
    assertEquals(identity.id, identityAgain.id)
    assertContentEquals(identity.x25519Private, identityAgain.x25519Private)
  }

  @Test
  fun updatesRemoveSaveFailuresAndEightFriendLimit() {
    val secrets = MemorySecrets()
    val store = PopopxHardwareStore(secrets = secrets, random = random())
    for (index in 1..PopopxHardwareStore.MAX_FRIENDS) {
      assertTrue(store.upsertFriend(record("node-$index", index)), "friend $index should fit")
    }
    assertEquals(8, store.friends().size)
    assertFalse(store.upsertFriend(record("node-9", 9)))
    assertEquals(8, store.friends().size)
    assertNull(store.friend("node-9"))

    // Existing nodes can still be updated at capacity.
    val updated = record("node-1", 1, address = "11:22:33:44:55:66", displayName = "Renamed")
    assertTrue(store.upsertFriend(updated))
    assertEquals("Renamed", store.friend("node-1")?.displayName)
    assertEquals("11:22:33:44:55:66", store.friend("node-1")?.peripheralAddress)

    // Removing frees a slot; removing a missing node counts as an idempotent success.
    assertTrue(store.removeFriend("node-2"))
    assertTrue(store.removeFriend("node-missing"))
    assertNull(store.friend("node-2"))
    assertTrue(store.upsertFriend(record("node-9", 9)))
    assertEquals(8, store.friends().size)
    assertNotNull(store.friend("node-9"))

    // Persist failures leave memory unchanged.
    secrets.failSet = true
    assertFalse(store.upsertFriend(record("node-1", 1, displayName = "Failed")))
    assertEquals("Renamed", store.friend("node-1")?.displayName)
    assertFalse(store.removeFriend("node-9"))
    assertNotNull(store.friend("node-9"))
    secrets.failSet = false
  }

  @Test
  fun clearErasesSnapshotAndAllowsFreshIdentity() {
    val secrets = MemorySecrets()
    val store = PopopxHardwareStore(secrets = secrets, random = random())
    val oldIdentity = assertNotNull(store.identity())
    assertTrue(store.upsertFriend(record("node-clear", 3)))
    assertTrue(store.clear())
    assertEquals(0, store.friends().size)
    assertNull(store.friend("node-clear"))
    assertNull(secrets.raw(PopopxHardwareStore.SERVICE, PopopxHardwareStore.ACCOUNT))
    val freshIdentity = assertNotNull(store.identity())
    assertTrue(freshIdentity.isValid())
    assertFalse(oldIdentity.x25519Private.contentEquals(freshIdentity.x25519Private))
    assertTrue(store.clear())
    assertNull(secrets.raw(PopopxHardwareStore.SERVICE, PopopxHardwareStore.ACCOUNT))
  }

  @Test
  fun corruptSnapshotsBlockAllAccessUntilClearedOrFixed() {
    val cases = listOf(
      "{" to "malformed json",
      """{"schema":2}""" to "schema mismatch",
      """{"schema":1,"phone_id":"popopx-android-00000000"}""" to "partial identity",
      "{\"schema\":1,\"phone_id\":\"bad id with spaces\",\"x25519_private\":\"\"}" to "invalid phone id",
      """{"schema":1,"friends":[{"node_id":"node-1","x25519_public":"AAAA","ed25519_public":"AAAA","caps":7,"paired_at_ms":1}]}""" to "invalid friend",
      """{"schema":1,"friends":[{"node_id":"node-1","x25519_public":"${PopopxHardwareCodec.base64(keyBytes(1))}","ed25519_public":"${PopopxHardwareCodec.base64(keyBytes(2))}","caps":7,"paired_at_ms":1},{"node_id":"node-1","x25519_public":"${PopopxHardwareCodec.base64(keyBytes(3))}","ed25519_public":"${PopopxHardwareCodec.base64(keyBytes(4))}","caps":7,"paired_at_ms":2}]}""" to "duplicate friend",
    )
    for ((payload, label) in cases) {
      val secrets = MemorySecrets()
      secrets.putRaw(PopopxHardwareStore.SERVICE, PopopxHardwareStore.ACCOUNT, payload)
      val store = PopopxHardwareStore(secrets = secrets, random = random())
      assertTrue(store.isCorrupt(), "$label should mark store corrupt")
      assertEquals(0, store.friends().size, label)
      assertNull(store.identity(), label)
      assertNull(store.friend("node-1"), label)
      assertFalse(store.upsertFriend(record("node-ok", 5)), label)
      assertFalse(store.removeFriend("node-1"), label)
      // Clear recovers from a corrupt snapshot.
      assertTrue(store.clear(), label)
      assertFalse(store.isCorrupt(), label)
      assertNotNull(store.identity(), label)
    }
  }

  @Test
  fun friendRecordHelpersAndValidation() {
    val qr = qr("node-valid", 7, caps = 0x05)
    val friend = PopopxHardwareFriendRecord.fromQr(qr, pairedAtMs = 1_700_000_123_000L, peripheralAddress = "  AA:BB  ", displayName = "  ")
    assertTrue(friend.isValid())
    assertEquals("node-valid", friend.displayName)
    assertEquals("AA:BB", friend.peripheralAddress)
    assertEquals(listOf("BLE", "LoRa"), friend.capsList)
    assertEquals(PopopxHardwareCodec.hex(qr.nodeX25519), friend.x25519PublicHex)
    assertEquals(64, friend.x25519PublicHex.length)
    assertEquals("node-valid", friend.shortNodeId())
    val longNode = record("node-abcdefghijklmnop", 8)
    assertEquals("node-abcdefg", longNode.shortNodeId())
    assertNull(longNode.peripheralAddress?.takeIf { it.isEmpty() })

    val zero = PopopxHardwareCodec.base64(ByteArray(32))
    assertFalse(friend.copy(x25519Public = zero).isValid())
    assertFalse(friend.copy(ed25519Public = zero).isValid())
    assertFalse(friend.copy(ed25519Public = "AAAA").isValid())
    assertFalse(friend.copy(x25519Public = "not-a-key").isValid())
    assertEquals("0".repeat(64), friend.copy(x25519Public = zero).x25519PublicHex)
    assertEquals("", friend.copy(x25519Public = "not-a-key").x25519PublicHex)
    assertFalse(friend.copy(caps = 0).isValid())
    assertFalse(friend.copy(caps = 0x08).isValid())
    assertFalse(friend.copy(caps = 0x80).isValid())
    assertFalse(friend.copy(pairedAtMs = 0L).isValid())
    assertFalse(friend.copy(nodeId = "").isValid())
    assertFalse(friend.copy(nodeId = "invalid id").isValid())
    assertFalse(friend.copy(nodeId = "x".repeat(65)).isValid())
  }
}
