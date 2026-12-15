package chat.popopx.common.business

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.LinearProgressIndicator
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import chat.popopx.common.ui.components.PopopxDivider
import chat.popopx.common.ui.glass.CommerceSurface
import chat.popopx.common.ui.glass.GlisseActionButton
import chat.popopx.common.ui.glass.GlissePillBadge
import chat.popopx.common.ui.theme.PopopxAlpha
import chat.popopx.common.ui.theme.PopopxBrand
import chat.popopx.common.ui.theme.PopopxSpace
import chat.popopx.common.ui.theme.PopopxTypeScale
import chat.popopx.res.*
import dev.icerock.moko.resources.compose.stringResource
import kotlinx.datetime.Instant
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime

/**
 * The native renderer for all eight `popopx.business.card.v1` types. Rendering is presentation only:
 * everything here arrives already decoded, compliance-checked and signature-verified by
 * `PopopxBusinessCard.decode`, and the action row is gated a second time on the endpoint rule — a card
 * carrying an external destination cannot reach a button even if some future decode path regresses.
 */
@Composable
fun PopopxBusinessCardView(
  card: PopopxBusinessCard,
  onAction: ((PopopxBusinessAction) -> Unit)? = null,
  busyActionId: String? = null,
) {
  CommerceSurface(modifier = Modifier.fillMaxWidth()) {
    Row(verticalAlignment = Alignment.CenterVertically) {
      Text(
        bizCardTypeTitle(card.cardType),
        style = PopopxTypeScale.headline,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colors.onBackground,
        modifier = Modifier.weight(1f),
      )
      Text(
        card.merchant.displayName,
        style = PopopxTypeScale.subheadline,
        color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
    }
    Spacer(Modifier.height(PopopxSpace.xs))
    when (card.cardType) {
      "merchant_profile" -> MerchantProfileBody(card)
      "catalog_item" -> CatalogItemBody(card)
      "order_summary" -> OrderSummaryBody(card)
      "booking_slot" -> BookingSlotBody(card)
      "quote_approval" -> QuoteApprovalBody(card)
      "ai_task_progress" -> AiTaskBody(card)
      "after_sales_ticket" -> AfterSalesBody(card)
      "video_content" -> VideoContentBody(card)
    }
    val usableActions = card.actions.filter { PopopxBusinessCard.endpointAllowed(it.endpoint) }
    if (onAction != null && usableActions.isNotEmpty()) {
      Spacer(Modifier.height(PopopxSpace.xs))
      PopopxDivider()
      Spacer(Modifier.height(PopopxSpace.xs))
      if (usableActions.size > 2) {
        Column(verticalArrangement = Arrangement.spacedBy(PopopxSpace.xs)) {
          usableActions.forEach { action -> ActionButton(action, card, onAction, busyActionId) }
        }
      } else {
        Row(horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xs)) {
          usableActions.forEach { action ->
            Row(Modifier.weight(1f)) { ActionButton(action, card, onAction, busyActionId) }
          }
        }
      }
    }
  }
}

@Composable
private fun ActionButton(
  action: PopopxBusinessAction,
  card: PopopxBusinessCard,
  onAction: (PopopxBusinessAction) -> Unit,
  busyActionId: String?,
) {
  val busy = busyActionId == action.actionId
  val label = bizActionLabel(action, card)
  GlisseActionButton(
    text = label,
    onClick = { if (!busy) onAction(action) },
    enabled = !busy,
    loading = busy,
    loadingText = label,
    primary = false,
    modifier = Modifier.fillMaxWidth(),
  )
}

// MARK: - per-type bodies

@Composable
private fun MerchantProfileBody(card: PopopxBusinessCard) {
  val industry = card.text("industry")
  val certification = card.text("certification_status")
  val availability = card.text("availability")
  val description = card.text("description")
  val welcome = card.text("welcome_message")
  if (!industry.isNullOrEmpty()) BizRow(stringResource(MR.strings.biz_field_industry), industry)
  if (!certification.isNullOrEmpty()) BizRow(stringResource(MR.strings.biz_field_certification), certification)
  if (!availability.isNullOrEmpty()) BizRow(stringResource(MR.strings.biz_field_availability), availability)
  if (!description.isNullOrEmpty()) BizRow(stringResource(MR.strings.biz_field_description), description)
  if (!welcome.isNullOrEmpty()) BizRow(stringResource(MR.strings.biz_field_welcome), welcome)
}

