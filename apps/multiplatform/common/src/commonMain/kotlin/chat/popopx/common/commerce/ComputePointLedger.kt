package chat.popopx.common.commerce

import chat.popopx.common.crypto.base64UrlDecode
import chat.popopx.common.crypto.base64UrlEncode
import chat.popopx.common.crypto.randomBytes
import chat.popopx.common.live.PopopxPeerServeReceipt
import chat.popopx.common.platform.Log
import kotlinx.serialization.Serializable

/** What a compute-point unlock or tip buys. Offline-only: there is no external payment gateway here. */
enum class PopopxComputeTarget(val wireValue: String, val spendKind: PopopxCreditsEntryKind) {
  LIVE_SESSION("live_session", PopopxCreditsEntryKind.LIVE_UNLOCK),
  CHANNEL_VIDEO("channel_video", PopopxCreditsEntryKind.CHANNEL_VIDEO_UNLOCK);

  companion object {
    fun fromWire(raw: String?): PopopxComputeTarget? = values().firstOrNull { it.wireValue == raw }
  }
}

/**
 * A self-issued, tamper-evident proof of one compute-point unlock. It is persisted inside the sealed
 * compute-state row, so an attacker editing preferences cannot mint an entitlement without the device
 * signing key. Retrying an unlock returns the same receipt and never debits twice.
 */
@Serializable
data class PopopxUnlockReceipt(
  val receiptId: String,
  val targetType: String,
  val targetId: String,
  val amount: Int,
  val transactionId: String,
  val issuedAtMs: Long,
  val nonce: String,
  val issuerPublicKey: String,
  val signature: String,
) {
  fun canonical(): ByteArray = PopopxCommerceSignature.canonical(
    "compute_unlock",
    listOf(
      receiptId,
      targetType,
      targetId,
      amount.toString(),
      transactionId,
      issuedAtMs.toString(),
      nonce,
      issuerPublicKey,
    ),
  )
}

@Serializable
data class PopopxComputeTipRecord(
  val tipId: String,
  val sessionId: String,
  val senderId: String,
  val senderName: String,
  val amount: Int,
  val actionId: String = "",
  val actionTitle: String = "",
  val message: String = "",
  val transactionId: String,
  val createdAtMs: Long,
  val signature: String = "",
) {
  fun canonical(): ByteArray = PopopxCommerceSignature.canonical(
    "compute_tip",
    listOf(
      tipId,
      sessionId,
      senderId,
      amount.toString(),
      actionId,
      transactionId,
      createdAtMs.toString(),
    ),
  )
}

@Serializable
data class PopopxTipLeaderboardEntry(
  val senderId: String,
  val senderName: String,
  val totalAmount: Int,
  val tipCount: Int,
)

@Serializable
data class PopopxComputeTipStats(
  val sessionId: String,
  val totalAmount: Int,
  val tipCount: Int,
  val leaderboard: List<PopopxTipLeaderboardEntry>,
)

sealed class PopopxUnlockResult {
  data class Unlocked(val receipt: PopopxUnlockReceipt) : PopopxUnlockResult()
  data class AlreadyUnlocked(val receipt: PopopxUnlockReceipt) : PopopxUnlockResult()
  data class Insufficient(val balance: Int, val required: Int) : PopopxUnlockResult()
  data class Rejected(val reason: String) : PopopxUnlockResult()
}

sealed class PopopxTipResult {
  data class Sent(val record: PopopxComputeTipRecord, val stats: PopopxComputeTipStats) : PopopxTipResult()
  data class Duplicate(val record: PopopxComputeTipRecord, val stats: PopopxComputeTipStats) : PopopxTipResult()
  data class Insufficient(val balance: Int, val required: Int) : PopopxTipResult()
  data class Rejected(val reason: String) : PopopxTipResult()
}

sealed class PopopxBandwidthRebateResult {
  data class Credited(val points: Int, val totalPoints: Int, val totalBytes: Long) : PopopxBandwidthRebateResult()
  data class Accumulated(val totalPoints: Int, val totalBytes: Long, val pendingBytes: Long) : PopopxBandwidthRebateResult()
  data class Duplicate(val totalPoints: Int, val totalBytes: Long) : PopopxBandwidthRebateResult()
  data class Rejected(val reason: String) : PopopxBandwidthRebateResult()
}

data class PopopxBandwidthRebateSummary(
  val sessionId: String,
  val totalBytes: Long,
  val pendingBytes: Long,
  val totalPoints: Int,
  val receipts: Int,
)

@Serializable
data class PopopxBandwidthReceiptRecord(
  val receiptId: String,
  val sessionId: String,
  val seq: Int,
  val bytes: Long,
  val senderPeerId: String,
  val receiverPeerId: String,
  val createdAtMs: Long,
  val receiverPublicKey: String,
  val signature: String,
)

