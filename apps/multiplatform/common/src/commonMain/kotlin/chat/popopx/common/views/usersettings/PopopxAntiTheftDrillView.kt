package chat.popopx.common.views.usersettings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.Icon
import androidx.compose.material.MaterialTheme
import androidx.compose.material.OutlinedTextField
import androidx.compose.material.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import SectionBottomSpacer
import chat.popopx.common.antitheft.PopopxAntiTheftMotionGuard
import chat.popopx.common.antitheft.PopopxMotionCriteria
import chat.popopx.common.antitheft.PopopxMotionSample
import chat.popopx.common.antitheft.PopopxMotionSensitivity
import chat.popopx.common.antitheft.PopopxMotionVerdict
import chat.popopx.common.duress.PopopxDuressAuthManager
import chat.popopx.common.duress.PopopxDuressOutcome
import chat.popopx.common.duress.PopopxDuressSetupError
import chat.popopx.common.ui.components.LocalPopopxToast
import chat.popopx.common.ui.components.PopopxDivider
import chat.popopx.common.ui.components.PopopxPrimaryButton
import chat.popopx.common.ui.components.PopopxSecondaryButton
import chat.popopx.common.ui.components.PopopxSection
import chat.popopx.common.ui.components.PopopxToastTone
import chat.popopx.common.ui.theme.PopopxAlpha
import chat.popopx.common.ui.theme.PopopxBrand
import chat.popopx.common.ui.theme.PopopxDangerFill
import chat.popopx.common.ui.theme.PopopxFieldSurface
import chat.popopx.common.ui.theme.PopopxRadiusControl
import chat.popopx.common.ui.theme.PopopxSeparator
import chat.popopx.common.ui.theme.PopopxSize
import chat.popopx.common.ui.theme.PopopxSpace
import chat.popopx.common.ui.theme.PopopxSuccess
import chat.popopx.common.ui.theme.PopopxTypeScale
import chat.popopx.common.views.helpers.*
import chat.popopx.res.*
import dev.icerock.moko.resources.compose.painterResource
import dev.icerock.moko.resources.compose.stringResource
import kotlin.math.roundToInt

/**
 * The one-tap rehearsal page, port of `PopopxAntiTheftDrillView` (`PopopxAntiTheftSettingsView.swift:1597-1921`).
 *
 * The load-bearing invariant: nothing on this page can lock, wipe or touch the sensors. The two motion drills feed
 * fixed synthetic samples into the same static pure functions the runtime uses, and the duress drill calls
 * `verify(pin)` — the method documented as side-effect-free — and never `submit(pin)`, which owns the wipe pipeline.
 */
fun showAntiTheftDrillPage() {
  ModalManager.fullscreen.showCustomModal { close ->
    ModalView(close = close, cardScreen = true) {
      PopopxAntiTheftDrillPage()
    }
  }
}

/** One rehearsal's inputs and outcome. The verdict is stored as the type, so the sentence is re-derived every frame. */
private data class AntiTheftDrillRun(
  val verdict: PopopxMotionVerdict,
  val sampleCount: Int,
  val peakG: Double,
  val peakOmega: Double,
  val thresholdG: Double,
  val thresholdOmega: Double?,
)