@Composable
private fun CatalogItemBody(card: PopopxBusinessCard) {
  val title = card.text("title")
  if (!title.isNullOrEmpty()) {
    Text(
      title,
      style = PopopxTypeScale.body,
      fontWeight = FontWeight.SemiBold,
      color = MaterialTheme.colors.onBackground,
    )
  }
  BizRow(stringResource(MR.strings.biz_field_price), bizPrice(card.long("price_minor"), card.text("currency")))
  val fulfillment = card.text("fulfillment_type")
  if (!fulfillment.isNullOrEmpty()) BizRow(stringResource(MR.strings.biz_field_fulfillment), bizFulfillmentLabel(fulfillment))
  card.long("inventory")?.let { BizRow(stringResource(MR.strings.biz_field_inventory), it.toString()) }
  card.text("credit_unit")?.takeIf { it.isNotEmpty() }?.let { BizRow(stringResource(MR.strings.biz_field_credit_unit), it) }
  card.text("sku")?.takeIf { it.isNotEmpty() }?.let { BizRow(stringResource(MR.strings.biz_field_sku), it) }
  card.text("description")?.takeIf { it.isNotEmpty() }?.let { BizRow(stringResource(MR.strings.biz_field_description), it) }
}

@Composable
private fun OrderSummaryBody(card: PopopxBusinessCard) {
  card.text("state")?.takeIf { it.isNotEmpty() }?.let {
    BizRow(stringResource(MR.strings.biz_field_status), bizOrderStateLabel(it))
  }
  val items = card.arrayField("items")?.items.orEmpty()
  if (items.isNotEmpty()) {
    BizRow(stringResource(MR.strings.biz_field_items), items.take(4).joinToString(", ") { bizLineText(it) })
  }
  BizRow(stringResource(MR.strings.biz_field_total), bizPrice(card.long("total_minor"), card.text("currency")))
  card.long("created_at_ms")?.let { BizRow(stringResource(MR.strings.biz_field_created), bizTimeText(it)) }
}

@Composable
private fun BookingSlotBody(card: PopopxBusinessCard) {
  val starts = card.long("starts_at_ms")
  val ends = card.long("ends_at_ms")
  if (starts != null) {
    BizRow(
      stringResource(MR.strings.biz_field_time),
      if (ends != null) bizTimeText(starts) + " – " + bizTimeText(ends).substringAfter(' ') else bizTimeText(starts),
    )
  }
  val workflowState = card.text("state")
  if (!workflowState.isNullOrEmpty()) BizRow(stringResource(MR.strings.biz_field_status), workflowState)
  val remaining = card.long("remaining")
  val capacity = card.long("capacity")
  if (remaining != null && capacity != null) {
    BizRow(stringResource(MR.strings.biz_field_remaining), "$remaining / $capacity")
  }
  card.text("receipt_signature")?.takeIf { it.isNotEmpty() }?.let {
    BizRow(stringResource(MR.strings.biz_fingerprint), it.take(12) + "…")
  }
}

@Composable
private fun QuoteApprovalBody(card: PopopxBusinessCard) {
  card.text("state")?.takeIf { it.isNotEmpty() }?.let { BizRow(stringResource(MR.strings.biz_field_status), it) }
  card.text("kind")?.takeIf { it.isNotEmpty() }?.let { BizRow(stringResource(MR.strings.biz_after_sales_kind), it) }
  card.long("expires_at_ms")?.let { BizRow(stringResource(MR.strings.biz_field_expires), bizTimeText(it)) }
  val detail = card.objectField("detail")
  if (detail != null) {
    detail.members.take(6).forEach { (name, value) ->
      val text = when (value) {
        is PopopxJsonValue.Text -> value.value
        is PopopxJsonValue.Number -> value.raw
        is PopopxJsonValue.Flag -> value.value.toString()
        else -> return@forEach
      }
      BizRow(name, text.take(240))
    }
  }
}

@Composable
private fun AiTaskBody(card: PopopxBusinessCard) {
  card.text("state")?.takeIf { it.isNotEmpty() }?.let { BizRow(stringResource(MR.strings.biz_field_status), it) }
  card.text("kind")?.takeIf { it.isNotEmpty() }?.let { BizRow(stringResource(MR.strings.biz_after_sales_kind), it) }
  val progress = card.double("progress")
  if (progress != null) {
    BizRow(stringResource(MR.strings.biz_field_progress), "${(progress * 100).toInt().coerceIn(0, 100)}%")
    LinearProgressIndicator(
      progress = progress.coerceIn(0.0, 1.0).toFloat(),
      modifier = Modifier.fillMaxWidth().height(4.dp),
      color = PopopxBrand,
    )
  }
  card.text("result")?.takeIf { it.isNotEmpty() }?.let {
    BizRow(stringResource(MR.strings.biz_field_resolution), it.take(400))
  }
}

