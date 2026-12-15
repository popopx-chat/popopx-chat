package chat.popopx.common.views.usersettings

import SectionItemView
import TextIconSpaced
import SectionBottomSpacer
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import chat.popopx.common.model.*
import chat.popopx.common.platform.ColumnWithScrollBar
import chat.popopx.common.platform.appVersionInfo
import chat.popopx.common.platform.chatModel
import chat.popopx.common.platform.showToast
import chat.popopx.common.ui.components.PopopxGhostButton
import chat.popopx.common.ui.components.PopopxPrimaryButton
import chat.popopx.common.ui.components.PopopxSecondaryButton
import chat.popopx.common.ui.components.PopopxSection
import chat.popopx.common.ui.theme.*
import chat.popopx.common.views.helpers.AlertManager
import chat.popopx.common.views.helpers.AppBarTitle
import chat.popopx.common.views.helpers.ModalManager
import chat.popopx.common.views.helpers.generalGetString
import chat.popopx.common.views.helpers.openExternalLink
import chat.popopx.common.views.helpers.openUriCatching
import chat.popopx.common.views.helpers.withBGApi
import chat.popopx.res.*
import dev.icerock.moko.resources.ImageResource
import dev.icerock.moko.resources.StringResource
import dev.icerock.moko.resources.compose.painterResource
import dev.icerock.moko.resources.compose.stringResource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.datetime.Clock
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime

// Support and appeals (guideline 1.2), ported 1:1 from apps/ios/Shared/Features/Settings/
// PopopxSettingsViews.swift (PopopxHelpSupportSheet :868-934, PopopxHelpAppealsSheet :952-1226)
// and the delivery half of PopopxReport (PopopxChatInfoView.swift:1278-1374).
//
// The operator-side payload is fixed English, independent of the device language — the same
// convention the conversation report uses. The user-facing sheet is fully localized.

private const val helpRepositoryUrl = "https://github.com/popopx-chat/popopx-chat"
private const val helpSupportAddress = "chat@popopx.chat"
private const val helpSupportSite = "https://popopx.chat"

/**
 * The support chat resolution + encrypted delivery, the Android twin of iOS `PopopxReport`.
 * A direct contact added from the team address, or the business group the support bot opens from
 * it; connecting first when needed and waiting (bounded) for the chat to accept messages.
 */
object PopopxHelpReport {
  /**
   * The preset support contact is identified by the address it was created from. A canonical
   * `/contact#/` address is one opaque string, so splitting on `?` would leave a prefix every
   * address-added contact's link starts with; a short link keeps its `?c=` certificate parameter
   * stripped so a re-encoded parameter still matches (same rule as iOS :1285-1289).
   */
  private val supportLinkPrefix: String =
    if (popopxTeamUri.contains("/contact#/")) popopxTeamUri
    else popopxTeamUri.substringBefore("?")

  private const val supportBusinessName = "POPOPX Official Support"

  fun supportContact(): Contact? = chatModel.chats.value.firstNotNullOfOrNull { chat ->
    val direct = chat.chatInfo as? ChatInfo.Direct ?: return@firstNotNullOfOrNull null
    val link = direct.contact.profile.contactLink
    if (link != null && link.startsWith(supportLinkPrefix)) direct.contact else null
  }

  fun supportBusinessGroup(): GroupInfo? = chatModel.chats.value.firstNotNullOfOrNull { chat ->
    val group = (chat.chatInfo as? ChatInfo.Group)?.groupInfo ?: return@firstNotNullOfOrNull null
    if (group.businessChat != null &&
      group.groupProfile.displayName.trim().equals(supportBusinessName, ignoreCase = true)) group else null
  }

  /** The support chat's name as the user sees it in the list, direct contact or business group. */
  fun supportChatName(): String? = supportContact()?.displayName ?: supportBusinessGroup()?.groupProfile?.displayName

