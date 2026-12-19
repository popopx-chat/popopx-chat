package chat.popopx.common.views.usersettings

import SectionBottomSpacer
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.Icon
import androidx.compose.material.MaterialTheme
import androidx.compose.material.OutlinedTextField
import androidx.compose.material.Slider
import androidx.compose.material.SliderDefaults
import androidx.compose.material.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import chat.popopx.common.antitheft.PopopxAntiTheftMotionGuard
import chat.popopx.common.antitheft.PopopxAppLockState
import chat.popopx.common.antitheft.PopopxBehaviorCriteria
import chat.popopx.common.antitheft.PopopxBehaviorGuard
import chat.popopx.common.antitheft.PopopxDuressRetentionStrategy
import chat.popopx.common.antitheft.PopopxInactivityTimeout
import chat.popopx.common.antitheft.PopopxLockReason
import chat.popopx.common.antitheft.PopopxMotionCriteria
import chat.popopx.common.antitheft.PopopxMotionSensitivity
import chat.popopx.common.duress.PopopxDuressAuthManager
import chat.popopx.common.duress.PopopxDuressSetupError
import chat.popopx.common.duress.PopopxLockoutSchedule
import chat.popopx.common.platform.ColumnWithScrollBar
import chat.popopx.common.platform.platform
import chat.popopx.common.platform.chatModel
import chat.popopx.common.ui.components.LocalPopopxToast
import chat.popopx.common.ui.components.PopopxCard
import chat.popopx.common.ui.components.PopopxDivider
import chat.popopx.common.ui.components.PopopxPickerRow
import chat.popopx.common.ui.components.PopopxPressable
import chat.popopx.common.ui.components.PopopxPrimaryButton
import chat.popopx.common.ui.components.PopopxSecondaryButton
import chat.popopx.common.ui.components.PopopxSection
import chat.popopx.common.ui.components.PopopxToggleRow
import chat.popopx.common.ui.components.PopopxToastTone
import chat.popopx.common.ui.theme.PopopxAlpha
import chat.popopx.common.ui.theme.PopopxBrand
import chat.popopx.common.ui.theme.PopopxDangerFill
import chat.popopx.common.ui.theme.PopopxFieldSurface
import chat.popopx.common.ui.theme.PopopxLabelHint
import chat.popopx.common.ui.theme.PopopxRadiusChip
import chat.popopx.common.ui.theme.PopopxRadiusControl
import chat.popopx.common.ui.theme.PopopxSize
import chat.popopx.common.ui.theme.PopopxSpace
import chat.popopx.common.ui.theme.PopopxSuccess
import chat.popopx.common.ui.theme.PopopxTypeScale
import chat.popopx.common.views.helpers.*
import chat.popopx.common.views.localauth.popopxLockoutPhrase
import chat.popopx.res.*
import dev.icerock.moko.resources.StringResource
import dev.icerock.moko.resources.compose.painterResource
import dev.icerock.moko.resources.compose.stringResource
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The Me → anti-theft page, port of `PopopxAntiTheftSettingsView.swift`.
 *
 * Card order, the four confirmation dialogs and the "OFF deletes the duress record" rule all follow the iOS
 * page 1:1. The one documented omission is the simulated-decoy toggle: no decoy generator is ported to
 * Android, so the row would control nothing (the wipe treats `SimulatedDecoy` as a labelled fallback).
 */
fun showAntiTheftSettingsPage() {
  ModalManager.start.showModal(settings = true, cardScreen = true) {
    ColumnWithScrollBar {
      AppBarTitle(generalGetString(MR.strings.at_page_title))
      PopopxAntiTheftPage()
      SectionBottomSpacer()
    }
  }
}

private data class AntiTheftRetainCandidate(val id: Long, val name: String)

