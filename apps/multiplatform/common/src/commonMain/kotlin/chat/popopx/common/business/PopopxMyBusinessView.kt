package chat.popopx.common.business

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.AlertDialog
import androidx.compose.material.MaterialTheme
import androidx.compose.material.OutlinedTextField
import androidx.compose.material.Text
import androidx.compose.material.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import chat.popopx.common.platform.BackHandler
import chat.popopx.common.platform.ColumnWithScrollBar
import chat.popopx.common.ui.components.LocalPopopxToast
import chat.popopx.common.ui.components.PopopxGhostButton
import chat.popopx.common.ui.components.PopopxPrimaryButton
import chat.popopx.common.ui.components.PopopxSecondaryButton
import chat.popopx.common.ui.components.PopopxSection
import chat.popopx.common.ui.glass.CommerceSurface
import chat.popopx.common.ui.glass.GlisseActionButton
import chat.popopx.common.ui.glass.GlissePillBadge
import chat.popopx.common.ui.components.PopopxToastTone
import chat.popopx.common.ui.theme.PopopxAlpha
import chat.popopx.common.ui.theme.PopopxBrand
import chat.popopx.common.ui.theme.PopopxSpace
import chat.popopx.common.ui.theme.PopopxTypeScale
import chat.popopx.common.views.eco.PopopxEcoWebView
import chat.popopx.common.views.helpers.AppBarTitle
import chat.popopx.common.views.helpers.ModalManager
import chat.popopx.common.views.helpers.ModalView
import chat.popopx.common.views.helpers.generalGetString
import chat.popopx.common.views.helpers.withBGApi
import chat.popopx.res.*
import dev.icerock.moko.resources.compose.stringResource
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import SectionBottomSpacer

/**
 * 「我的商业服务」 (`showMyBusinessPage`) and the per-connection service desk.
 *
 * The page aggregates what the phone already knows locally (connections, scopes, when they were made)
 * and the desk is the one place actions run: every perform call re-verifies the returned card against
 * the identity stored at connect time, so a compromised gateway cannot mint cards the renderer believes.
 *
 * Disconnect is the always-true local destroy (record + sealed keystore token) followed by a best-effort
 * forward call; the gateway has no customer-facing revoke route today, and the copy says exactly that
 * instead of pretending otherwise.
 */
fun showMyBusinessPage() {
  ModalManager.start.showModal(settings = true, cardScreen = true) {
    ColumnWithScrollBar {
      AppBarTitle(generalGetString(MR.strings.biz_page_title))
      PopopxMyBusinessPage()
      SectionBottomSpacer()
    }
  }
}

fun showPopopxBusinessDesk(connection: PopopxBusinessConnection) {
  ModalManager.start.showModalCloseable(cardScreen = true) { close ->
    PopopxBusinessDesk(connection, close)
  }
}

private data class PopopxAggregatedOrder(val merchant: String, val line: String)

