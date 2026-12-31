package chat.popopx.common.live

import chat.popopx.common.commerce.ComputePointLedger
import chat.popopx.common.commerce.PopopxComputeTipRecord
import chat.popopx.common.commerce.PopopxCreditsManager
import chat.popopx.common.commerce.PopopxUnlockReceipt
import chat.popopx.common.commerce.PopopxUnlockResult
import chat.popopx.common.crypto.AEAD_NONCE_BYTES
import chat.popopx.common.crypto.aesGcmOpen
import chat.popopx.common.crypto.aesGcmSeal
import chat.popopx.common.crypto.base64UrlDecode
import chat.popopx.common.crypto.base64UrlEncode
import chat.popopx.common.crypto.ed25519Sign
import chat.popopx.common.crypto.ed25519Verify
import chat.popopx.common.crypto.randomBytes
import chat.popopx.common.media.pipeline.PopopxQualityPreset
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

// MARK: - Actions & session configuration

@Serializable
data class PopopxLiveAction(
  val id: String,
  val title: String,
  val pricePoints: Int,
  val durationSeconds: Int = 30,
) {
  fun validate(): List<String> {
    val errors = ArrayList<String>()
    if (id.isBlank()) errors.add("action id blank")
    if (title.isBlank()) errors.add("action title blank")
    if (pricePoints <= 0) errors.add("action price must be positive")
    if (durationSeconds !in 5..300) errors.add("action duration out of range")
    return errors
  }
}

object PopopxLiveActionCatalog {
  const val MAX_ACTIONS = 4
  const val MIN_ACTIONS = 3

  fun defaults(): List<PopopxLiveAction> = listOf(
    PopopxLiveAction("thanks_heart", "感谢比心", 10, 20),
    PopopxLiveAction("voice_wish", "语音祝福", 20, 20),
    PopopxLiveAction("talent_show", "才艺展示", 50, 45),
    PopopxLiveAction("fan_request", "粉丝点单", 100, 60),
  )

  /** Keeps 1..4 valid entries in order; an empty or broken list falls back to the default set. */
  fun normalize(actions: List<PopopxLiveAction>): List<PopopxLiveAction> {
    val seen = LinkedHashSet<String>()
    val cleaned = actions.mapNotNull { action ->
      val trimmedId = action.id.trim()
      val trimmedTitle = action.title.trim().take(24)
      if (trimmedId.isEmpty() || trimmedTitle.isEmpty() || action.pricePoints <= 0) return@mapNotNull null
      if (!seen.add(trimmedId)) return@mapNotNull null
      action.copy(
        id = trimmedId,
        title = trimmedTitle,
        pricePoints = action.pricePoints.coerceIn(1, 100_000),
        durationSeconds = action.durationSeconds.coerceIn(5, 300),
      )
    }.take(MAX_ACTIONS)
    return if (cleaned.isEmpty()) defaults() else cleaned
  }

  fun validate(actions: List<PopopxLiveAction>): List<String> {
    val errors = ArrayList<String>()
    if (actions.size !in MIN_ACTIONS..MAX_ACTIONS) errors.add("expected $MIN_ACTIONS..$MAX_ACTIONS actions")
    val ids = HashSet<String>()
    for (action in actions) {
      errors.addAll(action.validate())
      if (!ids.add(action.id)) errors.add("duplicate action id")
    }
    return errors
  }
}