@Composable
private fun PopopxAntiTheftPage() {
  val manager = PopopxDuressAuthManager.shared
  val motion = PopopxAntiTheftMotionGuard.shared
  val behavior = PopopxBehaviorGuard.shared
  val toast = LocalPopopxToast.current
  val scope = rememberCoroutineScope()

  var duressOn by remember { mutableStateOf(manager.duressEnabled) }
  var biometricsOn by remember { mutableStateOf(manager.biometricsEnabled) }
  var tenStrikeOn by remember { mutableStateOf(manager.wipeOnTenthFailure) }
  var configured by remember { mutableStateOf(manager.normalConfigured to manager.duressConfigured) }
  var mnemonicSet by remember { mutableStateOf(manager.mnemonicConfigured) }
  var retention by remember { mutableStateOf(manager.retentionStrategy) }
  var failedAttempts by remember { mutableStateOf(manager.failedAttemptCount) }
  var coolingSeconds by remember { mutableStateOf(manager.remainingLockoutSeconds) }
  var retainCandidates by remember { mutableStateOf<List<AntiTheftRetainCandidate>?>(null) }
  var retainLoaded by remember { mutableStateOf(false) }

  // The page exposes entry/duress codes and the recovery phrase; keep the window secure while it is open
  // even when the global screen-protection toggle is off, restoring the user's preference on exit.
  DisposableEffect(Unit) {
    val restore = chatModel.controller.appPrefs.privacyProtectScreen.get()
    platform.androidApplyScreenProtection(true)
    onDispose { platform.androidApplyScreenProtection(restore) }
  }

  // Resolved once: the sensor inventory does not change while this page is open.
  val biometricsAvailable = remember { manager.biometricsAvailable }

  fun sync() {
    manager.refreshConfiguration()
    configured = manager.normalConfigured to manager.duressConfigured
    mnemonicSet = manager.mnemonicConfigured
    duressOn = manager.duressEnabled
    biometricsOn = manager.biometricsEnabled
    tenStrikeOn = manager.wipeOnTenthFailure
    retention = manager.retentionStrategy
    failedAttempts = manager.failedAttemptCount
    coolingSeconds = manager.remainingLockoutSeconds
  }

  suspend fun loadRetainCandidates() {
    retainCandidates = try {
      chatModel.controller.listUsers(chatModel.currentUser.value?.remoteHostId).map {
        AntiTheftRetainCandidate(id = it.user.userId, name = it.user.displayName)
      }
    } catch (e: Exception) {
      // The iOS page merges a failed read into "loaded, empty": the sheet then shows its honest sentence
      // instead of retrying silently.
      emptyList()
    }
    retainLoaded = true
  }

  LaunchedEffect(Unit) {
    manager.refreshConfiguration()
    sync()
    loadRetainCandidates()
  }
  // The cooldown is a wall clock: re-read it while the page is visible, one tick per second.
  LaunchedEffect(Unit) {
    while (true) {
      delay(1000)
      coolingSeconds = manager.remainingLockoutSeconds
    }
  }

  val duressOffTitle = stringResource(MR.strings.at_duress_off_dialog_title)
  val duressOffMessage = stringResource(MR.strings.at_duress_off_dialog_message)
  val duressOffConfirm = stringResource(MR.strings.at_duress_off_dialog_confirm)
  val duressOffDone = stringResource(MR.strings.at_duress_off_done)
  val clearTitle = stringResource(MR.strings.at_clear_dialog_title)
  val clearMessage = stringResource(MR.strings.at_clear_dialog_message)
  val clearConfirm = stringResource(MR.strings.at_clear_dialog_confirm)
  val clearedToast = stringResource(MR.strings.at_duress_cleared)
  val lockNowDone = stringResource(MR.strings.at_lock_now_done)

  Column(
    Modifier.fillMaxWidth().padding(horizontal = PopopxSpace.m),
    verticalArrangement = Arrangement.spacedBy(PopopxSpace.l),
  ) {
    // MARK: master
    PopopxSection(title = stringResource(MR.strings.at_group_master), footnote = stringResource(MR.strings.at_master_footnote)) {
      PopopxToggleRow(
        title = stringResource(MR.strings.at_enabled_row),
        checked = motion.enabled,
        note = stringResource(if (motion.enabled) MR.strings.at_enabled_note_on else MR.strings.at_enabled_note_off),
        icon = MR.images.ic_secure_shield_lock,
        onCheckedChange = { motion.enabled = it },
      )
      PopopxDivider()
      PopopxToggleRow(
        title = stringResource(MR.strings.at_instant_bg_row),
        checked = motion.instantLockOnBackground,
        note = stringResource(MR.strings.at_instant_bg_note),
        icon = MR.images.ic_bedtime_moon,
        onCheckedChange = { motion.instantLockOnBackground = it },
      )
      PopopxDivider()
      PopopxToggleRow(
        title = stringResource(MR.strings.at_biometrics_row),
        checked = biometricsOn,
        enabled = biometricsAvailable,
        note = if (biometricsAvailable) {
          stringResource(
            MR.strings.at_biometrics_note_format,
            PopopxDuressAuthManager.MAX_BIOMETRIC_FAILURES_BEFORE_KEYPAD.toString(),
          )
        } else {
          stringResource(MR.strings.at_biometrics_note_unavailable)
        },
        icon = MR.images.ic_person_filled,
        onCheckedChange = {
          manager.biometricsEnabled = it
          biometricsOn = it
        },
      )
      PopopxDivider()
      Row(
        Modifier.fillMaxWidth().padding(vertical = PopopxSpace.xs),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Text(
          stringResource(MR.strings.at_lock_now_row),
          style = PopopxTypeScale.subheadline,
          modifier = Modifier.weight(1f),
        )
        AntiTheftInlineButton(stringResource(MR.strings.at_lock_now_button)) {
          PopopxAppLockState.lock(PopopxLockReason.Manual)
          toast.show(lockNowDone, PopopxToastTone.Success)
        }
      }
      AntiTheftNote(stringResource(MR.strings.at_lock_now_note))
    }

    // MARK: sensitivity
    PopopxSection(title = stringResource(MR.strings.at_group_sensitivity), footnote = stringResource(MR.strings.at_sensitivity_footnote)) {
      AntiTheftSegmentedRow(
        labels = PopopxMotionSensitivity.entries.map { sensitivityLabel(it) },
        selectedIndex = motion.sensitivity.ordinal,
      ) { index ->
        motion.sensitivity = PopopxMotionSensitivity.entries[index]
      }
      AntiTheftHeadline(stringResource(MR.strings.at_threshold_headline))
      AntiTheftNote(
        stringResource(
          MR.strings.at_threshold_spike_format,
          popopxFixed(motion.sensitivity.spikeG),
          popopxFixed(motion.sensitivity.spinOmega),
        )
      )
      AntiTheftHeadline(stringResource(MR.strings.at_precondition_headline))
      AntiTheftNote(
        stringResource(
          MR.strings.at_precondition_format,
          popopxFixed(PopopxMotionCriteria.SPIKE_RISE_G),
          popopxFixed(PopopxMotionCriteria.CALM_LOOKBACK),
          popopxFixed(PopopxMotionCriteria.CALM_LOWER_G, 2),
          popopxFixed(PopopxMotionCriteria.CALM_UPPER_G, 2),
        )
      )
      PopopxDivider()
      PopopxToggleRow(
        title = stringResource(MR.strings.at_behavior_row),
        checked = behavior.enabled,
        note = stringResource(MR.strings.at_behavior_note),
        icon = MR.images.ic_back_hand,
        onCheckedChange = { behavior.enabled = it },
      )
      PopopxDivider()
      Row(
        Modifier.fillMaxWidth().padding(top = PopopxSpace.xs),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Text(
          stringResource(MR.strings.at_angle_row),
          style = PopopxTypeScale.subheadline,
          modifier = Modifier.weight(1f),
        )
        Text(
          "${behavior.angleLimitDegrees.toInt()}\u00B0",
          style = PopopxTypeScale.metric,
          fontWeight = FontWeight.SemiBold,
          color = if (behavior.enabled) PopopxBrand else MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.disabled),
        )
      }
      Slider(
        value = behavior.angleLimitDegrees.toFloat(),
        onValueChange = { behavior.angleLimitDegrees = it.toDouble() },
        valueRange = PopopxBehaviorCriteria.MINIMUM_ANGLE_LIMIT_DEGREES.toFloat()..
          PopopxBehaviorCriteria.MAXIMUM_ANGLE_LIMIT_DEGREES.toFloat(),
        // Every integer degree: (max - min) - 1 intermediate stops for step = 1 degree.
        steps = (PopopxBehaviorCriteria.MAXIMUM_ANGLE_LIMIT_DEGREES - PopopxBehaviorCriteria.MINIMUM_ANGLE_LIMIT_DEGREES).toInt() - 1,
        enabled = behavior.enabled,
        colors = SliderDefaults.colors(
          thumbColor = PopopxBrand,
          activeTrackColor = PopopxBrand,
        ),
      )
      AntiTheftHeadline(stringResource(MR.strings.at_angle_headline))
      AntiTheftNote(
        stringResource(
          MR.strings.at_angle_format,
          popopxFixed(PopopxBehaviorCriteria.MINIMUM_SUSTAINED_SECONDS, 0),
          popopxFixed(PopopxBehaviorCriteria.IRREGULAR_TOUCH_WINDOW, 0),
          PopopxBehaviorCriteria.MINIMUM_IRREGULAR_TOUCHES.toString(),
        )
      )
    }

    // MARK: inactivity
    PopopxSection(title = stringResource(MR.strings.at_group_inactivity), footnote = stringResource(MR.strings.at_inactivity_footnote)) {
      PopopxPickerRow(
        label = stringResource(MR.strings.at_inactivity_row),
        value = timeoutLabel(motion.inactivityTimeout),
        icon = MR.images.ic_timer,
        onClick = {
          openTimeoutSheet(current = motion.inactivityTimeout) { motion.inactivityTimeout = it }
        },
      )
    }

    // MARK: duress codes
    PopopxSection(title = stringResource(MR.strings.at_group_duress), footnote = stringResource(MR.strings.at_duress_footnote)) {
      PopopxToggleRow(
        title = stringResource(MR.strings.at_duress_switch_row),
        checked = duressOn,
        note = stringResource(if (duressOn) MR.strings.at_duress_switch_note_on else MR.strings.at_duress_switch_note_off),
        icon = MR.images.ic_vpn_key_filled,
        onCheckedChange = { wanted ->
          if (!wanted && manager.duressConfigured) {
            // Off deletes the duress record inside the manager's setter: the switch must not move until the
            // dialog's confirm, or a cancel would leave disk and screen disagreeing.
            AlertManager.shared.showAlertDialog(
              title = duressOffTitle,
              text = duressOffMessage,
              confirmText = duressOffConfirm,
              destructive = true,
              onConfirm = {
                manager.duressEnabled = false
                sync()
                toast.show(duressOffDone, PopopxToastTone.Warning)
              },
              onDismiss = { },
            )
          } else {
            manager.duressEnabled = wanted
            sync()
          }
        },
      )
      PopopxDivider()
      PopopxPickerRow(
        label = stringResource(MR.strings.at_duress_setup_row),
        value = when {
          !configured.first -> stringResource(MR.strings.at_duress_status_none)
          !configured.second -> stringResource(MR.strings.at_duress_status_normal_only)
          else -> stringResource(MR.strings.at_duress_status_both)
        },
        icon = MR.images.ic_lock,
        onClick = { openPinSheet(manager = manager) { sync() } },
      )
      AntiTheftValueLine(
        stringResource(MR.strings.at_duress_state_headline),
        stringResource(if (configured.second) MR.strings.at_duress_state_set else MR.strings.at_duress_state_unset),
        valueColor = if (configured.second) PopopxSuccess else MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
      )
      PopopxDivider()
      AntiTheftDangerRow(
        text = stringResource(MR.strings.at_duress_clear_row),
        enabled = configured.first || configured.second,
      ) {
        AlertManager.shared.showAlertDialog(
          title = clearTitle,
          text = clearMessage,
          confirmText = clearConfirm,
          destructive = true,
          onConfirm = {
            manager.clearAllPins()
            sync()
            toast.show(clearedToast, PopopxToastTone.Warning)
          },
          onDismiss = { },
        )
      }
    }

    // MARK: mnemonic
    val faceIdOffered = biometricsOn && biometricsAvailable && !manager.keypadRequired
    PopopxSection(title = stringResource(MR.strings.at_group_mnemonic), footnote = stringResource(MR.strings.at_mnemonic_footnote)) {
      AntiTheftValueLine(
        stringResource(MR.strings.at_mnemonic_state_headline),
        stringResource(if (mnemonicSet) MR.strings.at_mnemonic_state_set else MR.strings.at_mnemonic_state_unset),
        valueColor = if (mnemonicSet) PopopxSuccess else MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
      )
      PopopxPickerRow(
        label = stringResource(MR.strings.at_mnemonic_row),
        value = when {
          !mnemonicSet -> stringResource(MR.strings.at_mnemonic_row_generate)
          faceIdOffered -> stringResource(MR.strings.at_mnemonic_row_reveal_either)
          else -> stringResource(MR.strings.at_mnemonic_row_reveal)
        },
        icon = MR.images.ic_article,
        onClick = {
          openMnemonicSheet(
            manager = manager,
            faceIdOffered = faceIdOffered,
            onChanged = { sync() },
          )
        },
      )
      if (mnemonicSet) {
        AntiTheftCallout(stringResource(MR.strings.at_mnemonic_consequence), danger = true)
      }
    }

    // MARK: lockout
    PopopxSection(title = stringResource(MR.strings.at_group_lockout), footnote = stringResource(MR.strings.at_lockout_footnote)) {
      AntiTheftValueLine(
        stringResource(MR.strings.at_lockout_strikes_headline),
        if (failedAttempts == 0) {
          stringResource(MR.strings.at_lockout_strikes_none)
        } else {
          stringResource(
            MR.strings.at_lockout_strikes_format,
            failedAttempts.toString(),
            manager.strikesUntilWipe.toString(),
          )
        },
      )
      AntiTheftValueLine(
        stringResource(MR.strings.at_lockout_cooling_headline),
        if (coolingSeconds > 0.0) {
          stringResource(MR.strings.at_lockout_cooling_format, popopxLockoutPhrase(coolingSeconds))
        } else {
          stringResource(MR.strings.at_lockout_cooling_idle)
        },
        valueColor = if (coolingSeconds > 0.0) PopopxDangerFill else MaterialTheme.colors.onSurface,
      )
      AntiTheftHeadline(stringResource(MR.strings.at_lockout_schedule_headline))
      val stepTexts = mutableListOf<String>()
      for (attempt in 5..8) {
        stepTexts.add(
          stringResource(
            MR.strings.at_lockout_step_format,
            attempt.toString(),
            popopxLockoutPhrase(PopopxLockoutSchedule.lockoutSeconds(attempt)),
          )
        )
      }
      AntiTheftNote(stringResource(MR.strings.at_lockout_schedule_format, stepTexts.joinToString(" \u00B7 ")))
      PopopxDivider()
      PopopxToggleRow(
        title = stringResource(MR.strings.at_lockout_ten_strike_row),
        checked = tenStrikeOn,
        note = stringResource(if (tenStrikeOn) MR.strings.at_lockout_ten_strike_note_on else MR.strings.at_lockout_ten_strike_note_off),
        icon = MR.images.ic_delete_forever_filled,
        onCheckedChange = {
          manager.wipeOnTenthFailure = it
          tenStrikeOn = it
        },
      )
      if (tenStrikeOn) {
        AntiTheftCallout(stringResource(MR.strings.at_lockout_ten_strike_warning), danger = true)
      }
    }

    // MARK: rebuild after self-destruct
    PopopxSection(title = stringResource(MR.strings.at_group_rebuild), footnote = stringResource(MR.strings.at_rebuild_footnote)) {
      AntiTheftValueLine(
        stringResource(MR.strings.at_rebuild_current_headline),
        retentionLabel(retention),
      )
      AntiTheftSegmentedRow(
        labels = listOf(
          stringResource(MR.strings.at_retention_keep),
          stringResource(MR.strings.at_retention_decoy),
          stringResource(MR.strings.at_retention_empty),
        ),
        selectedIndex = retention.segmentIndex,
      ) { index ->
        if (index != retention.segmentIndex) {
          manager.retentionStrategy = PopopxDuressRetentionStrategy.fromSegmentIndex(index)
          retention = manager.retentionStrategy
        }
      }
      if (retention.isRetainExisting) {
        val retained = retention as? PopopxDuressRetentionStrategy.RetainExistingProfile
        PopopxPickerRow(
          label = stringResource(MR.strings.at_retain_row),
          value = retained?.displayName?.ifEmpty { null } ?: stringResource(MR.strings.at_retain_unchosen),
          icon = MR.images.ic_person_filled,
          onClick = {
            scope.launch {
              if (!retainLoaded) loadRetainCandidates()
              openRetainSheet(
                candidates = retainCandidates.orEmpty(),
                current = manager.retentionStrategy,
              ) { picked ->
                manager.retentionStrategy =
                  PopopxDuressRetentionStrategy.RetainExistingProfile(picked.id, picked.name)
                retention = manager.retentionStrategy
              }
            }
          },
        )
        if (retainLoaded && (retainCandidates?.size ?: 0) < 2) {
          AntiTheftCallout(
            stringResource(MR.strings.at_retain_foolproof_headline) + "\n" +
              stringResource(MR.strings.at_retain_foolproof_note),
            danger = true,
          )
        }
      } else {
        AntiTheftNote(stringResource(retentionNote(retention)))
      }
    }

    // MARK: drill
    PopopxSection(title = stringResource(MR.strings.at_group_drill), footnote = stringResource(MR.strings.at_drill_footnote)) {
      PopopxPickerRow(
        label = stringResource(MR.strings.at_drill_row),
        value = stringResource(MR.strings.at_drill_open_hint),
        icon = MR.images.ic_play_arrow_filled,
        onClick = { showAntiTheftDrillPage() },
      )
    }

    // MARK: limits
    PopopxSection(title = stringResource(MR.strings.at_group_risk)) {
      Icon(
        painterResource(MR.images.ic_warning_filled),
        null,
        Modifier.size(PopopxSize.iconL),
        tint = PopopxDangerFill,
      )
      Spacer(Modifier.height(PopopxSpace.xs))
      AntiTheftNote(stringResource(MR.strings.at_risk_irreversible), color = PopopxDangerFill)
      Spacer(Modifier.height(PopopxSpace.s))
      AntiTheftNote(stringResource(MR.strings.at_risk_forensics))
      Spacer(Modifier.height(PopopxSpace.s))
      AntiTheftNote(stringResource(MR.strings.at_risk_false_positive))
    }
  }
}