@Composable
private fun PopopxMyBusinessPage() {
  val connections = PopopxBusinessStore.connections
  val toast = LocalPopopxToast.current
  val note = stringResource(MR.strings.biz_note)
  val empty = stringResource(MR.strings.biz_page_empty)
  val disconnectedText = stringResource(MR.strings.biz_disconnect_done)
  val disconnectedUnrevokedText = stringResource(MR.strings.biz_disconnect_done_unrevoked)
  var ordersLoading by remember { mutableStateOf(false) }
  var ordersError by remember { mutableStateOf<String?>(null) }
  var orders by remember { mutableStateOf<List<PopopxAggregatedOrder>>(emptyList()) }
  var busyDisconnectId by remember { mutableStateOf<String?>(null) }

  fun loadOrdersAcross() {
    if (ordersLoading) return
    val snapshot = connections
    if (snapshot.isEmpty()) {
      orders = emptyList()
      ordersError = null
      return
    }
    ordersLoading = true
    ordersError = null
    withBGApi {
      val collected = ArrayList<PopopxAggregatedOrder>()
      var failure: String? = null
      snapshot.forEach { connection ->
        val token = PopopxBusinessSessionVault.read(connection.serviceId) ?: return@forEach
        when (val outcome = PopopxBusinessClient.mine(connection, token)) {
          is PopopxBusinessOutcome.Ok -> {
            val tree = outcome.value as? PopopxJsonValue.Obj
            val items = PopopxBusinessJson.arrAt(tree?.find("orders"))?.items.orEmpty()
            items.take(PopopxBusinessLimits.MAXIMUM_MINE_ITEMS).forEach { item ->
              mineItemText(item)?.let { collected.add(PopopxAggregatedOrder(connection.displayName, it)) }
            }
            PopopxBusinessStore.touch(connection.serviceId)
          }
          is PopopxBusinessOutcome.Failure -> if (failure == null) failure = outcome.code
        }
      }
      orders = collected
      ordersError = failure
      ordersLoading = false
    }
  }

  fun disconnect(connection: PopopxBusinessConnection) {
    if (busyDisconnectId != null) return
    busyDisconnectId = connection.serviceId
    withBGApi {
      val token = PopopxBusinessSessionVault.read(connection.serviceId)
      var revoked = false
      if (token != null) {
        when (PopopxBusinessClient.disconnectBestEffort(connection, token)) {
          is PopopxBusinessOutcome.Ok -> revoked = true
          is PopopxBusinessOutcome.Failure -> revoked = false
        }
      }
      PopopxBusinessStore.remove(connection.serviceId)
      busyDisconnectId = null
      if (revoked) {
        toast.show(disconnectedText, PopopxToastTone.Success)
      } else {
        toast.show(disconnectedUnrevokedText, PopopxToastTone.Warning)
      }
    }
  }

  LaunchedEffect(connections.map { it.serviceId }.joinToString("|")) {
    loadOrdersAcross()
  }

  Column(Modifier.fillMaxWidth()) {
    Text(
      note,
      style = PopopxTypeScale.subheadline,
      color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary),
      modifier = Modifier.padding(start = PopopxSpace.xxs, end = PopopxSpace.xxs, bottom = PopopxSpace.s),
    )
    if (connections.isEmpty()) {
      Text(
        empty,
        style = PopopxTypeScale.body,
        color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary),
        modifier = Modifier.padding(horizontal = PopopxSpace.xxs),
      )
    }
    if (connections.isNotEmpty()) {
      CommerceSurface(modifier = Modifier.fillMaxWidth().padding(bottom = PopopxSpace.m)) {
        Text(stringResource(MR.strings.biz_mine_title), style = PopopxTypeScale.headline, color = MaterialTheme.colors.onBackground)
        when {
          ordersLoading && orders.isEmpty() -> Text(
            stringResource(MR.strings.biz_mine_loading),
            style = PopopxTypeScale.body,
            color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary),
          )
          orders.isEmpty() && ordersError != null -> Text(
            bizErrorString(ordersError ?: ""),
            style = PopopxTypeScale.body,
            color = MaterialTheme.colors.error,
          )
          orders.isEmpty() -> Text(
            stringResource(MR.strings.biz_mine_empty),
            style = PopopxTypeScale.body,
            color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary),
          )
          else -> orders.forEach { order ->
            Row(
              Modifier.fillMaxWidth().heightIn(min = 40.dp),
              horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xs),
              verticalAlignment = Alignment.CenterVertically,
            ) {
              Text(
                order.merchant,
                style = PopopxTypeScale.caption,
                color = PopopxBrand,
                modifier = Modifier.weight(0.35f),
              )
              Text(
                order.line,
                style = PopopxTypeScale.subheadline,
                color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary),
                modifier = Modifier.weight(0.65f),
              )
            }
          }
        }
        if (ordersError != null && orders.isNotEmpty()) {
          Text(bizErrorString(ordersError ?: ""), style = PopopxTypeScale.caption, color = MaterialTheme.colors.error)
        }
      }
    }
    connections.forEach { connection ->
      val disconnecting = busyDisconnectId == connection.serviceId
      CommerceSurface(modifier = Modifier.fillMaxWidth().padding(bottom = PopopxSpace.m)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
          Text(
            connection.displayName,
            style = PopopxTypeScale.headline,
            color = MaterialTheme.colors.onBackground,
            modifier = Modifier.weight(1f),
          )
          GlissePillBadge(stringResource(MR.strings.biz_connect_connected))
        }
        Text(connection.serviceId, style = PopopxTypeScale.caption, color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary))
        BizRow(stringResource(MR.strings.biz_fingerprint), connection.fingerprint.take(16) + "…")
        BizRow(
          stringResource(MR.strings.biz_connection_scopes),
          connection.scopes.take(PopopxBusinessLimits.MAXIMUM_SCOPE_ITEMS)
            .map { scopeName -> bizScopeLabel(scopeName) }
            .joinToString(", "),
          stacked = true,
        )
        BizRow(stringResource(MR.strings.biz_connection_connected_at), bizTimeText(connection.connectedAtMs))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xs)) {
          GlisseActionButton(
            text = stringResource(MR.strings.biz_desk_title),
            onClick = { showPopopxBusinessDesk(connection) },
            modifier = Modifier.weight(1f),
          )
          GlisseActionButton(
            text = stringResource(MR.strings.biz_connection_disconnect),
            onClick = { disconnect(connection) },
            enabled = busyDisconnectId == null,
            loading = disconnecting,
            primary = false,
            modifier = Modifier.weight(1f),
          )
        }
      }
    }
  }
}

