package chat.popopx.common.mesh

import chat.popopx.common.platform.Log
import chat.popopx.common.signal.PopopxSilentChatMask
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Exchanges the full static mesh public key over an already-encrypted SMP friendship channel using
 * the canonical `PPXID1:<lowercase-key>` control payload. A key matching an already-bound fingerprint
 * adopts the existing live contact row (preferring the authenticated sender when a fingerprint is
 * forked). Deleted contacts may leave stale rows behind, so rows whose contact is no longer live are
 * ignored and the authenticated SMP sender binds as a new fork instead of silently adopting the
 * stale row. The side that created the invitation never scans the peer's link and has no `mesh_fp`
 * yet, so a key whose fingerprint is unbound may bind to the authenticated SMP sender only when that
 * contact has no pinned fingerprint at all; a contact that already has a binding still fails closed.
 */
object PopopxMeshIdentityExchange {
  const val ANNOUNCE_COOLDOWN_MILLIS: Long = 15_000L

  private val lock = Any()
  private val lastSentAt = HashMap<Long, Long>()
  private val inFlight = HashSet<Long>()
  private val scope = CoroutineScope(
    SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, error ->
      Log.w("POPOPX_MESH", "mesh_identity_announce_failed reason=${error::class.simpleName}")
    },
  )

  /** Reads the local static public key without ever generating a new identity or starting the radio. */
  fun localPublicKeyHex(
    secrets: PopopxMeshSecretStoring = PopopxMeshSecretStore(),
    mountedEngine: PopopxMeshEngine? = runCatching { PopopxMeshKillSwitch.shared.engine() }.getOrNull(),
  ): String? {
    mountedEngine?.localMeshPublicKeyHex?.trim()?.lowercase()?.takeIf { it.isMeshPublicKey() }?.let { return it }
    val stored = runCatching {
      secrets.data(PopopxMeshSecretStore.IDENTITY_SERVICE, PopopxMeshSecretStore.IDENTITY_ACCOUNT)
    }.getOrNull() ?: return null
    val identity = runCatching { PopopxMeshIdentity.of(stored) }.getOrNull() ?: return null
    return identity.meshPublicKeyHex.takeIf { it.isMeshPublicKey() }
  }

  fun parseIdentity(rawText: String): PopopxMeshControlFrame.MeshIdentity? {
    val trimmed = rawText.trim()
    if (!trimmed.startsWith(PopopxMeshControlFrame.MESH_IDENTITY_PREFIX)) return null
    return PopopxMeshControlFrame.of(trimmed) as? PopopxMeshControlFrame.MeshIdentity
  }

  private fun isPremaskOnly(contactId: Long): Boolean =
    PopopxSilentChatMask.isPremaskedRelayContact(contactId) &&
      !PopopxSilentChatMask.hidesContactWithoutPremask(contactId) &&
      !PopopxSilentChatMask.isBlindRelayContact(contactId) &&
      !PopopxMeshRelayContactsStore.shared.isRelayContact(contactId) &&
      !PopopxBlindRelayProductionHost.shared.isInboundTemporaryContact(contactId) &&
      !PopopxMeshBridgeInboundRouting.isBridgeIncomingContactId(contactId) &&
      !PopopxBridgeIncomingChats.isBridgeIncoming(contactId)

  private fun skipsContact(contactId: Long, allowPremasked: Boolean = false): Boolean {
    if (contactId <= 0L) return true
    if (PopopxSilentChatMask.hidesContact(contactId)) {
      if (!allowPremasked || !isPremaskOnly(contactId)) return true
    }
    if (PopopxSilentChatMask.isBlindRelayContact(contactId)) return true
    if (PopopxMeshRelayContactsStore.shared.isRelayContact(contactId)) return true
    if (PopopxBlindRelayProductionHost.shared.isInboundTemporaryContact(contactId)) return true
    if (PopopxMeshBridgeInboundRouting.isBridgeIncomingContactId(contactId)) return true
    if (PopopxBridgeIncomingChats.isBridgeIncoming(contactId)) return true
    return false
  }

  private fun releasePremaskAfterIdentity(
    contactId: Long,
    premaskOnly: Boolean,
    fingerprint: String,
    releasePremasked: (Long) -> Boolean,
  ) {
    if (!premaskOnly) return
    val released = releasePremasked(contactId)
    Log.i(
      "POPOPX_MESH",
      "mesh_identity_recv channel=smp contact=$contactId premask_released=${if (released) 1 else 0} " +
        "fp=${fingerprint.take(8)}",
    )
  }

  /** Fire-and-forget, rate-limited announce on contactConnected/contactSndReady/inbound message. */
  fun requestAnnounce(contactId: Long, reason: String, nowMillis: Long = System.currentTimeMillis()) {
    if (skipsContact(contactId)) return
    val key = localPublicKeyHex()
    if (key == null) {
      Log.i(
        "POPOPX_MESH",
        "mesh_identity_send_skipped contact=$contactId trigger=$reason reason=no_identity",
      )
      return
    }
    synchronized(lock) {
      if (contactId in inFlight) {
        Log.i(
          "POPOPX_MESH",
          "mesh_identity_send_skipped contact=$contactId trigger=$reason reason=in_flight",
        )
        return
      }
      val last = lastSentAt[contactId]
      if (last != null && nowMillis - last < ANNOUNCE_COOLDOWN_MILLIS) {
        Log.i(
          "POPOPX_MESH",
          "mesh_identity_send_skipped contact=$contactId trigger=$reason reason=rate_limited",
        )
        return
      }
      inFlight.add(contactId)
    }
    scope.launch {
      try {
        announceNow(contactId = contactId, keyHex = key, reason = reason, nowMillis = nowMillis)
      } catch (e: CancellationException) {
        throw e
      } catch (e: Throwable) {
        Log.w(
          "POPOPX_MESH",
          "mesh_identity_send_failed channel=smp contact=$contactId trigger=$reason " +
            "reason=${e::class.simpleName}",
        )
      } finally {
        synchronized(lock) { inFlight.remove(contactId) }
      }
    }
  }

  suspend fun announceNow(
    contactId: Long,
    keyHex: String? = localPublicKeyHex(),
    reason: String = "manual",
    nowMillis: Long = System.currentTimeMillis(),
    sendText: suspend (Long, String) -> List<Long> = { id, text ->
      PopopxMeshBridgeProductionDelivery.sendTextToContact(id, text)
    },
    deleteItems: suspend (Long, List<Long>) -> Boolean = { id, itemIds ->
      PopopxMeshBridgeProductionDelivery.deleteInternalItems(id, itemIds)
    },
  ): Boolean {
    if (contactId <= 0L) return false
    val canonical = keyHex?.trim()?.lowercase()?.takeIf { it.isMeshPublicKey() }
    if (canonical == null) {
      Log.w("POPOPX_MESH", "mesh_identity_send_skipped contact=$contactId reason=invalid_key")
      return false
    }
    val frame = PopopxMeshControlFrame.MeshIdentity(canonical)
    val itemIds = try {
      sendText(contactId, frame.text)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      Log.w(
        "POPOPX_MESH",
        "mesh_identity_send_failed channel=smp contact=$contactId trigger=$reason " +
          "reason=${e::class.simpleName}",
      )
      return false
    }
    if (itemIds.isEmpty()) {
      Log.i(
        "POPOPX_MESH",
        "mesh_identity_send_deferred channel=smp contact=$contactId trigger=$reason reason=not_sent",
      )
      return false
    }
    val cleaned = try {
      deleteItems(contactId, itemIds)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      Log.w(
        "POPOPX_MESH",
        "mesh_identity_cleanup_failed contact=$contactId reason=${e::class.simpleName}",
      )
      false
    }
    val sentAt = maxOf(nowMillis, synchronized(lock) { lastSentAt[contactId] ?: 0L })
    synchronized(lock) { lastSentAt[contactId] = sentAt }
    Log.i(
      "POPOPX_MESH",
      "mesh_identity_sent channel=smp contact=$contactId trigger=$reason items=${itemIds.size} " +
        "cleaned=${if (cleaned) 1 else 0}",
    )
    return true
  }

  fun adoptFromSmp(
    contactId: Long,
    rawText: String,
    store: PopopxMeshContactLinkStore = PopopxMeshContactLinkStore(PopopxMeshSecretStore()),
    nowMillis: Long = System.currentTimeMillis(),
    isLiveContact: (Long) -> Boolean = { id ->
      runCatching {
        PopopxMeshBridgeProductionDelivery.productionDirectContactIds().contains(id)
      }.getOrDefault(false)
    },
    onAdopted: (Long) -> Unit = { adoptedContactId ->
      PopopxMessageRouter.shared.requestFlushForContact(adoptedContactId, "mesh_identity_smp")
    },
    releasePremasked: (Long) -> Boolean = { id ->
      val released = PopopxBlindRelayProductionHost.shared.releasePremaskedInboundContact(id, "mesh_identity")
      if (!released) PopopxSilentChatMask.clearPremaskedRelayIds(contactId = id)
      released || !PopopxSilentChatMask.isPremaskedRelayContact(id)
    },
    announce: (Long, String) -> Unit = { id, reason -> requestAnnounce(id, reason) },
  ): PopopxMeshContactLink? {
    if (contactId <= 0L) {
      Log.w("POPOPX_MESH", "mesh_identity_recv channel=smp contact=0 rejected=1 reason=invalid_contact")
      return null
    }
    val trimmed = rawText.trim()
    if (!trimmed.startsWith(PopopxMeshControlFrame.MESH_IDENTITY_PREFIX)) return null
    val frame = parseIdentity(trimmed)
    if (frame == null) {
      Log.w(
        "POPOPX_MESH",
        "mesh_identity_recv channel=smp contact=$contactId rejected=1 reason=invalid_payload",
      )
      return null
    }
    val keyBytes = frame.meshPublicKey.meshHexToBytes()
    if (keyBytes == null || keyBytes.size != PopopxMeshIdentity.KEY_BYTE_COUNT) {
      Log.w(
        "POPOPX_MESH",
        "mesh_identity_recv channel=smp contact=$contactId rejected=1 reason=invalid_key_length",
      )
      return null
    }
    val fingerprint = PopopxMeshIdentity.fingerprintHex(keyBytes)
    val premaskOnly = isPremaskOnly(contactId)
    if (skipsContact(contactId, allowPremasked = premaskOnly)) {
      Log.w(
        "POPOPX_MESH",
        "mesh_identity_recv channel=smp contact=$contactId rejected=1 reason=skipped_contact " +
          "fp=${fingerprint.take(8)}",
      )
      return null
    }
    val matching = store.forFingerprint(fingerprint)
    val own = store.forContact(contactId)
    if (own.isNotEmpty() && own.none { it.meshFingerprint == fingerprint }) {
      Log.w(
        "POPOPX_MESH",
        "mesh_identity_recv channel=smp contact=$contactId rejected=1 reason=unknown_fingerprint " +
          "fp=${fingerprint.take(8)}",
      )
      return null
    }
    val liveMatching = matching.filter { isLiveContact(it.contactId) }
    val senderIsLive = isLiveContact(contactId)
    // A live authenticated sender with no own link is authoritative for this session; fork its row
    // instead of adopting another live contact that shares the key.
    if (liveMatching.isNotEmpty() && !(senderIsLive && own.isEmpty())) {
      val preferred = contactId.takeIf { senderIsLive }
        ?: liveMatching.maxByOrNull { it.updatedAtMillis }?.contactId
      val adopted = store.adoptPublicKey(
        meshPublicKeyHex = frame.meshPublicKey,
        expectedFingerprint = fingerprint,
        preferredContactId = preferred,
        nowMillis = nowMillis,
      )
      if (adopted == null) {
        Log.w(
          "POPOPX_MESH",
          "mesh_identity_recv channel=smp contact=$contactId rejected=1 reason=adopt_failed",
        )
        return null
      }
      Log.i(
        "POPOPX_MESH",
        "mesh_identity_recv channel=smp contact=$contactId adopted=1 preferred=${if (senderIsLive) 1 else 0} " +
          "adopted_contact=${adopted.contactId} fp=${fingerprint.take(8)}",
      )
      releasePremaskAfterIdentity(contactId, premaskOnly, fingerprint, releasePremasked)
      onAdopted(adopted.contactId)
      if (premaskOnly) announce(adopted.contactId, "mesh_identity_adopted")
      return adopted
    }
    if (own.isNotEmpty()) {
      val adopted = store.adoptPublicKey(
        meshPublicKeyHex = frame.meshPublicKey,
        expectedFingerprint = fingerprint,
        preferredContactId = contactId,
        nowMillis = nowMillis,
      )
      if (adopted == null) {
        Log.w(
          "POPOPX_MESH",
          "mesh_identity_recv channel=smp contact=$contactId rejected=1 reason=adopt_failed",
        )
        return null
      }
      Log.i(
        "POPOPX_MESH",
        "mesh_identity_recv channel=smp contact=$contactId adopted=1 preferred=1 " +
          "adopted_contact=${adopted.contactId} fp=${fingerprint.take(8)}",
      )
      releasePremaskAfterIdentity(contactId, premaskOnly, fingerprint, releasePremasked)
      onAdopted(adopted.contactId)
      if (premaskOnly) announce(adopted.contactId, "mesh_identity_adopted")
      return adopted
    }
    val bound = store.bind(
      contactId = contactId,
      meshFingerprint = fingerprint,
      smpIdentity = null,
      nowMillis = nowMillis,
      meshPublicKeyHex = frame.meshPublicKey,
    )
    if (bound == null) {
      Log.w(
        "POPOPX_MESH",
        "mesh_identity_recv channel=smp contact=$contactId rejected=1 reason=adopt_failed",
      )
      return null
    }
    val fork = if (matching.isNotEmpty()) "fork_bound=1 " else ""
    Log.i(
      "POPOPX_MESH",
      "mesh_identity_recv channel=smp contact=$contactId adopted=1 newly_bound=1 preferred=1 ${fork}" +
        "adopted_contact=${bound.contactId} fp=${fingerprint.take(8)}",
    )
    releasePremaskAfterIdentity(contactId, premaskOnly, fingerprint, releasePremasked)
    onAdopted(bound.contactId)
    if (premaskOnly) announce(bound.contactId, "mesh_identity_adopted")
    return bound
  }
}
