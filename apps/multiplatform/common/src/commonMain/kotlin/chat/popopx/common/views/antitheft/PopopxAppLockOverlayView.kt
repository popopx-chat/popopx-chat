package chat.popopx.common.views.antitheft

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.MaterialTheme
import androidx.compose.material.OutlinedTextField
import androidx.compose.material.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import chat.popopx.common.antitheft.PopopxAntiTheftMotionGuard
import chat.popopx.common.antitheft.PopopxAppLockState
import chat.popopx.common.antitheft.PopopxLockReason
import chat.popopx.common.duress.PopopxDuressAttempt
import chat.popopx.common.duress.PopopxDuressAuthManager
import chat.popopx.common.duress.PopopxDuressSetupError
import chat.popopx.common.views.helpers.generalGetString
import chat.popopx.common.views.helpers.popopxDuressSetupErrorMessage
import chat.popopx.common.views.helpers.withLongRunningApi
import chat.popopx.common.views.localauth.PopopxLockKeypad
import chat.popopx.common.views.localauth.PopopxLockPinDots
import chat.popopx.common.views.localauth.popopxLockoutPhrase
import chat.popopx.res.*
import dev.icerock.moko.resources.compose.stringResource
import kotlinx.coroutines.delay

/**
 * The app-wide lock panel — the Android port of `PopopxAppLockOverlayView.swift`'s model and panel.
 *
 * Mounted unconditionally as the topmost drawing sibling in `App.kt`'s outer Box, the way iOS mounts its overlay on
 * the topmost window container: alerts, call invitations and the link-device card all draw beneath it, so a sensor
 * that fires mid-dialog really covers the dialog. It draws nothing while the app is unlocked.
 *
 * The two derived flags carry the two questions, exactly as on iOS:
 * - `coversContent` (== `isLocked`) decides whether this composable exists at all;
 * - `showsLockUI` (== locked and not silently wiping) decides whether the panel or the breathing screen renders.
 * The duress silence exists so the wipe screen keeps breathing instead of showing any verdict — nothing on this
 * screen may separate the wiping code from the ordinary one.
 */
@Composable
fun PopopxAppLockOverlayHost() {
  if (PopopxAppLockState.coversContent || PopopxAppLockState.duressSilentFlow) {
    PopopxAppLockOverlay()
  }
}

private enum class Phase { Keypad, Breathing, MinimalUnlock, LockedOut, MnemonicReset }

