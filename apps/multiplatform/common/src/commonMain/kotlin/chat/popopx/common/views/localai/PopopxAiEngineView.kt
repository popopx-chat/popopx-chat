package chat.popopx.common.views.localai

import SectionBottomSpacer
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.AlertDialog
import androidx.compose.material.CircularProgressIndicator
import androidx.compose.material.LinearProgressIndicator
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Surface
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import chat.popopx.common.localai.PopopxAIRuntime
import chat.popopx.common.autoreply.PopopxAutoReplySettings
import chat.popopx.common.autoreply.popopxAutoReplyModeLabel
import chat.popopx.common.localai.PopopxLocalAIDownloadGate
import chat.popopx.common.localai.PopopxLocalAIEngineState
import chat.popopx.common.localai.PopopxLocalAIPolicy
import chat.popopx.common.localai.PopopxLocalAIRouteReport
import chat.popopx.common.localai.PopopxLocalAITier
import chat.popopx.common.localai.PopopxLocalAIUnavailableReason
import chat.popopx.common.localai.PopopxMnnError
import chat.popopx.common.localai.PopopxMnnFailure
import chat.popopx.common.localai.PopopxMnnInstalledModel
import chat.popopx.common.localai.PopopxMnnCatalog
import chat.popopx.common.localai.PopopxMnnMemory
import chat.popopx.common.localai.PopopxMnnModelEntry
import chat.popopx.common.localai.PopopxMnnModels
import chat.popopx.common.localai.popopxLocalAiDownloadGate
import chat.popopx.common.localai.popopxMnnModelUpToDate
import chat.popopx.common.platform.ColumnWithScrollBar
import chat.popopx.common.platform.showToast
import chat.popopx.common.ui.components.PopopxDivider
import chat.popopx.common.ui.components.PopopxPressable
import chat.popopx.common.ui.components.PopopxSection
import chat.popopx.common.ui.theme.PopopxAlpha
import chat.popopx.common.ui.theme.PopopxBrand
import chat.popopx.common.ui.theme.PopopxHairlineStrong
import chat.popopx.common.ui.theme.PopopxLabelHint
import chat.popopx.common.ui.theme.PopopxOnBrand
import chat.popopx.common.ui.theme.PopopxRadiusControl
import chat.popopx.common.ui.theme.PopopxSize
import chat.popopx.common.ui.theme.PopopxRadiusCard
import chat.popopx.common.ui.glass.CommerceSurface
import chat.popopx.common.ui.glass.GlisseGlassCard
import chat.popopx.common.ui.glass.GlissePillBadge
import chat.popopx.common.ui.glass.PopopxGlassTier
import chat.popopx.common.ui.theme.PopopxSpace
import chat.popopx.common.ui.theme.PopopxSuccess
import chat.popopx.common.ui.theme.PopopxSurface
import chat.popopx.common.ui.theme.PopopxTypeScale
import chat.popopx.common.views.commerce.rememberPopopxMembershipPhase
import chat.popopx.common.views.commerce.showPopopxBadgePaywall
import chat.popopx.common.views.helpers.AppBarTitle
import chat.popopx.common.views.helpers.ModalManager
import chat.popopx.res.*
import dev.icerock.moko.resources.StringResource
import dev.icerock.moko.resources.compose.stringResource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// 「发现 → 端侧 AI 引擎」. The page shows the three tiers honestly (a dormant bridge is called
// dormant, not "loading"), lets the user pin the routing policy, and owns the whole model
// lifecycle: download with progress, SHA-256-gated seal, and one-tap removal. Model bytes never
// ship in the APK — the signed catalog carries only sizes, digests and URLs.