@Serializable
data class PopopxLiveSessionConfig(
  val sessionId: String,
  val title: String,
  val hostId: String,
  val hostName: String,
  /** Where the live was started from: discover, chat, group or channel. */
  val targetKind: String = "discover",
  val targetId: String = "",
  val qualityPreset: String = PopopxQualityPreset.default.wireValue,
  val cameraFront: Boolean = false,
  val microphoneEnabled: Boolean = true,
  val requiresPoints: Boolean = false,
  val entrancePoints: Int = 0,
  val chatPolicy: String = PopopxLiveChatPolicy.EVERYONE,
  val actions: List<PopopxLiveAction> = PopopxLiveActionCatalog.defaults(),
  val createdAtMs: Long = 0L,
  /** Numeric group bound to a group-scoped live/stage room (0 when not started inside a group). */
  val groupId: Long = 0L,
  /** Blank keeps the room default (group rooms default to the free online meeting mode). */
  val stageMode: String = "",
) {
  val resolvedQuality: PopopxQualityPreset get() = PopopxQualityPreset.fromWire(qualityPreset) ?: PopopxQualityPreset.default
  val resolvedActions: List<PopopxLiveAction> get() = PopopxLiveActionCatalog.normalize(actions)
  val paidEntrance: Boolean get() = requiresPoints && entrancePoints > 0
  val entranceCost: Int get() = if (paidEntrance) entrancePoints else 0
  val resolvedChatPolicy: String
    get() = if (chatPolicy == PopopxLiveChatPolicy.PAID_ONLY) PopopxLiveChatPolicy.PAID_ONLY else PopopxLiveChatPolicy.EVERYONE
  val resolvedStageMode: PopopxStageMode
    get() = PopopxStageMode.fromWire(stageMode) ?: PopopxStageMode.MEETING
  val groupScoped: Boolean
    get() = targetKind == "group" || groupId > 0L

  fun validate(): List<String> {
    val errors = ArrayList<String>()
    if (sessionId.isBlank()) errors.add("session id blank")
    if (title.trim().isEmpty()) errors.add("title blank")
    if (hostId.isBlank()) errors.add("host id blank")
    if (entrancePoints < 0) errors.add("entrance points negative")
    if (requiresPoints && entrancePoints <= 0) errors.add("paid live requires positive entrance points")
    if (groupId < 0L) errors.add("group id negative")
    if (stageMode.isNotBlank() && PopopxStageMode.fromWire(stageMode) == null) errors.add("unknown stage mode")
    errors.addAll(PopopxLiveActionCatalog.validate(resolvedActions))
    return errors
  }
}

object PopopxLiveChatPolicy {
  const val EVERYONE = "everyone"
  const val PAID_ONLY = "paid_only"
}

// MARK: - Paywall state machine (15 second free preview)

sealed class PopopxLiveGateState {
  data object Free : PopopxLiveGateState()
  data class Preview(val endsAtMs: Long) : PopopxLiveGateState() {
    fun remainingMs(nowMs: Long): Long = (endsAtMs - nowMs).coerceAtLeast(0L)
  }
  data object Locked : PopopxLiveGateState()
  data object Unlocking : PopopxLiveGateState()
  data class Unlocked(val receipt: PopopxUnlockReceipt) : PopopxLiveGateState()
  data class Insufficient(val balance: Int, val required: Int) : PopopxLiveGateState()
  data class Failed(val reason: String) : PopopxLiveGateState()
}

class PopopxLivePaywallGate(
  val requiredPoints: Int,
  val previewDurationMs: Long = DEFAULT_PREVIEW_MS,
) {
  var state: PopopxLiveGateState = PopopxLiveGateState.Locked
    private set

  val isPaid: Boolean get() = requiredPoints > 0

  val canPlay: Boolean
    get() = when (val current = state) {
      PopopxLiveGateState.Free, is PopopxLiveGateState.Preview, is PopopxLiveGateState.Unlocked -> true
      PopopxLiveGateState.Locked, PopopxLiveGateState.Unlocking,
      is PopopxLiveGateState.Insufficient, is PopopxLiveGateState.Failed -> false
    }

  val overlayVisible: Boolean
    get() = when (state) {
      PopopxLiveGateState.Locked, PopopxLiveGateState.Unlocking,
      is PopopxLiveGateState.Insufficient, is PopopxLiveGateState.Failed -> true
      else -> false
    }

  fun start(nowMs: Long, ledger: ComputePointLedger? = null, sessionId: String = ""): PopopxLiveGateState {
    if (requiredPoints <= 0) {
      state = PopopxLiveGateState.Free
      return state
    }
    if (ledger != null && sessionId.isNotBlank()) {
      val receipt = ledger.unlockReceipt(chat.popopx.common.commerce.PopopxComputeTarget.LIVE_SESSION, sessionId)
      if (receipt != null && ledger.verifyReceipt(receipt)) {
        state = PopopxLiveGateState.Unlocked(receipt)
        return state
      }
    }
    state = PopopxLiveGateState.Preview(nowMs + previewDurationMs)
    return state
  }

  fun tick(nowMs: Long): PopopxLiveGateState {
    val current = state
    if (current is PopopxLiveGateState.Preview && current.remainingMs(nowMs) <= 0L) {
      state = PopopxLiveGateState.Locked
    }
    return state
  }

  fun previewRemainingMs(nowMs: Long): Long = (state as? PopopxLiveGateState.Preview)?.remainingMs(nowMs) ?: 0L

  fun beginUnlock(): Boolean {
    if (requiredPoints <= 0) return false
    if (state is PopopxLiveGateState.Unlocked || state is PopopxLiveGateState.Unlocking) return false
    state = PopopxLiveGateState.Unlocking
    return true
  }

  fun completeUnlock(result: PopopxUnlockResult): PopopxLiveGateState {
    state = when (result) {
      is PopopxUnlockResult.Unlocked -> PopopxLiveGateState.Unlocked(result.receipt)
      is PopopxUnlockResult.AlreadyUnlocked -> PopopxLiveGateState.Unlocked(result.receipt)
      is PopopxUnlockResult.Insufficient -> PopopxLiveGateState.Insufficient(result.balance, result.required)
      is PopopxUnlockResult.Rejected -> PopopxLiveGateState.Failed(result.reason)
    }
    return state
  }

  fun confirmUnlock(ledger: ComputePointLedger, sessionId: String): PopopxLiveGateState {
    if (!beginUnlock()) return state
    return completeUnlock(ledger.unlockLive(sessionId, requiredPoints))
  }

  fun restoreUnlocked(receipt: PopopxUnlockReceipt): PopopxLiveGateState {
    state = PopopxLiveGateState.Unlocked(receipt)
    return state
  }

  companion object {
    const val DEFAULT_PREVIEW_MS = 15_000L
  }
}

