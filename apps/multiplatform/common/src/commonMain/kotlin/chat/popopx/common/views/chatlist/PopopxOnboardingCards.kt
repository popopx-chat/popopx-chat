package chat.popopx.common.views.chatlist

import SectionBottomSpacer
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.Divider
import androidx.compose.material.Icon
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import chat.popopx.common.meshtastic.PopopxMeshtasticConnectivity
import chat.popopx.common.meshtastic.PopopxMeshtasticConnectivityState
import chat.popopx.common.meshtastic.PopopxMeshtasticRuntime
import chat.popopx.common.model.Chat
import chat.popopx.common.model.ChatInfo
import chat.popopx.common.platform.ColumnWithScrollBar
import chat.popopx.common.platform.chatModel
import chat.popopx.common.platform.showToast
import chat.popopx.common.ui.components.PopopxCard
import chat.popopx.common.ui.components.PopopxPrimaryButton
import chat.popopx.common.ui.components.PopopxSecondaryButton
import chat.popopx.common.ui.theme.*
import chat.popopx.common.views.chat.PopopxMeshtasticChannelDialog
import chat.popopx.common.views.chat.PopopxMeshtasticGuideDialog
import chat.popopx.common.views.chat.rememberPopopxMeshtasticChatState
import chat.popopx.common.views.helpers.AppBarTitle
import chat.popopx.common.views.helpers.AutoMirroredIcon
import chat.popopx.common.views.helpers.DefaultBasicTextField
import chat.popopx.common.views.helpers.ModalManager
import chat.popopx.common.views.helpers.generalGetString
import chat.popopx.common.views.tabs.PopopxTab
import chat.popopx.common.views.tabs.PopopxTabRouter
import chat.popopx.common.views.usersettings.showPopopxMeshtasticSettings
import chat.popopx.res.*
import dev.icerock.moko.resources.ImageResource
import dev.icerock.moko.resources.StringResource
import dev.icerock.moko.resources.compose.painterResource
import dev.icerock.moko.resources.compose.stringResource
import java.net.URI
import java.net.URLDecoder

// The first-run icebreaker, the local private-tools sheet and the connectivity explainer, ported from
// apps/ios/Shared/Features/Chats/ChatsListView.swift (PopopxIcebreakerCard / PopopxPrivateToolsSheet /
// PopopxLinkSanitizer) and apps/ios/Shared/Navigation/PopopxTelemetryHeader.swift
// (PopopxConnectivityExplainerSheet / PopopxChatConnectivityStrip), key for key and sentence for
// sentence.
//
// The card is content of the message list, not a dialog: a fresh install scrolls it where the plain
// empty state used to be, and the dismissal is stored per profile (`popopxIcebreakerDismissedProfiles`),
// unlike the iOS `@AppStorage` boolean — one account closing the card must not take the guide away from
// the next account on the same install. All three rows reach something real: the guide row opens
// the same POPOPX support contact Settings uses, the tools row is this sheet (no network call at
// all), and the QR row opens the permanent address page. Nothing here invents a new endpoint.

// The dismissal is per profile. The device-global boolean this replaces meant one account closing the
// card took the guide away from every account created afterwards on the same install, and there was no
// way back short of reinstalling — the same shape the Private notes collision had, one layer up.

/**
 * "No real conversation among the visible rows". The core seeds the local Private-notes folder, a demo
 * contact with no messages and hidden service chats, and none of them counts — the guide must stay
 * reachable on a fresh account whose list already shows the notes row.
 */
fun popopxHasConversationChats(chats: List<Chat>): Boolean =
  chats.any { it.chatInfo !is ChatInfo.Local && it.chatItems.isNotEmpty() }

/** The guide's visibility inputs as one pure predicate so a desktopTest can pin every gate. */
fun popopxShowsIcebreaker(
  isAndroid: Boolean,
  searching: Boolean,
  hasConversationChats: Boolean,
  filtered: Boolean,
  dismissed: Boolean,
): Boolean = isAndroid && !searching && !hasConversationChats && !filtered && !dismissed

/** Whether [userId] is in the stored, comma-separated set of profiles that dismissed the guide. */
fun popopxIcebreakerDismissedFor(stored: String?, userId: Long?): Boolean =
  userId != null && stored.orEmpty().split(',').any { it.trim().toLongOrNull() == userId }