@Composable
fun PopopxDiscoverAiEngineRow() {
  GlisseGlassCard(
    modifier = Modifier.padding(horizontal = PopopxSpace.gutter, vertical = PopopxSpace.xs),
    cornerRadius = PopopxRadiusCard,
    tier = PopopxGlassTier.Regular,
    contentPadding = PaddingValues(PopopxSpace.s),
  ) {
    Row(
      Modifier
        .fillMaxWidth()
        .heightIn(min = PopopxSize.hitTarget)
        .clickable {
          ModalManager.start.showModalCloseable(cardScreen = true) { close ->
            PopopxAiEnginePage(close)
          }
        }
        .padding(PopopxSpace.xs),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(PopopxSpace.s)
    ) {
      Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
          .size(38.dp)
          .clip(RoundedCornerShape(PopopxRadiusControl))
          .background(PopopxBrand.copy(alpha = PopopxAlpha.wash))
      ) {
        Text(
          stringResource(MR.strings.ai_engine_title).take(1),
          style = PopopxTypeScale.headline,
          color = PopopxBrand
        )
      }
      Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
          stringResource(MR.strings.ai_engine_title),
          style = PopopxTypeScale.headline,
          color = MaterialTheme.colors.onBackground,
          maxLines = 1
        )
        Text(
          stringResource(MR.strings.discover_ai_engine_subtitle),
          style = PopopxTypeScale.subheadline,
          color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary),
          maxLines = 2
        )
      }
    }
  }
}

/** Everything the page needs, read off the main thread in one pass. */
private class PopopxAiEnginePageState(
  val catalog: List<PopopxMnnModelEntry>,
  val installed: Map<String, PopopxMnnInstalledModel>,
  val upToDateIds: Set<String>,
  val reports: List<PopopxLocalAIRouteReport>,
  val recommended: Map<String, Boolean>,
  val lowRam: Boolean,
  val catalogFailed: Boolean,
)

private fun loadPopopxAiEnginePageState(): PopopxAiEnginePageState {
  val catalogResult = PopopxMnnModels.manager.catalog()
  val catalog = catalogResult.getOrNull().orEmpty()
  val installed = PopopxMnnModels.manager.installed()
  return PopopxAiEnginePageState(
    catalog = catalog,
    installed = installed,
    upToDateIds = catalog
      .filter { entry -> installed[entry.id]?.let { popopxMnnModelUpToDate(it, entry) } == true }
      .map { it.id }
      .toSet(),
    reports = PopopxAIRuntime.reports(),
    recommended = catalog.associate { it.id to PopopxMnnMemory.isRecommended(it.totalBytes) },
    lowRam = PopopxMnnMemory.prefersLightModel(),
    catalogFailed = catalogResult.isFailure,
  )
}