@Composable
private fun PopopxAntiTheftDrillPage() {
  val motion = PopopxAntiTheftMotionGuard.shared
  val duress = PopopxDuressAuthManager.shared
  val toast = LocalPopopxToast.current

  var snatchRun by remember { mutableStateOf<AntiTheftDrillRun?>(null) }
  var freeFallRun by remember { mutableStateOf<AntiTheftDrillRun?>(null) }
  var drillPin by rememberSaveable { mutableStateOf("") }
  var drillOutcome by remember { mutableStateOf<PopopxDuressOutcome?>(null) }
  var drillFeedback by remember { mutableStateOf<CharSequence?>(null) }
  var busy by rememberSaveable { mutableStateOf(false) }

  val noEraseToast = stringResource(MR.strings.at_drill_duress_no_erase_toast)

  // iOS clears the field before validating, so a refused attempt never leaves the code on screen (Swift:1871-1889).
  fun runDuressDrill() {
    if (busy) return
    val pin = drillPin
    drillPin = ""
    drillOutcome = null
    drillFeedback = null
    if (!PopopxDuressAuthManager.isValidPin(pin)) {
      drillFeedback = popopxDuressSetupErrorMessage(PopopxDuressSetupError.Kind.MalformedPin)
      return
    }
    busy = true
    withLongRunningApi {
      try {
        if (!duress.normalConfigured) {
          // An unconfigured device answers immediately and by itself: verify() would return the same value, but
          // paying for two derivations on a device with no code to check would be theater.
          drillOutcome = PopopxDuressOutcome.NotConfigured
        } else {
          val outcome = duress.verify(pin)
          drillOutcome = outcome
          toast.show(noEraseToast, PopopxToastTone.Success)
        }
      } finally {
        busy = false
      }
    }
  }

  Column(
    Modifier
      .fillMaxSize()
      .padding(top = AppBarHeight * fontSizeSqrtMultiplier)
      .verticalScroll(rememberScrollState())
      .padding(horizontal = PopopxSpace.m),
    verticalArrangement = Arrangement.spacedBy(PopopxSpace.l),
  ) {
    AppBarTitle(generalGetString(MR.strings.at_drill_page_title))

    // MARK: invariant declaration
    PopopxSection(
      title = stringResource(MR.strings.at_drill_invariant_group),
      footnote = stringResource(MR.strings.at_drill_invariant_footnote),
    ) {
      Row(horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xs)) {
        Icon(
          painterResource(MR.images.ic_secure_shield_lock),
          null,
          Modifier.padding(top = 1.dp).size(PopopxSize.iconS),
          tint = PopopxSuccess,
        )
        Text(
          stringResource(MR.strings.at_drill_invariant_line),
          style = PopopxTypeScale.callout,
          color = MaterialTheme.colors.onSurface,
        )
      }
    }

    // MARK: this device's sensors
    PopopxSection(
      title = stringResource(MR.strings.at_drill_sensor_group),
      footnote = stringResource(MR.strings.at_drill_sensor_footnote),
    ) {
      DrillLine(
        stringResource(MR.strings.at_drill_sensor_available_headline),
        stringResource(if (motion.motionAvailable) MR.strings.at_drill_sensor_available_yes else MR.strings.at_drill_sensor_available_no),
      )
      DrillLine(
        stringResource(MR.strings.at_drill_sensor_running_headline),
        stringResource(if (motion.isRunning) MR.strings.at_drill_running_yes else MR.strings.at_drill_running_no),
      )
      DrillLine(stringResource(MR.strings.at_drill_peak_g_headline), popopxFixed(motion.peakG, 2))
      DrillLine(stringResource(MR.strings.at_drill_peak_omega_headline), popopxFixed(motion.peakOmega, 2))
      DrillLine(stringResource(MR.strings.at_drill_verdict_headline), drillVerdictSentence(motion.lastVerdict))
    }

    // MARK: snatch rehearsal
    PopopxSection(
      title = stringResource(MR.strings.at_drill_snatch_group),
      footnote = stringResource(MR.strings.at_drill_snatch_footnote),
    ) {
      PopopxSecondaryButton(
        text = stringResource(MR.strings.at_drill_snatch_run),
        icon = MR.images.ic_back_hand,
        onClick = {
          // Synthetic samples + static pure functions. There is no lock(reason:) here, and none would be allowed.
          snatchRun = drillRun(
            samples = PopopxMotionCriteria.syntheticSnatch(),
            sensitivity = motion.sensitivity,
            thresholdG = motion.sensitivity.spikeG,
            thresholdOmega = motion.sensitivity.spinOmega,
          )
        },
      )
      snatchRun?.let { run ->
        PopopxDivider()
        DrillResultPlate(run)
      }
    }

    // MARK: free-fall rehearsal
    PopopxSection(
      title = stringResource(MR.strings.at_drill_free_fall_group),
      footnote = stringResource(MR.strings.at_drill_free_fall_footnote),
    ) {
      PopopxSecondaryButton(
        text = stringResource(MR.strings.at_drill_free_fall_run),
        icon = MR.images.ic_arrow_downward,
        onClick = {
          // The free-fall threshold is one of the criteria's fixed constants, unrelated to the sensitivity tier.
          freeFallRun = drillRun(
            samples = PopopxMotionCriteria.syntheticFreeFall(),
            sensitivity = motion.sensitivity,
            thresholdG = PopopxMotionCriteria.IMPACT_G,
            thresholdOmega = null,
          )
        },
      )
      freeFallRun?.let { run ->
        PopopxDivider()
        DrillResultPlate(run)
      }
    }

    // MARK: duress-code rehearsal
    PopopxSection(
      title = stringResource(MR.strings.at_drill_duress_group),
      footnote = stringResource(MR.strings.at_drill_duress_footnote),
    ) {
      OutlinedTextField(
        value = drillPin,
        onValueChange = { raw ->
          drillPin = raw.filter { it in '0'..'9' }.take(PopopxDuressAuthManager.PIN_LENGTH)
        },
        label = { Text(stringResource(MR.strings.at_drill_duress_field_label)) },
        placeholder = { Text(stringResource(MR.strings.at_drill_duress_field_prompt)) },
        enabled = !busy,
        singleLine = true,
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
        modifier = Modifier.fillMaxWidth(),
      )
      Spacer(Modifier.height(PopopxSpace.xs))
      PopopxPrimaryButton(
        text = stringResource(MR.strings.at_drill_duress_run),
        icon = MR.images.ic_vpn_key_filled,
        enabled = PopopxDuressAuthManager.isValidPin(drillPin) && !busy,
        onClick = { runDuressDrill() },
      )
      drillOutcome?.let { outcome ->
        PopopxDivider()
        Text(
          drillOutcomeSentence(outcome),
          style = PopopxTypeScale.callout,
          color = MaterialTheme.colors.onSurface,
        )
      }
      drillFeedback?.let { feedback ->
        Text(
          feedback.toString(),
          style = PopopxTypeScale.caption,
          color = PopopxDangerFill,
        )
      }
    }

    SectionBottomSpacer()
  }
}

