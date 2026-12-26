package chat.popopx.common.views.commerce

import chat.popopx.common.platform.appPlatform
import chat.popopx.common.views.helpers.generalGetString
import chat.popopx.res.*

/**
 * The user-visible one-line description of a commerce card, reused wherever the full card cannot
 * mount (chat-list previews, notifications, quotes, link-card second lines, local summaries).
 * It never includes the signed wire token: voucher ids, packet ids and signatures stay inside the
 * card or the message's own payload.
 */
internal fun PopopxCommerceContent.summaryText(): String? = when (this) {
  is PopopxCommerceContent.Gift -> if (payload.note.isEmpty()) {
    String.format(generalGetString(MR.strings.gift_line_format), payload.period.days)
  } else {
    String.format(generalGetString(MR.strings.gift_line_note_format), payload.period.days, payload.note)
  }
  is PopopxCommerceContent.CreditGift -> if (payload.note.isEmpty()) {
    String.format(generalGetString(MR.strings.gift_credit_line_format), payload.creditsAmount)
  } else {
    String.format(generalGetString(MR.strings.gift_credit_line_note_format), payload.creditsAmount, payload.note)
  }
  is PopopxCommerceContent.Packet -> {
    val head = if (payload.recipients > 1) {
      String.format(generalGetString(MR.strings.commerce_rp_line_format), payload.amount) + " · " +
        String.format(generalGetString(MR.strings.commerce_packet_split), payload.recipients)
    } else {
      String.format(generalGetString(MR.strings.commerce_rp_line_format), payload.amount)
    }
    if (payload.note.isEmpty()) head else "$head · ${payload.note}"
  }
  else -> null
}

// Commerce cards mount only on Android, so every host that replaces the token with its summary is
// Android-only too; desktop keeps showing the original message text everywhere.
internal fun popopxCommerceSummary(text: String?): String? =
  popopxCommerceSummaryFor(text, appPlatform.isAndroid)

/** [popopxCommerceSummary] with the platform branch injected so the masking rules are testable on desktop. */
internal fun popopxCommerceSummaryFor(text: String?, android: Boolean): String? =
  if (!android) null else PopopxCommerceContent.detect(text)?.summaryText()