@Composable
fun PopopxAiEnginePage(close: () -> Unit) {
  var pageState by remember { mutableStateOf<PopopxAiEnginePageState?>(null) }
  var reloadToken by remember { mutableStateOf(0) }
  var installingId by remember { mutableStateOf<String?>(null) }
  var removingId by remember { mutableStateOf<String?>(null) }
  var progress by remember { mutableStateOf(0.0) }
  var failedId by remember { mutableStateOf<String?>(null) }
  var failedError by remember { mutableStateOf<PopopxMnnError?>(null) }
  var genericFailure by remember { mutableStateOf(false) }
  val membershipPhase = rememberPopopxMembershipPhase()
  var expiredPrompt by remember { mutableStateOf(false) }

  val installedMessage = stringResource(MR.strings.ai_engine_installed_toast)
  val removedMessage = stringResource(MR.strings.ai_engine_removed_toast)

  LaunchedEffect(reloadToken) {
    pageState = withContext(Dispatchers.IO) { loadPopopxAiEnginePageState() }
  }

  LaunchedEffect(installingId) {
    val id = installingId ?: return@LaunchedEffect
    val entry = pageState?.catalog?.firstOrNull { it.id == id }
    if (entry == null) {
      installingId = null
      return@LaunchedEffect
    }
    failedId = null
    failedError = null
    genericFailure = false
    val result = withContext(Dispatchers.IO) {
      try {
        // An install over an already-installed model is an upgrade; the engine may still hold the
        // decrypted working copy of the old sealed bytes, so drop it first (same as remove).
        PopopxAIRuntime.engine.release()
        PopopxMnnModels.manager.install(entry) { fraction -> progress = fraction }
        Result.success(Unit)
      } catch (e: Exception) {
        Result.failure(e)
      }
    }
    installingId = null
    if (result.isSuccess) {
      failedId = null
      failedError = null
      genericFailure = false
      showToast(installedMessage)
    } else {
      failedId = id
      failedError = (result.exceptionOrNull() as? PopopxMnnFailure)?.error
      genericFailure = failedError == null
    }
    reloadToken++
  }

  LaunchedEffect(removingId) {
    val id = removingId ?: return@LaunchedEffect
    val removed = withContext(Dispatchers.IO) {
      runCatching {
        // The engine may hold the decrypted working copy of this very model; drop it first.
        PopopxAIRuntime.engine.release()
        PopopxMnnModels.manager.remove(id)
      }.isSuccess
    }
    removingId = null
    if (removed) {
      if (failedId == id) {
        failedId = null
        failedError = null
        genericFailure = false
      }
      showToast(removedMessage)
    } else {
      failedId = id
      failedError = null
      genericFailure = true
    }
    reloadToken++
  }

  ColumnWithScrollBar {
    AppBarTitle(stringResource(MR.strings.ai_engine_title))
    Text(
      stringResource(MR.strings.ai_engine_subtitle),
      style = PopopxTypeScale.caption,
      color = MaterialTheme.colors.onSurface.copy(alpha = 0.7f),
      modifier = Modifier.padding(bottom = PopopxSpace.s),
    )

    PopopxSection(title = stringResource(MR.strings.ai_engine_usage_title)) {
      Text(
        stringResource(MR.strings.ai_engine_usage_body),
        style = PopopxTypeScale.callout,
        color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
      )
    }

    Spacer(Modifier.height(PopopxSpace.m))
    val state = pageState
    val policy = PopopxAIRuntime.policy()

    PopopxSection(title = stringResource(MR.strings.ai_engine_policy_title)) {
      PopopxAiPolicyRow(
        title = stringResource(MR.strings.ai_engine_policy_auto),
        note = stringResource(MR.strings.ai_engine_policy_auto_note),
        selected = policy == PopopxLocalAIPolicy.Auto,
      ) {
        if (policy != PopopxLocalAIPolicy.Auto) {
          PopopxAIRuntime.setPolicy(PopopxLocalAIPolicy.Auto)
          reloadToken++
        }
      }
      PopopxDivider()
      PopopxAiPolicyRow(
        title = stringResource(MR.strings.ai_engine_policy_mac),
        note = stringResource(MR.strings.ai_engine_policy_mac_note),
        selected = policy == PopopxLocalAIPolicy.Preferred(PopopxLocalAITier.MacNode),
      ) {
        if (policy != PopopxLocalAIPolicy.Preferred(PopopxLocalAITier.MacNode)) {
          PopopxAIRuntime.setPolicy(PopopxLocalAIPolicy.Preferred(PopopxLocalAITier.MacNode))
          reloadToken++
        }
      }
      PopopxDivider()
      PopopxAiPolicyRow(
        title = stringResource(MR.strings.ai_engine_policy_mnn),
        note = stringResource(MR.strings.ai_engine_policy_mnn_note),
        selected = policy == PopopxLocalAIPolicy.Preferred(PopopxLocalAITier.MnnOnDevice),
      ) {
        if (policy != PopopxLocalAIPolicy.Preferred(PopopxLocalAITier.MnnOnDevice)) {
          PopopxAIRuntime.setPolicy(PopopxLocalAIPolicy.Preferred(PopopxLocalAITier.MnnOnDevice))
          reloadToken++
        }
      }
      PopopxDivider()
      PopopxAiPolicyRow(
        title = stringResource(MR.strings.ai_engine_policy_rules),
        note = stringResource(MR.strings.ai_engine_policy_rules_note),
        selected = policy == PopopxLocalAIPolicy.Preferred(PopopxLocalAITier.RulesFallback),
      ) {
        if (policy != PopopxLocalAIPolicy.Preferred(PopopxLocalAITier.RulesFallback)) {
          PopopxAIRuntime.setPolicy(PopopxLocalAIPolicy.Preferred(PopopxLocalAITier.RulesFallback))
          reloadToken++
        }
      }
    }

    Spacer(Modifier.height(PopopxSpace.m))
    val dormant = state != null && state.reports.any {
      it.tier == PopopxLocalAITier.MnnOnDevice &&
        (it.state as? PopopxLocalAIEngineState.Unavailable)?.reason == PopopxLocalAIUnavailableReason.DORMANT_BRIDGE
    }
    PopopxSection(
      title = stringResource(MR.strings.ai_engine_status_title),
      footnote = if (dormant) stringResource(MR.strings.ai_engine_dormant_note) else null,
    ) {
      if (state == null) {
        LinearProgressIndicator(Modifier.fillMaxWidth())
      } else {
        for ((index, report) in state.reports.withIndex()) {
          if (index > 0) PopopxDivider()
          PopopxAiTierRow(report)
        }
      }
    }

    Spacer(Modifier.height(PopopxSpace.m))
    PopopxSection(
      title = stringResource(MR.strings.ai_engine_models_title),
      footnote = stringResource(MR.strings.ai_engine_models_footnote),
    ) {
      when {
        state == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
        state.catalogFailed || state.catalog.isEmpty() -> Text(
          stringResource(MR.strings.ai_engine_error_catalog),
          style = PopopxTypeScale.callout,
          color = MaterialTheme.colors.error,
        )
        else -> {
          val anyBusy = installingId != null || removingId != null
          if (state.lowRam) {
            Text(
              stringResource(MR.strings.ai_engine_low_ram_pocket_hint),
              style = PopopxTypeScale.caption,
              color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
              modifier = Modifier.padding(bottom = PopopxSpace.xs),
            )
          }
          val orderedModels = state.catalog.sortedBy { entry ->
            if (entry.id == PopopxMnnCatalog.POCKET_MODEL_ID) 0 else 1
          }
          for (entry in orderedModels) {
            val pocketTier = entry.id == PopopxMnnCatalog.POCKET_MODEL_ID
            val recommendedEntry = state.recommended[entry.id] ?: true
            Spacer(Modifier.height(PopopxSpace.xs))
            GlisseGlassCard(
              modifier = Modifier.fillMaxWidth(),
              cornerRadius = PopopxRadiusCard,
              tier = if (pocketTier || recommendedEntry) PopopxGlassTier.Tinted else PopopxGlassTier.Regular,
              contentPadding = PaddingValues(PopopxSpace.s),
            ) {
              PopopxAiModelRow(
                entry = entry,
                installed = state.installed[entry.id],
                upToDate = entry.id in state.upToDateIds,
                recommended = recommendedEntry,
                installing = installingId == entry.id,
                removeBusy = removingId == entry.id,
                anyBusy = anyBusy,
                progress = progress,
                failure = if (failedId == entry.id) failedError else null,
                genericFailure = failedId == entry.id && genericFailure,
                onDownload = {
                  if (installingId == null && removingId == null) {
                    when (popopxLocalAiDownloadGate(membershipPhase)) {
                      PopopxLocalAIDownloadGate.START -> {
                        progress = 0.0
                        installingId = entry.id
                      }
                      PopopxLocalAIDownloadGate.ASK_TO_RENEW -> expiredPrompt = true
                    }
                  }
                },
                onUpgrade = {
                  if (installingId == null && removingId == null) {
                    progress = 0.0
                    installingId = entry.id
                  }
                },
                onRemove = {
                  if (installingId == null && removingId == null) removingId = entry.id
                },
              )
            }
          }
        }
      }
    }

    Spacer(Modifier.height(PopopxSpace.m))
    PopopxSection(title = stringResource(MR.strings.autoreply_title)) {
      PopopxPressable(onClick = { showPopopxAutoReplySettings() }) {
        Row(
          Modifier.fillMaxWidth().padding(vertical = 10.dp),
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Text(
            stringResource(MR.strings.autoreply_entry_note),
            style = PopopxTypeScale.callout,
            color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
            modifier = Modifier.weight(1f),
          )
          Spacer(Modifier.width(PopopxSpace.s))
          Text(
            stringResource(popopxAutoReplyModeLabel(PopopxAutoReplySettings.config.mode)),
            style = PopopxTypeScale.caption,
            color = PopopxLabelHint,
          )
        }
      }
    }

    Spacer(Modifier.height(PopopxSpace.s))
    Text(
      stringResource(MR.strings.ai_engine_sealed_note),
      style = PopopxTypeScale.caption,
      color = MaterialTheme.colors.onSurface.copy(alpha = 0.55f),
    )
    Spacer(Modifier.height(PopopxSpace.s))
    SectionBottomSpacer()
  }

  // The download tap of an expired membership lands here: an explicit expiry prompt whose CTA is
  // the one-tap activate/renew jump — the button itself never greys out by entitlement.
  if (expiredPrompt) {
    AlertDialog(
      onDismissRequest = { expiredPrompt = false },
      title = { Text(stringResource(MR.strings.ai_engine_expired_prompt_title)) },
      text = { Text(stringResource(MR.strings.ai_engine_expired_prompt_body)) },
      confirmButton = {
        TextButton(
          onClick = {
            expiredPrompt = false
            showPopopxBadgePaywall(notice = true)
          }
        ) {
          Text(stringResource(MR.strings.ai_engine_expired_prompt_cta), color = MaterialTheme.colors.primary)
        }
      },
      dismissButton = {
        TextButton(onClick = { expiredPrompt = false }) {
          Text(stringResource(MR.strings.cancel_verb))
        }
      },
    )
  }
}

