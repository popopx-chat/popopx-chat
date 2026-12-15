package chat.popopx.common.business

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.MaterialTheme
import androidx.compose.material.OutlinedTextField
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp
import androidx.compose.ui.Modifier
import androidx.compose.material.Icon
import chat.popopx.common.platform.ColumnWithScrollBar
import chat.popopx.common.ui.glass.GlisseActionButton
import androidx.compose.ui.text.input.KeyboardType
import chat.popopx.common.ui.components.LocalPopopxToast
import chat.popopx.common.ui.components.PopopxPrimaryButton
import chat.popopx.common.ui.components.PopopxSecondaryButton
import chat.popopx.common.ui.components.PopopxToastTone
import chat.popopx.common.ui.theme.PopopxAlpha
import chat.popopx.common.ui.theme.PopopxSpace
import chat.popopx.common.ui.theme.PopopxTypeScale
import chat.popopx.common.views.helpers.AppBarTitle
import chat.popopx.common.views.helpers.generalGetString
import chat.popopx.common.views.helpers.withBGApi
import chat.popopx.res.*
import dev.icerock.moko.resources.compose.painterResource
import dev.icerock.moko.resources.compose.stringResource

/**
 * The connect sheet behind a `popopx://service/…` link. Two checkpoints decide whether a merchant card
 * ever renders as "verified": the public key the gateway names must hash to the link's fingerprint, and
 * the card's Ed25519 signature must verify under that key (both inside `PopopxBusinessCard.decode`).
 * Only after the user confirms is anything persisted — and what persists is the pairwise pseudonym plus a
 * keystore-sealed session token, never contact data (the protocol has no field for it).
 */