@Composable
private fun PopopxAppLockOverlay() {
  val manager = PopopxDuressAuthManager.shared

  // The headline and the biometric key are frozen at begin(): a cooldown, a wrong code or a re-read of the
  // configuration may change everything else on screen, but the reason the phone locked must not flicker.
  var phase by remember { mutableStateOf(Phase.Keypad) }
  var headline by remember { mutableStateOf("") }
  var showsBiometricKey by remember { mutableStateOf(false) }
  // Not saveable on purpose: a half-typed passcode and a mnemonic phrase must not go into the Activity's saved
  // instance state (iOS keeps them in @State and scrubs the mnemonic before the await).
  var pin by remember { mutableStateOf("") }
  var hint by remember { mutableStateOf<String?>(null) }
  var lockoutRemaining by remember { mutableStateOf(0.0) }
  var mnemonicPhrase by remember { mutableStateOf("") }
  var mnemonicNewPin by remember { mutableStateOf("") }
  var mnemonicConfirmPin by remember { mutableStateOf("") }
  var mnemonicError by remember { mutableStateOf<String?>(null) }
  var busy by remember { mutableStateOf(false) }
  var biometricInFlight by remember { mutableStateOf(false) }

  fun completeUnlock() {
    // iOS's order (`PopopxAppLockOverlayView.swift:602-618`): clear the biometric debt *before* unlocking, then
    // unlock. `submit` deliberately does not pay that debt, so if this line is missing, a user who failed two
    // sheets stays on the keypad until the code is typed — forever, because nothing else resets it.
    manager.resetBiometricFailures()
    PopopxAppLockState.unlock()
    PopopxAntiTheftMotionGuard.shared.lockedDidChange()
    mnemonicPhrase = ""
    mnemonicNewPin = ""
    mnemonicConfirmPin = ""
    mnemonicError = null
    pin = ""
    hint = null
    busy = false
    biometricInFlight = false
    phase = Phase.Keypad
  }

  fun enterLockedOut(seconds: Double) {
    lockoutRemaining = seconds
    phase = Phase.LockedOut
    busy = false
    biometricInFlight = false
  }

  /** Every non-success answer after a submit or a biometric read, one place so the two roads cannot diverge. */
  fun finishWrong() {
    pin = ""
    hint = generalGetString(MR.strings.duress_lock_wrong)
    val remaining = manager.remainingLockoutSeconds
    if (remaining > 0.0) {
      enterLockedOut(remaining)
    } else {
      phase = Phase.Keypad
      busy = false
      biometricInFlight = false
    }
  }

  LaunchedEffect(Unit) {
    manager.refreshConfiguration()
    headline = when (PopopxAppLockState.reason) {
      PopopxLockReason.Snatch -> generalGetString(MR.strings.duress_reason_snatch)
      PopopxLockReason.FreeFall -> generalGetString(MR.strings.duress_reason_free_fall)
      PopopxLockReason.Behavior -> generalGetString(MR.strings.duress_reason_behavior)
      PopopxLockReason.Inactivity -> generalGetString(MR.strings.duress_reason_inactivity)
      PopopxLockReason.Background -> generalGetString(MR.strings.duress_reason_background)
      PopopxLockReason.Manual, null -> generalGetString(MR.strings.duress_lock_locked_title)
    }
    showsBiometricKey = manager.prefersBiometricUnlock
    // The cooldown is checked *first* (iOS's begin order): a lockout left over from the previous panel must not be
    // bypassable by the biometric prompt that a configuration check would otherwise arm.
    if (manager.isLockedOut) {
      enterLockedOut(manager.remainingLockoutSeconds)
    } else if (manager.normalConfigured) {
      phase = Phase.Keypad
      if (showsBiometricKey) {
        biometricInFlight = true
        try {
          when (val attempt = manager.requestBiometricUnlock()) {
            PopopxDuressAttempt.Unlocked -> completeUnlock()
            is PopopxDuressAttempt.LockedOut -> enterLockedOut(attempt.remainingSeconds)
            else -> {
              // Cancelled or refused reads count inside the manager; the key re-evaluates because two failures
              // force the keypad. No wrong-hint here: a cancelled sheet is not a mistyped code (iOS keeps the
              // same silence for the auto prompt).
              showsBiometricKey = manager.prefersBiometricUnlock
              biometricInFlight = false
            }
          }
        } catch (e: Exception) {
          showsBiometricKey = manager.prefersBiometricUnlock
          biometricInFlight = false
        }
        biometricInFlight = false
      }
    } else {
      phase = Phase.MinimalUnlock
    }
    PopopxAntiTheftMotionGuard.shared.lockedDidChange()
  }

  // The cooldown is a wall clock, so it is re-read while it says locked. Keyed on the phase only: the loop writes
  // the seconds, so keying on them would restart the effect every tick.
  LaunchedEffect(phase) {
    if (phase != Phase.LockedOut) return@LaunchedEffect
    while (manager.remainingLockoutSeconds > 0.0) {
      delay(1000)
      lockoutRemaining = manager.remainingLockoutSeconds
    }
    lockoutRemaining = 0.0
    hint = null
    manager.refreshConfiguration()
    showsBiometricKey = manager.prefersBiometricUnlock
    phase = if (manager.normalConfigured) Phase.Keypad else Phase.MinimalUnlock
  }

  fun submit() {
    if (!PopopxDuressAuthManager.isValidPin(pin) || busy) return
    busy = true
    hint = null
    phase = Phase.Breathing
    withLongRunningApi {
      when (val attempt = manager.submit(pin)) {
        PopopxDuressAttempt.Unlocked -> completeUnlock()
        PopopxDuressAttempt.Duress -> {
          // The wiping code. `submit` owns the whole erase-and-rebuild pipeline, so this surface does nothing but
          // finish the ordinary unlock — same sentence, same minimum flow, nothing on screen separates the two.
          completeUnlock()
        }
        PopopxDuressAttempt.Wrong -> {
          finishWrong()
        }
        is PopopxDuressAttempt.LockedOut -> enterLockedOut(attempt.remainingSeconds)
        PopopxDuressAttempt.NotConfigured -> {
          phase = Phase.MinimalUnlock
          busy = false
        }
      }
    }
  }

  fun askBiometrically() {
    if (busy || biometricInFlight) return
    biometricInFlight = true
    withLongRunningApi {
      try {
        when (val attempt = manager.requestBiometricUnlock()) {
          PopopxDuressAttempt.Unlocked -> completeUnlock()
          is PopopxDuressAttempt.LockedOut -> enterLockedOut(attempt.remainingSeconds)
          else -> {
            // Every other answer, including "this device has no biometric", ends at the keypad: the downgrade
            // never goes the other way. The cooldown is re-read because the refused prompt may have spent a strike.
            showsBiometricKey = manager.prefersBiometricUnlock
            finishWrong()
          }
        }
      } catch (e: Exception) {
        showsBiometricKey = manager.prefersBiometricUnlock
        finishWrong()
      }
      biometricInFlight = false
    }
  }

  fun submitMnemonic() {
    if (busy) return
    val phrase = mnemonicPhrase
    val newPin = mnemonicNewPin
    val confirmingPin = mnemonicConfirmPin
    // Scrub the plaintext *before* the await (iOS's discipline): the manager runs a KDF over the phrase and the
    // fields must not keep showing it while that happens.
    mnemonicPhrase = ""
    mnemonicNewPin = ""
    mnemonicConfirmPin = ""
    mnemonicError = null
    busy = true
    withLongRunningApi {
      try {
        manager.resetEntryPinWithMnemonic(phrase, newPin, confirmingPin)
        manager.refreshConfiguration()
        phase = Phase.Keypad
        completeUnlock()
      } catch (e: PopopxDuressSetupError) {
        mnemonicError = popopxDuressSetupErrorMessage(e.kind)
        // A refusal that spent the last strike flips straight to the cooldown instead of inviting a retry.
        if (manager.isLockedOut) enterLockedOut(manager.remainingLockoutSeconds) else busy = false
      } catch (e: Exception) {
        mnemonicError = generalGetString(MR.strings.duress_lock_mnemonic_failed)
        busy = false
      }
    }
  }

  val keypadLive = phase == Phase.Keypad && !busy && !biometricInFlight
  val keypadVisible = phase == Phase.Keypad || phase == Phase.Breathing
  val canOfferMnemonicReset = manager.mnemonicConfigured && manager.normalConfigured && !manager.isLockedOut
  val statusText = when {
    phase == Phase.Breathing -> generalGetString(MR.strings.duress_lock_unlocking)
    hint != null -> hint!!
    phase == Phase.LockedOut -> generalGetString(MR.strings.duress_lock_disabled_title)
    phase == Phase.MnemonicReset -> generalGetString(MR.strings.duress_lock_mnemonic_prompt)
    phase == Phase.MinimalUnlock -> generalGetString(MR.strings.duress_lock_minimal_prompt)
    else -> generalGetString(MR.strings.duress_lock_prompt)
  }

  Box(
    Modifier
      .fillMaxSize()
      .background(MaterialTheme.colors.background)
      // Swallows every pointer event that reaches this subtree's *root*: hit-testing already stops at the topmost
      // sibling, and the Main pass visits children before the parent, so the keypad and the mnemonic form still work
      // while nothing beneath the overlay can react.
      .pointerInput(Unit) {
        awaitPointerEventScope {
          while (true) {
            awaitPointerEvent().changes.forEach { it.consume() }
          }
        }
      }
  ) {
    Column(
      Modifier.fillMaxSize().systemBarsPadding().imePadding(),
      horizontalAlignment = Alignment.CenterHorizontally,
    ) {
      Spacer(Modifier.height(28.dp))
      Text(
        headline,
        style = MaterialTheme.typography.h2,
        textAlign = TextAlign.Center,
        modifier = Modifier.padding(horizontal = 24.dp)
      )
      Text(
        statusText,
        style = MaterialTheme.typography.body1,
        textAlign = TextAlign.Center,
        color = if (hint != null && phase == Phase.Keypad) MaterialTheme.colors.error else MaterialTheme.colors.onSurface,
        modifier = Modifier.padding(horizontal = 32.dp, vertical = 8.dp),
        maxLines = 3
      )

      // The middle slot keeps one height across every stage: the keypad below never moves while a decision that
      // could be coerced (breathing, cooldown) is in flight.
      Box(Modifier.fillMaxWidth().weight(1f)) {
        when (phase) {
          Phase.Keypad, Phase.Breathing -> Column(
            Modifier.align(Alignment.Center),
            horizontalAlignment = Alignment.CenterHorizontally
          ) {
            PopopxLockPinDots(pin.length, phase == Phase.Breathing)
            Spacer(Modifier.height(10.dp))
            Text(
              if (pin.length == PopopxDuressAuthManager.PIN_LENGTH)
                stringResource(MR.strings.duress_lock_digits_complete, PopopxDuressAuthManager.PIN_LENGTH)
              else
                stringResource(MR.strings.duress_lock_digits_progress, pin.length, PopopxDuressAuthManager.PIN_LENGTH),
              style = MaterialTheme.typography.caption,
              color = MaterialTheme.colors.onSurface.copy(alpha = 0.5f)
            )
          }
          Phase.LockedOut -> Column(
            Modifier
              .align(Alignment.Center)
              .semantics { contentDescription = generalGetString(MR.strings.duress_lock_disabled_voiceover) },
            horizontalAlignment = Alignment.CenterHorizontally
          ) {
            Text(
              stringResource(MR.strings.duress_lock_disabled_format, popopxLockoutPhrase(lockoutRemaining)),
              style = MaterialTheme.typography.body1,
              color = MaterialTheme.colors.error,
              textAlign = TextAlign.Center
            )
            Spacer(Modifier.height(8.dp))
            Text(
              generalGetString(MR.strings.duress_lock_disabled_footnote),
              style = MaterialTheme.typography.caption,
              color = MaterialTheme.colors.onSurface.copy(alpha = 0.6f),
              textAlign = TextAlign.Center,
              modifier = Modifier.padding(horizontal = 32.dp)
            )
          }
          Phase.MinimalUnlock -> Column(
            Modifier.align(Alignment.Center).padding(horizontal = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally
          ) {
            Text(
              generalGetString(MR.strings.duress_lock_minimal_note),
              style = MaterialTheme.typography.body2,
              color = MaterialTheme.colors.onSurface.copy(alpha = 0.75f),
              textAlign = TextAlign.Center
            )
            Spacer(Modifier.height(20.dp))
            Text(
              generalGetString(MR.strings.duress_lock_minimal_unlock),
              color = MaterialTheme.colors.primary,
              modifier = Modifier
                .clickable { completeUnlock() }
                .padding(horizontal = 24.dp, vertical = 12.dp)
            )
          }
          Phase.MnemonicReset -> Column(
            Modifier
              .fillMaxSize()
              .verticalScroll(rememberScrollState())
              .padding(horizontal = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
          ) {
            Text(
              generalGetString(MR.strings.duress_lock_mnemonic_phrase_prompt),
              style = MaterialTheme.typography.body2,
              color = MaterialTheme.colors.onSurface.copy(alpha = 0.75f)
            )
            MnemonicField(
              label = generalGetString(MR.strings.duress_lock_mnemonic_phrase_field),
              value = mnemonicPhrase,
              enabled = !busy,
              numeric = false,
              onValueChange = { mnemonicPhrase = it }
            )
            MnemonicField(
              label = generalGetString(MR.strings.duress_lock_mnemonic_new_pin),
              value = mnemonicNewPin,
              enabled = !busy,
              numeric = true,
              onValueChange = { mnemonicNewPin = it.filter { c -> c in '0'..'9' }.take(PopopxDuressAuthManager.PIN_LENGTH) }
            )
            MnemonicField(
              label = generalGetString(MR.strings.duress_lock_mnemonic_confirm_pin),
              value = mnemonicConfirmPin,
              enabled = !busy,
              numeric = true,
              onValueChange = { mnemonicConfirmPin = it.filter { c -> c in '0'..'9' }.take(PopopxDuressAuthManager.PIN_LENGTH) }
            )
            Text(
              generalGetString(MR.strings.duress_lock_mnemonic_consequence),
              style = MaterialTheme.typography.caption,
              color = MaterialTheme.colors.onSurface.copy(alpha = 0.6f)
            )
            if (mnemonicError != null) {
              Text(mnemonicError!!, style = MaterialTheme.typography.body2, color = MaterialTheme.colors.error)
            }
            val ready = mnemonicPhrase.isNotBlank() &&
              PopopxDuressAuthManager.isValidPin(mnemonicNewPin) &&
              mnemonicNewPin == mnemonicConfirmPin
            Row(horizontalArrangement = Arrangement.spacedBy(18.dp)) {
              Text(
                generalGetString(MR.strings.duress_lock_mnemonic_cancel),
                color = MaterialTheme.colors.onSurface,
                modifier = Modifier
                  .clickable(enabled = !busy) {
                    mnemonicPhrase = ""
                    mnemonicNewPin = ""
                    mnemonicConfirmPin = ""
                    mnemonicError = null
                    phase = Phase.Keypad
                  }
                  .padding(vertical = 10.dp)
              )
              Text(
                generalGetString(MR.strings.duress_lock_mnemonic_submit),
                color = if (!busy && ready) MaterialTheme.colors.primary else MaterialTheme.colors.onSurface.copy(alpha = 0.3f),
                modifier = Modifier
                  .clickable(enabled = !busy && ready) { submitMnemonic() }
                  .padding(vertical = 10.dp)
              )
            }
            Spacer(Modifier.height(24.dp))
          }
        }
      }

      // The keypad stays mounted at alpha 0 through every other stage (anti-reflow, iOS's layout contract): its
      // height must not change while a coerceable decision is in flight.
      Box(Modifier.alpha(if (keypadVisible) 1f else 0f)) {
        PopopxLockKeypad(
          pin = pin,
          onValueChange = { pin = it },
          live = keypadLive,
          onSubmit = { submit() },
          onBiometric = { askBiometrically() },
          biometricAvailable = showsBiometricKey && !manager.isLockedOut,
          mnemonicLabel = if (canOfferMnemonicReset && phase == Phase.Keypad)
            generalGetString(MR.strings.duress_lock_mnemonic_entry) else null,
          onMnemonic = {
            hint = null
            phase = Phase.MnemonicReset
          },
        )
      }
    }
  }
}

@Composable
private fun MnemonicField(
  label: String,
  value: String,
  enabled: Boolean,
  numeric: Boolean,
  onValueChange: (String) -> Unit,
) {
  OutlinedTextField(
    value = value,
    onValueChange = onValueChange,
    label = { Text(label) },
    enabled = enabled,
    singleLine = numeric,
    maxLines = if (numeric) 1 else 5,
    visualTransformation = if (numeric) PasswordVisualTransformation() else VisualTransformation.None,
    keyboardOptions = KeyboardOptions(
      keyboardType = if (numeric) KeyboardType.NumberPassword else KeyboardType.Password
    ),
    modifier = Modifier.fillMaxWidth()
  )
}
