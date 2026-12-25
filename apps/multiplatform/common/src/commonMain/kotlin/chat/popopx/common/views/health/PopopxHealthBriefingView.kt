package chat.popopx.common.views.health

import SectionBottomSpacer
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.AlertDialog
import androidx.compose.material.LinearProgressIndicator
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import chat.popopx.common.health.POPOPX_HEALTH_LINK_TEMPLATE
import chat.popopx.common.health.POPOPX_HEALTH_SOURCE_CONNECT
import chat.popopx.common.health.POPOPX_HEALTH_SOURCE_LINK
import chat.popopx.common.health.POPOPX_HEALTH_SOURCE_MANUAL
import chat.popopx.common.health.POPOPX_HEALTH_SOURCE_SHARE
import chat.popopx.common.health.PopopxHealthAdvice
import chat.popopx.common.health.PopopxHealthBrief
import chat.popopx.common.health.PopopxHealthBriefs
import chat.popopx.common.health.popopxExtractHealthBrief
import chat.popopx.common.health.popopxHealthAdviceFor
import chat.popopx.common.localai.PopopxAIRuntime
import chat.popopx.common.localai.PopopxHealthTrendFacts
import chat.popopx.common.localai.PopopxHealthTrends
import chat.popopx.common.localai.PopopxLocalAIEngineState
import chat.popopx.common.localai.PopopxLocalAITier
import chat.popopx.common.platform.ColumnWithScrollBar
import chat.popopx.common.platform.showToast
import chat.popopx.common.ui.components.PopopxCard
import chat.popopx.common.ui.components.PopopxEmptyCard
import chat.popopx.common.ui.components.PopopxGhostButton
import chat.popopx.common.ui.components.PopopxPrimaryButton
import chat.popopx.common.ui.components.PopopxSection
import chat.popopx.common.ui.glass.PopopxGlassCard
import chat.popopx.common.ui.theme.PopopxAlpha
import chat.popopx.common.ui.theme.PopopxBrand
import chat.popopx.common.ui.theme.PopopxLabelHint
import chat.popopx.common.ui.theme.PopopxRadiusControl
import chat.popopx.common.ui.theme.PopopxSpace
import chat.popopx.common.ui.theme.PopopxTypeScale
import chat.popopx.common.views.helpers.AppBarTitle
import chat.popopx.common.views.helpers.ModalManager
import chat.popopx.common.views.tabs.PopopxTab
import chat.popopx.common.views.tabs.PopopxTabRouter
import chat.popopx.res.*
import dev.icerock.moko.resources.StringResource
import dev.icerock.moko.resources.compose.stringResource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale

// 「发现 → 本地健康简报」. Everything on this page is local: the ledger state lives in
// PopopxHealthBriefs (sealed prefs), the three intake channels converge on the same import sheet,
// and the only thing that ever leaves the page is the copied deep-link TEMPLATE — an example URL
// whose numbers the user's own automation will replace.

@Composable
fun PopopxDiscoverHealthBriefingRow() {
  PopopxCard(
    modifier = Modifier.padding(horizontal = PopopxSpace.gutter, vertical = PopopxSpace.xs),
    contentPadding = PaddingValues(0.dp),
  ) {
    Row(
      Modifier
        .fillMaxWidth()
        .clickable {
          ModalManager.start.showModalCloseable(cardScreen = true) { close ->
            PopopxHealthBriefingPage(close)
          }
        }
        .padding(PopopxSpace.s),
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
          stringResource(MR.strings.health_title).take(1),
          style = PopopxTypeScale.headline,
          color = PopopxBrand
        )
      }
      Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
          stringResource(MR.strings.health_title),
          style = PopopxTypeScale.headline,
          color = MaterialTheme.colors.onBackground,
          maxLines = 1
        )
        Text(
          stringResource(MR.strings.discover_health_subtitle),
          style = PopopxTypeScale.subheadline,
          color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary),
          maxLines = 2
        )
      }
    }
  }
}