private fun drillRun(
  samples: List<PopopxMotionSample>,
  sensitivity: PopopxMotionSensitivity,
  thresholdG: Double,
  thresholdOmega: Double?,
): AntiTheftDrillRun = AntiTheftDrillRun(
  verdict = PopopxMotionCriteria.evaluate(samples, sensitivity),
  sampleCount = samples.size,
  peakG = samples.maxOf { it.g },
  peakOmega = samples.maxOf { it.omega },
  thresholdG = thresholdG,
  thresholdOmega = thresholdOmega,
)

/** The verdict sentence: the numbers come from the criteria themselves, the sentence pattern from the string table. */
@Composable
private fun drillVerdictSentence(verdict: PopopxMotionVerdict?): String = when (verdict) {
  null -> stringResource(MR.strings.at_drill_verdict_none)
  PopopxMotionVerdict.None -> stringResource(MR.strings.at_drill_verdict_none)
  is PopopxMotionVerdict.Snatch -> stringResource(
    MR.strings.at_drill_verdict_snatch_format,
    popopxFixed(verdict.g, 2),
    popopxFixed(verdict.omega, 2),
  )
  is PopopxMotionVerdict.FreeFall -> stringResource(
    MR.strings.at_drill_verdict_free_fall_format,
    popopxFixed(verdict.peakG, 2),
    verdict.weightlessMs.roundToInt().toString(),
  )
}

@Composable
private fun drillOutcomeSentence(outcome: PopopxDuressOutcome): String = stringResource(
  when (outcome) {
    PopopxDuressOutcome.Unlocked -> MR.strings.at_drill_outcome_normal
    PopopxDuressOutcome.Duress -> MR.strings.at_drill_outcome_duress
    PopopxDuressOutcome.Wrong -> MR.strings.at_drill_outcome_wrong
    PopopxDuressOutcome.NotConfigured -> MR.strings.at_drill_outcome_not_configured
  }
)