// MARK: - Chat permission / length / throttle gate

sealed class PopopxLiveChatGateResult {
  data class Allowed(val text: String) : PopopxLiveChatGateResult()
  data object Empty : PopopxLiveChatGateResult()
  data class TooLong(val maxChars: Int) : PopopxLiveChatGateResult()
  data object PaidOnly : PopopxLiveChatGateResult()
  data class Throttled(val remainingMs: Long) : PopopxLiveChatGateResult()
}

class PopopxLiveChatGate(
  val maxChars: Int = DEFAULT_MAX_CHARS,
  val throttleMs: Long = DEFAULT_THROTTLE_MS,
) {
  private var lastSentAtMs: Long? = null

  fun check(
    text: String,
    policy: String,
    hasPaidAccess: Boolean,
    nowMs: Long,
    isHost: Boolean = false,
  ): PopopxLiveChatGateResult {
    val trimmed = text.trim()
    if (trimmed.isEmpty()) return PopopxLiveChatGateResult.Empty
    if (trimmed.length > maxChars) return PopopxLiveChatGateResult.TooLong(maxChars)
    if (!isHost && policy == PopopxLiveChatPolicy.PAID_ONLY && !hasPaidAccess) {
      return PopopxLiveChatGateResult.PaidOnly
    }
    val last = lastSentAtMs
    if (!isHost && last != null) {
      val elapsed = nowMs - last
      if (elapsed in 0 until throttleMs) return PopopxLiveChatGateResult.Throttled(throttleMs - elapsed)
    }
    return PopopxLiveChatGateResult.Allowed(trimmed)
  }

  fun submit(
    text: String,
    policy: String,
    hasPaidAccess: Boolean,
    nowMs: Long,
    isHost: Boolean = false,
  ): PopopxLiveChatGateResult {
    val result = check(text, policy, hasPaidAccess, nowMs, isHost)
    if (result is PopopxLiveChatGateResult.Allowed) lastSentAtMs = nowMs
    return result
  }

  fun reset() {
    lastSentAtMs = null
  }

  companion object {
    const val DEFAULT_MAX_CHARS = 120
    const val DEFAULT_THROTTLE_MS = 700L
  }
}

// MARK: - Wire payloads

@Serializable
data class PopopxLiveChatMessage(
  val messageId: String,
  val sessionId: String,
  val senderId: String,
  val senderName: String,
  val text: String,
  val createdAtMs: Long,
  val tipHighlight: Boolean = false,
  val tipAmount: Int = 0,
) {
  fun canonical(): ByteArray = buildString {
    append("popopx.live.chat.v1|")
    append(messageId).append('|')
    append(sessionId).append('|')
    append(senderId).append('|')
    append(senderName).append('|')
    append(text).append('|')
    append(createdAtMs).append('|')
    append(if (tipHighlight) 1 else 0).append('|')
    append(tipAmount)
  }.encodeToByteArray()
}

/**
 * The payload a viewer signs/seals when a compute-point tip selects a host action. It is sent to the host
 * and all viewers so every client can render the same action banner and queue the host cue card.
 */