// MARK: - sheets and dialogs

private fun openPinSheet(manager: PopopxDuressAuthManager, onClosed: () -> Unit) {
  manager.refreshConfiguration()
  ModalManager.fullscreen.showCustomModal { close ->
    ModalView(close = { close(); onClosed() }, cardScreen = true) {
      AntiTheftPinSheet(manager = manager, dismiss = { close(); onClosed() })
    }
  }
}

private fun openTimeoutSheet(current: PopopxInactivityTimeout, onPicked: (PopopxInactivityTimeout) -> Unit) {
  ModalManager.fullscreen.showCustomModal { close ->
    ModalView(close = close, cardScreen = true) {
      AntiTheftTimeoutSheet(current = current, onPicked = { picked ->
        onPicked(picked)
        close()
      })
    }
  }
}

private fun openMnemonicSheet(
  manager: PopopxDuressAuthManager,
  faceIdOffered: Boolean,
  onChanged: () -> Unit,
) {
  ModalManager.fullscreen.showCustomModal { close ->
    ModalView(close = close, cardScreen = true) {
      AntiTheftMnemonicSheet(
        manager = manager,
        faceIdOffered = faceIdOffered,
        onChanged = onChanged,
        dismiss = { close(); onChanged() },
      )
    }
  }
}

private fun openRetainSheet(
  candidates: List<AntiTheftRetainCandidate>,
  current: PopopxDuressRetentionStrategy,
  onPicked: (AntiTheftRetainCandidate) -> Unit,
) {
  ModalManager.fullscreen.showCustomModal { close ->
    ModalView(close = close, cardScreen = true) {
      AntiTheftRetainSheet(candidates = candidates, current = current, onPicked = { picked ->
        onPicked(picked)
        close()
      })
    }
  }
}