@Composable
fun PopopxBusinessConnectSheet(link: PopopxBusinessLink?, close: () -> Unit) {
  val toast = LocalPopopxToast.current
  // A `gateway` hint the link carries pre-empts the last typed origin: scanning the merchant's own QR
  // should land the sheet ready to connect. The field stays editable, and trust never depends on it.
  var origin by rememberSaveable { mutableStateOf(connectOriginInitial(link?.gateway, PopopxBusinessStore.lastOrigin)) }
  var phase by remember { mutableStateOf<Phase>(if (link == null) Phase.Invalid else Phase.Idle) }
  var confirming by remember { mutableStateOf(false) }

  val titleText = stringResource(MR.strings.biz_connect_title)
  val originLabel = stringResource(MR.strings.biz_connect_origin)
  val originHint = stringResource(MR.strings.biz_connect_origin_hint)
  val noteText = stringResource(MR.strings.biz_note)
  val connectText = stringResource(MR.strings.biz_connect_action)
  val busyText = stringResource(MR.strings.biz_connect_busy)
  val verifiedText = stringResource(MR.strings.biz_connect_verified)
  val scopesTitle = stringResource(MR.strings.biz_scopes_title)
  val fingerprintText = stringResource(MR.strings.biz_fingerprint)
  val confirmText = stringResource(MR.strings.biz_connect_confirm)
  val closeText = stringResource(MR.strings.biz_close)
  val invalidText = stringResource(MR.strings.biz_link_invalid)
  val connectedText = stringResource(MR.strings.biz_connect_connected)

  fun verify() {
    if (phase is Phase.Busy || phase is Phase.Verified) return
    val target = link ?: return
    when (val decision = decideConnectOrigin(origin)) {
      is ConnectOrigin.Refused -> phase = Phase.Failed(decision.code)
      is ConnectOrigin.Ready -> {
        phase = Phase.Busy
        withBGApi {
          val nonce = PopopxBusinessStore.find(target.serviceId)?.clientNonce
            ?: PopopxBusinessClient.freshClientNonce()
          when (val outcome =
            PopopxBusinessClient.redeem(decision.origin, target.channel, nonce, target.serviceId, target.fingerprint)) {
            is PopopxBusinessOutcome.Ok -> phase = Phase.Verified(outcome.value, decision.origin, nonce)
            is PopopxBusinessOutcome.Failure -> phase = Phase.Failed(outcome.code)
          }
        }
      }
    }
  }

  fun confirm(verified: Phase.Verified) {
    if (confirming) return
    val target = link ?: return
    val redeemed = verified.redeemed
    confirming = true
    if (!PopopxBusinessSessionVault.store(target.serviceId, redeemed.sessionToken)) {
      confirming = false
      phase = Phase.Failed("vault_failed")
      return
    }
    PopopxBusinessStore.rememberOrigin(verified.normalizedOrigin)
    PopopxBusinessStore.upsert(
      PopopxBusinessConnection(
        serviceId = target.serviceId,
        origin = verified.normalizedOrigin,
        fingerprint = target.fingerprint,
        servicePublicKey = redeemed.servicePublicKey,
        displayName = redeemed.identityCard.merchant.displayName,
        pairwiseId = redeemed.pairwiseId,
        clientNonce = verified.clientNonce,
        scopes = redeemed.scopes,
        connectedAtMs = System.currentTimeMillis(),
        lastOkAtMs = 0L,
      )
    )
    confirming = false
    toast.show(connectedText, PopopxToastTone.Success)
    close()
  }

  ColumnWithScrollBar {
    Column(
      Modifier
        .fillMaxWidth()
        .padding(horizontal = PopopxSpace.m)
    ) {
      AppBarTitle(titleText, withPadding = false)
    when (val current = phase) {
      Phase.Invalid -> {
        Text(invalidText, style = PopopxTypeScale.body, color = MaterialTheme.colors.error)
      }
      Phase.Idle, is Phase.Busy, is Phase.Failed -> {
        OutlinedTextField(
          value = origin,
          onValueChange = { origin = it },
          label = { Text(originLabel) },
          placeholder = { Text(originHint) },
          singleLine = true,
          keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
          modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(PopopxSpace.s))
        Text(
          noteText,
          style = PopopxTypeScale.subheadline,
          color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary),
        )
        if (current is Phase.Failed) {
          Spacer(Modifier.height(PopopxSpace.s))
          Row(
            Modifier
              .fillMaxWidth()
              .background(MaterialTheme.colors.error.copy(alpha = 0.12f), RoundedCornerShape(10.dp))
              .padding(PopopxSpace.s),
            horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xs),
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Icon(painterResource(MR.images.ic_error), contentDescription = null, tint = MaterialTheme.colors.error, modifier = Modifier.size(18.dp))
            Text(bizErrorString(current.code), style = PopopxTypeScale.body, color = MaterialTheme.colors.error)
          }
        }
        Spacer(Modifier.height(PopopxSpace.m))
        GlisseActionButton(
          text = if (current is Phase.Busy) busyText else connectText,
          onClick = ::verify,
          loading = current is Phase.Busy,
          loadingText = busyText,
          enabled = link != null,
          modifier = Modifier.fillMaxWidth(),
        )
      }
      is Phase.Verified -> {
        Text(verifiedText, style = PopopxTypeScale.headline, color = MaterialTheme.colors.onBackground)
        Spacer(Modifier.height(PopopxSpace.s))
        PopopxBusinessCardView(current.redeemed.identityCard)
        Spacer(Modifier.height(PopopxSpace.m))
        Text(scopesTitle, style = PopopxTypeScale.headline, color = MaterialTheme.colors.onBackground)
        Spacer(Modifier.height(PopopxSpace.xxs))
        Column(verticalArrangement = Arrangement.spacedBy(PopopxSpace.xxs)) {
          current.redeemed.scopes.take(PopopxBusinessLimits.MAXIMUM_SCOPE_ITEMS).forEach { scopeName ->
            Text(
              bizScopeLabel(scopeName),
              style = PopopxTypeScale.subheadline,
              color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary),
            )
          }
        }
        Spacer(Modifier.height(PopopxSpace.xs))
        Text(
          fingerprintText + " · " + current.redeemed.identityCard.merchant.fingerprint.take(16) + "…",
          style = PopopxTypeScale.subheadline,
          color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary),
        )
        Spacer(Modifier.height(PopopxSpace.m))
        GlisseActionButton(
          text = confirmText,
          onClick = { confirm(current) },
          enabled = !confirming,
          loading = confirming,
          modifier = Modifier.fillMaxWidth(),
        )
      }
    }
    Spacer(Modifier.height(PopopxSpace.s))
    PopopxSecondaryButton(text = closeText, onClick = close, modifier = Modifier.fillMaxWidth())
    Spacer(Modifier.height(PopopxSpace.m))
  }
  }
}