@Serializable
data class PopopxLiveActionTipPayload(
  val version: Int = 1,
  val tipId: String,
  val sessionId: String,
  val senderId: String,
  val senderName: String,
  val actionId: String,
  val actionTitle: String,
  val amount: Int,
  val message: String = "",
  val createdAtMs: Long = 0L,
  val transactionId: String = "",
  val signature: String = "",
  /** Optional co-speaker/guest receiving this action tip; blank targets the host/main stage. */
  val targetSpeakerId: String = "",
) {
  fun canonical(): ByteArray = buildString {
    append("popopx.live.action_tip.v1|")
    append(version).append('|')
    append(tipId).append('|')
    append(sessionId).append('|')
    append(senderId).append('|')
    append(senderName).append('|')
    append(actionId).append('|')
    append(actionTitle).append('|')
    append(amount).append('|')
    append(message).append('|')
    append(createdAtMs).append('|')
    append(transactionId)
    if (targetSpeakerId.isNotBlank()) append('|').append(targetSpeakerId)
  }.encodeToByteArray()

  fun validate(): Boolean =
    version == 1 &&
      tipId.isNotBlank() &&
      sessionId.isNotBlank() &&
      senderId.isNotBlank() &&
      actionId.isNotBlank() &&
      actionTitle.isNotBlank() &&
      amount > 0 &&
      message.length <= 120 &&
      targetSpeakerId.length <= 64
}

@Serializable
data class PopopxLiveLikeFrame(
  val sessionId: String,
  val windowStartMs: Long,
  val windowEndMs: Long,
  val totalLikes: Int,
  val likesByViewer: Map<String, Int> = emptyMap(),
  val onlineViewerIds: Set<String> = emptySet(),
)

@Serializable
data class PopopxLiveCueBroadcast(
  val cueId: String,
  val tipId: String,
  val sessionId: String,
  val viewerId: String,
  val viewerName: String,
  val actionId: String,
  val actionTitle: String,
  val amount: Int,
  val status: String,
  val createdAtMs: Long,
  val startedAtMs: Long = 0L,
  val completedAtMs: Long = 0L,
  val durationSeconds: Int = 30,
)

/**
 * Encrypted live control frames. Chat text, action-tip payloads and cue updates are sealed with the
 * same session content key as the media segments (AES-GCM with a per-frame random nonce and AAD).
 */