@Composable
private fun PopopxAiPolicyRow(title: String, note: String, selected: Boolean, onClick: () -> Unit) {
  Row(
    Modifier
      .fillMaxWidth()
      .heightIn(min = PopopxSize.hitTarget)
      .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
      .padding(vertical = 6.dp),
    verticalAlignment = Alignment.CenterVertically
  ) {
    Box(
      Modifier
        .size(20.dp)
        .border(1.5.dp, if (selected) PopopxBrand else PopopxHairlineStrong, CircleShape),
      contentAlignment = Alignment.Center
    ) {
      if (selected) {
        Box(
          Modifier
            .size(10.dp)
            .background(PopopxBrand, CircleShape)
        )
      }
    }
    Spacer(Modifier.width(PopopxSpace.s))
    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
      Text(
        title,
        style = PopopxTypeScale.body,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colors.onSurface,
      )
      Text(
        note,
        style = PopopxTypeScale.subheadline,
        color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
      )
    }
  }
}

@Composable
private fun PopopxAiTierRow(report: PopopxLocalAIRouteReport) {
  val ready = report.state is PopopxLocalAIEngineState.Ready
  Row(
    Modifier
      .fillMaxWidth()
      .padding(vertical = 6.dp),
    verticalAlignment = Alignment.CenterVertically
  ) {
    Box(
      Modifier
        .size(8.dp)
        .background(if (ready) PopopxSuccess else PopopxLabelHint, CircleShape)
    )
    Spacer(Modifier.width(PopopxSpace.s))
    Text(
      popopxAiTierTitle(report.tier),
      style = PopopxTypeScale.body,
      modifier = Modifier.weight(1f),
    )
    Text(
      popopxAiTierStateText(report.tier, report.state),
      style = PopopxTypeScale.subheadline,
      color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
    )
  }
}