/** [stored] with [userId] added; idempotent, order-stable, and tolerant of foreign fragments. */
fun popopxDismissIcebreaker(stored: String?, userId: Long?): String {
  if (userId == null || popopxIcebreakerDismissedFor(stored, userId)) return stored.orEmpty()
  val ids = stored.orEmpty().split(',').mapNotNull { it.trim().toLongOrNull()?.takeIf { id -> id > 0 } }.toSet() + userId
  return ids.sorted().joinToString(",")
}

/**
 * The icebreaker card. Three one-tap rows, a close button with a full hit target, and a hairline card —
 * the same geometry as the iOS `PopopxIcebreakerCard` (0.5pt hairline, 16pt radius, 16pt padding).
 */
@Composable
internal fun PopopxIcebreakerCard(
  onGuide: () -> Unit,
  onTools: () -> Unit,
  onMyQR: () -> Unit,
  onDismiss: () -> Unit,
) {
  PopopxCard {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
      Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(PopopxSpace.xxs)) {
        Text(
          stringResource(MR.strings.icebreaker_title),
          style = PopopxTypeScale.headline,
          color = MaterialTheme.colors.onBackground,
        )
        Text(
          stringResource(MR.strings.icebreaker_detail),
          style = PopopxTypeScale.subheadline,
          color = MaterialTheme.colors.secondary,
        )
      }
      Box(
        Modifier
          .size(PopopxSize.control)
          .clip(CircleShape)
          .clickable { onDismiss() },
        contentAlignment = Alignment.Center,
      ) {
        Icon(
          painterResource(MR.images.ic_close),
          stringResource(MR.strings.icebreaker_dismiss),
          Modifier.size(PopopxSize.iconL),
          tint = PopopxLabelHint,
        )
      }
    }
    Spacer(Modifier.height(PopopxSpace.xs))
    IcebreakerRow(MR.images.ic_forum, stringResource(MR.strings.icebreaker_guide_title), stringResource(MR.strings.icebreaker_guide_detail), onGuide)
    OnboardingDivider()
    IcebreakerRow(MR.images.ic_checklist, stringResource(MR.strings.icebreaker_tools_title), stringResource(MR.strings.icebreaker_tools_detail), onTools)
    OnboardingDivider()
    IcebreakerRow(MR.images.ic_qr_code, stringResource(MR.strings.icebreaker_qr_title), stringResource(MR.strings.icebreaker_qr_detail), onMyQR)
  }
}

@Composable
private fun IcebreakerRow(icon: ImageResource, title: String, detail: String, onClick: () -> Unit) {
  Row(
    Modifier
      .fillMaxWidth()
      .clickable(onClick = onClick)
      .padding(vertical = PopopxSpace.xs),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Box(
      Modifier
        .size(38.dp)
        .clip(RoundedCornerShape(PopopxRadiusControl))
        .background(PopopxBrand.copy(alpha = 0.12f)),
      contentAlignment = Alignment.Center,
    ) {
      Icon(painterResource(icon), null, Modifier.size(PopopxSize.iconL), tint = PopopxBrand)
    }
    Spacer(Modifier.width(PopopxSpace.s))
    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
      Text(title, style = PopopxTypeScale.headline, color = MaterialTheme.colors.onBackground)
      Text(detail, style = PopopxTypeScale.caption, color = MaterialTheme.colors.secondary)
    }
    Spacer(Modifier.width(PopopxSpace.xs))
    AutoMirroredIcon(
      painterResource(MR.images.ic_chevron_right),
      null,
      Modifier.size(PopopxSize.iconS),
      tint = PopopxLabelHint,
    )
  }
}

@Composable
private fun OnboardingDivider() {
  Divider(color = PopopxSeparator, thickness = PopopxSize.stroke)
}

// MARK: - Private tools (local only)

/** The result of one link-cleaning pass (`PopopxLinkCleanResult`, ChatsListView.swift:2071-2077). */
internal data class PopopxLinkCleanResult(val clean: String, val removed: Int, val invalid: Boolean) {
  companion object {
    val invalid = PopopxLinkCleanResult("", 0, true)
  }
}