object PopopxLiveWire {
  private val json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
  }

  fun sealJson(contentKey: ByteArray, aad: String, plaintext: ByteArray): String? {
    if (contentKey.size != 32) return null
    val nonce = randomBytes(AEAD_NONCE_BYTES)
    val sealed = aesGcmSeal(contentKey, nonce, plaintext, aad.encodeToByteArray()) ?: return null
    return base64UrlEncode(nonce + sealed)
  }

  fun openJson(contentKey: ByteArray, aad: String, encoded: String): ByteArray? {
    if (contentKey.size != 32) return null
    val packed = base64UrlDecode(encoded) ?: return null
    if (packed.size <= AEAD_NONCE_BYTES) return null
    val nonce = packed.copyOfRange(0, AEAD_NONCE_BYTES)
    val ciphertext = packed.copyOfRange(AEAD_NONCE_BYTES, packed.size)
    return aesGcmOpen(contentKey, nonce, ciphertext, aad.encodeToByteArray())
  }

  fun encodeChatMessage(message: PopopxLiveChatMessage, contentKey: ByteArray): String? {
    if (message.messageId.isBlank() || message.sessionId.isBlank() || message.text.isBlank()) return null
    val aad = "popopx.live.chat.v1|${message.sessionId}"
    return sealJson(contentKey, aad, json.encodeToString(message).encodeToByteArray())
  }

  fun decodeChatMessage(encoded: String, contentKey: ByteArray, expectedSessionId: String): PopopxLiveChatMessage? {
    val aad = "popopx.live.chat.v1|$expectedSessionId"
    val raw = openJson(contentKey, aad, encoded) ?: return null
    val message = runCatching {
      json.decodeFromString(PopopxLiveChatMessage.serializer(), raw.decodeToString())
    }.getOrNull() ?: return null
    if (message.sessionId != expectedSessionId || message.messageId.isBlank() || message.text.isBlank()) return null
    return message
  }

  fun encodeActionTip(payload: PopopxLiveActionTipPayload, contentKey: ByteArray): String? {
    if (!payload.validate()) return null
    val aad = "popopx.live.action_tip.v1|${payload.sessionId}"
    return sealJson(contentKey, aad, json.encodeToString(payload).encodeToByteArray())
  }

  fun decodeActionTip(encoded: String, contentKey: ByteArray, expectedSessionId: String): PopopxLiveActionTipPayload? {
    val aad = "popopx.live.action_tip.v1|$expectedSessionId"
    val raw = openJson(contentKey, aad, encoded) ?: return null
    val payload = runCatching {
      json.decodeFromString(PopopxLiveActionTipPayload.serializer(), raw.decodeToString())
    }.getOrNull() ?: return null
    if (payload.sessionId != expectedSessionId || !payload.validate()) return null
    return payload
  }

  fun encodeCue(cue: PopopxLiveCueBroadcast, contentKey: ByteArray): String? {
    if (cue.cueId.isBlank() || cue.sessionId.isBlank()) return null
    val aad = "popopx.live.cue.v1|${cue.sessionId}"
    return sealJson(contentKey, aad, json.encodeToString(cue).encodeToByteArray())
  }

  fun decodeCue(encoded: String, contentKey: ByteArray, expectedSessionId: String): PopopxLiveCueBroadcast? {
    val aad = "popopx.live.cue.v1|$expectedSessionId"
    val raw = openJson(contentKey, aad, encoded) ?: return null
    val cue = runCatching {
      json.decodeFromString(PopopxLiveCueBroadcast.serializer(), raw.decodeToString())
    }.getOrNull() ?: return null
    if (cue.sessionId != expectedSessionId || cue.cueId.isBlank()) return null
    return cue
  }

  fun encodeLikeFrame(frame: PopopxLiveLikeFrame): String = json.encodeToString(frame)

  fun decodeLikeFrame(encoded: String): PopopxLiveLikeFrame? = runCatching {
    json.decodeFromString(PopopxLiveLikeFrame.serializer(), encoded)
  }.getOrNull()

  fun signActionTip(payload: PopopxLiveActionTipPayload, privateKey: ByteArray): String? =
    ed25519Sign(privateKey, payload.canonical())?.let { base64UrlEncode(it) }

  fun verifyActionTipSignature(payload: PopopxLiveActionTipPayload, publicKey: ByteArray): Boolean {
    val sig = base64UrlDecode(payload.signature) ?: return false
    return ed25519Verify(publicKey, payload.canonical(), sig)
  }

  fun actionTipFromRecord(record: PopopxComputeTipRecord): PopopxLiveActionTipPayload =
    PopopxLiveActionTipPayload(
      tipId = record.tipId,
      sessionId = record.sessionId,
      senderId = record.senderId,
      senderName = record.senderName,
      actionId = record.actionId,
      actionTitle = record.actionTitle,
      amount = record.amount,
      message = record.message,
      createdAtMs = record.createdAtMs,
      transactionId = record.transactionId,
      signature = record.signature,
    )
}

// MARK: - Action cue queue

@Serializable
enum class PopopxActionCueStatus { PENDING, IN_PROGRESS, COMPLETED, EXPIRED }

@Serializable
data class PopopxActionCueSnapshot(
  val cueId: String,
  val tipId: String,
  val sessionId: String,
  val viewerId: String,
  val viewerName: String,
  val actionId: String,
  val actionTitle: String,
  val amount: Int,
  val createdAtMs: Long,
  val durationSeconds: Int = 30,
  val status: PopopxActionCueStatus = PopopxActionCueStatus.PENDING,
  val startedAtMs: Long = 0L,
  val completedAtMs: Long = 0L,
) {
  fun remainingMs(nowMs: Long): Long {
    if (status != PopopxActionCueStatus.IN_PROGRESS) {
      return durationSeconds.coerceAtLeast(1).toLong() * 1_000L
    }
    val endsAt = startedAtMs + durationSeconds.coerceAtLeast(1).toLong() * 1_000L
    return (endsAt - nowMs).coerceAtLeast(0L)
  }

  fun toBroadcast(): PopopxLiveCueBroadcast = PopopxLiveCueBroadcast(
    cueId = cueId,
    tipId = tipId,
    sessionId = sessionId,
    viewerId = viewerId,
    viewerName = viewerName,
    actionId = actionId,
    actionTitle = actionTitle,
    amount = amount,
    status = status.name.lowercase(),
    createdAtMs = createdAtMs,
    startedAtMs = startedAtMs,
    completedAtMs = completedAtMs,
    durationSeconds = durationSeconds,
  )
}

sealed class PopopxActionQueueResult {
  data class Added(val cue: PopopxActionCueSnapshot) : PopopxActionQueueResult()
  data class Duplicate(val cue: PopopxActionCueSnapshot) : PopopxActionQueueResult()
  data class Rejected(val reason: String) : PopopxActionQueueResult()
  data class Transitioned(val cue: PopopxActionCueSnapshot) : PopopxActionQueueResult()
  data object NotFound : PopopxActionQueueResult()
}