@Composable
private fun popopxAiTierTitle(tier: PopopxLocalAITier): String = stringResource(
  when (tier) {
    PopopxLocalAITier.MacNode -> MR.strings.ai_engine_tier_mac
    PopopxLocalAITier.MnnOnDevice -> MR.strings.ai_engine_tier_mnn
    PopopxLocalAITier.RulesFallback -> MR.strings.ai_engine_tier_rules
  }
)

@Composable
private fun popopxAiTierStateText(tier: PopopxLocalAITier, state: PopopxLocalAIEngineState): String =
  when (state) {
    is PopopxLocalAIEngineState.Ready ->
      if (tier == PopopxLocalAITier.RulesFallback) {
        stringResource(MR.strings.ai_engine_state_rules_always)
      } else {
        stringResource(MR.strings.ai_engine_state_ready)
      }
    is PopopxLocalAIEngineState.Unavailable -> stringResource(
      when {
        tier == PopopxLocalAITier.MacNode -> MR.strings.ai_engine_state_offline
        state.reason == PopopxLocalAIUnavailableReason.DORMANT_BRIDGE -> MR.strings.ai_engine_state_dormant
        state.reason == PopopxLocalAIUnavailableReason.NO_MODEL -> MR.strings.ai_engine_state_no_model
        state.reason == PopopxLocalAIUnavailableReason.LOW_MEMORY -> MR.strings.ai_engine_state_low_memory
        else -> MR.strings.ai_engine_state_load_failed
      }
    )
  }