@Composable
fun PopopxHealthBriefingPage(close: () -> Unit) {
  val briefs = PopopxHealthBriefs.state
  var paste by remember { mutableStateOf("") }
  var pasteFailed by remember { mutableStateOf(false) }
  var saving by remember { mutableStateOf<PopopxHealthBrief?>(null) }
  var saveFailed by remember { mutableStateOf(false) }
  var confirmingClear by remember { mutableStateOf(false) }
  var clearing by remember { mutableStateOf(false) }
  val clipboard = LocalClipboardManager.current
  val savedMessage = stringResource(MR.strings.health_saved)
  val clearedMessage = stringResource(MR.strings.health_clear_done)
  val copiedMessage = stringResource(MR.strings.copied)

  LaunchedEffect(saving) {
    val brief = saving ?: return@LaunchedEffect
    val ok = withContext(Dispatchers.IO) {
      try {
        PopopxHealthBriefs.save(brief)
        true
      } catch (e: Exception) {
        false
      }
    }
    saving = null
    if (ok) {
      saveFailed = false
      paste = ""
      showToast(savedMessage)
    } else {
      saveFailed = true
    }
  }
  LaunchedEffect(clearing) {
    if (!clearing) return@LaunchedEffect
    withContext(Dispatchers.IO) { PopopxHealthBriefs.clear() }
    clearing = false
    confirmingClear = false
    showToast(clearedMessage)
  }

  ColumnWithScrollBar {
    AppBarTitle(stringResource(MR.strings.health_title))
    Text(
      stringResource(MR.strings.health_subtitle),
      style = PopopxTypeScale.caption,
      color = MaterialTheme.colors.onSurface.copy(alpha = 0.7f),
      modifier = Modifier.padding(bottom = PopopxSpace.s),
    )

    val latest = briefs.firstOrNull()
    if (latest != null) {
      PopopxHealthLatestCard(latest)
    } else {
      PopopxEmptyCard {
        Text(
          stringResource(MR.strings.health_empty_title),
          style = PopopxTypeScale.headline,
          modifier = Modifier.padding(bottom = PopopxSpace.xs),
        )
        Text(
          stringResource(MR.strings.health_empty_body),
          style = PopopxTypeScale.callout,
          color = MaterialTheme.colors.onSurface.copy(alpha = 0.7f),
        )
      }
    }

    val trendFacts = remember(briefs) { PopopxHealthTrends.facts(briefs) }
    if (trendFacts != null) {
      Spacer(Modifier.height(PopopxSpace.s))
      PopopxHealthTrendsCard(trendFacts)
    }

    Spacer(Modifier.height(PopopxSpace.m))
    PopopxSection(title = stringResource(MR.strings.health_manual_title)) {
      OutlinedTextField(
        value = paste,
        onValueChange = {
          paste = it
          pasteFailed = false
          saveFailed = false
        },
        placeholder = { Text(stringResource(MR.strings.health_manual_placeholder), style = PopopxTypeScale.caption) },
        modifier = Modifier.fillMaxWidth(),
        maxLines = 5,
      )
      PopopxPrimaryButton(
        text = stringResource(MR.strings.health_manual_parse),
        modifier = Modifier.padding(top = PopopxSpace.xs),
        enabled = paste.isNotBlank() && saving == null,
        onClick = {
          if (saving != null) return@PopopxPrimaryButton
          val extraction = popopxExtractHealthBrief(paste, POPOPX_HEALTH_SOURCE_MANUAL)
          if (extraction != null) {
            saving = extraction.brief
          } else {
            pasteFailed = true
          }
        },
      )
      if (pasteFailed) {
        Text(
          stringResource(MR.strings.health_manual_failed),
          style = PopopxTypeScale.caption,
          color = MaterialTheme.colors.error,
          modifier = Modifier.padding(top = PopopxSpace.xs),
        )
      }
      if (saveFailed) {
        Text(
          stringResource(MR.strings.health_save_failed),
          style = PopopxTypeScale.caption,
          color = MaterialTheme.colors.error,
          modifier = Modifier.padding(top = PopopxSpace.xs),
        )
      }
    }

    if (briefs.size > 1) {
      Spacer(Modifier.height(PopopxSpace.m))
      PopopxSection(title = stringResource(MR.strings.health_history_title)) {
        for (brief in briefs.drop(1)) {
          PopopxHealthHistoryRow(brief)
          Spacer(Modifier.height(PopopxSpace.xs))
        }
      }
    }

    Spacer(Modifier.height(PopopxSpace.m))
    PopopxSection(title = stringResource(MR.strings.health_automation_title)) {
      Text(
        stringResource(MR.strings.health_automation_body),
        style = PopopxTypeScale.callout,
        color = MaterialTheme.colors.onSurface.copy(alpha = 0.7f),
      )
      Text(
        POPOPX_HEALTH_LINK_TEMPLATE,
        style = PopopxTypeScale.caption,
        fontFamily = FontFamily.Monospace,
        modifier = Modifier.padding(top = PopopxSpace.xs),
      )
      PopopxGhostButton(
        text = stringResource(MR.strings.health_automation_copy),
        modifier = Modifier.padding(top = PopopxSpace.xs),
        onClick = {
          clipboard.setText(AnnotatedString(POPOPX_HEALTH_LINK_TEMPLATE))
          showToast(copiedMessage)
        },
      )
      Text(
        stringResource(MR.strings.health_no_permissions_note),
        style = PopopxTypeScale.caption,
        color = MaterialTheme.colors.onSurface.copy(alpha = 0.55f),
        modifier = Modifier.padding(top = PopopxSpace.s),
      )
    }

    Spacer(Modifier.height(PopopxSpace.m))
    PopopxSection(footnote = null) {
      if (confirmingClear) {
        Text(
          stringResource(MR.strings.health_clear_confirm),
          style = PopopxTypeScale.callout,
          color = MaterialTheme.colors.error,
        )
        Row(
          Modifier.fillMaxWidth().padding(top = PopopxSpace.s),
          horizontalArrangement = Arrangement.spacedBy(PopopxSpace.s),
          verticalAlignment = Alignment.CenterVertically,
        ) {
          PopopxGhostButton(
            text = stringResource(MR.strings.cancel_verb),
            modifier = Modifier.weight(1f),
            onClick = { if (!clearing) confirmingClear = false },
          )
          PopopxPrimaryButton(
            text = stringResource(MR.strings.health_clear),
            modifier = Modifier.weight(1f),
            enabled = !clearing,
            loading = clearing,
            loadingText = stringResource(MR.strings.health_clearing),
            onClick = { if (!clearing) clearing = true },
          )
        }
      } else {
        PopopxGhostButton(
          text = stringResource(MR.strings.health_clear),
          modifier = Modifier.fillMaxWidth(),
          onClick = { if (briefs.isNotEmpty() && saving == null) confirmingClear = true },
        )
      }
    }
    Spacer(Modifier.height(PopopxSpace.s))
    SectionBottomSpacer()
  }
}