@Composable
private fun AntiTheftPinSheet(
  manager: PopopxDuressAuthManager,
  dismiss: () -> Unit,
) {
  val toast = LocalPopopxToast.current
  val nativeEntry = remember { manager.nativeEntryPasswordActive() }
  val ghostSd = remember { !nativeEntry && manager.nativeSelfDestructGhostActive() }

  var normal by rememberSaveable { mutableStateOf("") }
  var normalConfirm by rememberSaveable { mutableStateOf("") }
  var duressPin by rememberSaveable { mutableStateOf("") }
  var duressConfirm by rememberSaveable { mutableStateOf("") }
  var native by rememberSaveable { mutableStateOf("") }
  var nativeSd by rememberSaveable { mutableStateOf("") }
  var feedback by remember { mutableStateOf<String?>(null) }
  var busy by remember { mutableStateOf(false) }

  val writtenText = stringResource(MR.strings.at_pin_toast_written)
  val rejectedText = stringResource(MR.strings.at_pin_toast_rejected)
  val unexpectedText = stringResource(MR.strings.at_pin_unexpected_failure)
  val commitTitle = stringResource(MR.strings.at_commit_dialog_title)
  val commitMessage = stringResource(MR.strings.at_commit_dialog_message)
  val commitConfirm = stringResource(MR.strings.at_commit_dialog_confirm)

  fun clearFields() {
    normal = ""
    normalConfirm = ""
    duressPin = ""
    duressConfirm = ""
    native = ""
    nativeSd = ""
  }

  // The button below stays tappable and every refusal names itself right above it. The greyed-out primary button
  // was the 2026-12-12 device report: tapping it did nothing and nothing said why. The manager re-checks the same
  // gates (setBothPins), this copy exists so the sheet can answer without a round trip through the store.
  fun validatePins(): String? = when {
    !manager.duressEnabled -> popopxDuressSetupErrorMessage(PopopxDuressSetupError.Kind.DuressSwitchOff)
    !PopopxDuressAuthManager.isValidPin(normal) -> popopxDuressSetupErrorMessage(PopopxDuressSetupError.Kind.MalformedPin)
    normal != normalConfirm -> popopxDuressSetupErrorMessage(PopopxDuressSetupError.Kind.PinConfirmMismatch)
    !PopopxDuressAuthManager.isValidPin(duressPin) -> popopxDuressSetupErrorMessage(PopopxDuressSetupError.Kind.MalformedPin)
    duressPin != duressConfirm -> popopxDuressSetupErrorMessage(PopopxDuressSetupError.Kind.PinConfirmMismatch)
    normal == duressPin -> popopxDuressSetupErrorMessage(PopopxDuressSetupError.Kind.PinsMustDiffer)
    nativeEntry && native.length !in 4..16 -> popopxDuressSetupErrorMessage(PopopxDuressSetupError.Kind.NativePasscodeRequired)
    else -> null
  }

  fun writePins() {
    if (busy) return
    busy = true
    feedback = null
    withLongRunningApi {
      try {
        // One entry, every gate before the first write: the previous split call (normal, then duress) replaced
        // the entry code before learning the duress switch was off, and the refusal it then raised read as
        // "nothing happened" while the entry code had in fact changed.
        manager.setBothPins(
          normalFirst = normal,
          normalConfirm = normalConfirm,
          duressFirst = duressPin,
          duressConfirm = duressConfirm,
          nativePasscode = if (nativeEntry) native.ifEmpty { null } else null,
          nativeSelfDestructCode = if (ghostSd) nativeSd.ifEmpty { null } else null,
        )
        manager.refreshConfiguration()
        clearFields()
        busy = false
        toast.show(writtenText, PopopxToastTone.Success)
        // Success closes the sheet and the page's own sync pulls the new "set" states. The phrase that
        // setNormalPin may have generated in passing is reachable from the mnemonic row (view with the entry
        // code just written) — this sheet no longer parks the owner on a transcription page (iOS fix-round parity).
        dismiss()
      } catch (e: PopopxDuressSetupError) {
        feedback = popopxDuressSetupErrorMessage(e.kind)
        clearFields()
        busy = false
        toast.show(rejectedText, PopopxToastTone.Warning)
      } catch (e: Exception) {
        feedback = unexpectedText
        clearFields()
        busy = false
        toast.show(rejectedText, PopopxToastTone.Warning)
      }
    }
  }

  Column(
    Modifier
      .fillMaxSize()
      .padding(top = AppBarHeight * fontSizeSqrtMultiplier)
      .verticalScroll(rememberScrollState())
      .padding(horizontal = PopopxSpace.m)
      .padding(bottom = PopopxSpace.l),
    verticalArrangement = Arrangement.spacedBy(PopopxSpace.m),
  ) {
    AppBarTitle(
      stringResource(MR.strings.at_pin_sheet_title),
      withPadding = false,
      bottomPadding = PopopxSpace.xs,
    )
    Text(
      stringResource(MR.strings.at_pin_sheet_subtitle),
      style = PopopxTypeScale.subheadline,
      color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
    )
    if (nativeEntry) {
      AntiTheftHeadline(stringResource(MR.strings.at_pin_native_group))
      AntiTheftPinField(
        label = stringResource(MR.strings.at_pin_native_label),
        placeholder = stringResource(MR.strings.at_pin_native_prompt),
        value = native,
        numeric = false,
        maxLength = 16,
        enabled = !busy,
      ) { native = it }
      AntiTheftCallout(stringResource(MR.strings.at_pin_native_footnote), danger = true)
    }
    if (ghostSd) {
      AntiTheftHeadline(stringResource(MR.strings.at_pin_native_sd_group))
      AntiTheftPinField(
        label = stringResource(MR.strings.at_pin_native_sd_label),
        placeholder = stringResource(MR.strings.at_pin_native_prompt),
        value = nativeSd,
        numeric = false,
        maxLength = 16,
        enabled = !busy,
      ) { nativeSd = it }
      AntiTheftCallout(stringResource(MR.strings.at_pin_native_sd_footnote), danger = true)
    }

    AntiTheftHeadline(stringResource(MR.strings.at_pin_group_normal))
    AntiTheftPinField(
      label = stringResource(MR.strings.at_pin_normal_label),
      placeholder = stringResource(MR.strings.at_pin_prompt),
      value = normal,
      enabled = !busy,
    ) { normal = it }
    AntiTheftPinField(
      label = stringResource(MR.strings.at_pin_normal_confirm_label),
      placeholder = stringResource(MR.strings.at_pin_prompt),
      value = normalConfirm,
      enabled = !busy,
    ) { normalConfirm = it }
    AntiTheftPinStateLine(normal, normalConfirm)
    AntiTheftNote(stringResource(MR.strings.at_pin_normal_footnote))

    AntiTheftHeadline(stringResource(MR.strings.at_pin_group_duress))
    AntiTheftPinField(
      label = stringResource(MR.strings.at_pin_duress_label),
      placeholder = stringResource(MR.strings.at_pin_prompt),
      value = duressPin,
      enabled = !busy,
    ) { duressPin = it }
    AntiTheftPinField(
      label = stringResource(MR.strings.at_pin_duress_confirm_label),
      placeholder = stringResource(MR.strings.at_pin_prompt),
      value = duressConfirm,
      enabled = !busy,
    ) { duressConfirm = it }
    AntiTheftPinStateLine(duressPin, duressConfirm)
    AntiTheftNote(stringResource(MR.strings.at_pin_duress_footnote))

    AntiTheftCallout(stringResource(MR.strings.at_pin_irreversible_note), danger = true)
    if (feedback != null) {
      // Directly above the button, in the page's warning shape: the reason must be where the tap happened.
      AntiTheftCallout(feedback!!, danger = true)
    }
    PopopxPrimaryButton(
      text = stringResource(MR.strings.at_pin_write_button),
      enabled = !busy,
      onClick = {
        val problem = validatePins()
        if (problem != null) {
          feedback = problem
          toast.show(rejectedText, PopopxToastTone.Warning)
        } else {
          AlertManager.shared.showAlertDialog(
            title = commitTitle,
            text = commitMessage,
            confirmText = commitConfirm,
            destructive = true,
            onConfirm = { writePins() },
            onDismiss = { },
          )
        }
      },
    )
  }
}