@Composable
private fun PopopxBusinessDesk(connection: PopopxBusinessConnection, close: () -> Unit) {
  val toast = LocalPopopxToast.current
  val sessionToken = remember { PopopxBusinessSessionVault.read(connection.serviceId) }

  var mineTree by remember { mutableStateOf<PopopxJsonValue?>(null) }
  var mineLoading by remember { mutableStateOf(false) }
  var mineError by remember { mutableStateOf<String?>(null) }
  var catalogCards by remember { mutableStateOf<List<PopopxBusinessCard>>(emptyList()) }
  var catalogRefused by remember { mutableStateOf(0) }
  var catalogError by remember { mutableStateOf<String?>(null) }
  var slotCards by remember { mutableStateOf<List<PopopxBusinessCard>>(emptyList()) }
  var slotRefused by remember { mutableStateOf(0) }
  var slotError by remember { mutableStateOf<String?>(null) }
  var videoCards by remember { mutableStateOf<List<PopopxBusinessCard>>(emptyList()) }
  var orderCards by remember { mutableStateOf<List<PopopxBusinessCard>>(emptyList()) }
  var orderRefused by remember { mutableStateOf(0) }
  var orderError by remember { mutableStateOf<String?>(null) }
  var ticketRequest by remember { mutableStateOf<TicketRequest?>(null) }
  var busyKey by remember { mutableStateOf<String?>(null) }
  var replyCard by remember { mutableStateOf<PopopxBusinessCard?>(null) }
  var replyMessage by remember { mutableStateOf<String?>(null) }
  var cartId by remember { mutableStateOf<String?>(null) }
  var confirmingDisconnect by remember { mutableStateOf(false) }
  var disconnectBusy by remember { mutableStateOf(false) }
  var pendingConfirm by remember { mutableStateOf<Pair<PopopxBusinessAction, PopopxBusinessCard>?>(null) }
  var pendingInput by remember { mutableStateOf<InputRequest?>(null) }
  var askOrderAddress by remember { mutableStateOf(false) }

  val doneText = stringResource(MR.strings.biz_action_done)
  val failedText = stringResource(MR.strings.biz_action_failed)
  val disconnectedText = stringResource(MR.strings.biz_disconnect_done)
  val disconnectedUnrevokedText = stringResource(MR.strings.biz_disconnect_done_unrevoked)
  val refusedText = stringResource(MR.strings.biz_card_refused_notice)
  val videoOpenFailedText = stringResource(MR.strings.biz_video_open_failed)

  fun mergeReplyCard(updated: PopopxBusinessCard) {
    val previous = replyCard
    if (previous != null &&
      PopopxBusinessCardStatusPolicy.clearsStatusOnRemoteCardChange(previous, updated, busy = busyKey != null && busyKey != "refresh")
    ) {
      replyMessage = null
    }
    replyCard = updated
  }

  fun syncReplyCardFrom(cards: List<PopopxBusinessCard>) {
    val shown = replyCard ?: return
    val key = bizCardKey(shown)
    cards.firstOrNull { bizCardKey(it) == key }?.let { fresh -> mergeReplyCard(fresh) }
  }

  fun adoptCards(cards: List<PopopxBusinessCard>) {
    cards.forEach { card ->
      when (card.cardType) {
        "order_summary" -> orderCards = upsertBusinessCard(orderCards, card)
        "video_content" -> videoCards = upsertBusinessCard(videoCards, card)
        "catalog_item" -> catalogCards = upsertBusinessCard(catalogCards, card)
      }
    }
    syncReplyCardFrom(cards)
  }

  fun loadMine() {
    if (mineLoading) return
    val token = sessionToken ?: return
    mineLoading = true
    mineError = null
    withBGApi {
      when (val outcome = PopopxBusinessClient.mine(connection, token)) {
        is PopopxBusinessOutcome.Ok -> {
          mineTree = outcome.value
          PopopxBusinessStore.touch(connection.serviceId)
        }
        is PopopxBusinessOutcome.Failure -> mineError = outcome.code
      }
      mineLoading = false
    }
  }

  fun loadCatalog() {
    if (busyKey != null) return
    val token = sessionToken ?: return
    busyKey = "catalog"
    catalogError = null
    withBGApi {
      when (val outcome = PopopxBusinessClient.fetchCards(connection, token, "/api/v1/business/catalog")) {
        is PopopxBusinessOutcome.Ok -> {
          catalogCards = outcome.value.cards
          catalogRefused = outcome.value.refused
          videoCards = outcome.value.videoCards
          catalogError = null
          syncReplyCardFrom(outcome.value.cards + outcome.value.videoCards)
          PopopxBusinessStore.touch(connection.serviceId)
        }
        is PopopxBusinessOutcome.Failure -> catalogError = outcome.code
      }
      busyKey = null
    }
  }

  fun loadOrders() {
    if (busyKey != null) return
    val token = sessionToken ?: return
    busyKey = "orders"
    orderError = null
    withBGApi {
      when (val outcome = PopopxBusinessClient.fetchCards(connection, token, "/api/v1/business/orders")) {
        is PopopxBusinessOutcome.Ok -> {
          orderCards = outcome.value.cards
          orderRefused = outcome.value.refused
          orderError = null
          syncReplyCardFrom(outcome.value.cards)
          PopopxBusinessStore.touch(connection.serviceId)
        }
        is PopopxBusinessOutcome.Failure -> orderError = outcome.code
      }
      busyKey = null
    }
  }

  fun refreshDesk() {
    if (busyKey != null) return
    val token = sessionToken ?: return
    busyKey = "refresh"
    withBGApi {
      when (val mineOutcome = PopopxBusinessClient.mine(connection, token)) {
        is PopopxBusinessOutcome.Ok -> {
          mineTree = mineOutcome.value
          mineError = null
        }
        is PopopxBusinessOutcome.Failure -> mineError = mineOutcome.code
      }
      when (val catalogOutcome = PopopxBusinessClient.fetchCards(connection, token, "/api/v1/business/catalog")) {
        is PopopxBusinessOutcome.Ok -> {
          catalogCards = catalogOutcome.value.cards
          catalogRefused = catalogOutcome.value.refused
          videoCards = catalogOutcome.value.videoCards
          catalogError = null
          syncReplyCardFrom(catalogOutcome.value.cards + catalogOutcome.value.videoCards)
        }
        is PopopxBusinessOutcome.Failure -> catalogError = catalogOutcome.code
      }
      when (val ordersOutcome = PopopxBusinessClient.fetchCards(connection, token, "/api/v1/business/orders")) {
        is PopopxBusinessOutcome.Ok -> {
          orderCards = ordersOutcome.value.cards
          orderRefused = ordersOutcome.value.refused
          orderError = null
          syncReplyCardFrom(ordersOutcome.value.cards)
        }
        is PopopxBusinessOutcome.Failure -> orderError = ordersOutcome.code
      }
      PopopxBusinessStore.touch(connection.serviceId)
      busyKey = null
    }
  }

  fun loadSlots() {
    if (busyKey != null) return
    val token = sessionToken ?: return
    busyKey = "slots"
    slotError = null
    withBGApi {
      when (val outcome = PopopxBusinessClient.fetchCards(connection, token, "/api/v1/business/bookings/slots")) {
        is PopopxBusinessOutcome.Ok -> {
          slotCards = outcome.value.cards
          slotRefused = outcome.value.refused
          PopopxBusinessStore.touch(connection.serviceId)
        }
        is PopopxBusinessOutcome.Failure -> slotError = outcome.code
      }
      busyKey = null
    }
  }

  fun runPerform(
    action: PopopxBusinessAction,
    payload: JsonObject?,
    query: Map<String, String>,
    onSuccess: ((PopopxBusinessActionReply) -> Unit)? = null,
  ) {
    if (busyKey != null) return
    val token = sessionToken
    if (token == null) {
      toast.show(failedText, PopopxToastTone.Warning)
      return
    }
    busyKey = action.actionId
    withBGApi {
      when (val outcome = PopopxBusinessClient.perform(connection, token, action.endpoint, payload, query)) {
        is PopopxBusinessOutcome.Ok -> {
          val reply = outcome.value
          adoptCards(reply.cards + reply.videoCards)
          reply.card?.let { card ->
            adoptCards(listOf(card))
            mergeReplyCard(card)
          }
          replyMessage = reply.message?.takeIf { it.isNotEmpty() }
          cartIdOf(reply.tree)?.let { cartId = it }
          if (action.actionId == "place_order") cartId = null
          if (reply.card == null && reply.message.isNullOrEmpty() && onSuccess == null) {
            toast.show(doneText, PopopxToastTone.Success)
          }
          onSuccess?.invoke(reply)
          loadMine()
        }
        is PopopxBusinessOutcome.Failure -> toast.show(bizErrorString(outcome.code), PopopxToastTone.Warning)
      }
      busyKey = null
    }
  }

  fun runWatchVideo(card: PopopxBusinessCard, action: PopopxBusinessAction) {
    if (card.merchant.serviceId != connection.serviceId) {
      toast.show(failedText, PopopxToastTone.Warning)
      return
    }
    val videoId = card.text("video_id")
    if (videoId.isNullOrEmpty()) {
      toast.show(failedText, PopopxToastTone.Warning)
      return
    }
    runPerform(action, null, emptyMap()) { reply ->
      val playerUrl = PopopxBusinessJson.textAt((reply.tree as? PopopxJsonValue.Obj)?.find("player_url"))
      val resolved = playerUrl?.let { PopopxTicketUrlResolver.resolve(it, connection.origin, videoId) }
      if (resolved == null) {
        toast.show(videoOpenFailedText, PopopxToastTone.Warning)
      } else {
        val title = reply.card?.text("title")?.takeIf { it.isNotEmpty() } ?: card.text("title").orEmpty()
        ticketRequest = TicketRequest(title = title, url = resolved)
      }
    }
  }

  fun execute(action: PopopxBusinessAction, card: PopopxBusinessCard, input: String = "") {
    when {
      action.endpoint.endsWith("/catalog") -> loadCatalog()
      action.endpoint.endsWith("/mine") -> refreshDesk()
      action.actionId == "watch_video" -> runWatchVideo(card, action)
      action.endpoint.contains("/ai/task") -> {
        val taskId = card.text("task_id") ?: return
        runPerform(action, null, mapOf("task_id" to taskId))
      }
      action.endpoint.contains("/after-sales/progress") -> {
        val ticketId = card.text("ticket_id") ?: return
        runPerform(action, null, mapOf("ticket_id" to ticketId))
      }
      else -> {
        val payload = bizActionPayload(action, card, input)
        if (payload == null) toast.show(failedText, PopopxToastTone.Warning) else runPerform(action, payload, emptyMap())
      }
    }
  }

  fun onCardAction(card: PopopxBusinessCard, action: PopopxBusinessAction) {
    // A catalog card's book_slot has no slot to name yet — the bookable window lives in the slots list.
    if (action.actionId == "book_slot" && card.text("slot_id") == null) {
      loadSlots()
      return
    }
    val inputRequest = inputRequestFor(action, card)
    when {
      inputRequest != null -> pendingInput = inputRequest
      action.requiresConfirmation -> pendingConfirm = action to card
      else -> execute(action, card)
    }
  }

  LaunchedEffect(connection.serviceId) {
    if (sessionToken != null) refreshDesk()
  }

  LaunchedEffect(ticketRequest) {
    val request = ticketRequest ?: return@LaunchedEffect
    ModalManager.start.showCustomModal { close ->
      ModalView(close = close, showClose = false, showAppBar = false, cardScreen = true) {
        PopopxTicketSheet(request, close)
      }
    }
    ticketRequest = null
  }

  ColumnWithScrollBar {
    Column(
      Modifier
        .fillMaxWidth()
        .padding(horizontal = PopopxSpace.m)
    ) {
      AppBarTitle(connection.displayName, withPadding = false)
    if (sessionToken == null) {
      Text(
        stringResource(MR.strings.biz_error_vault),
        style = PopopxTypeScale.body,
        color = MaterialTheme.colors.error,
      )
      Spacer(Modifier.height(PopopxSpace.m))
    }
    BizRow(stringResource(MR.strings.biz_fingerprint), connection.fingerprint.take(16) + "…")
    BizRow(
      stringResource(MR.strings.biz_connection_scopes),
      connection.scopes.map { scopeName -> bizScopeLabel(scopeName) }.joinToString(", "),
      stacked = true,
    )
    Spacer(Modifier.height(PopopxSpace.s))

    replyCard?.let { card ->
      Text(
        stringResource(MR.strings.biz_reply_title),
        style = PopopxTypeScale.headline,
        color = MaterialTheme.colors.onBackground,
      )
      Spacer(Modifier.height(PopopxSpace.xs))
      PopopxBusinessCardView(card, onAction = { action -> onCardAction(card, action) }, busyActionId = busyKey)
      Spacer(Modifier.height(PopopxSpace.m))
    }
    replyMessage?.let { message ->
      Text(message, style = PopopxTypeScale.body, color = MaterialTheme.colors.onBackground)
      Spacer(Modifier.height(PopopxSpace.m))
    }

    if (cartId != null) {
      PopopxSection(title = stringResource(MR.strings.biz_cart_title), modifier = Modifier.padding(bottom = PopopxSpace.m)) {
        BizRow(stringResource(MR.strings.biz_cart_id), cartId ?: "")
        Spacer(Modifier.height(PopopxSpace.xs))
        PopopxPrimaryButton(
          text = stringResource(MR.strings.biz_cart_order),
          onClick = { askOrderAddress = true },
        )
      }
    }

    PopopxSection(title = stringResource(MR.strings.biz_mine_title), modifier = Modifier.padding(bottom = PopopxSpace.m)) {
      when {
        mineLoading && mineTree == null -> Text(stringResource(MR.strings.biz_mine_loading), style = PopopxTypeScale.body)
        mineError != null -> Text(bizErrorString(mineError ?: ""), style = PopopxTypeScale.body, color = MaterialTheme.colors.error)
        mineTree == null -> Text(stringResource(MR.strings.biz_mine_empty), style = PopopxTypeScale.body)
        else -> MineLists(mineTree as PopopxJsonValue.Obj)
      }
      Spacer(Modifier.height(PopopxSpace.xs))
      PopopxSecondaryButton(
        text = stringResource(MR.strings.biz_connection_refresh),
        onClick = { refreshDesk() },
        loading = busyKey == "refresh",
      )
    }

    PopopxSection(title = stringResource(MR.strings.biz_videos_title), modifier = Modifier.padding(bottom = PopopxSpace.m)) {
      when {
        catalogError != null -> Text(bizErrorString(catalogError ?: ""), style = PopopxTypeScale.body, color = MaterialTheme.colors.error)
        videoCards.isEmpty() -> Text(stringResource(MR.strings.biz_videos_empty), style = PopopxTypeScale.body)
        else -> videoCards.forEach { card ->
          PopopxBusinessCardView(card, onAction = { action -> onCardAction(card, action) }, busyActionId = busyKey)
          Spacer(Modifier.height(PopopxSpace.s))
        }
      }
      if (catalogRefused > 0) {
        Text(refusedText, style = PopopxTypeScale.subheadline, color = MaterialTheme.colors.error)
      }
    }

    PopopxSection(title = stringResource(MR.strings.biz_orders_title), modifier = Modifier.padding(bottom = PopopxSpace.m)) {
      when {
        orderError != null -> Text(bizErrorString(orderError ?: ""), style = PopopxTypeScale.body, color = MaterialTheme.colors.error)
        orderCards.isEmpty() -> Text(stringResource(MR.strings.biz_mine_empty), style = PopopxTypeScale.body)
        else -> orderCards.forEach { card ->
          PopopxBusinessCardView(card, onAction = { action -> onCardAction(card, action) }, busyActionId = busyKey)
          Spacer(Modifier.height(PopopxSpace.s))
        }
      }
      if (orderRefused > 0) {
        Text(refusedText, style = PopopxTypeScale.subheadline, color = MaterialTheme.colors.error)
      }
      Spacer(Modifier.height(PopopxSpace.xs))
      PopopxSecondaryButton(
        text = stringResource(MR.strings.biz_connection_refresh),
        onClick = { loadOrders() },
        loading = busyKey == "orders",
      )
    }

    PopopxSection(title = stringResource(MR.strings.biz_catalog_title), modifier = Modifier.padding(bottom = PopopxSpace.m)) {
      when {
        catalogError != null -> Text(bizErrorString(catalogError ?: ""), style = PopopxTypeScale.body, color = MaterialTheme.colors.error)
        catalogCards.isEmpty() -> Text(stringResource(MR.strings.biz_mine_empty), style = PopopxTypeScale.body)
        else -> catalogCards.forEach { card ->
          PopopxBusinessCardView(card, onAction = { action -> onCardAction(card, action) }, busyActionId = busyKey)
          Spacer(Modifier.height(PopopxSpace.s))
        }
      }
      if (catalogRefused > 0) {
        Text(refusedText, style = PopopxTypeScale.subheadline, color = MaterialTheme.colors.error)
      }
      Spacer(Modifier.height(PopopxSpace.xs))
      PopopxSecondaryButton(
        text = stringResource(MR.strings.biz_catalog_load),
        onClick = { loadCatalog() },
        loading = busyKey == "catalog",
      )
    }

    PopopxSection(title = stringResource(MR.strings.biz_slots_title), modifier = Modifier.padding(bottom = PopopxSpace.m)) {
      when {
        slotError != null -> Text(bizErrorString(slotError ?: ""), style = PopopxTypeScale.body, color = MaterialTheme.colors.error)
        slotCards.isEmpty() -> Text(stringResource(MR.strings.biz_mine_empty), style = PopopxTypeScale.body)
        else -> slotCards.forEach { card ->
          PopopxBusinessCardView(card, onAction = { action -> onCardAction(card, action) }, busyActionId = busyKey)
          Spacer(Modifier.height(PopopxSpace.s))
        }
      }
      if (slotRefused > 0) {
        Text(refusedText, style = PopopxTypeScale.subheadline, color = MaterialTheme.colors.error)
      }
      Spacer(Modifier.height(PopopxSpace.xs))
      PopopxSecondaryButton(
        text = stringResource(MR.strings.biz_slots_load),
        onClick = { loadSlots() },
        loading = busyKey == "slots",
      )
    }

    PopopxSecondaryButton(
      text = stringResource(MR.strings.biz_connection_disconnect),
      onClick = { confirmingDisconnect = true },
      enabled = !disconnectBusy,
    )
    Spacer(Modifier.height(PopopxSpace.s))
    PopopxGhostButton(text = stringResource(MR.strings.biz_close), onClick = close)
    Spacer(Modifier.height(PopopxSpace.m))
  }
  }

  pendingConfirm?.let { (action, card) ->
    AlertDialog(
      onDismissRequest = { pendingConfirm = null },
      title = { Text(bizActionLabel(action, card)) },
      text = { Text(stringResource(MR.strings.biz_action_confirm_body)) },
      confirmButton = {
        TextButton(onClick = {
          pendingConfirm = null
          execute(action, card)
        }) { Text(stringResource(MR.strings.biz_action_input_submit)) }
      },
      dismissButton = {
        TextButton(onClick = { pendingConfirm = null }) { Text(stringResource(MR.strings.biz_close)) }
      },
    )
  }

  pendingInput?.let { request ->
    BizInputDialog(
      request = request,
      onDismiss = { pendingInput = null },
      onSubmit = { inputs ->
        pendingInput = null
        when (request.mode) {
          InputMode.AFTER_SALES -> {
            val payload = buildJsonObject {
              put("kind", inputs["kind"].orEmpty())
              put("reason", inputs["reason"].orEmpty())
              put("order_id", inputs["order_id"].orEmpty())
            }
            runPerform(request.action, payload, emptyMap())
          }
          InputMode.ASK_AI -> {
            val payload = buildJsonObject { put("message", inputs["message"].orEmpty()) }
            runPerform(request.action, payload, emptyMap())
          }
          InputMode.RESCHEDULE -> {
            val workflowId = request.card.text("workflow_id") ?: return@BizInputDialog
            val payload = buildJsonObject {
              put("workflow_id", workflowId)
              put("slot_id", inputs["slot_id"].orEmpty())
            }
            runPerform(request.action, payload, emptyMap())
          }
        }
      },
    )
  }

  if (askOrderAddress) {
    var address by remember { mutableStateOf("") }
    AlertDialog(
      onDismissRequest = { askOrderAddress = false },
      title = { Text(stringResource(MR.strings.biz_cart_order)) },
      text = {
        OutlinedTextField(
          value = address,
          onValueChange = { address = it },
          label = { Text(stringResource(MR.strings.biz_cart_address)) },
          singleLine = true,
          modifier = Modifier.fillMaxWidth(),
        )
      },
      confirmButton = {
        TextButton(onClick = {
          val currentCart = cartId
          askOrderAddress = false
          if (currentCart != null) {
            val payload = buildJsonObject {
              put("cart_id", currentCart)
              if (address.isNotBlank()) put("delivery_address", address.trim())
            }
            val pseudoAction = PopopxBusinessAction(
              actionId = "place_order",
              label = "",
              endpoint = "/api/v1/business/orders",
              requiresConfirmation = false,
            )
            runPerform(pseudoAction, payload, emptyMap())
          }
        }) { Text(stringResource(MR.strings.biz_action_input_submit)) }
      },
      dismissButton = {
        TextButton(onClick = { askOrderAddress = false }) { Text(stringResource(MR.strings.biz_close)) }
      },
    )
  }

  if (confirmingDisconnect) {
    AlertDialog(
      onDismissRequest = { confirmingDisconnect = false },
      title = { Text(stringResource(MR.strings.biz_disconnect_confirm_title)) },
      text = { Text(stringResource(MR.strings.biz_disconnect_confirm_body)) },
      confirmButton = {
        TextButton(onClick = {
          if (disconnectBusy) return@TextButton
          confirmingDisconnect = false
          disconnectBusy = true
          val token = sessionToken
          withBGApi {
            var revoked = false
            if (token != null) {
              when (val outcome = PopopxBusinessClient.disconnectBestEffort(connection, token)) {
                is PopopxBusinessOutcome.Ok -> revoked = true
                is PopopxBusinessOutcome.Failure -> revoked = false
              }
            }
            PopopxBusinessStore.remove(connection.serviceId)
            disconnectBusy = false
            if (revoked) {
              toast.show(disconnectedText, PopopxToastTone.Success)
            } else {
              toast.show(disconnectedUnrevokedText, PopopxToastTone.Warning)
            }
            close()
          }
        }) { Text(stringResource(MR.strings.biz_connection_disconnect)) }
      },
      dismissButton = {
        TextButton(onClick = { confirmingDisconnect = false }) {
          Text(stringResource(MR.strings.biz_disconnect_cancel))
        }
      },
    )
  }
}