@Composable
private fun PopopxHealthLatestCard(brief: PopopxHealthBrief) {
  PopopxGlassCard(
    Modifier
      .fillMaxWidth()
      .clip(RoundedCornerShape(16.dp))
  ) {
    Column(Modifier.fillMaxWidth().padding(PopopxSpace.m), verticalArrangement = Arrangement.spacedBy(6.dp)) {
      Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
          stringResource(MR.strings.health_latest_title),
          style = PopopxTypeScale.headline,
          fontWeight = FontWeight.SemiBold,
          modifier = Modifier.weight(1f),
        )
        Text(
          brief.date,
          style = PopopxTypeScale.caption,
          color = MaterialTheme.colors.onSurface.copy(alpha = 0.7f),
        )
      }
      brief.steps?.let { PopopxHealthMetricRow(MR.strings.health_steps, "$it") }
      brief.restingHrBpm?.let {
        PopopxHealthMetricRow(MR.strings.health_hr, String.format(stringResource(MR.strings.health_hr_value), it))
      }
      brief.sleepMinutes?.let { PopopxHealthMetricRow(MR.strings.health_sleep, popopxHealthSleepText(it)) }
      Text(
        popopxHealthSourceLabel(brief.source),
        style = PopopxTypeScale.caption,
        color = MaterialTheme.colors.onSurface.copy(alpha = 0.55f),
      )
      val advice = popopxHealthAdviceFor(brief)
      if (advice.isNotEmpty()) {
        Spacer(Modifier.height(2.dp))
        for (item in advice) {
          Text(
            "· " + stringResource(popopxHealthAdviceLabel(item)),
            style = PopopxTypeScale.callout,
            color = PopopxBrand,
          )
        }
      }
    }
  }
}