@Composable
private fun PopopxAiModelRow(
  entry: PopopxMnnModelEntry,
  installed: PopopxMnnInstalledModel?,
  upToDate: Boolean,
  recommended: Boolean,
  installing: Boolean,
  removeBusy: Boolean,
  anyBusy: Boolean,
  progress: Double,
  failure: PopopxMnnError?,
  genericFailure: Boolean,
  onDownload: () -> Unit,
  onUpgrade: () -> Unit,
  onRemove: () -> Unit,
) {
  Column(Modifier.fillMaxWidth().padding(vertical = PopopxSpace.xs)) {
    // The light tier wears its own badge instead of the generic one: "Recommended" is a memory
    // verdict, while the Pocket entry is the page's standing suggestion on every device.
    val lightTier = entry.id == PopopxMnnCatalog.POCKET_MODEL_ID
    Row(verticalAlignment = Alignment.CenterVertically) {
      Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
          Text(
            entry.displayName,
            style = PopopxTypeScale.body,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colors.onSurface,
          )
          if (recommended && !lightTier) {
            Spacer(Modifier.width(PopopxSpace.xs))
            GlissePillBadge(stringResource(MR.strings.ai_engine_recommended))
          }
        }
        Text(
          if (lightTier) {
            popopxAiModelMeta(entry, stringResource(MR.strings.ai_engine_pocket_recommended))
          } else {
            popopxAiModelMeta(entry)
          },
          style = PopopxTypeScale.caption,
          color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
        )
        if (lightTier) {
          Text(
            stringResource(MR.strings.ai_engine_pocket_description),
            style = PopopxTypeScale.caption,
            color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
          )
        }
        if (!recommended) {
          Text(
            stringResource(MR.strings.ai_engine_not_recommended),
            style = PopopxTypeScale.caption,
            color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
          )
        }
        if (installed != null) {
          Text(
            stringResource(MR.strings.ai_engine_installed),
            style = PopopxTypeScale.caption,
            color = PopopxSuccess,
          )
        }
      }
      Spacer(Modifier.width(PopopxSpace.s))
      when {
        // Installing covers a first download and an upgrade alike: the row shows the progress bar
        // and the same percent caption either way.
        installing -> PopopxAiFilledAction(
          text = stringResource(MR.strings.ai_engine_downloading),
          enabled = false,
          loading = true,
          onClick = onDownload,
        )
        installed != null -> Row(
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xs),
        ) {
          if (upToDate) {
            // The sealed file set already equals the catalog's, so an Upgrade button would
            // promise a change that does not exist; the row states the truth instead.
            Text(
              stringResource(MR.strings.ai_engine_latest),
              style = PopopxTypeScale.caption,
              color = PopopxSuccess,
              maxLines = 1,
            )
          } else {
            PopopxAiOutlineAction(
              text = stringResource(MR.strings.ai_engine_upgrade),
              enabled = !anyBusy,
              loading = false,
              onClick = onUpgrade,
            )
          }
          PopopxAiOutlineAction(
            text = stringResource(if (removeBusy) MR.strings.ai_engine_removing else MR.strings.ai_engine_remove),
            enabled = !anyBusy || removeBusy,
            loading = removeBusy,
            onClick = onRemove,
          )
        }
        else -> PopopxAiFilledAction(
          // After a failure the same button stays tappable and says Retry, so a network blip is
          // one tap away from resuming — never a silent reset to an indistinguishable Download.
          text = stringResource(
            if (failure != null || genericFailure) MR.strings.ai_engine_retry else MR.strings.ai_engine_download
          ),
          enabled = !anyBusy,
          loading = false,
          onClick = onDownload,
        )
      }
    }
    if (installing) {
      Spacer(Modifier.height(PopopxSpace.xs))
      LinearProgressIndicator(
        progress = progress.toFloat().coerceIn(0f, 1f),
        modifier = Modifier.fillMaxWidth(),
      )
      Text(
        String.format(stringResource(MR.strings.ai_engine_downloading_percent), "${(progress * 100).toInt()}%"),
        style = PopopxTypeScale.caption,
        color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
        modifier = Modifier.padding(top = 2.dp),
      )
    }
    if (failure != null || genericFailure) {
      Text(
        stringResource(
          if (genericFailure || failure == null) MR.strings.ai_engine_error_generic else popopxAiErrorRes(failure)
        ),
        style = PopopxTypeScale.caption,
        color = MaterialTheme.colors.error,
        modifier = Modifier.padding(top = PopopxSpace.xs),
      )
    }
  }
}

@Composable
private fun popopxAiModelMeta(entry: PopopxMnnModelEntry, secondLabel: String? = null): String {
  val size = popopxAiModelSizeLabel(
    entry.totalBytes,
    stringResource(MR.strings.ai_engine_size_mb),
    stringResource(MR.strings.ai_engine_size_gb),
  )
  return listOfNotNull(size, secondLabel ?: entry.license).joinToString(" · ")
}