@Composable
private fun AntiTheftTimeoutSheet(
  current: PopopxInactivityTimeout,
  onPicked: (PopopxInactivityTimeout) -> Unit,
) {
  Column(
    Modifier
      .fillMaxSize()
      .padding(top = AppBarHeight * fontSizeSqrtMultiplier)
      .verticalScroll(rememberScrollState())
      .padding(horizontal = PopopxSpace.m)
      .padding(bottom = PopopxSpace.l),
    verticalArrangement = Arrangement.spacedBy(PopopxSpace.m),
  ) {
    AppBarTitle(
      stringResource(MR.strings.at_timeout_sheet_title),
      withPadding = false,
      bottomPadding = PopopxSpace.xs,
    )
    Text(
      stringResource(MR.strings.at_timeout_sheet_subtitle),
      style = PopopxTypeScale.subheadline,
      color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
    )
    PopopxCard {
      PopopxInactivityTimeout.entries.forEachIndexed { index, timeout ->
        if (index > 0) PopopxDivider()
        AntiTheftRadioRow(
          title = timeoutLabel(timeout),
          note = timeoutNote(timeout),
          selected = current == timeout,
        ) { onPicked(timeout) }
      }
    }
  }
}

@Composable
private fun AntiTheftMnemonicSheet(
  manager: PopopxDuressAuthManager,
  faceIdOffered: Boolean,
  onChanged: () -> Unit,
  dismiss: () -> Unit,
) {
  val toast = LocalPopopxToast.current
  val clipboard = LocalClipboardManager.current
  var configured by remember { mutableStateOf(manager.mnemonicConfigured) }
  var words by remember { mutableStateOf<List<String>>(emptyList()) }
  var unlockPin by rememberSaveable { mutableStateOf("") }
  var feedback by remember { mutableStateOf<String?>(null) }
  var busy by remember { mutableStateOf(false) }

  val toastShown = stringResource(MR.strings.at_mnemonic_toast_shown)
  val toastRejected = stringResource(MR.strings.at_mnemonic_toast_rejected)
  val regenRejectedToast = stringResource(MR.strings.at_mnemonic_regen_toast_rejected)
  val toastGenerated = stringResource(MR.strings.at_mnemonic_toast_generated)
  val unexpectedRead = stringResource(MR.strings.at_mnemonic_unexpected_failure)
  val unexpectedRegen = stringResource(MR.strings.at_mnemonic_regen_unexpected_failure)
  val generateFailed = stringResource(MR.strings.at_mnemonic_generate_failed)
  val faceReason = stringResource(MR.strings.at_mnemonic_sheet_face_id_reason)
  val regenFaceReason = stringResource(MR.strings.at_mnemonic_regen_face_id_reason)
  val regenTitle = stringResource(MR.strings.at_mnemonic_regen_title)
  val regenMessage = stringResource(MR.strings.at_mnemonic_regen_message)
  val regenConfirm = stringResource(MR.strings.at_mnemonic_regen_confirm)
  val copiedText = stringResource(MR.strings.copied)

  val pinValid = PopopxDuressAuthManager.isValidPin(unlockPin)
  val door = when {
    pinValid -> MnemonicDoor.ENTRY_PIN
    faceIdOffered -> MnemonicDoor.BIOMETRIC
    else -> MnemonicDoor.UNAVAILABLE
  }

  fun reveal() {
    val pin = unlockPin
    // iOS clears the field on every attempt, success and failure alike.
    unlockPin = ""
    words = emptyList()
    feedback = null
    busy = true
    withLongRunningApi {
      try {
        words = manager.revealMnemonic(pin)
        toast.show(toastShown, PopopxToastTone.Success)
      } catch (e: PopopxDuressSetupError) {
        feedback = popopxDuressSetupErrorMessage(e.kind)
        toast.show(toastRejected, PopopxToastTone.Warning)
      } catch (e: Exception) {
        feedback = unexpectedRead
        toast.show(toastRejected, PopopxToastTone.Warning)
      }
      busy = false
    }
  }

  fun revealBiometric() {
    words = emptyList()
    feedback = null
    busy = true
    withLongRunningApi {
      try {
        words = manager.revealMnemonicWithBiometrics(faceReason)
        toast.show(toastShown, PopopxToastTone.Success)
      } catch (e: PopopxDuressSetupError) {
        feedback = popopxDuressSetupErrorMessage(e.kind)
        toast.show(toastRejected, PopopxToastTone.Warning)
      } catch (e: Exception) {
        feedback = unexpectedRead
        toast.show(toastRejected, PopopxToastTone.Warning)
      }
      busy = false
    }
  }

  fun regenerate() {
    if (busy) return
    busy = true
    feedback = null
    words = emptyList()
    withLongRunningApi {
      val generated = try {
        manager.generateMnemonic()
      } catch (e: Exception) {
        null
      }
      if (generated != null) {
        words = generated
        toast.show(toastGenerated, PopopxToastTone.Success)
      } else {
        feedback = generateFailed
        toast.show(regenRejectedToast, PopopxToastTone.Warning)
      }
      manager.refreshConfiguration()
      configured = manager.mnemonicConfigured
      onChanged()
      busy = false
    }
  }

  fun requestRegenerate() {
    if (busy) return
    if (!configured) {
      regenerate()
      return
    }
    val pin = unlockPin
    val usePin = PopopxDuressAuthManager.isValidPin(pin)
    if (!usePin && !faceIdOffered) return
    if (usePin) unlockPin = ""
    busy = true
    feedback = null
    withLongRunningApi {
      try {
        // Identity first, destructive confirm second — iOS's order, so the tap on the dialog is the last gate.
        if (usePin) manager.verifyEntryPin(pin) else manager.verifyIdentityWithBiometrics(regenFaceReason)
        busy = false
        AlertManager.shared.showAlertDialog(
          title = regenTitle,
          text = regenMessage,
          confirmText = regenConfirm,
          destructive = true,
          onConfirm = { regenerate() },
          onDismiss = { },
        )
      } catch (e: PopopxDuressSetupError) {
        feedback = popopxDuressSetupErrorMessage(e.kind)
        busy = false
        toast.show(regenRejectedToast, PopopxToastTone.Warning)
      } catch (e: Exception) {
        feedback = unexpectedRegen
        busy = false
        toast.show(regenRejectedToast, PopopxToastTone.Warning)
      }
    }
  }

  // Opening the row whose tail reads 「立即生成」 is the whole ask — generate on entry so the tap lands on the
  // words instead of a second button. The row used to be disabled until an entry code existed, which is the
  // 2026-12-12 report: it answered with nothing at all, and an entry code is not a precondition of a phrase.
  LaunchedEffect(Unit) {
    if (!manager.mnemonicConfigured) regenerate()
  }

  val regenLabel = when {
    !configured -> stringResource(MR.strings.at_mnemonic_sheet_generate)
    door == MnemonicDoor.ENTRY_PIN -> stringResource(MR.strings.at_mnemonic_sheet_regenerate_verified)
    door == MnemonicDoor.BIOMETRIC -> stringResource(MR.strings.at_mnemonic_sheet_regenerate_face_id)
    else -> stringResource(MR.strings.at_mnemonic_sheet_regenerate)
  }
  val regenEnabled = !busy && (!configured || door != MnemonicDoor.UNAVAILABLE)

  Column(
    Modifier
      .fillMaxSize()
      .padding(top = AppBarHeight * fontSizeSqrtMultiplier)
      .verticalScroll(rememberScrollState())
      .padding(horizontal = PopopxSpace.m)
      .padding(bottom = PopopxSpace.l),
    verticalArrangement = Arrangement.spacedBy(PopopxSpace.m),
  ) {
    AppBarTitle(
      stringResource(MR.strings.at_mnemonic_sheet_title),
      withPadding = false,
      bottomPadding = PopopxSpace.xs,
    )
    Text(
      stringResource(
        when {
          !configured -> MR.strings.at_mnemonic_sheet_hint_none
          faceIdOffered -> MR.strings.at_mnemonic_sheet_hint_have_biometric
          else -> MR.strings.at_mnemonic_sheet_hint_have
        }
      ),
      style = PopopxTypeScale.subheadline,
      color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
    )
    if (words.isNotEmpty()) {
      AntiTheftHeadline(stringResource(MR.strings.at_mnemonic_sheet_group))
      AntiTheftMnemonicGrid(words)
    }
    if (configured && words.isEmpty()) {
      AntiTheftHeadline(stringResource(MR.strings.at_mnemonic_sheet_group))
      AntiTheftPinField(
        label = stringResource(MR.strings.at_mnemonic_sheet_pin_label),
        placeholder = stringResource(MR.strings.at_pin_prompt),
        value = unlockPin,
        enabled = !busy,
      ) { unlockPin = it }
      Row(horizontalArrangement = Arrangement.spacedBy(PopopxSpace.s)) {
        PopopxPrimaryButton(
          text = stringResource(MR.strings.at_mnemonic_sheet_reveal),
          enabled = pinValid && !busy,
          modifier = Modifier.weight(1f),
          onClick = { reveal() },
        )
        if (faceIdOffered) {
          PopopxSecondaryButton(
            text = stringResource(MR.strings.at_mnemonic_sheet_reveal_face_id),
            enabled = !busy,
            modifier = Modifier.weight(1f),
            onClick = { revealBiometric() },
          )
        }
      }
    }
    if (words.isNotEmpty()) {
      Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(PopopxSpace.s),
      ) {
        PopopxSecondaryButton(
          text = stringResource(MR.strings.copy_verb),
          icon = MR.images.ic_content_copy,
          enabled = !busy,
          modifier = Modifier.weight(1f),
          onClick = {
            clipboard.setText(AnnotatedString(words.joinToString(" ")))
            toast.show(copiedText, PopopxToastTone.Success)
          },
        )
        PopopxSecondaryButton(
          text = stringResource(MR.strings.at_mnemonic_sheet_hide),
          enabled = !busy,
          modifier = Modifier.weight(1f),
          onClick = {
            words = emptyList()
            feedback = null
          },
        )
      }
    }
    if (feedback != null) {
      Text(
        feedback!!,
        style = PopopxTypeScale.subheadline,
        color = PopopxDangerFill,
      )
    }
    PopopxPrimaryButton(
      text = regenLabel,
      icon = if (configured) MR.images.ic_refresh else MR.images.ic_note_add,
      enabled = regenEnabled,
      onClick = { requestRegenerate() },
    )
    if (words.isNotEmpty()) {
      AntiTheftCallout(stringResource(MR.strings.at_mnemonic_sheet_paper_note), danger = true)
    }
    AntiTheftNote(stringResource(MR.strings.at_mnemonic_sheet_footnote))
    if (configured) {
      AntiTheftHeadline(stringResource(MR.strings.at_mnemonic_sheet_why_group))
      AntiTheftNote(stringResource(MR.strings.at_mnemonic_sheet_why_no_count))
    }
  }
}