@Composable
private fun PopopxHealthMetricRow(label: StringResource, value: String) {
  Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
    Text(
      stringResource(label),
      style = PopopxTypeScale.body,
      color = MaterialTheme.colors.onSurface.copy(alpha = 0.7f),
      modifier = Modifier.weight(1f),
    )
    Text(value, style = PopopxTypeScale.body, fontWeight = FontWeight.Medium)
  }
}

/**
 * The trends card: window facts first (always local, always deterministic), then — when a model
 * answers — its prose replaces the rule lines and says so. The Mac button only ever DISPATCHES:
 * the deep analysis arrives later as a conversation card, so nothing here waits on the network.
 */
@Composable
private fun PopopxHealthTrendsCard(facts: PopopxHealthTrendFacts) {
  var polished by remember(facts) { mutableStateOf<String?>(null) }
  var polishChecked by remember(facts) { mutableStateOf(false) }
  var macLive by remember(facts) { mutableStateOf(false) }
  var sending by remember(facts) { mutableStateOf(false) }
  val localeTag = remember { Locale.getDefault().toLanguageTag() }
  val sentMessage = stringResource(MR.strings.health_trends_sent)
  val failedMessage = stringResource(MR.strings.health_trends_send_failed)

  LaunchedEffect(facts) {
    macLive = withContext(Dispatchers.IO) {
      PopopxAIRuntime.reports().firstOrNull { it.tier == PopopxLocalAITier.MacNode }
        ?.state is PopopxLocalAIEngineState.Ready
    }
    polished = withContext(Dispatchers.IO) { PopopxAIRuntime.healthTrendsPolish(facts, localeTag) }
    polishChecked = true
  }
  LaunchedEffect(sending) {
    if (!sending) return@LaunchedEffect
    val ok = withContext(Dispatchers.IO) { PopopxAIRuntime.dispatchHealthTrends(facts) }
    sending = false
    showToast(if (ok) sentMessage else failedMessage)
  }

  PopopxGlassCard(
    Modifier
      .fillMaxWidth()
      .clip(RoundedCornerShape(16.dp))
  ) {
    Column(Modifier.fillMaxWidth().padding(PopopxSpace.m), verticalArrangement = Arrangement.spacedBy(6.dp)) {
      Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
          stringResource(MR.strings.health_trends_title),
          style = PopopxTypeScale.headline,
          fontWeight = FontWeight.SemiBold,
          modifier = Modifier.weight(1f),
        )
        Text(
          facts.latestDate,
          style = PopopxTypeScale.caption,
          color = MaterialTheme.colors.onSurface.copy(alpha = 0.7f),
        )
      }
      val answer = polished
      if (answer != null) {
        Text(answer, style = PopopxTypeScale.callout)
        Text(
          stringResource(MR.strings.health_trends_model_note),
          style = PopopxTypeScale.caption,
          color = MaterialTheme.colors.onSurface.copy(alpha = 0.55f),
        )
      } else {
        for (line in popopxHealthTrendsRuleLines(facts)) {
          Text("· " + line, style = PopopxTypeScale.callout)
        }
        if (polishChecked) {
          Text(
            stringResource(MR.strings.health_trends_rules_note),
            style = PopopxTypeScale.caption,
            color = MaterialTheme.colors.onSurface.copy(alpha = 0.55f),
          )
        }
      }
      if (macLive) {
        PopopxGhostButton(
          text = stringResource(if (sending) MR.strings.health_trends_sending else MR.strings.health_trends_send_mac),
          modifier = Modifier.padding(top = PopopxSpace.xs),
          onClick = { if (!sending) sending = true },
        )
      }
    }
  }
}

@Composable
private fun popopxHealthTrendsRuleLines(facts: PopopxHealthTrendFacts): List<String> {
  val lines = mutableListOf<String>()
  lines += String.format(stringResource(MR.strings.health_trends_window), facts.sampledDays, facts.windowDays)
  facts.avgSteps?.let { avg ->
    lines += if (facts.stepsDeltaPct != null) {
      String.format(
        stringResource(MR.strings.health_trends_steps_delta),
        "$avg",
        popopxTrendSigned(facts.stepsDeltaPct)
      )
    } else {
      String.format(stringResource(MR.strings.health_trends_steps), "$avg")
    }
  }
  facts.avgSleepMinutes?.let { avg ->
    lines += if (facts.sleepDeltaPct != null) {
      String.format(
        stringResource(MR.strings.health_trends_sleep_delta),
        popopxHealthSleepText(avg),
        popopxTrendSigned(facts.sleepDeltaPct)
      )
    } else {
      String.format(stringResource(MR.strings.health_trends_sleep), popopxHealthSleepText(avg))
    }
  }
  facts.avgRestingHrBpm?.let { avg ->
    lines += if (facts.hrDeltaPct != null) {
      String.format(
        stringResource(MR.strings.health_trends_hr_delta),
        "$avg",
        popopxTrendSigned(facts.hrDeltaPct)
      )
    } else {
      String.format(stringResource(MR.strings.health_trends_hr), "$avg")
    }
  }
  return lines
}