  suspend fun deliver(text: String): Boolean {
    val rh = chatModel.remoteHostId()
    supportContact()?.let { support ->
      if (!support.sndReady) {
        if (chatModel.controller.apiConnectContactViaAddress(rh, incognito = false, contactId = support.contactId) == null) {
          return false
        }
      }
      if (!awaitSendable(25) { chatModel.getContactChat(support.contactId) }) return false
      val items = chatModel.controller.apiSendMessages(
        rh = rh,
        type = ChatType.Direct,
        id = support.contactId,
        scope = null,
        composedMessages = listOf(ComposedMessage(null, null, MsgContent.MCText(text), mapOf()))
      )
      return pushAndReport(items, rh)
    }
    supportBusinessGroup()?.let { group ->
      if (!awaitSendable(25) { chatModel.getGroupChat(group.groupId) }) return false
      val items = chatModel.controller.apiSendMessages(
        rh = rh,
        type = ChatType.Group,
        id = group.groupId,
        scope = null,
        composedMessages = listOf(ComposedMessage(null, null, MsgContent.MCText(text), mapOf()))
      )
      return pushAndReport(items, rh)
    }
    return false
  }

  // apiSendMessages does not push into the model by itself; without this the ticket exists in the
  // database but not in the open conversation (same rule as PopopxEcoHostSender).
  private suspend fun pushAndReport(items: List<AChatItem>?, rh: Long?): Boolean {
    if (items.isNullOrEmpty()) return false
    for (item in items) chatModel.chatsContext.addChatItem(rh, item.chatInfo, item.chatItem)
    return true
  }

  /** Polls the live chat list until the chat accepts messages — the same gate compose uses. */
  private suspend fun awaitSendable(timeoutSeconds: Int, find: () -> Chat?): Boolean {
    val deadline = Clock.System.now().toEpochMilliseconds() + timeoutSeconds * 1000L
    while (Clock.System.now().toEpochMilliseconds() < deadline) {
      if (find()?.chatInfo?.sendMsgEnabled == true) return true
      delay(500)
    }
    return false
  }
}

/** The open-source address row: the row opens the system browser, the trailing key copies the same address. */
@Composable
fun PopopxHelpSourceRow() {
  val clipboard = LocalClipboardManager.current
  val uriHandler = LocalUriHandler.current
  SectionItemView({ uriHandler.openExternalLink(helpRepositoryUrl) }) {
    Icon(painterResource(MR.images.ic_code), null, tint = MaterialTheme.colors.secondary)
    TextIconSpaced()
    Column(Modifier.weight(1f)) {
      Text(stringResource(MR.strings.help_source_code))
      Text(
        helpRepositoryUrl,
        style = PopopxTypeScale.caption,
        color = MaterialTheme.colors.secondary,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis
      )
    }
    IconButton(onClick = {
      clipboard.setText(AnnotatedString(helpRepositoryUrl))
      showToast(generalGetString(MR.strings.help_repository_copied))
    }) {
      Icon(
        painterResource(MR.images.ic_content_copy),
        stringResource(MR.strings.help_copy_address),
        tint = MaterialTheme.colors.secondary
      )
    }
  }
}

/** A settings row with a title and a one-line note under it (iOS `PopopxSettingsActionButton` with note). */
@Composable
fun PopopxHelpActionRow(icon: ImageResource, title: String, note: String, onClick: () -> Unit) {
  SectionItemView(onClick) {
    Icon(painterResource(icon), null, tint = MaterialTheme.colors.secondary)
    TextIconSpaced()
    Column(Modifier.weight(1f)) {
      Text(title)
      Text(
        note,
        style = PopopxTypeScale.caption,
        color = MaterialTheme.colors.secondary,
        modifier = Modifier.padding(top = 2.dp)
      )
    }
  }
}

fun showPopopxHelpSupportSheet() {
  ModalManager.start.showModalCloseable(cardScreen = true) { close -> PopopxHelpSupportSheet(close) }
}

fun showPopopxHelpAppealsSheet() {
  ModalManager.start.showModalCloseable(cardScreen = true) { close -> PopopxHelpAppealsSheet(close) }
}