private enum class MnemonicDoor { ENTRY_PIN, BIOMETRIC, UNAVAILABLE }

@Composable
private fun AntiTheftRetainSheet(
  candidates: List<AntiTheftRetainCandidate>,
  current: PopopxDuressRetentionStrategy,
  onPicked: (AntiTheftRetainCandidate) -> Unit,
) {
  val selectedId = (current as? PopopxDuressRetentionStrategy.RetainExistingProfile)?.profileId
  Column(
    Modifier
      .fillMaxSize()
      .padding(top = AppBarHeight * fontSizeSqrtMultiplier)
      .verticalScroll(rememberScrollState())
      .padding(horizontal = PopopxSpace.m)
      .padding(bottom = PopopxSpace.l),
    verticalArrangement = Arrangement.spacedBy(PopopxSpace.m),
  ) {
    AppBarTitle(
      stringResource(MR.strings.at_retain_sheet_title),
      withPadding = false,
      bottomPadding = PopopxSpace.xs,
    )
    Text(
      stringResource(MR.strings.at_retain_sheet_subtitle),
      style = PopopxTypeScale.subheadline,
      color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
    )
    if (candidates.isEmpty()) {
      AntiTheftNote(stringResource(MR.strings.at_retain_sheet_empty))
    } else {
      PopopxCard {
        candidates.forEachIndexed { index, candidate ->
          if (index > 0) PopopxDivider()
          AntiTheftRadioRow(
            title = candidate.name,
            note = null,
            selected = selectedId == candidate.id,
          ) { onPicked(candidate) }
        }
      }
    }
  }
}