/**
 * `PopopxLinkSanitizer` (ChatsListView.swift:2078-2101), key for key. The parameter list is the iOS
 * set; case-insensitive names match it too. The query is rebuilt in its original order and encoding —
 * the raw parts are filtered, never re-serialised — so `?c=` server keys inside the fragment and any
 * percent-escapes elsewhere come out byte-identical. Runs entirely in-process.
 */
internal object PopopxLinkSanitizer {
  val trackingKeys: Set<String> = setOf(
    "utm_source", "utm_medium", "utm_campaign", "utm_term", "utm_content", "utm_id", "utm_name",
    "fbclid", "gclid", "dclid", "msclkid", "yclid", "twclid", "ttclid", "igshid", "mc_cid", "mc_eid",
    "_hsenc", "_hsmi", "mkt_tok", "ref", "ref_src", "ref_url", "spm", "scm", "vero_id", "oly_anon_id", "oly_enc_id",
  )

  fun clean(raw: String): PopopxLinkCleanResult {
    val trimmed = raw.trim()
    val uri = try {
      URI(trimmed)
    } catch (e: Exception) {
      null
    }
    val scheme = uri?.scheme?.lowercase()
    if (uri == null || (scheme != "http" && scheme != "https") || uri.host.isNullOrEmpty()) {
      return PopopxLinkCleanResult.invalid
    }
    val rawQuery = uri.rawQuery
    if (rawQuery.isNullOrEmpty()) return PopopxLinkCleanResult(trimmed, 0, false)
    val parts = rawQuery.split("&")
    val kept = parts.filter { part ->
      val name = try {
        URLDecoder.decode(part.substringBefore('='), "UTF-8")
      } catch (e: Exception) {
        part.substringBefore('=')
      }
      name.lowercase() !in trackingKeys
    }
    val rebuilt = buildString {
      append(uri.scheme).append(':')
      uri.rawAuthority?.let { append("//").append(it) }
      uri.rawPath?.let { append(it) }
      if (kept.isNotEmpty()) append('?').append(kept.joinToString("&"))
      uri.rawFragment?.let { append('#').append(it) }
    }
    return PopopxLinkCleanResult(rebuilt, parts.size - kept.size, false)
  }
}

/** One two-level menu topic (`PopopxToolTopic`, ChatsListView.swift:2104-2109). */
private class PopopxToolTopic(
  val id: String,
  val title: StringResource,
  val icon: ImageResource,
  val answers: List<StringResource>,
)

private fun popopxToolTopics(): List<PopopxToolTopic> = listOf(
  PopopxToolTopic(
    id = "privacy", title = MR.strings.tools_topic_privacy, icon = MR.images.ic_lock_filled,
    answers = listOf(MR.strings.tools_answer_encrypted, MR.strings.tools_answer_no_number),
  ),
  PopopxToolTopic(
    id = "safety", title = MR.strings.tools_topic_safety, icon = MR.images.ic_check_circle,
    answers = listOf(MR.strings.tools_answer_verified, MR.strings.tools_answer_disappearing),
  ),
  PopopxToolTopic(
    id = "invites", title = MR.strings.tools_topic_invites, icon = MR.images.ic_group,
    answers = listOf(MR.strings.tools_answer_sealed, MR.strings.tools_answer_reject),
  ),
)

fun showPopopxPrivateToolsSheet() {
  ModalManager.start.showModalCloseable(cardScreen = true) { close ->
    PopopxPrivateToolsSheet(close)
  }
}

/**
 * The utility screen behind the icebreaker's second tap: a tracking-parameter cleaner, a two-level
 * menu of plain-language answers, and nothing else. No network call, no account, no remote config.
 */