@Composable
private fun PopopxHelpSupportSheet(close: () -> Unit) {
  val clipboard = LocalClipboardManager.current
  val uriHandler = LocalUriHandler.current
  ColumnWithScrollBar {
    AppBarTitle(stringResource(MR.strings.help_support_row))
    Column(
      Modifier.fillMaxWidth().padding(horizontal = PopopxSpace.m),
      verticalArrangement = Arrangement.spacedBy(PopopxSpace.m)
    ) {
      Text(
        stringResource(MR.strings.help_support_subtitle),
        style = PopopxTypeScale.subheadline,
        color = MaterialTheme.colors.secondary
      )
      PopopxSection(title = stringResource(MR.strings.help_support_questions_title)) {
        SupportQuestion(MR.strings.help_support_q1, MR.strings.help_support_a1)
        Spacer(Modifier.height(PopopxSpace.m))
        SupportQuestion(MR.strings.help_support_q2, MR.strings.help_support_a2)
        Spacer(Modifier.height(PopopxSpace.m))
        SupportQuestion(MR.strings.help_support_q3, MR.strings.help_support_a3)
      }
      PopopxSection(title = stringResource(MR.strings.help_support_write_title)) {
        SelectionContainer {
          Text(helpSupportAddress, style = PopopxTypeScale.headline, color = PopopxBrand)
        }
        Spacer(Modifier.height(PopopxSpace.s))
        PopopxSecondaryButton(
          stringResource(MR.strings.help_support_copy),
          onClick = {
            clipboard.setText(AnnotatedString(helpSupportAddress))
            showToast(generalGetString(MR.strings.help_support_copied))
          },
          icon = MR.images.ic_content_copy
        )
        Spacer(Modifier.height(PopopxSpace.xs))
        PopopxSecondaryButton(
          stringResource(MR.strings.help_support_open_site),
          onClick = { uriHandler.openExternalLink(helpSupportSite) },
          icon = MR.images.ic_open_in_new
        )
      }
      PopopxGhostButton(stringResource(MR.strings.popopx_paywall_close), onClick = close)
      SectionBottomSpacer()
    }
  }
}

@Composable
private fun SupportQuestion(question: StringResource, answer: StringResource) {
  Column(Modifier.fillMaxWidth()) {
    Text(stringResource(question), style = PopopxTypeScale.headline, color = MaterialTheme.colors.onBackground)
    Spacer(Modifier.height(PopopxSpace.xxs))
    Text(stringResource(answer), style = PopopxTypeScale.caption, color = MaterialTheme.colors.secondary)
  }
}

/** The four request kinds, in page order (iOS `PopopxAppealKind`). */
private enum class PopopxAppealKind(val titleRes: StringResource) {
  CONTENT(MR.strings.help_appeals_type_content),
  RESTRICTION(MR.strings.help_appeals_type_restriction),
  ABUSE(MR.strings.help_appeals_type_abuse),
  PRIVACY(MR.strings.help_appeals_type_privacy)
}

private enum class TicketDelivery { IDLE, SENDING, SENT, FAILED }

/**
 * Appeals & complaints: the ticket reference is minted on this device (date + random suffix); the
 * submit step sends the reference, category and details to official support over the encrypted
 * chat, after an explicit confirmation. Email stays as the fallback route.
 */