@Composable
private fun AfterSalesBody(card: PopopxBusinessCard) {
  card.text("kind")?.takeIf { it.isNotEmpty() }?.let {
    BizRow(stringResource(MR.strings.biz_after_sales_kind), bizTicketKindLabel(it))
  }
  card.text("state")?.takeIf { it.isNotEmpty() }?.let { BizRow(stringResource(MR.strings.biz_field_status), it) }
  card.text("reason")?.takeIf { it.isNotEmpty() }?.let { BizRow(stringResource(MR.strings.biz_field_reason), it) }
  card.text("resolution")?.takeIf { it.isNotEmpty() }?.let {
    BizRow(stringResource(MR.strings.biz_field_resolution), it)
  }
  card.long("created_at_ms")?.let { BizRow(stringResource(MR.strings.biz_field_created), bizTimeText(it)) }
  card.long("updated_at_ms")?.let { BizRow(stringResource(MR.strings.biz_field_updated), bizTimeText(it)) }
}

@Composable
private fun VideoContentBody(card: PopopxBusinessCard) {
  val locked = card.bool("locked") == true
  val cover = card.text("cover_url")
  if (!cover.isNullOrEmpty()) {
    Box(
      modifier = Modifier.fillMaxWidth().aspectRatio(16f / 9f).clip(RoundedCornerShape(12.dp)),
      contentAlignment = Alignment.Center,
    ) {
      PopopxRemoteImage(
        url = cover,
        modifier = Modifier.fillMaxWidth().aspectRatio(16f / 9f),
        contentScale = ContentScale.Crop,
      )
      Box(
        modifier = Modifier.size(44.dp).clip(CircleShape).background(Color.Black.copy(alpha = 0.42f)),
        contentAlignment = Alignment.Center,
      ) {
        Text("▶", style = PopopxTypeScale.headline, color = Color.White)
      }
    }
    Spacer(Modifier.height(PopopxSpace.xs))
  }
  Row(verticalAlignment = Alignment.CenterVertically) {
    val title = card.text("title")
    if (!title.isNullOrEmpty()) {
      Text(
        title,
        style = PopopxTypeScale.body,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colors.onBackground,
        modifier = Modifier.weight(1f),
      )
    } else {
      Spacer(Modifier.weight(1f))
    }
    if (locked) {
      GlissePillBadge(
        text = stringResource(MR.strings.biz_video_locked),
        tint = MaterialTheme.colors.error,
      )
    }
  }
  card.long("duration_ms")?.let {
    BizRow(stringResource(MR.strings.biz_field_duration), bizDurationText(it))
  }
  card.text("description")?.takeIf { it.isNotEmpty() }?.let {
    BizRow(stringResource(MR.strings.biz_field_description), it)
  }
}

// MARK: - atoms and labels

/** Long or multi-line values leave the inline label column and stack instead of colliding with it. */
internal fun bizRowStacked(value: String, stacked: Boolean): Boolean =
  stacked || value.length > 18 || value.contains('\n')

@Composable
internal fun BizRow(label: String, value: String, stacked: Boolean = false) {
  if (bizRowStacked(value, stacked)) {
    Column(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
      Text(
        label,
        style = PopopxTypeScale.subheadline,
        color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
      Spacer(Modifier.height(PopopxSpace.xxs))
      Text(
        value,
        style = PopopxTypeScale.body,
        color = MaterialTheme.colors.onBackground,
        modifier = Modifier.fillMaxWidth(),
      )
    }
  } else {
    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.Top) {
      Text(
        label,
        style = PopopxTypeScale.subheadline,
        color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.widthIn(min = 76.dp, max = 112.dp),
      )
      Spacer(Modifier.width(PopopxSpace.xs))
      Text(
        value,
        style = PopopxTypeScale.body,
        color = MaterialTheme.colors.onBackground,
        modifier = Modifier.weight(1f),
      )
    }
  }
}

@Composable
internal fun bizCardTypeTitle(cardType: String): String = when (cardType) {
  "merchant_profile" -> stringResource(MR.strings.biz_card_merchant)
  "catalog_item" -> stringResource(MR.strings.biz_card_catalog)
  "order_summary" -> stringResource(MR.strings.biz_card_order)
  "booking_slot" -> stringResource(MR.strings.biz_card_booking)
  "quote_approval" -> stringResource(MR.strings.biz_card_quote)
  "ai_task_progress" -> stringResource(MR.strings.biz_card_ai_task)
  "after_sales_ticket" -> stringResource(MR.strings.biz_card_after_sales)
  "video_content" -> stringResource(MR.strings.biz_card_video)
  else -> cardType
}