@Serializable
internal data class PopopxComputeLedgerState(
  val version: Int = 1,
  val unlocks: List<PopopxUnlockReceipt> = emptyList(),
  val tips: List<PopopxComputeTipRecord> = emptyList(),
  val bandwidthReceipts: List<PopopxBandwidthReceiptRecord> = emptyList(),
)

/**
 * The compute-point ledger shared by live admission, live tipping and paid channel videos. It wraps
 * the existing [PopopxCreditsManager] wallet and adds three things it deliberately does not own:
 * idempotent unlock/tip receipts, persistent unlock entitlements and per-live-room tip statistics.
 */
class ComputePointLedger(
  private val manager: PopopxCreditsManager = PopopxCreditsManager.shared,
  private val store: PopopxCommerceStore = PopopxCommerceStore(),
  private val signature: PopopxCommerceSignature = PopopxCommerceSignature.shared,
  private val nowMs: () -> Long = { commerceNowMs() },
  private val newId: () -> String = { commerceNewUuid() },
) {
  private var state = PopopxComputeLedgerState()
  private var loaded = false

  @Synchronized
  private fun loadIfNeeded() {
    if (loaded) return
    loaded = true
    state = store.readComputeState()?.let { raw ->
      runCatching { commerceJson.decodeFromString(PopopxComputeLedgerState.serializer(), raw) }.getOrNull()
    } ?: PopopxComputeLedgerState()
  }

  private fun save() {
    val encoded = commerceJson.encodeToString(PopopxComputeLedgerState.serializer(), state)
    store.writeComputeState(encoded)
  }

  fun balance(): Int = manager.balance

  val observableBalance: Int get() = manager.observableBalance

  @Synchronized
  fun unlockLive(sessionId: String, amount: Int, note: String = "Live entrance"): PopopxUnlockResult =
    unlock(PopopxComputeTarget.LIVE_SESSION, sessionId, amount, note)

  @Synchronized
  fun unlockChannelVideo(videoId: String, amount: Int, note: String = "Channel video unlock"): PopopxUnlockResult =
    unlock(PopopxComputeTarget.CHANNEL_VIDEO, videoId, amount, note)

  @Synchronized
  fun unlock(target: PopopxComputeTarget, targetId: String, amount: Int, note: String): PopopxUnlockResult {
    loadIfNeeded()
    if (targetId.isBlank() || amount <= 0) return PopopxUnlockResult.Rejected("invalid target or amount")
    state.unlocks.firstOrNull { it.targetType == target.wireValue && it.targetId == targetId }?.let {
      return PopopxUnlockResult.AlreadyUnlocked(it)
    }
    val entryId = "compute.unlock.${target.wireValue}.${PopopxCommerceSignature.shortDigest("${target.wireValue}|$targetId")}"
    val spend = manager.spendOnce(entryId, amount, target.spendKind, note)
    val transactionId = when (spend) {
      is PopopxSpendResult.Charged -> spend.entry.id
      is PopopxSpendResult.AlreadySettled -> spend.entryId
      is PopopxSpendResult.Insufficient -> return PopopxUnlockResult.Insufficient(spend.balance, spend.required)
      is PopopxSpendResult.Failed -> return PopopxUnlockResult.Rejected(spend.reason)
    }
    val receiptId = "unlock.${PopopxCommerceSignature.shortDigest("${target.wireValue}|$targetId|$amount|$transactionId")}"
    val nonce = base64UrlEncode(randomBytes(16))
    val issuedAt = nowMs()
    val publicKey = signature.localPublicKeyBase64URL()
    if (publicKey.isEmpty()) return PopopxUnlockResult.Rejected("signing key unavailable")
    val unsigned = PopopxUnlockReceipt(
      receiptId = receiptId,
      targetType = target.wireValue,
      targetId = targetId,
      amount = amount,
      transactionId = transactionId,
      issuedAtMs = issuedAt,
      nonce = nonce,
      issuerPublicKey = publicKey,
      signature = "",
    )
    val sig = signature.signatureBase64URL(unsigned.canonical())
      ?: return PopopxUnlockResult.Rejected("signing failed")
    val receipt = unsigned.copy(signature = sig)
    state = state.copy(unlocks = (state.unlocks + receipt).takeLast(500))
    save()
    return PopopxUnlockResult.Unlocked(receipt)
  }

  @Synchronized
  fun hasUnlockedLive(sessionId: String): Boolean {
    loadIfNeeded()
    return state.unlocks.any {
      it.targetType == PopopxComputeTarget.LIVE_SESSION.wireValue && it.targetId == sessionId && verifyReceipt(it)
    }
  }

  @Synchronized
  fun hasUnlockedChannelVideo(videoId: String): Boolean {
    loadIfNeeded()
    return state.unlocks.any {
      it.targetType == PopopxComputeTarget.CHANNEL_VIDEO.wireValue && it.targetId == videoId && verifyReceipt(it)
    }
  }

  @Synchronized
  fun unlockReceipt(target: PopopxComputeTarget, targetId: String): PopopxUnlockReceipt? {
    loadIfNeeded()
    return state.unlocks.firstOrNull { it.targetType == target.wireValue && it.targetId == targetId }
  }

  /** Public verification hook used by tests and the channel/live gates before trusting a stored receipt. */
  fun verifyReceipt(receipt: PopopxUnlockReceipt): Boolean {
    if (receipt.targetType.isBlank() || receipt.targetId.isBlank() || receipt.amount <= 0) return false
    if (PopopxComputeTarget.fromWire(receipt.targetType) == null) return false
    if (receipt.issuerPublicKey.isEmpty() || receipt.signature.isEmpty()) return false
    if (receipt.issuerPublicKey != signature.localPublicKeyBase64URL()) return false
    if (base64UrlDecode(receipt.nonce)?.size != 16) return false
    return signature.verify(receipt.signature, receipt.canonical(), receipt.issuerPublicKey)
  }

  @Synchronized
  fun verifyStoredReceipt(receipt: PopopxUnlockReceipt): Boolean = verifyReceipt(receipt)

  @Synchronized
  fun tipLive(
    sessionId: String,
    senderId: String,
    senderName: String,
    amount: Int,
    actionId: String? = null,
    actionTitle: String? = null,
    message: String? = null,
    tipId: String? = null,
  ): PopopxTipResult {
    loadIfNeeded()
    if (sessionId.isBlank() || senderId.isBlank() || amount <= 0) {
      return PopopxTipResult.Rejected("invalid tip")
    }
    val id = tipId?.takeIf { it.isNotBlank() } ?: newId()
    state.tips.firstOrNull { it.tipId == id && it.sessionId == sessionId }?.let {
      return PopopxTipResult.Duplicate(it, statsFor(sessionId))
    }
    val entryId = "compute.tip.$id"
    val spend = manager.spendOnce(entryId, amount, PopopxCreditsEntryKind.LIVE_TIP, "Live tip")
    val transactionId = when (spend) {
      is PopopxSpendResult.Charged -> spend.entry.id
      is PopopxSpendResult.AlreadySettled -> spend.entryId
      is PopopxSpendResult.Insufficient -> return PopopxTipResult.Insufficient(spend.balance, spend.required)
      is PopopxSpendResult.Failed -> return PopopxTipResult.Rejected(spend.reason)
    }
    val cleanAction = actionId?.trim().orEmpty()
    val createdAt = nowMs()
    val unsigned = PopopxComputeTipRecord(
      tipId = id,
      sessionId = sessionId,
      senderId = senderId,
      senderName = senderName.trim().take(32).ifEmpty { "Guest" },
      amount = amount,
      actionId = cleanAction,
      actionTitle = actionTitle?.trim().orEmpty().take(32),
      message = message?.trim().orEmpty().take(120),
      transactionId = transactionId,
      createdAtMs = createdAt,
      signature = "",
    )
    val sig = signature.signatureBase64URL(unsigned.canonical()).orEmpty()
    val record = unsigned.copy(signature = sig)
    state = state.copy(tips = (state.tips + record).takeLast(1_000))
    save()
    return PopopxTipResult.Sent(record, statsFor(sessionId))
  }

  @Synchronized
  fun tipStats(sessionId: String): PopopxComputeTipStats {
    loadIfNeeded()
    return statsFor(sessionId)
  }

  @Synchronized
  fun leaderboard(sessionId: String): List<PopopxTipLeaderboardEntry> = tipStats(sessionId).leaderboard

  @Synchronized
  fun tipsForSession(sessionId: String): List<PopopxComputeTipRecord> {
    loadIfNeeded()
    return state.tips.filter { it.sessionId == sessionId }
  }

  @Synchronized
  fun totalTipsForSession(sessionId: String): Int = tipStats(sessionId).totalAmount

  /**
   * Accumulates a receiver-signed P2P serve receipt; every complete 10 MB of validated served ciphertext credits one
   * compute point idempotently. A receipt can be replayed safely and is rejected if its Ed25519 signature fails.
   */
  @Synchronized
  fun creditBandwidthReceipt(receipt: PopopxPeerServeReceipt): PopopxBandwidthRebateResult {
    loadIfNeeded()
    if (receipt.sessionId.isBlank() || receipt.bytes <= 0L || receipt.receiptId.isBlank()) {
      return PopopxBandwidthRebateResult.Rejected("invalid receipt")
    }
    if (!receipt.verify()) return PopopxBandwidthRebateResult.Rejected("bad receipt signature")
    val existing = bandwidthReceiptsFor(receipt.sessionId)
    val beforeBytes = existing.sumOf { it.bytes }
    val beforePoints = bandwidthPoints(beforeBytes)
    if (existing.any { it.receiptId == receipt.receiptId }) {
      return PopopxBandwidthRebateResult.Duplicate(beforePoints, beforeBytes)
    }
    val record = PopopxBandwidthReceiptRecord(
      receiptId = receipt.receiptId,
      sessionId = receipt.sessionId,
      seq = receipt.seq,
      bytes = receipt.bytes,
      senderPeerId = receipt.senderPeerId,
      receiverPeerId = receipt.receiverPeerId,
      createdAtMs = receipt.createdAtMs,
      receiverPublicKey = receipt.receiverPublicKey,
      signature = receipt.signature,
    )
    state = state.copy(bandwidthReceipts = (state.bandwidthReceipts + record).takeLast(MAX_BANDWIDTH_RECEIPTS))
    save()
    val afterBytes = beforeBytes + receipt.bytes
    val afterPoints = bandwidthPoints(afterBytes)
    val delta = afterPoints - beforePoints
    if (delta > 0) {
      val entryId = "compute.bandwidth.${receipt.sessionId}.$afterPoints"
      val credited = manager.creditBandwidthRebate(entryId, delta, "Live P2P sharing $afterPoints compute point(s)")
      if (!credited) {
        Log.w("POPOPX_COMMERCE", "bandwidth_rebate_duplicate session=${receipt.sessionId} points=$afterPoints")
      }
      return PopopxBandwidthRebateResult.Credited(delta, afterPoints, afterBytes)
    }
    return PopopxBandwidthRebateResult.Accumulated(afterPoints, afterBytes, afterBytes - afterPoints.toLong() * BANDWIDTH_REBATE_UNIT_BYTES)
  }

  @Synchronized
  fun bandwidthRebateSummary(sessionId: String): PopopxBandwidthRebateSummary {
    loadIfNeeded()
    val receipts = bandwidthReceiptsFor(sessionId)
    val bytes = receipts.sumOf { it.bytes }
    val points = bandwidthPoints(bytes)
    return PopopxBandwidthRebateSummary(
      sessionId = sessionId,
      totalBytes = bytes,
      pendingBytes = bytes - points.toLong() * BANDWIDTH_REBATE_UNIT_BYTES,
      totalPoints = points,
      receipts = receipts.size,
    )
  }

  private fun bandwidthReceiptsFor(sessionId: String): List<PopopxBandwidthReceiptRecord> =
    state.bandwidthReceipts.filter { it.sessionId == sessionId }

  private fun bandwidthPoints(bytes: Long): Int =
    if (bytes <= 0L) 0 else (bytes / BANDWIDTH_REBATE_UNIT_BYTES).toInt()

  @Synchronized
  fun wipeComputeState() {
    state = PopopxComputeLedgerState()
    loaded = true
    save()
  }

  private fun statsFor(sessionId: String): PopopxComputeTipStats {
    val sessionTips = state.tips.filter { it.sessionId == sessionId }
    val grouped = LinkedHashMap<String, PopopxTipLeaderboardEntry>()
    for (tip in sessionTips) {
      val current = grouped[tip.senderId]
      grouped[tip.senderId] = if (current == null) {
        PopopxTipLeaderboardEntry(tip.senderId, tip.senderName, tip.amount, 1)
      } else {
        current.copy(
          senderName = tip.senderName.ifBlank { current.senderName },
          totalAmount = current.totalAmount + tip.amount,
          tipCount = current.tipCount + 1,
        )
      }
    }
    val leaderboard = grouped.values.sortedWith(
      compareByDescending<PopopxTipLeaderboardEntry> { it.totalAmount }
        .thenBy { it.senderName }
        .thenBy { it.senderId },
    )
    return PopopxComputeTipStats(
      sessionId = sessionId,
      totalAmount = sessionTips.sumOf { it.amount },
      tipCount = sessionTips.size,
      leaderboard = leaderboard,
    )
  }

  companion object {
    const val BANDWIDTH_REBATE_UNIT_BYTES = 10L * 1024L * 1024L
    const val MAX_BANDWIDTH_RECEIPTS = 2_000
    val shared: ComputePointLedger by lazy { ComputePointLedger() }
  }
}