@Composable
private fun PopopxHelpAppealsSheet(close: () -> Unit) {
  val clipboard = LocalClipboardManager.current
  val uriHandler = LocalUriHandler.current
  var kind by remember { mutableStateOf<PopopxAppealKind?>(null) }
  var details by remember { mutableStateOf("") }
  var reference by remember { mutableStateOf("") }
  var ticket by remember { mutableStateOf<String?>(null) }
  var delivery by remember { mutableStateOf(TicketDelivery.IDLE) }
  val supportName = PopopxHelpReport.supportChatName() ?: "Official Support"
  val canSubmit = kind != null && details.trim().isNotEmpty() && ticket == null

  fun sendTicket(t: String) {
    if (delivery == TicketDelivery.SENDING) return
    delivery = TicketDelivery.SENDING
    withBGApi {
      val ok = PopopxHelpReport.deliver(wireMessage(t, kind, details, reference))
      withContext(Dispatchers.Main) { delivery = if (ok) TicketDelivery.SENT else TicketDelivery.FAILED }
    }
  }

  fun composeEmail(t: String): String = buildString {
    appendLine("To: $helpSupportAddress")
    appendLine("Ticket: $t")
    appendLine("Kind: ${kind?.let { generalGetString(it.titleRes) } ?: "-"}")
    appendLine()
    appendLine(details.trim())
    val linked = reference.trim()
    if (linked.isNotEmpty()) {
      appendLine()
      appendLine("Reference: $linked")
    }
  }

  fun copyAndEmail(t: String) {
    clipboard.setText(AnnotatedString(composeEmail(t)))
    showToast(generalGetString(MR.strings.help_appeals_copied))
    uriHandler.openUriCatching("mailto:$helpSupportAddress?subject=POPOPX%20$t")
  }

  ColumnWithScrollBar {
    AppBarTitle(stringResource(MR.strings.help_appeals_row))
    Column(
      Modifier.fillMaxWidth().padding(horizontal = PopopxSpace.m),
      verticalArrangement = Arrangement.spacedBy(PopopxSpace.m)
    ) {
      Text(
        stringResource(MR.strings.help_appeals_subtitle),
        style = PopopxTypeScale.subheadline,
        color = MaterialTheme.colors.secondary
      )
      val openedTicket = ticket
      if (openedTicket == null) {
        PopopxSection(title = stringResource(MR.strings.help_appeals_kind_title)) {
          PopopxAppealKind.entries.forEachIndexed { index, option ->
            if (index > 0) Spacer(Modifier.height(PopopxSpace.xs))
            AppealKindRow(stringResource(option.titleRes), kind == option) { kind = option }
          }
        }
        PopopxSection(title = stringResource(MR.strings.help_appeals_details_title)) {
          AppealField(details, { details = it }, stringResource(MR.strings.help_appeals_details_prompt), 96.dp)
        }
        PopopxSection(title = stringResource(MR.strings.help_appeals_reference_title)) {
          AppealField(reference, { reference = it }, stringResource(MR.strings.help_appeals_reference_prompt), PopopxSize.control)
        }
        Text(
          stringResource(MR.strings.help_appeals_local_note),
          style = PopopxTypeScale.caption,
          color = MaterialTheme.colors.secondary
        )
      } else {
        PopopxSection {
          Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
              painterResource(MR.images.ic_check_circle_filled),
              null,
              Modifier.size(PopopxSize.iconL),
              tint = PopopxSuccessInk
            )
            Spacer(Modifier.width(PopopxSpace.xs))
            Text(
              stringResource(MR.strings.help_appeals_ticket_created).format(openedTicket),
              style = PopopxTypeScale.headline
            )
          }
          Spacer(Modifier.height(PopopxSpace.s))
          when (delivery) {
            TicketDelivery.SENDING -> Row(verticalAlignment = Alignment.CenterVertically) {
              CircularProgressIndicator(Modifier.size(16.dp), color = PopopxBrand, strokeWidth = 2.dp)
              Spacer(Modifier.width(PopopxSpace.xs))
              Text(
                stringResource(MR.strings.help_appeals_sending),
                style = PopopxTypeScale.caption,
                color = MaterialTheme.colors.secondary
              )
            }
            TicketDelivery.SENT -> Text(
              stringResource(MR.strings.help_appeals_sent).format(supportName),
              style = PopopxTypeScale.caption,
              color = MaterialTheme.colors.secondary
            )
            TicketDelivery.FAILED -> Text(
              stringResource(MR.strings.help_appeals_failed),
              style = PopopxTypeScale.caption,
              color = MaterialTheme.colors.secondary
            )
            TicketDelivery.IDLE -> {}
          }
          Spacer(Modifier.height(PopopxSpace.s))
          Text(
            stringResource(MR.strings.help_appeals_receipt_note),
            style = PopopxTypeScale.caption,
            color = MaterialTheme.colors.secondary
          )
          Spacer(Modifier.height(PopopxSpace.xxs))
          Text(helpSupportAddress, style = PopopxTypeScale.caption, color = MaterialTheme.colors.secondary)
        }
      }
      Text(
        stringResource(MR.strings.help_appeals_follow_up),
        style = PopopxTypeScale.caption,
        color = MaterialTheme.colors.secondary
      )
      if (openedTicket == null) {
        // The tap only opens the confirmation; the ticket is minted and sent only after the user
        // confirms, so nothing leaves the device before an explicit decision.
        PopopxPrimaryButton(
          stringResource(MR.strings.help_appeals_submit),
          onClick = {
            AlertManager.shared.showAlertDialog(
              title = generalGetString(MR.strings.help_appeals_confirm_title),
              text = generalGetString(MR.strings.help_appeals_confirm_message),
              confirmText = generalGetString(MR.strings.send_verb),
              dismissText = generalGetString(MR.strings.cancel_verb),
              parseHtml = false,
              onConfirm = {
                if (ticket == null && canSubmit) {
                  val minted = makeTicket()
                  ticket = minted
                  sendTicket(minted)
                }
              }
            )
          },
          enabled = canSubmit,
          loading = delivery == TicketDelivery.SENDING
        )
      } else {
        if (delivery == TicketDelivery.SENDING) {
          PopopxPrimaryButton(
            stringResource(MR.strings.help_appeals_sending),
            onClick = { copyAndEmail(openedTicket) },
            loading = true
          )
        } else {
          PopopxPrimaryButton(
            stringResource(MR.strings.help_appeals_copy_email),
            onClick = { copyAndEmail(openedTicket) },
            icon = MR.images.ic_mail
          )
        }
        if (delivery == TicketDelivery.FAILED) {
          Spacer(Modifier.height(PopopxSpace.xs))
          PopopxSecondaryButton(
            stringResource(MR.strings.help_appeals_retry),
            onClick = { sendTicket(openedTicket) },
            icon = MR.images.ic_refresh
          )
        }
      }
      PopopxGhostButton(stringResource(MR.strings.popopx_paywall_close), onClick = close)
      SectionBottomSpacer()
    }
  }
}