@Composable
private fun DrillLine(label: String, value: String) {
  Row(
    Modifier.fillMaxWidth().padding(vertical = PopopxSpace.xxs),
    verticalAlignment = Alignment.Top,
  ) {
    Text(
      label,
      style = PopopxTypeScale.overline,
      color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
      modifier = Modifier.weight(1f),
    )
    Text(
      value,
      style = PopopxTypeScale.metric,
      color = MaterialTheme.colors.onSurface,
      textAlign = TextAlign.End,
      modifier = Modifier.padding(start = PopopxSpace.s),
    )
  }
}

/** One rehearsal's result: whether the current tier would trigger, the verdict, and the peak against its threshold. */
@Composable
private fun DrillResultPlate(run: AntiTheftDrillRun) {
  Column(
    Modifier
      .fillMaxWidth()
      .clip(RoundedCornerShape(PopopxRadiusControl))
      .background(PopopxFieldSurface)
      .padding(PopopxSpace.s),
    verticalArrangement = Arrangement.spacedBy(PopopxSpace.xs),
  ) {
    Text(
      stringResource(if (run.verdict.isHit) MR.strings.at_drill_will_trigger else MR.strings.at_drill_will_not_trigger),
      style = PopopxTypeScale.headline,
      color = MaterialTheme.colors.onSurface.copy(alpha = if (run.verdict.isHit) 1f else PopopxAlpha.secondary),
    )
    Text(
      drillVerdictSentence(run.verdict),
      style = PopopxTypeScale.callout,
      color = MaterialTheme.colors.onSurface,
    )
    DrillGauge(
      label = stringResource(MR.strings.at_drill_gauge_g),
      value = popopxFixed(run.peakG, 2) + " / " + popopxFixed(run.thresholdG, 2),
      fraction = run.peakG / run.thresholdG,
    )
    val thresholdOmega = run.thresholdOmega
    if (thresholdOmega != null) {
      DrillGauge(
        label = stringResource(MR.strings.at_drill_gauge_omega),
        value = popopxFixed(run.peakOmega, 2) + " / " + popopxFixed(thresholdOmega, 2),
        fraction = run.peakOmega / thresholdOmega,
      )
    } else {
      // nil threshold means "this criterion does not look at angular velocity at all": only the peak is shown,
      // no made-up ratio bar is drawn.
      DrillLine(
        stringResource(MR.strings.at_drill_omega_no_threshold_headline),
        popopxFixed(run.peakOmega, 2),
      )
    }
    Text(
      stringResource(MR.strings.at_drill_sample_count_format, run.sampleCount.toString()),
      style = PopopxTypeScale.micro,
      color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
    )
  }
}

/**
 * The threshold comparison bar. Exceeding the threshold only means "will re-authenticate once", so the brand color
 * is used rather than danger red: in this app red speaks only of the unrecoverable things.
 */
@Composable
private fun DrillGauge(label: String, value: String, fraction: Double) {
  val clamped = fraction.coerceIn(0.0, 1.0).toFloat()
  Column(verticalArrangement = Arrangement.spacedBy(PopopxSpace.xxs)) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
      Text(
        label,
        style = PopopxTypeScale.overline,
        color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
        modifier = Modifier.weight(1f),
      )
      Text(
        value,
        style = PopopxTypeScale.metric,
        color = MaterialTheme.colors.onSurface,
      )
    }
    Box(
      Modifier
        .fillMaxWidth()
        .height(PopopxSpace.xs)
        .clip(RoundedCornerShape(PopopxSpace.xxs))
        .background(PopopxSeparator),
    ) {
      Box(
        Modifier
          .fillMaxWidth(clamped)
          .fillMaxHeight()
          .background(PopopxBrand),
      )
    }
  }
}