/**
 * Host-side pending action queue. Incoming action tips enqueue a PENDING cue; the host activates the
 * oldest cue (IN_PROGRESS with countdown), then marks it COMPLETED. Overdue active cues expire.
 */
class PopopxActionCueQueue(
  private val maxSize: Int = 20,
) {
  private val cues = ArrayList<PopopxActionCueSnapshot>()

  @Synchronized
  fun enqueue(cue: PopopxActionCueSnapshot): PopopxActionQueueResult {
    if (cue.cueId.isBlank() || cue.sessionId.isBlank() || cue.actionTitle.isBlank() || cue.amount <= 0) {
      return PopopxActionQueueResult.Rejected("invalid cue")
    }
    cues.firstOrNull { it.tipId == cue.tipId || it.cueId == cue.cueId }?.let {
      return PopopxActionQueueResult.Duplicate(it)
    }
    if (cues.count { it.status == PopopxActionCueStatus.PENDING || it.status == PopopxActionCueStatus.IN_PROGRESS } >= maxSize) {
      return PopopxActionQueueResult.Rejected("queue full")
    }
    val added = cue.copy(status = PopopxActionCueStatus.PENDING, startedAtMs = 0L, completedAtMs = 0L)
    cues.add(added)
    return PopopxActionQueueResult.Added(added)
  }

  @Synchronized
  fun begin(cueId: String, nowMs: Long): PopopxActionQueueResult {
    val index = cues.indexOfFirst { it.cueId == cueId }
    if (index < 0) return PopopxActionQueueResult.NotFound
    val current = cues[index]
    if (current.status != PopopxActionCueStatus.PENDING) return PopopxActionQueueResult.Transitioned(current)
    val started = current.copy(status = PopopxActionCueStatus.IN_PROGRESS, startedAtMs = nowMs)
    cues[index] = started
    return PopopxActionQueueResult.Transitioned(started)
  }

  @Synchronized
  fun activateNext(nowMs: Long): PopopxActionCueSnapshot? {
    cues.firstOrNull { it.status == PopopxActionCueStatus.IN_PROGRESS }?.let { return it }
    val next = cues.firstOrNull { it.status == PopopxActionCueStatus.PENDING } ?: return null
    return when (val result = begin(next.cueId, nowMs)) {
      is PopopxActionQueueResult.Transitioned -> result.cue
      else -> null
    }
  }

  @Synchronized
  fun complete(cueId: String, nowMs: Long): PopopxActionQueueResult {
    val index = cues.indexOfFirst { it.cueId == cueId }
    if (index < 0) return PopopxActionQueueResult.NotFound
    val current = cues[index]
    if (current.status != PopopxActionCueStatus.PENDING && current.status != PopopxActionCueStatus.IN_PROGRESS) {
      return PopopxActionQueueResult.Transitioned(current)
    }
    val done = current.copy(status = PopopxActionCueStatus.COMPLETED, completedAtMs = nowMs)
    cues[index] = done
    return PopopxActionQueueResult.Transitioned(done)
  }

  @Synchronized
  fun expireOverdue(nowMs: Long): List<PopopxActionCueSnapshot> {
    val expired = ArrayList<PopopxActionCueSnapshot>()
    for (index in cues.indices) {
      val cue = cues[index]
      if (cue.status == PopopxActionCueStatus.IN_PROGRESS && cue.remainingMs(nowMs) <= 0L) {
        val next = cue.copy(status = PopopxActionCueStatus.EXPIRED)
        cues[index] = next
        expired.add(next)
      }
    }
    return expired
  }

  @Synchronized
  fun active(): PopopxActionCueSnapshot? = cues.firstOrNull { it.status == PopopxActionCueStatus.IN_PROGRESS }

  @Synchronized
  fun pending(): List<PopopxActionCueSnapshot> = cues.filter { it.status == PopopxActionCueStatus.PENDING }

  @Synchronized
  fun snapshots(): List<PopopxActionCueSnapshot> = cues.toList()

  @Synchronized
  fun clear() {
    cues.clear()
  }
}

internal fun popopxLiveNewId(prefix: String): String =
  "$prefix.${base64UrlEncode(randomBytes(9))}"

internal fun popopxLiveBalance(manager: PopopxCreditsManager): Int = manager.balance