private sealed class Phase {
  object Idle : Phase()
  object Busy : Phase()
  object Invalid : Phase()
  data class Failed(val code: String) : Phase()
  data class Verified(
    val redeemed: PopopxBusinessRedeemed,
    val normalizedOrigin: String,
    val clientNonce: String,
  ) : Phase()
}

/** What the connect sheet does with the address field: a normalized origin, or the refusal to show. */
internal sealed class ConnectOrigin {
  data class Ready(val origin: String) : ConnectOrigin()
  data class Refused(val code: String) : ConnectOrigin()
}

/**
 * The origin the sheet opens with: a `gateway` the link itself carried pre-empts the last origin this
 * device used — URI parameter first, local configuration second. The field stays editable either way.
 */
internal fun connectOriginInitial(linkGateway: String?, storedOrigin: String): String =
  linkGateway ?: storedOrigin

/**
 * The one gate between the address field and `redeem`. [PopopxBusinessClient.normalizeOrigin] decides
 * usability — an http(s) origin with a host and no credentials/query/fragment, the same grammar the
 * parser applies to a link's `gateway` hint, so a hint and a typed origin can never disagree about
 * what is usable. A field still empty (or nothing but the bare `https://` typing scaffold) means no
 * gateway was ever configured and says so, mirroring the iOS `.noGateway` sentence; anything else
 * unparseable is an invalid address. Pure: no I/O, no throw.
 */
internal fun decideConnectOrigin(typed: String): ConnectOrigin {
  PopopxBusinessClient.normalizeOrigin(typed)?.let { return ConnectOrigin.Ready(it) }
  val bare = typed.trim().trimEnd('/').lowercase()
  return ConnectOrigin.Refused(if (bare.isEmpty() || bare == "https:") "no_gateway" else "origin_invalid")
}

/** Localises every refusal the decode/verify chain and the client can produce. */
internal fun bizErrorString(code: String): String = when (code) {
  "no_gateway" -> generalGetString(MR.strings.biz_connect_no_gateway)
  "origin_invalid" -> generalGetString(MR.strings.biz_connect_origin_invalid)
  "network" -> generalGetString(MR.strings.biz_error_network)
  "card_fingerprint_mismatch", "card_public_key_invalid" -> generalGetString(MR.strings.biz_error_fingerprint)
  "card_signature_invalid" -> generalGetString(MR.strings.biz_error_signature)
  "compliance_external_payment" -> generalGetString(MR.strings.biz_error_compliance)
  "card_untrusted", "card_service_mismatch" -> generalGetString(MR.strings.biz_error_card_untrusted)
  "vault_failed" -> generalGetString(MR.strings.biz_error_vault)
  "video_locked" -> generalGetString(MR.strings.biz_error_video_locked)
  "video_not_found" -> generalGetString(MR.strings.biz_error_video_not_found)
  else -> generalGetString(MR.strings.biz_error_gateway)
}

@Composable
internal fun bizScopeLabel(scope: String): String = when (scope) {
  "profile:read" -> stringResource(MR.strings.biz_scope_profile)
  "catalog:read" -> stringResource(MR.strings.biz_scope_catalog)
  "order:write" -> stringResource(MR.strings.biz_scope_order)
  "workflow:write" -> stringResource(MR.strings.biz_scope_workflow)
  "after_sales:write" -> stringResource(MR.strings.biz_scope_after_sales)
  else -> scope
}
