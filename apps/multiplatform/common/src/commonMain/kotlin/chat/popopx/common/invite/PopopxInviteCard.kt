package chat.popopx.common.invite

import chat.popopx.common.crypto.sha256Hex
import chat.popopx.common.mesh.PopopxMeshBridgeHeaderBuilder
import chat.popopx.common.mesh.PopopxMeshFullInvitationLink
import chat.popopx.common.views.commerce.popopxCommerceSummary
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * A chat message that is exactly one Popopx invitation link, ready to render as a card instead of
 * raw text. Detection reuses the existing received-link classifier and strict Core link parsers so a
 * sealed `/i/v1/` share, a full `/invitation#/?...` link and a short `i#<linkId>/<key>` share are
 * recognized, while contact-only links and ordinary URLs stay plain text.
 *
 * [link] keeps the original trimmed message so the connect funnel can unwrap a sealed share and
 * recover its mesh fingerprint; [summary] is a short digest code that identifies the card without
 * echoing the relay host, queue id or key; [displayName] is the sharer's profile name embedded in
 * the link data or, when absent, the linked contact's name.
 */
data class PopopxInviteCard(
  val link: String,
  val summary: String,
  val displayName: String? = null,
) {
  companion object {
    /** A message longer than this is not a single pasted invitation link. */
    private const val MAX_MESSAGE_CHARS = 8_192

    fun detect(text: String?, linkedDisplayName: String? = null): PopopxInviteCard? {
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
        displayName = popopxLinkCardInfo(target, linkedDisplayName).displayName,
      )
    }
  }
}

/** Classifies a link card's second line: Popopx connect links hide their raw URI behind a name or
 * localized hint, while ordinary web links keep showing the URL. */
internal data class PopopxLinkCardInfo(
  val isConnectLink: Boolean,
  val displayName: String?,
)

/** Reads the sharer's profile name from Core's `data` query JSON (`profile`, `relayProfile` or
 * `groupProfile`), never failing a card when the JSON is malformed. */
internal fun popopxLinkDataDisplayName(data: String?): String? {
  val raw = data?.trim().orEmpty()
  if (raw.isEmpty()) return null
  val root = runCatching { Json.parseToJsonElement(raw) }.getOrNull() as? JsonObject ?: return null
  for (key in listOf("profile", "relayProfile", "groupProfile")) {
    val profile = root[key] as? JsonObject ?: continue
    val primitive = profile["displayName"] as? JsonPrimitive ?: continue
    if (!primitive.isString) continue
    val name = primitive.content.trim()
    if (name.isNotEmpty()) return name
  }
  return null
}

internal fun popopxLinkCardInfo(link: String?, linkedDisplayName: String? = null): PopopxLinkCardInfo {
  val raw = link?.trim().orEmpty()
  if (raw.isEmpty()) return PopopxLinkCardInfo(isConnectLink = false, displayName = null)
  val fallback = linkedDisplayName?.trim()?.takeIf { it.isNotEmpty() }
  val target = when (val received = classifyReceivedLink(raw)) {
    is PopopxReceivedLink.Unreadable -> return PopopxLinkCardInfo(isConnectLink = true, displayName = fallback)
    is PopopxReceivedLink.Opened -> received.opened
    is PopopxReceivedLink.Plain -> received.uri
  }
  val full = PopopxMeshFullInvitationLink.parse(target)
  val short = PopopxMeshBridgeHeaderBuilder.isShortLink(target)
  if (full == null && !short) return PopopxLinkCardInfo(isConnectLink = false, displayName = null)
  val embedded = full?.userData?.let(::popopxLinkDataDisplayName)
  return PopopxLinkCardInfo(isConnectLink = true, displayName = embedded ?: fallback)
}

internal fun popopxLinkCardSecondLine(
  link: String?,
  linkedDisplayName: String?,
  friendlyConnectHint: String,
): String {
  val raw = link.orEmpty()
  popopxCommerceSummary(raw)?.let { return it }
  val info = popopxLinkCardInfo(raw, linkedDisplayName)
  return if (info.isConnectLink) info.displayName ?: friendlyConnectHint else raw
}