@Composable
internal fun PopopxPrivateToolsSheet(close: () -> Unit) {
  val clipboard = LocalClipboardManager.current
  val link = remember { mutableStateOf(TextFieldValue("")) }
  var result by remember { mutableStateOf<PopopxLinkCleanResult?>(null) }
  var expanded by remember { mutableStateOf(setOf<String>()) }
  val topics = remember { popopxToolTopics() }
  val copiedText = stringResource(MR.strings.copied)

  ColumnWithScrollBar {
    AppBarTitle(stringResource(MR.strings.tools_title))
    Column(
      Modifier.fillMaxWidth().padding(horizontal = PopopxSpace.m),
      verticalArrangement = Arrangement.spacedBy(PopopxSpace.l),
    ) {
      PopopxCard {
        Text(stringResource(MR.strings.tools_cleaner_title), style = PopopxTypeScale.headline, color = MaterialTheme.colors.onBackground)
        Spacer(Modifier.height(PopopxSpace.xxs))
        Text(stringResource(MR.strings.tools_cleaner_footnote), style = PopopxTypeScale.caption, color = MaterialTheme.colors.secondary)
        Spacer(Modifier.height(PopopxSpace.s))
        val fieldShape = RoundedCornerShape(PopopxRadiusControl)
        Box(
          Modifier
            .fillMaxWidth()
            .height(40.dp)
            .clip(fieldShape)
            .background(PopopxFieldSurface)
            .border(PopopxSize.hairline, PopopxHairlineStrong, fieldShape)
            .padding(horizontal = PopopxSpace.s),
          contentAlignment = Alignment.CenterStart,
        ) {
          DefaultBasicTextField(
            Modifier.fillMaxWidth(),
            link,
            placeholder = {
              Text(
                stringResource(MR.strings.tools_cleaner_prompt),
                style = PopopxTypeScale.body,
                color = PopopxLabelHint,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
              )
            },
            textStyle = PopopxTypeScale.body.copy(color = MaterialTheme.colors.onBackground),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done),
            onValueChange = { link.value = it },
          )
        }
        Spacer(Modifier.height(PopopxSpace.s))
        PopopxPrimaryButton(
          text = stringResource(MR.strings.tools_cleaner_button),
          onClick = { result = PopopxLinkSanitizer.clean(link.value.text) },
          icon = MR.images.ic_check,
          enabled = link.value.text.isNotBlank(),
        )
        val verdict = result
        if (verdict != null) {
          Spacer(Modifier.height(PopopxSpace.s))
          if (verdict.invalid) {
            Text(
              stringResource(MR.strings.tools_cleaner_invalid),
              style = PopopxTypeScale.caption,
              color = PopopxDangerFill,
            )
          } else {
            Text(
              verdict.clean,
              style = PopopxTypeScale.caption,
              color = MaterialTheme.colors.onBackground,
            )
            Spacer(Modifier.height(PopopxSpace.xxs))
            Text(
              if (verdict.removed > 0) stringResource(MR.strings.tools_cleaner_removed, verdict.removed)
              else stringResource(MR.strings.tools_cleaner_clean),
              style = PopopxTypeScale.micro,
              color = PopopxLabelHint,
            )
            Spacer(Modifier.height(PopopxSpace.xs))
            Row(
              Modifier
                .clip(RoundedCornerShape(PopopxRadiusControl))
                .clickable {
                  clipboard.setText(AnnotatedString(verdict.clean))
                  showToast(copiedText)
                }
                .padding(vertical = PopopxSpace.xs),
              verticalAlignment = Alignment.CenterVertically,
            ) {
              Icon(painterResource(MR.images.ic_content_copy), null, Modifier.size(PopopxSize.iconM), tint = PopopxBrand)
              Spacer(Modifier.width(PopopxSpace.xxs))
              Text(stringResource(MR.strings.tools_copy), style = PopopxTypeScale.subheadline, color = PopopxBrand)
            }
          }
        }
      }
      PopopxCard {
        Text(stringResource(MR.strings.tools_menu_title), style = PopopxTypeScale.headline, color = MaterialTheme.colors.onBackground)
        Spacer(Modifier.height(PopopxSpace.xs))
        topics.forEachIndexed { index, topic ->
          val open = topic.id in expanded
          Row(
            Modifier
              .fillMaxWidth()
              .heightIn(min = PopopxSize.hitTarget)
              .clickable {
                expanded = if (open) expanded - topic.id else expanded + topic.id
              },
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Icon(painterResource(topic.icon), null, Modifier.size(PopopxSize.iconL), tint = PopopxBrand)
            Spacer(Modifier.width(PopopxSpace.xs))
            Text(stringResource(topic.title), style = PopopxTypeScale.headline, color = MaterialTheme.colors.onBackground, modifier = Modifier.weight(1f))
            AutoMirroredIcon(
              painterResource(if (open) MR.images.ic_chevron_up else MR.images.ic_chevron_right),
              null,
              Modifier.size(PopopxSize.iconS),
              tint = PopopxLabelHint,
            )
          }
          if (open) {
            Column(
              Modifier.padding(start = PopopxSpace.xs, bottom = PopopxSpace.xs),
              verticalArrangement = Arrangement.spacedBy(PopopxSpace.xs),
            ) {
              topic.answers.forEach { answer ->
                Row(verticalAlignment = Alignment.Top) {
                  Box(
                    Modifier
                      .padding(top = 6.dp)
                      .size(4.dp)
                      .background(PopopxBrand, CircleShape)
                  )
                  Spacer(Modifier.width(PopopxSpace.xs))
                  Text(stringResource(answer), style = PopopxTypeScale.caption, color = MaterialTheme.colors.secondary)
                }
              }
            }
          }
          if (index < topics.lastIndex) OnboardingDivider()
        }
      }
      Text(
        stringResource(MR.strings.tools_footnote),
        style = PopopxTypeScale.caption,
        color = PopopxLabelHint,
      )
      SectionBottomSpacer()
    }
  }
}

