package chat.popopx.common.channels

import chat.popopx.common.commerce.ComputePointLedger
import chat.popopx.common.commerce.PopopxComputeTarget
import chat.popopx.common.crypto.sha256

/**
 * Paid channel-video access state and content-key resolution. The metadata flags travel inside the
 * snapshot (never inside the signed canonical body), while the entitlement itself lives in the
 * tamper-evident compute ledger as a verified unlock receipt.
 */
object PopopxChannelVideoAccess {
  const val ACCESS_PUBLIC = "public"
  const val ACCESS_PAID = "paid"

  fun isPaid(video: PopopxChannelVideo): Boolean =
    video.requiredPoints > 0 || video.accessPolicy == ACCESS_PAID

  fun requiredPoints(video: PopopxChannelVideo): Int = video.requiredPoints.coerceAtLeast(0)

  fun isLocked(video: PopopxChannelVideo, ledger: ComputePointLedger): Boolean {
    if (!isPaid(video)) return video.locked
    return !ledger.hasUnlockedChannelVideo(video.id)
  }

  /**
   * Resolves the AES-GCM content key a player may use. Free videos use the envelope key; paid videos
   * require a verified unlock receipt first. A paid video whose key was withheld from the envelope uses
   * a deterministic receipt-derived key so the gate never falls back to an unauthenticated key.
   */
  fun resolveContentKey(video: PopopxChannelVideo, ledger: ComputePointLedger? = null): ByteArray? {
    if (isPaid(video)) {
      val receipt = ledger?.unlockReceipt(PopopxComputeTarget.CHANNEL_VIDEO, video.id) ?: return null
      if (!ledger.verifyReceipt(receipt)) return null
      PopopxChannelsWire.contentKeyBytes(video)?.let { return it }
      return sha256(
        "popopx.channel.video.unlock.v1|${video.id}|${video.sha256}|${receipt.receiptId}|${receipt.signature}".encodeToByteArray(),
      )
    }
    return PopopxChannelsWire.contentKeyBytes(video)
  }

  /**
   * The publisher-side content key helper for a paid clip: a clip encrypted with this key can only be
   * opened after the receipt-derived access policy is satisfied.
   */
  fun paidAccessKey(videoId: String, videoSha256: String, receiptId: String, receiptSignature: String): ByteArray =
    sha256("popopx.channel.video.unlock.v1|$videoId|$videoSha256|$receiptId|$receiptSignature".encodeToByteArray())
}