private fun popopxTrendSigned(pct: Int): String = if (pct > 0) "+$pct%" else "$pct%"

@Composable
private fun PopopxHealthHistoryRow(brief: PopopxHealthBrief) {
  Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
    Text(
      brief.date,
      style = PopopxTypeScale.caption,
      fontWeight = FontWeight.Medium,
      modifier = Modifier.width(96.dp),
    )
    Text(
      popopxHealthSummary(brief),
      style = PopopxTypeScale.caption,
      color = MaterialTheme.colors.onSurface.copy(alpha = 0.7f),
      maxLines = 1,
      overflow = TextOverflow.Ellipsis,
      modifier = Modifier.weight(1f),
    )
    Text(
      popopxHealthSourceLabel(brief.source),
      style = PopopxTypeScale.caption,
      color = PopopxLabelHint,
    )
  }
}

@Composable
private fun popopxHealthSummary(brief: PopopxHealthBrief): String {
  val parts = mutableListOf<String>()
  brief.steps?.let { parts += "${stringResource(MR.strings.health_steps)} $it" }
  brief.restingHrBpm?.let { parts += "${stringResource(MR.strings.health_hr)} $it" }
  brief.sleepMinutes?.let { parts += popopxHealthSleepText(it) }
  return parts.joinToString(" · ")
}

@Composable
internal fun popopxHealthSleepText(minutes: Int): String {
  val hours = minutes / 60
  val rest = minutes % 60
  return when {
    hours > 0 && rest > 0 -> String.format(stringResource(MR.strings.health_sleep_hours_format), hours, rest)
    hours > 0 -> String.format(stringResource(MR.strings.health_sleep_hours_only), hours)
    else -> String.format(stringResource(MR.strings.health_sleep_minutes_format), minutes)
  }
}

@Composable
private fun popopxHealthSourceLabel(source: String): String = stringResource(
  when (source) {
    POPOPX_HEALTH_SOURCE_LINK -> MR.strings.health_source_link
    POPOPX_HEALTH_SOURCE_SHARE -> MR.strings.health_source_share
    POPOPX_HEALTH_SOURCE_CONNECT -> MR.strings.health_source_connect
    else -> MR.strings.health_source_manual
  }
)

private fun popopxHealthAdviceLabel(advice: PopopxHealthAdvice): StringResource = when (advice) {
  PopopxHealthAdvice.STEPS_LOW -> MR.strings.health_advice_steps_low
  PopopxHealthAdvice.STEPS_STEADY -> MR.strings.health_advice_steps_steady
  PopopxHealthAdvice.STEPS_GREAT -> MR.strings.health_advice_steps_great
  PopopxHealthAdvice.SLEEP_SHORT -> MR.strings.health_advice_sleep_short
  PopopxHealthAdvice.SLEEP_OK -> MR.strings.health_advice_sleep_ok
  PopopxHealthAdvice.SLEEP_LONG -> MR.strings.health_advice_sleep_long
  PopopxHealthAdvice.HR_ELEVATED -> MR.strings.health_advice_hr_elevated
}

/**
 * The confirmation the three intake channels share (VIEW link, ACTION_SEND, and — via the same
 * store call — the manual paste). The busy latch is set synchronously in the click handler so a
 * double tap cannot save twice, and the save itself runs on IO because it decrypts and re-seals
 * the whole ledger.
 */