// MARK: - Connectivity explainer

fun showPopopxConnectivityExplainer() {
  ModalManager.start.showModalCloseable(cardScreen = true) { close ->
    PopopxConnectivityExplainer(close)
  }
}

/**
 * `PopopxConnectivityExplainerSheet` (PopopxTelemetryHeader.swift:728-838): the current mode, the
 * three plain-language modes, and the Cabin radar shortcut. The button replaces the sheet with the
 * Cabin tab through `PopopxTabRouter`, the Android counterpart of posting
 * `.popopxCabinRadarRequested`.
 */
@Composable
internal fun PopopxConnectivityExplainer(close: () -> Unit) {
  val status = rememberPopopxMessagesStatus()
  val chatState = rememberPopopxMeshtasticChatState(null)
  val runtime = PopopxMeshtasticRuntime.shared
  var showChannelDialog by rememberSaveable { mutableStateOf(false) }
  ColumnWithScrollBar {
    AppBarTitle(stringResource(MR.strings.connectivity_explainer_title))
    Column(
      Modifier.fillMaxWidth().padding(horizontal = PopopxSpace.m),
      verticalArrangement = Arrangement.spacedBy(PopopxSpace.l),
    ) {
      PopopxCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
          val look = if (status.meshtastic.showInStatusCapsule) {
            popopxMeshtasticPill(status.meshtastic)
          } else {
            popopxNetworkPill(status.network, labelled = true)
          }
          Box(
            Modifier
              .size(38.dp)
              .clip(RoundedCornerShape(PopopxRadiusControl))
              .background(look.tint.copy(alpha = 0.12f)),
            contentAlignment = Alignment.Center,
          ) {
            Icon(painterResource(look.icon), null, Modifier.size(PopopxSize.iconL), tint = look.tint)
          }
          Spacer(Modifier.width(PopopxSpace.s))
          Text(look.text, style = PopopxTypeScale.headline, color = look.tint, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
      }
      PopopxCard {
        ExplainerModeRow(MR.images.ic_lock_filled, PopopxBrand, stringResource(MR.strings.connectivity_explainer_encrypted_title), stringResource(MR.strings.connectivity_explainer_encrypted_body))
        OnboardingDivider()
        ExplainerModeRow(MR.images.ic_wifi_tethering, PopopxMeshInk, stringResource(MR.strings.connectivity_explainer_nearby_title), stringResource(MR.strings.connectivity_explainer_nearby_body))
        OnboardingDivider()
        ExplainerModeRow(MR.images.ic_wifi_off, MaterialTheme.colors.secondary, stringResource(MR.strings.connectivity_explainer_offline_title), stringResource(MR.strings.connectivity_explainer_offline_body))
      }
      PopopxCard {
        ExplainerMeshtasticRow(
          connectivity = status.meshtastic,
          onClick = { showChannelDialog = true },
        )
        if (status.meshtastic.bridgeActive) {
          PopopxMeshtasticBridgeBanner(
            connectivity = status.meshtastic,
            modifier = Modifier.padding(top = PopopxSpace.xs),
          )
        }
        Spacer(Modifier.height(PopopxSpace.xs))
        OnboardingDivider()
        Spacer(Modifier.height(PopopxSpace.xs))
        PopopxSecondaryButton(
          text = stringResource(MR.strings.popopx_meshtastic_settings_button),
          onClick = {
            close()
            showPopopxMeshtasticSettings()
          },
          icon = MR.images.ic_settings,
        )
      }
      PopopxPrimaryButton(
        text = stringResource(MR.strings.connectivity_explainer_cabin),
        onClick = {
          close()
          // The open-curtain chat is drawn over the whole shell, so the radar shortcut closes it the
          // way it closes the sheet on iOS; the tab request is consumed by the shell.
          chatModel.chatId.value = null
          PopopxTabRouter.requested.value = PopopxTab.CABIN
        },
        icon = MR.images.ic_wifi_tethering,
      )
      Text(
        stringResource(MR.strings.connectivity_explainer_note),
        style = PopopxTypeScale.caption,
        color = PopopxLabelHint,
      )
      SectionBottomSpacer()
    }
  }
  if (showChannelDialog) {
    PopopxMeshtasticChannelDialog(
      state = chatState,
      onDismiss = { showChannelDialog = false },
      onSelectAuto = {
        showChannelDialog = false
        runtime.resetChannelToAuto()
      },
      onSelectChannel = { channel ->
        showChannelDialog = false
        runtime.selectChannel(channel)
      },
      onOpenSettings = {
        showChannelDialog = false
        close()
        showPopopxMeshtasticSettings()
      },
    )
  }
  if (chatState.router.meshtasticGuideRequired) {
    PopopxMeshtasticGuideDialog(
      state = chatState,
      onDismiss = { runtime.dismissMeshtasticGuide() },
    )
  }
}