@Composable
internal fun bizOrderStateLabel(value: String): String = when (value) {
  "pending_confirmation" -> stringResource(MR.strings.biz_order_state_pending_confirmation)
  "confirmed" -> stringResource(MR.strings.biz_order_state_confirmed)
  "processing" -> stringResource(MR.strings.biz_order_state_processing)
  "fulfilled" -> stringResource(MR.strings.biz_order_state_fulfilled)
  "completed" -> stringResource(MR.strings.biz_order_state_completed)
  "cancelled" -> stringResource(MR.strings.biz_order_state_cancelled)
  "refunded" -> stringResource(MR.strings.biz_order_state_refunded)
  else -> value
}

@Composable
private fun bizFulfillmentLabel(value: String): String = when (value) {
  "physical_goods" -> stringResource(MR.strings.biz_fulfill_physical)
  "local_service" -> stringResource(MR.strings.biz_fulfill_service)
  "digital_entitlement" -> stringResource(MR.strings.biz_fulfill_digital)
  "ai_compute" -> stringResource(MR.strings.biz_fulfill_ai)
  else -> value
}

@Composable
internal fun bizTicketKindLabel(value: String): String = when (value) {
  "refund" -> stringResource(MR.strings.biz_kind_refund)
  "exchange" -> stringResource(MR.strings.biz_kind_exchange)
  "repair" -> stringResource(MR.strings.biz_kind_repair)
  "dispute" -> stringResource(MR.strings.biz_kind_dispute)
  else -> value
}

/** The gateway mints English labels; known actions get an on-device label, unknown ones stay verbatim. */
@Composable
internal fun bizActionLabel(action: PopopxBusinessAction, card: PopopxBusinessCard? = null): String = when (action.actionId) {
  "open_catalog" -> stringResource(MR.strings.biz_action_open_catalog)
  "my_services" -> stringResource(MR.strings.biz_action_my_services)
  "start_after_sales", "request_after_sales" -> stringResource(MR.strings.biz_action_after_sales)
  "add_to_cart" ->
    if (card?.cardType == "video_content") stringResource(MR.strings.biz_action_buy_unlock)
    else stringResource(MR.strings.biz_action_add_to_cart)
  "watch_video" -> stringResource(MR.strings.biz_action_watch_video)
  "book_slot" -> stringResource(MR.strings.biz_action_book)
  "ask_ai" -> stringResource(MR.strings.biz_action_ask_ai)
  "confirm_order" -> stringResource(MR.strings.biz_action_confirm)
  "cancel_order" -> stringResource(MR.strings.biz_action_cancel)
  "reschedule" -> stringResource(MR.strings.biz_action_reschedule)
  "approve" -> stringResource(MR.strings.biz_action_approve)
  "decline" -> stringResource(MR.strings.biz_action_decline)
  else -> action.label
}

internal fun bizPrice(minor: Long?, currency: String?): String {
  if (minor == null) return "—"
  val cents = (minor % 100).toInt().let { if (it < 0) -it else it }
  val major = minor / 100
  val amount = "$major.${cents.toString().padStart(2, '0')}"
  return if (currency.isNullOrEmpty()) amount else "$currency $amount"
}

internal fun bizTimeText(ms: Long): String {
  val dateTime = Instant.fromEpochMilliseconds(ms).toLocalDateTime(TimeZone.currentSystemDefault())
  val hour = dateTime.hour.toString().padStart(2, '0')
  val minute = dateTime.minute.toString().padStart(2, '0')
  return dateTime.date.toString() + " " + hour + ":" + minute
}

internal fun bizDurationText(ms: Long): String {
  val totalSeconds = (ms.coerceAtLeast(0L) + 500L) / 1000L
  val hours = totalSeconds / 3600L
  val minutes = (totalSeconds % 3600L) / 60L
  val seconds = totalSeconds % 60L
  return if (hours > 0L) {
    "$hours:${minutes.toString().padStart(2, '0')}:${seconds.toString().padStart(2, '0')}"
  } else {
    "$minutes:${seconds.toString().padStart(2, '0')}"
  }
}

private fun bizLineText(value: PopopxJsonValue): String {
  val obj = value as? PopopxJsonValue.Obj ?: return ""
  val title = PopopxBusinessJson.textAt(obj.find("title"))
    ?: PopopxBusinessJson.textAt(obj.find("item_id"))
    ?: return ""
  val quantity = PopopxBusinessJson.longAt(obj.find("quantity"))
  return if (quantity != null && quantity > 1) "$title ×$quantity" else title
}