@Composable
private fun MineLists(tree: PopopxJsonValue.Obj) {
  val sections = listOf(
    "orders" to MR.strings.biz_mine_orders,
    "workflows" to MR.strings.biz_mine_workflows,
    "tickets" to MR.strings.biz_mine_tickets,
    "ai_tasks" to MR.strings.biz_mine_ai_tasks,
    "entitlements" to MR.strings.biz_mine_entitlements,
  )
  var any = false
  sections.forEach { (key, labelRes) ->
    val items = PopopxBusinessJson.arrAt(tree.find(key))?.items.orEmpty()
    if (items.isNotEmpty()) {
      any = true
      Text(
        stringResource(labelRes),
        style = PopopxTypeScale.headline,
        color = MaterialTheme.colors.onBackground,
        modifier = Modifier.padding(top = PopopxSpace.xs),
      )
      items.take(PopopxBusinessLimits.MAXIMUM_MINE_ITEMS).forEach { item -> MineItemRow(item) }
    }
  }
  if (!any) {
    Text(stringResource(MR.strings.biz_mine_empty), style = PopopxTypeScale.body)
  }
}

private fun mineItemText(item: PopopxJsonValue): String? {
  val obj = item as? PopopxJsonValue.Obj ?: return null
  val preferred = listOf(
    "order_id", "workflow_id", "ticket_id", "task_id", "entitlement_id", "id",
    "state", "status", "kind", "total_minor", "progress",
  )
  val parts = ArrayList<String>(4)
  preferred.forEach { name ->
    if (parts.size >= 4) return@forEach
    val text = when (val value = obj.find(name)) {
      is PopopxJsonValue.Text -> value.value
      is PopopxJsonValue.Number -> value.raw
      else -> null
    }
    if (!text.isNullOrEmpty()) parts.add(text.take(60))
  }
  if (parts.isEmpty()) return null
  return parts.joinToString(" · ")
}