/**
 * Sub-GiB packs render in decimal MB (174 MB for MNN-Pocket-0.3B) — the unit the model
 * repositories quote their weights in; GiB-class packs keep the established "%.1f GB" binary
 * label, so the Qwen rows read exactly as before. Pure so the tests pin the bucket boundary.
 */
internal fun popopxAiModelSizeLabel(totalBytes: Long, mbFormat: String, gbFormat: String): String =
  if (totalBytes < 1024L * 1024 * 1024) {
    String.format(mbFormat, String.format("%.0f", totalBytes / 1_000_000.0))
  } else {
    String.format(gbFormat, String.format("%.1f", totalBytes.toDouble() / (1024.0 * 1024.0 * 1024.0)))
  }

private fun popopxAiErrorRes(error: PopopxMnnError): StringResource = when (error) {
  PopopxMnnError.NOT_ENOUGH_SPACE -> MR.strings.ai_engine_error_space
  PopopxMnnError.DOWNLOAD_FAILED -> MR.strings.ai_engine_error_download
  PopopxMnnError.DOWNLOAD_NETWORK -> MR.strings.ai_engine_error_network
  PopopxMnnError.DOWNLOAD_HTTP -> MR.strings.ai_engine_error_http
  PopopxMnnError.WRITE_FAILED -> MR.strings.ai_engine_error_write
  PopopxMnnError.SIZE_MISMATCH -> MR.strings.ai_engine_error_size
  PopopxMnnError.DIGEST_MISMATCH -> MR.strings.ai_engine_error_digest
  PopopxMnnError.SEAL_FAILED -> MR.strings.ai_engine_error_seal
  PopopxMnnError.KEY_UNAVAILABLE -> MR.strings.ai_engine_error_key
  PopopxMnnError.CATALOG_UNAVAILABLE -> MR.strings.ai_engine_error_catalog
  PopopxMnnError.INVALID_PATH,
  PopopxMnnError.MANIFEST_UNREADABLE,
  PopopxMnnError.NOT_INSTALLED,
  -> MR.strings.ai_engine_error_generic
}

@Composable
private fun PopopxAiFilledAction(text: String, enabled: Boolean, loading: Boolean, onClick: () -> Unit) {
  PopopxPressable(onClick = onClick, enabled = enabled && !loading, haptic = true) {
    Surface(
      modifier = Modifier.heightIn(min = PopopxSize.hitTarget),
      shape = RoundedCornerShape(PopopxRadiusControl),
      color = PopopxBrand.copy(alpha = if (enabled) 1f else PopopxAlpha.disabled),
      border = BorderStroke(1.dp, PopopxOnBrand.copy(alpha = if (enabled) 0.30f else 0f)),
    ) {
      Box(
        Modifier.padding(horizontal = PopopxSpace.m, vertical = PopopxSpace.s),
        contentAlignment = Alignment.Center
      ) {
        if (loading) {
          CircularProgressIndicator(Modifier.size(16.dp), color = PopopxOnBrand, strokeWidth = 2.dp)
        } else {
          Text(text, style = PopopxTypeScale.headline, color = PopopxOnBrand, maxLines = 1)
        }
      }
    }
  }
}

@Composable
private fun PopopxAiOutlineAction(
  text: String,
  enabled: Boolean,
  loading: Boolean,
  onClick: () -> Unit,
) {
  PopopxPressable(onClick = onClick, enabled = enabled && !loading) {
    Surface(
      modifier = Modifier.heightIn(min = PopopxSize.hitTarget),
      shape = RoundedCornerShape(PopopxRadiusControl),
      color = PopopxSurface,
      border = BorderStroke(PopopxSize.hairline, PopopxHairlineStrong),
    ) {
      Box(
        Modifier.padding(horizontal = PopopxSpace.m, vertical = PopopxSpace.s),
        contentAlignment = Alignment.Center
      ) {
        if (loading) {
          CircularProgressIndicator(Modifier.size(16.dp), color = PopopxBrand, strokeWidth = 2.dp)
        } else {
          Text(
            text,
            style = PopopxTypeScale.headline,
            color = PopopxBrand.copy(alpha = if (enabled) 1f else PopopxAlpha.disabled),
            maxLines = 1
          )
        }
      }
    }
  }
}