@Composable
private fun AppealKindRow(title: String, selected: Boolean, onClick: () -> Unit) {
  Row(
    Modifier
      .fillMaxWidth()
      .clickable(onClick = onClick)
      .padding(vertical = 6.dp),
    verticalAlignment = Alignment.CenterVertically
  ) {
    Icon(
      painterResource(if (selected) MR.images.ic_check_circle_filled else MR.images.ic_radio_button_unchecked),
      null,
      Modifier.size(PopopxSize.iconL),
      tint = if (selected) PopopxBrand else MaterialTheme.colors.secondary
    )
    Spacer(Modifier.width(PopopxSpace.s))
    Text(title, style = PopopxTypeScale.body)
  }
}

@Composable
private fun AppealField(value: String, onValueChange: (String) -> Unit, placeholder: String, minHeight: Dp) {
  BasicTextField(
    value = value,
    onValueChange = onValueChange,
    textStyle = PopopxTypeScale.body.copy(color = MaterialTheme.colors.onBackground),
    cursorBrush = SolidColor(PopopxBrand),
    modifier = Modifier.fillMaxWidth().heightIn(min = minHeight),
    decorationBox = { inner ->
      Box {
        if (value.isEmpty()) {
          Text(placeholder, style = PopopxTypeScale.body, color = MaterialTheme.colors.secondary)
        }
        inner()
      }
    }
  )
}

/** The operator side reads fixed English, independent of the device language (iOS :1167-1188). */
private fun wireMessage(ticket: String, kind: PopopxAppealKind?, details: String, reference: String): String {
  val trimmedRef = reference.trim()
  return buildString {
    appendLine("POPOPX appeal ticket")
    appendLine("Ticket: $ticket")
    appendLine("Kind: ${wireKind(kind)}")
    appendLine("Time: ${Clock.System.now()}")
    appendLine("Reference: ${trimmedRef.ifEmpty { "None" }}")
    appendLine("Details: ${details.trim()}")
    append("App: POPOPX ${appVersionInfo.first} (${appVersionInfo.second ?: "unknown"})")
  }
}

private fun wireKind(kind: PopopxAppealKind?): String = when (kind) {
  PopopxAppealKind.CONTENT -> "Content or behaviour report"
  PopopxAppealKind.RESTRICTION -> "Restriction appeal"
  PopopxAppealKind.ABUSE -> "Service account abuse"
  PopopxAppealKind.PRIVACY -> "Privacy or security issue"
  null -> "Unspecified"
}

/** No 0/O/1/I: the reference is read aloud and retyped. */
private fun makeTicket(): String {
  val today = Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault())
  val date = "${today.year}${today.monthNumber.toString().padStart(2, '0')}${today.dayOfMonth.toString().padStart(2, '0')}"
  val alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
  val suffix = (1..6).map { alphabet.random() }.joinToString("")
  return "PX-$date-$suffix"
}