@Composable
private fun MineItemRow(item: PopopxJsonValue) {
  val line = mineItemText(item) ?: return
  Text(
    line,
    style = PopopxTypeScale.subheadline,
    color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary),
  )
}

// MARK: - input dialogs

private enum class InputMode { AFTER_SALES, ASK_AI, RESCHEDULE }

private data class InputRequest(
  val mode: InputMode,
  val action: PopopxBusinessAction,
  val card: PopopxBusinessCard,
)

private fun inputRequestFor(action: PopopxBusinessAction, card: PopopxBusinessCard): InputRequest? = when (action.actionId) {
  "start_after_sales", "request_after_sales" -> InputRequest(InputMode.AFTER_SALES, action, card)
  "ask_ai" -> InputRequest(InputMode.ASK_AI, action, card)
  "reschedule" -> InputRequest(InputMode.RESCHEDULE, action, card)
  else -> null
}

/** Payload for the non-dialog actions; null means the card lacks the id the endpoint needs. */
internal fun bizActionPayload(action: PopopxBusinessAction, card: PopopxBusinessCard, input: String): JsonObject? =
  when (action.actionId) {
    "add_to_cart" -> {
      val itemId = card.text("item_id")?.takeIf { it.isNotEmpty() }
        ?: card.text("required_item_id")?.takeIf { it.isNotEmpty() && card.cardType == "video_content" }
        ?: return null
      buildJsonObject {
        put("items", kotlinx.serialization.json.buildJsonArray {
          add(buildJsonObject {
            put("item_id", itemId)
            put("quantity", 1)
          })
        })
      }
    }
    "book_slot" -> card.text("slot_id")?.let { buildJsonObject { put("slot_id", it) } }
    "confirm_order", "cancel_order" -> card.text("order_id")?.let { buildJsonObject { put("order_id", it) } }
    "cancel_booking" -> card.text("workflow_id")?.let { buildJsonObject { put("workflow_id", it) } }
    "reschedule" -> card.text("workflow_id")?.let {
      buildJsonObject {
        put("workflow_id", it)
        put("slot_id", input)
      }
    }
    "approve" -> card.text("workflow_id")?.let {
      buildJsonObject {
        put("workflow_id", it)
        put("approve", true)
        put("note", "")
      }
    }
    "decline" -> card.text("workflow_id")?.let {
      buildJsonObject {
        put("workflow_id", it)
        put("approve", false)
        put("note", "")
      }
    }
    else -> buildJsonObject { }
  }

