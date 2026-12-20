package chat.popopx.common.invite

import chat.popopx.common.crypto.sha256Hex
import chat.popopx.common.mesh.PopopxMeshBridgeHeaderBuilder
import chat.popopx.common.mesh.PopopxMeshFullInvitationLink

/**
 * A chat message that is exactly one Popopx invitation link, ready to render as a card instead of
 * raw text. Detection reuses the existing received-link classifier and strict Core link parsers so a
 * sealed `/i/v1/` share, a full `/invitation#/?...` link and a short `i#<linkId>/<key>` share are
 * recognized, while contact-only links and ordinary URLs stay plain text.
 *
 * [link] keeps the original trimmed message so the connect funnel can unwrap a sealed share and
 * recover its mesh fingerprint; [summary] is a short digest code that identifies the card without
 * echoing the relay host, queue id or key.
 */
data class PopopxInviteCard(
  val link: String,
  val summary: String,
) {
  companion object {
    /** A message longer than this is not a single pasted invitation link. */
    private const val MAX_MESSAGE_CHARS = 8_192

    fun detect(text: String?): PopopxInviteCard? {
      val candidate = text?.trim() ?: return null
      if (candidate.isEmpty() || candidate.length > MAX_MESSAGE_CHARS) return null
      if (candidate.any { it.code !in 0x21..0x7E }) return null
      val target = when (val received = classifyReceivedLink(candidate)) {
        is PopopxReceivedLink.Unreadable -> return null
        is PopopxReceivedLink.Opened -> received.opened
        is PopopxReceivedLink.Plain -> received.uri
      }
      val isInvitation =
        PopopxMeshFullInvitationLink.parseInvitation(target) != null ||
          PopopxMeshBridgeHeaderBuilder.isInvitationShortLink(target)
      if (!isInvitation) return null
      val digest = sha256Hex(candidate.encodeToByteArray()).take(8).uppercase()
      return PopopxInviteCard(
        link = candidate,
        summary = "${digest.take(4)}-${digest.drop(4)}",
      )
    }
  }
}