@Composable
private fun ExplainerMeshtasticRow(
  connectivity: PopopxMeshtasticConnectivity,
  onClick: () -> Unit,
) {
  val stateTint = when {
    connectivity.bridgeActive -> PopopxBrand
    connectivity.state == PopopxMeshtasticConnectivityState.RADIO_CONNECTED -> PopopxSuccessInk
    else -> PopopxDangerFill
  }
  val stateText = when (connectivity.state) {
    PopopxMeshtasticConnectivityState.NEARBY_BRIDGE ->
      stringResource(MR.strings.popopx_meshtastic_status_nearby_bridge)
    PopopxMeshtasticConnectivityState.RADIO_CONNECTED ->
      stringResource(MR.strings.popopx_meshtastic_connected)
    PopopxMeshtasticConnectivityState.RADIO_DISCONNECTED ->
      stringResource(MR.strings.popopx_meshtastic_radio_disconnected)
  }
  Row(
    Modifier
      .fillMaxWidth()
      .clip(RoundedCornerShape(PopopxRadiusControl))
      .clickable(onClick = onClick)
      .padding(vertical = PopopxSpace.xxs),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Box(
      Modifier
        .size(28.dp)
        .clip(RoundedCornerShape(PopopxRadiusChip))
        .background(PopopxBrand.copy(alpha = 0.12f)),
      contentAlignment = Alignment.Center,
    ) {
      Icon(painterResource(MR.images.ic_radiowaves_up_forward_4_bar), null, Modifier.size(PopopxSize.iconM), tint = PopopxBrand)
    }
    Spacer(Modifier.width(PopopxSpace.s))
    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(PopopxSpace.xxs)) {
      Text(
        stringResource(MR.strings.popopx_meshtastic_channel_meshtastic),
        style = PopopxTypeScale.headline,
        color = MaterialTheme.colors.onBackground,
      )
      Text(
        stringResource(MR.strings.popopx_meshtastic_switch_meshtastic_desc),
        style = PopopxTypeScale.caption,
        color = MaterialTheme.colors.secondary,
      )
      Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xxs),
      ) {
        Box(Modifier.size(PopopxSize.statusDot).background(stateTint, CircleShape))
        Text(stateText, style = PopopxTypeScale.caption, color = stateTint)
      }
    }
    Spacer(Modifier.width(PopopxSpace.xs))
    AutoMirroredIcon(
      painterResource(MR.images.ic_chevron_right),
      null,
      Modifier.size(PopopxSize.iconS),
      tint = PopopxLabelHint,
    )
  }
}