internal fun bizCardKey(card: PopopxBusinessCard): String {
  val identity = when (card.cardType) {
    "video_content" -> card.text("video_id")
    "order_summary" -> card.text("order_id")
    "catalog_item" -> card.text("item_id")
    "booking_slot" -> card.text("slot_id")
    "after_sales_ticket" -> card.text("ticket_id")
    "ai_task_progress" -> card.text("task_id")
    "quote_approval" -> card.text("workflow_id")
    else -> null
  }?.takeIf { it.isNotEmpty() } ?: card.cardId
  return card.cardType + ":" + identity
}

internal fun upsertBusinessCard(cards: List<PopopxBusinessCard>, updated: PopopxBusinessCard): List<PopopxBusinessCard> {
  val key = bizCardKey(updated)
  var replaced = false
  val merged = cards.map { existing ->
    if (bizCardKey(existing) == key) {
      replaced = true
      updated
    } else {
      existing
    }
  }
  return if (replaced) merged else cards + updated
}

private data class TicketRequest(val title: String, val url: String)

@Composable
private fun PopopxTicketSheet(request: TicketRequest, close: () -> Unit) {
  BackHandler(onBack = close)
  Column(
    Modifier
      .fillMaxSize()
      .background(MaterialTheme.colors.background)
      .statusBarsPadding()
      .navigationBarsPadding()
  ) {
    Row(
      Modifier.fillMaxWidth().padding(horizontal = PopopxSpace.m, vertical = PopopxSpace.s),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Text(
        request.title,
        style = PopopxTypeScale.headline,
        color = MaterialTheme.colors.onBackground,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.weight(1f),
      )
      PopopxGhostButton(
        text = stringResource(MR.strings.biz_close),
        onClick = close,
        modifier = Modifier.fillMaxWidth(0.34f),
      )
    }
    PopopxEcoWebView(request.url, Modifier.fillMaxWidth().weight(1f))
  }
}