// MARK: - shared atoms

@Composable
private fun sensitivityLabel(sensitivity: PopopxMotionSensitivity): String = stringResource(
  when (sensitivity) {
    PopopxMotionSensitivity.Low -> MR.strings.at_sensitivity_less
    PopopxMotionSensitivity.Medium -> MR.strings.at_sensitivity_standard
    PopopxMotionSensitivity.High -> MR.strings.at_sensitivity_more
  }
)

@Composable
private fun timeoutLabel(timeout: PopopxInactivityTimeout): String = stringResource(
  when (timeout) {
    PopopxInactivityTimeout.OneMinute -> MR.strings.at_timeout_one
    PopopxInactivityTimeout.ThreeMinutes -> MR.strings.at_timeout_three
    PopopxInactivityTimeout.FiveMinutes -> MR.strings.at_timeout_five
    PopopxInactivityTimeout.FifteenMinutes -> MR.strings.at_timeout_fifteen
    PopopxInactivityTimeout.Never -> MR.strings.at_timeout_never
  }
)

@Composable
private fun timeoutNote(timeout: PopopxInactivityTimeout): String = stringResource(
  when (timeout) {
    PopopxInactivityTimeout.OneMinute -> MR.strings.at_timeout_note_one
    PopopxInactivityTimeout.ThreeMinutes -> MR.strings.at_timeout_note_three
    PopopxInactivityTimeout.FiveMinutes -> MR.strings.at_timeout_note_five
    PopopxInactivityTimeout.FifteenMinutes -> MR.strings.at_timeout_note_fifteen
    PopopxInactivityTimeout.Never -> MR.strings.at_timeout_note_never
  }
)

@Composable
private fun retentionLabel(strategy: PopopxDuressRetentionStrategy): String = stringResource(
  when (strategy) {
    is PopopxDuressRetentionStrategy.RetainExistingProfile -> MR.strings.at_retention_keep
    PopopxDuressRetentionStrategy.SimulatedDecoy -> MR.strings.at_retention_decoy
    PopopxDuressRetentionStrategy.EmptyProfile -> MR.strings.at_retention_empty
  }
)

@Composable
private fun retentionNote(strategy: PopopxDuressRetentionStrategy): StringResource = when (strategy) {
  is PopopxDuressRetentionStrategy.RetainExistingProfile -> MR.strings.at_retention_note_retain
  PopopxDuressRetentionStrategy.SimulatedDecoy -> MR.strings.at_retention_note_decoy
  PopopxDuressRetentionStrategy.EmptyProfile -> MR.strings.at_retention_note_empty
}

@Composable
private fun AntiTheftHeadline(text: String) {
  Text(
    text,
    style = PopopxTypeScale.overline,
    color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
    modifier = Modifier.padding(top = PopopxSpace.xs),
  )
}

@Composable
private fun AntiTheftNote(
  text: String,
  color: Color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
) {
  Text(text, style = PopopxTypeScale.caption, color = color)
}

@Composable
private fun AntiTheftValueLine(
  label: String,
  value: String,
  valueColor: Color = MaterialTheme.colors.onSurface,
) {
  Row(
    Modifier.fillMaxWidth().padding(vertical = PopopxSpace.xxs),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Text(
      label,
      style = PopopxTypeScale.subheadline,
      color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
      modifier = Modifier.weight(1f),
    )
    Text(
      value,
      style = PopopxTypeScale.subheadline,
      fontWeight = FontWeight.Medium,
      color = valueColor,
      textAlign = TextAlign.End,
      modifier = Modifier.padding(start = PopopxSpace.s),
    )
  }
}

@Composable
private fun AntiTheftCallout(text: String, danger: Boolean = false) {
  val ink = if (danger) PopopxDangerFill else PopopxBrand
  Row(
    Modifier
      .fillMaxWidth()
      .clip(RoundedCornerShape(PopopxRadiusChip))
      .background(ink.copy(alpha = PopopxAlpha.wash))
      .padding(horizontal = PopopxSpace.s, vertical = PopopxSpace.xs),
  ) {
    Icon(
      painterResource(if (danger) MR.images.ic_warning_filled else MR.images.ic_secure_shield_lock),
      null,
      Modifier.size(PopopxSize.iconS),
      tint = ink,
    )
    Spacer(Modifier.width(PopopxSpace.xs))
    Text(
      text,
      style = PopopxTypeScale.caption,
      color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
    )
  }
}