@Composable
fun PopopxHealthImportSheet(brief: PopopxHealthBrief, onDismiss: () -> Unit) {
  var saving by remember(brief) { mutableStateOf(false) }
  var failed by remember(brief) { mutableStateOf(false) }
  val savedMessage = stringResource(MR.strings.health_saved)

  LaunchedEffect(saving) {
    if (!saving) return@LaunchedEffect
    val ok = withContext(Dispatchers.IO) {
      try {
        PopopxHealthBriefs.save(brief)
        true
      } catch (e: Exception) {
        false
      }
    }
    saving = false
    if (ok) {
      showToast(savedMessage)
      PopopxTabRouter.requested.value = PopopxTab.DISCOVER
      onDismiss()
    } else {
      failed = true
    }
  }

  AlertDialog(
    onDismissRequest = { if (!saving) onDismiss() },
    title = { Text(stringResource(MR.strings.health_import_title), style = PopopxTypeScale.headline) },
    text = {
      Column(verticalArrangement = Arrangement.spacedBy(PopopxSpace.xs)) {
        Row(Modifier.fillMaxWidth()) {
          Text(
            stringResource(MR.strings.health_date),
            style = PopopxTypeScale.caption,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.padding(end = PopopxSpace.xs),
          )
          Text(brief.date, style = PopopxTypeScale.caption, color = MaterialTheme.colors.onSurface.copy(alpha = 0.7f))
        }
        brief.steps?.let {
          Row(Modifier.fillMaxWidth()) {
            Text(
              stringResource(MR.strings.health_steps),
              style = PopopxTypeScale.caption,
              fontWeight = FontWeight.Medium,
              modifier = Modifier.padding(end = PopopxSpace.xs),
            )
            Text("$it", style = PopopxTypeScale.caption, color = MaterialTheme.colors.onSurface.copy(alpha = 0.7f))
          }
        }
        brief.restingHrBpm?.let {
          Row(Modifier.fillMaxWidth()) {
            Text(
              stringResource(MR.strings.health_hr),
              style = PopopxTypeScale.caption,
              fontWeight = FontWeight.Medium,
              modifier = Modifier.padding(end = PopopxSpace.xs),
            )
            Text(
              String.format(stringResource(MR.strings.health_hr_value), it),
              style = PopopxTypeScale.caption,
              color = MaterialTheme.colors.onSurface.copy(alpha = 0.7f),
            )
          }
        }
        brief.sleepMinutes?.let {
          Row(Modifier.fillMaxWidth()) {
            Text(
              stringResource(MR.strings.health_sleep),
              style = PopopxTypeScale.caption,
              fontWeight = FontWeight.Medium,
              modifier = Modifier.padding(end = PopopxSpace.xs),
            )
            Text(popopxHealthSleepText(it), style = PopopxTypeScale.caption, color = MaterialTheme.colors.onSurface.copy(alpha = 0.7f))
          }
        }
        Row(Modifier.fillMaxWidth()) {
          Text(
            stringResource(MR.strings.health_source),
            style = PopopxTypeScale.caption,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.padding(end = PopopxSpace.xs),
          )
          Text(
            popopxHealthSourceLabel(brief.source),
            style = PopopxTypeScale.caption,
            color = MaterialTheme.colors.onSurface.copy(alpha = 0.7f),
          )
        }
        Text(
          stringResource(MR.strings.health_import_body),
          style = PopopxTypeScale.caption,
          color = MaterialTheme.colors.onSurface.copy(alpha = 0.7f),
        )
        if (failed) {
          Text(stringResource(MR.strings.health_save_failed), style = PopopxTypeScale.caption, color = MaterialTheme.colors.error)
        }
        if (saving) {
          LinearProgressIndicator(Modifier.fillMaxWidth())
          Text(
            stringResource(MR.strings.health_saving),
            style = PopopxTypeScale.caption,
            color = MaterialTheme.colors.onSurface.copy(alpha = 0.7f),
          )
        }
      }
    },
    confirmButton = {
      TextButton(
        onClick = { if (!saving) saving = true },
        enabled = !saving,
      ) {
        Text(
          if (saving) stringResource(MR.strings.health_saving) else stringResource(MR.strings.health_import_save),
          color = if (!saving) MaterialTheme.colors.primary else MaterialTheme.colors.primary.copy(alpha = 0.4f),
        )
      }
    },
    dismissButton = {
      TextButton(onClick = onDismiss, enabled = !saving) {
        Text(stringResource(MR.strings.cancel_verb))
      }
    },
  )
}