private fun cartIdOf(tree: PopopxJsonValue?): String? {
  val cart = PopopxBusinessJson.objAt((tree as? PopopxJsonValue.Obj)?.find("cart")) ?: return null
  return PopopxBusinessJson.textAt(cart.find("cart_id"))
}

@Composable
private fun BizInputDialog(
  request: InputRequest,
  onDismiss: () -> Unit,
  onSubmit: (Map<String, String>) -> Unit,
) {
  var primary by remember { mutableStateOf("") }
  var secondary by remember {
    mutableStateOf(request.card.text("order_id") ?: "")
  }
  var kind by remember { mutableStateOf("refund") }
  val kinds = listOf("refund", "exchange", "repair", "dispute")

  AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text(bizActionLabel(request.action, request.card)) },
    text = {
      Column {
        when (request.mode) {
          InputMode.AFTER_SALES -> {
            Row(horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xs)) {
              kinds.forEach { candidate ->
                Text(
                  bizTicketKindLabel(candidate),
                  style = PopopxTypeScale.headline,
                  color = if (kind == candidate) PopopxBrand else MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary),
                  modifier = Modifier
                    .heightIn(min = 48.dp)
                    .clickable { kind = candidate }
                    .padding(vertical = PopopxSpace.s),
                )
              }
            }
            OutlinedTextField(
              value = primary,
              onValueChange = { primary = it },
              label = { Text(stringResource(MR.strings.biz_after_sales_reason)) },
              modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
              value = secondary,
              onValueChange = { secondary = it },
              label = { Text(stringResource(MR.strings.biz_after_sales_order)) },
              singleLine = true,
              modifier = Modifier.fillMaxWidth(),
            )
          }
          InputMode.ASK_AI -> {
            OutlinedTextField(
              value = primary,
              onValueChange = { primary = it },
              label = { Text(stringResource(MR.strings.biz_ai_message)) },
              modifier = Modifier.fillMaxWidth(),
            )
          }
          InputMode.RESCHEDULE -> {
            OutlinedTextField(
              value = primary,
              onValueChange = { primary = it },
              label = { Text(stringResource(MR.strings.biz_reschedule_slot)) },
              singleLine = true,
              keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
              modifier = Modifier.fillMaxWidth(),
            )
          }
        }
      }
    },
    confirmButton = {
      TextButton(onClick = {
        when (request.mode) {
          InputMode.AFTER_SALES -> onSubmit(
            mapOf("kind" to kind, "reason" to primary.trim(), "order_id" to secondary.trim()),
          )
          InputMode.ASK_AI -> onSubmit(mapOf("message" to primary.trim()))
          InputMode.RESCHEDULE -> onSubmit(mapOf("slot_id" to primary.trim()))
        }
      }) { Text(stringResource(MR.strings.biz_action_input_submit)) }
    },
    dismissButton = {
      TextButton(onClick = onDismiss) { Text(stringResource(MR.strings.biz_close)) }
    },
  )
}