@Composable
private fun AntiTheftSegmentedRow(
  labels: List<String>,
  selectedIndex: Int,
  onSelect: (Int) -> Unit,
) {
  Row(
    Modifier
      .fillMaxWidth()
      .clip(RoundedCornerShape(PopopxRadiusControl))
      .background(PopopxFieldSurface)
      .padding(PopopxSpace.xxs),
    horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xxs),
  ) {
    labels.forEachIndexed { index, label ->
      val selected = index == selectedIndex
      Box(
        Modifier
          .weight(1f)
          .clip(RoundedCornerShape(PopopxRadiusChip))
          .background(if (selected) MaterialTheme.colors.surface else Color.Transparent)
          .clickable { onSelect(index) }
          .padding(vertical = PopopxSpace.xs),
        contentAlignment = Alignment.Center,
      ) {
        Text(
          label,
          style = PopopxTypeScale.caption,
          fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
          color = if (selected) {
            MaterialTheme.colors.onSurface
          } else {
            MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary)
          },
          maxLines = 1,
        )
      }
    }
  }
}

@Composable
private fun AntiTheftRadioRow(
  title: String,
  note: String?,
  selected: Boolean,
  onClick: () -> Unit,
) {
  Row(
    Modifier
      .fillMaxWidth()
      .clickable(onClickLabel = title) { onClick() }
      .padding(vertical = PopopxSpace.xs),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Column(Modifier.weight(1f)) {
      Text(title, style = PopopxTypeScale.subheadline)
      if (note != null) {
        Text(
          note,
          style = PopopxTypeScale.caption,
          color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
          modifier = Modifier.padding(top = 2.dp),
        )
      }
    }
    Spacer(Modifier.width(PopopxSpace.s))
    Icon(
      painterResource(if (selected) MR.images.ic_check_circle_filled else MR.images.ic_circle),
      null,
      Modifier.size(PopopxSize.iconL),
      tint = if (selected) PopopxBrand else PopopxLabelHint,
    )
  }
}

@Composable
private fun AntiTheftDangerRow(text: String, enabled: Boolean, onClick: () -> Unit) {
  Text(
    text,
    style = PopopxTypeScale.callout,
    color = PopopxDangerFill.copy(alpha = if (enabled) 1f else PopopxAlpha.disabled),
    modifier = Modifier
      .fillMaxWidth()
      .clickable(enabled = enabled) { onClick() }
      .padding(vertical = PopopxSpace.s),
  )
}

@Composable
private fun AntiTheftInlineButton(text: String, onClick: () -> Unit) {
  PopopxPressable(onClick = onClick, haptic = true) {
    Text(
      text,
      style = PopopxTypeScale.subheadline,
      fontWeight = FontWeight.SemiBold,
      color = PopopxBrand,
      modifier = Modifier
        .clip(RoundedCornerShape(PopopxRadiusChip))
        .background(PopopxBrand.copy(alpha = PopopxAlpha.wash))
        .padding(horizontal = PopopxSpace.m, vertical = PopopxSpace.xs),
    )
  }
}

@Composable
private fun AntiTheftPinField(
  label: String,
  placeholder: String,
  value: String,
  enabled: Boolean = true,
  numeric: Boolean = true,
  maxLength: Int = PopopxDuressAuthManager.PIN_LENGTH,
  onValueChange: (String) -> Unit,
) {
  OutlinedTextField(
    value = value,
    onValueChange = { raw ->
      onValueChange(
        if (numeric) raw.filter { it in '0'..'9' }.take(maxLength) else raw.take(maxLength)
      )
    },
    label = { Text(label) },
    placeholder = { Text(placeholder, style = PopopxTypeScale.caption) },
    singleLine = true,
    enabled = enabled,
    visualTransformation = if (numeric) PasswordVisualTransformation() else VisualTransformation.None,
    keyboardOptions = KeyboardOptions(
      keyboardType = if (numeric) KeyboardType.NumberPassword else KeyboardType.Password
    ),
    modifier = Modifier.fillMaxWidth(),
  )
}

@Composable
private fun AntiTheftPinStateLine(first: String, second: String) {
  val valid = PopopxDuressAuthManager.isValidPin(first)
  val matched = valid && first == second
  val icon = when {
    first.isEmpty() -> MR.images.ic_circle
    matched -> MR.images.ic_check_circle_filled
    else -> MR.images.ic_cancel_filled
  }
  val ink = when {
    first.isEmpty() -> PopopxLabelHint
    matched -> PopopxSuccess
    else -> PopopxDangerFill
  }
  val sentence = when {
    first.isEmpty() -> stringResource(
      MR.strings.at_pin_state_empty_format,
      PopopxDuressAuthManager.PIN_LENGTH.toString(),
    )
    !valid -> stringResource(
      MR.strings.at_pin_state_short_format,
      PopopxDuressAuthManager.PIN_LENGTH.toString(),
      first.length.toString(),
    )
    matched -> stringResource(MR.strings.at_pin_state_matched)
    else -> stringResource(MR.strings.at_pin_state_mismatched)
  }
  Row(verticalAlignment = Alignment.CenterVertically) {
    Icon(painterResource(icon), null, Modifier.size(PopopxSize.iconS), tint = ink)
    Spacer(Modifier.width(PopopxSpace.xxs))
    Text(
      sentence,
      style = PopopxTypeScale.caption,
      color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
    )
  }
}

@Composable
private fun AntiTheftMnemonicGrid(words: List<String>) {
  val label = stringResource(MR.strings.at_mnemonic_grid_label)
  Column(
    Modifier
      .fillMaxWidth()
      .semantics { contentDescription = label },
    verticalArrangement = Arrangement.spacedBy(PopopxSpace.xs),
  ) {
    for (row in 0 until (words.size + 1) / 2) {
      Row(horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xs)) {
        for (column in 0..1) {
          val index = row * 2 + column
          if (index < words.size) {
            Row(
              Modifier
                .weight(1f)
                .clip(RoundedCornerShape(PopopxRadiusChip))
                .background(PopopxFieldSurface)
                .padding(horizontal = PopopxSpace.xs, vertical = PopopxSpace.xxs),
              verticalAlignment = Alignment.CenterVertically,
            ) {
              Text(
                (index + 1).toString(),
                style = PopopxTypeScale.micro,
                color = PopopxLabelHint,
                textAlign = TextAlign.End,
                modifier = Modifier.width(18.dp),
              )
              Spacer(Modifier.width(PopopxSpace.xxs))
              Text(
                words[index],
                style = PopopxTypeScale.subheadline,
                fontWeight = FontWeight.Medium,
              )
            }
          } else {
            Spacer(Modifier.weight(1f))
          }
        }
      }
    }
  }
}

/** One decimal by default; commonMain has no `String.format`, and the thresholds are read aloud. */
internal fun popopxFixed(value: Double, digits: Int = 1): String {
  if (!value.isFinite()) return "0"
  val scale = when (digits) {
    0 -> 1L
    1 -> 10L
    2 -> 100L
    else -> 1000L
  }
  val scaled = kotlin.math.round(kotlin.math.abs(value) * scale).toLong()
  val sign = if (value < 0 && scaled != 0L) "-" else ""
  if (digits == 0) return "$sign${scaled / scale}"
  val fraction = (scaled % scale).toString().padStart(digits, '0')
  return "$sign${scaled / scale}.$fraction"
}