@Composable
internal fun PopopxMeshtasticBridgeBanner(
  connectivity: PopopxMeshtasticConnectivity,
  modifier: Modifier = Modifier,
  onClick: (() -> Unit)? = null,
) {
  val text = if (connectivity.nearbyBridgeActive) {
    stringResource(MR.strings.popopx_meshtastic_cross_bridge_hint)
  } else {
    stringResource(MR.strings.popopx_meshtastic_cross_bridge_active)
  }
  val shape = RoundedCornerShape(PopopxRadiusControl)
  Row(
    modifier
      .fillMaxWidth()
      .clip(shape)
      .background(PopopxBrand.copy(alpha = 0.12f))
      .border(PopopxSize.hairline, PopopxBrand.copy(alpha = 0.35f), shape)
      .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
      .padding(horizontal = PopopxSpace.s, vertical = PopopxSpace.xs),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xxs),
  ) {
    Box(Modifier.size(PopopxSize.statusDot).background(PopopxBrand, CircleShape))
    Icon(
      painterResource(MR.images.ic_radiowaves_up_forward_4_bar),
      null,
      Modifier.size(PopopxSize.iconM),
      tint = PopopxBrand,
    )
    Text(
      text,
      style = PopopxTypeScale.caption,
      color = PopopxBrand,
      modifier = Modifier.weight(1f),
    )
    if (onClick != null) {
      AutoMirroredIcon(
        painterResource(MR.images.ic_chevron_right),
        null,
        Modifier.size(PopopxSize.iconS),
        tint = PopopxBrand,
      )
    }
  }
}

@Composable
private fun ExplainerModeRow(icon: ImageResource, tint: androidx.compose.ui.graphics.Color, title: String, body: String) {
  Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
    Box(
      Modifier
        .padding(top = 2.dp)
        .size(28.dp)
        .clip(RoundedCornerShape(PopopxRadiusChip))
        .background(tint.copy(alpha = 0.12f)),
      contentAlignment = Alignment.Center,
    ) {
      Icon(painterResource(icon), null, Modifier.size(PopopxSize.iconM), tint = tint)
    }
    Spacer(Modifier.width(PopopxSpace.s))
    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(PopopxSpace.xxs)) {
      Text(title, style = PopopxTypeScale.headline, color = MaterialTheme.colors.onBackground)
      Text(body, style = PopopxTypeScale.caption, color = MaterialTheme.colors.secondary)
    }
  }
}

// MARK: - Chat connectivity strip

/**
 * `PopopxChatConnectivityStrip` (PopopxTelemetryHeader.swift:813-870): one small capsule between the
 * app bar and the messages, saying which mode is carrying the conversation in plain words. It is the
 * second door into the same explainer as the Messages pill; `Unknown` draws nothing, so a cold start
 * does not flash a state the resolver has not decided yet.
 */
@Composable
fun PopopxChatConnectivityStrip(modifier: Modifier = Modifier) {
  val status = rememberPopopxMessagesStatus()
  val meshtasticCapsule = status.meshtastic.showInStatusCapsule
  if (!meshtasticCapsule && status.network is PopopxNetworkTier.Unknown) return
  val network = if (meshtasticCapsule) {
    popopxMeshtasticPill(status.meshtastic)
  } else {
    popopxNetworkPill(status.network, labelled = true)
  }
  Column(modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
    Row(
      Modifier
        .fillMaxWidth()
        .clickable { showPopopxConnectivityExplainer() }
        .padding(vertical = PopopxSpace.xxs),
      horizontalArrangement = Arrangement.Center,
    ) {
      val shape = RoundedCornerShape(PopopxSpace.l)
      Row(
        Modifier
          .height(24.dp)
          .clip(shape)
          .background(PopopxSurface)
          .border(PopopxSize.hairline, PopopxHairlineStrong, shape)
          .padding(horizontal = PopopxSpace.s),
        horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xxs),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Box(Modifier.size(PopopxSize.statusDot).background(network.tint, CircleShape))
        Icon(painterResource(network.icon), null, Modifier.size(PopopxSize.iconM), tint = network.tint)
        Text(
          network.text,
          style = PopopxTypeScale.micro,
          color = network.tint,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
      }
    }
    if (status.meshtastic.bridgeActive) {
      PopopxMeshtasticBridgeBanner(
        connectivity = status.meshtastic,
        modifier = Modifier
          .padding(horizontal = PopopxSpace.m)
          .padding(bottom = PopopxSpace.xxs),
        onClick = { showPopopxConnectivityExplainer() },
      )
    }
  }
}
