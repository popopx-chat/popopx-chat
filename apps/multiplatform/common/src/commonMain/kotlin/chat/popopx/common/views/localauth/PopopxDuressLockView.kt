package chat.popopx.common.views.localauth

import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Surface
import androidx.compose.material.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import chat.popopx.common.AppLock
import chat.popopx.common.duress.PopopxDuressAttempt
import chat.popopx.common.duress.PopopxDuressAuthManager
import chat.popopx.common.views.helpers.ModalManager
import chat.popopx.common.views.helpers.generalGetString
import chat.popopx.common.views.helpers.withLongRunningApi
import chat.popopx.res.*
import dev.icerock.moko.resources.compose.stringResource
import kotlinx.coroutines.delay

/**
 * The lock screen the duress module owns — the keypad, the cooldown, the biometric shortcut, the storage wipe and the
 * three-tap gate in one composable.
 *
 * Android-only: mounted from `AppLock.runAuthenticate` behind `appPlatform.isAndroid`, so desktop never composes a
 * line of it and none of the 376 baselines can move.
 *
 * The sentences are the iOS overlay's sentences (`PopopxLockCopy`, PopopxAppLockOverlayView.swift:116-127), and the
 * load-bearing one is that the wiping code and the ordinary code get **word-for-word the same** prompt and the same
 * "Unlocking…" while the answer is computed. Any other wording is the signal a bystander reads off the screen.
 */
@Composable
fun PopopxDuressLockView(
  onUnlocked: () -> Unit,
  onDismiss: () -> Unit,
) {
  val manager = PopopxDuressAuthManager.shared
  val pin = rememberSaveable { mutableStateOf("") }
  var busy by rememberSaveable { mutableStateOf(false) }
  var hint by remember { mutableStateOf<CharSequence?>(null) }
  var lockedOutFor by remember { mutableStateOf(0.0) }
  val panic = remember { PopopxPanicWipeUiState() }

  // What is on disk wins over what an earlier composition cached: a code set — or erased — on the settings screen
  // has to be visible here before the first key is pressed.
  LaunchedEffect(Unit) { manager.refreshConfiguration() }

  val lockedOut = lockedOutFor > 0.0
  // The cooldown is a wall clock, so it is re-read while it says locked. Keyed on the derived boolean rather than on
  // the seconds: the loop writes the seconds, so keying on them would restart the effect every tick.
  LaunchedEffect(lockedOut) {
    if (!lockedOut) return@LaunchedEffect
    while (manager.remainingLockoutSeconds > 0.0) {
      delay(1000)
      lockedOutFor = manager.remainingLockoutSeconds
    }
    lockedOutFor = 0.0
    hint = null
  }
  val keypadLive = !busy && !lockedOut

  fun completeUnlock() {
    // iOS's order (`PopopxAppLockOverlayView.swift:602-618`): clear the biometric debt *before* unlocking, then
    // unlock. The debt is deliberately not paid by `submit`, so if this line is missing, a user who failed two
    // sheets stays on the keypad until the code is typed — forever, because nothing else resets it.
    manager.resetBiometricFailures()
    AppLock.laFailed.value = false
    pin.value = ""
    hint = null
    lockedOutFor = 0.0
    busy = false
    onUnlocked()
  }

  fun submit() {
    if (!PopopxDuressAuthManager.isValidPin(pin.value) || busy) return
    busy = true
    hint = null
    withLongRunningApi {
      when (val attempt = manager.submit(pin.value)) {
        PopopxDuressAttempt.Unlocked -> completeUnlock()
        PopopxDuressAttempt.Duress -> {
          // The wiping code. `submit` now owns the whole erase-and-rebuild pipeline (strategy snapshot → erasure
          // → credential demotion → silent flow), so there is nothing left for this screen to do but finish the
          // ordinary unlock animation — same sentence, same minimum flow. Nothing on screen separates the two
          // branches, and there is no process exit on this path (iOS rule 1, restated in `PopopxStorageWipe`).
          completeUnlock()
        }
        PopopxDuressAttempt.Wrong -> {
          hint = generalGetString(MR.strings.duress_lock_wrong)
          pin.value = ""
          busy = false
        }
        is PopopxDuressAttempt.LockedOut -> {
          lockedOutFor = attempt.remainingSeconds
          busy = false
        }
        PopopxDuressAttempt.NotConfigured -> {
          // The record is gone from under this screen. Hand the door back to whatever flow the app owns instead of
          // showing a keypad that can never be right.
          busy = false
          onDismiss()
        }
      }
    }
  }

  fun askBiometrically() {
    if (busy) return
    busy = true
    withLongRunningApi {
      val attempt = try {
        manager.requestBiometricUnlock()
      } catch (e: Exception) {
        // The manager raises only for a prompt refused during a cooldown, which is the keypad's message to show.
        null
      }
      if (attempt == PopopxDuressAttempt.Unlocked) {
        completeUnlock()
      } else {
        // Every other answer, including "this device has no biometric", ends at the keypad. That is the downgrade the
        // routing rule is for, and it never goes the other way; the cooldown is re-read because the refused prompt
        // may itself have spent a strike.
        hint = generalGetString(MR.strings.duress_lock_wrong)
        lockedOutFor = manager.remainingLockoutSeconds
        busy = false
      }
    }
  }

  Box(Modifier.fillMaxSize().systemBarsPadding()) {
    Column(
      Modifier.fillMaxSize(),
      horizontalAlignment = Alignment.CenterHorizontally,
      verticalArrangement = Arrangement.SpaceBetween
    ) {
      Spacer(Modifier.height(28.dp))

      Column(horizontalAlignment = Alignment.CenterHorizontally) {
        // The three-tap gate lives on the headline: the one element that is always visible and is not a control, so
        // arming the wipe costs nothing that another tap needs. The reason the corner trigger iOS mounts is not
        // copied here is in the commit body.
        Text(
          if (lockedOut) generalGetString(MR.strings.duress_lock_disabled_title)
          else generalGetString(MR.strings.duress_lock_locked_title),
          style = MaterialTheme.typography.h2,
          modifier = Modifier
            .padding(12.dp)
            .pointerInput(Unit) { detectTapGestures(onTap = { panic.tap() }) }
        )
        Text(
          text = when {
            busy -> generalGetString(MR.strings.duress_lock_unlocking)
            hint != null -> hint.toString()
            else -> generalGetString(MR.strings.duress_lock_prompt)
          },
          style = MaterialTheme.typography.body1,
          textAlign = TextAlign.Center,
          color = if (hint != null) MaterialTheme.colors.error else MaterialTheme.colors.onSurface,
          modifier = Modifier.padding(horizontal = 32.dp),
          maxLines = 3
        )
        Spacer(Modifier.height(22.dp))
        PopopxLockPinDots(pin.value.length, busy)
        Spacer(Modifier.height(10.dp))
        // The count is spoken and shown; it never contains a digit of the code itself (iOS:850-858).
        Text(
          if (pin.value.length == PopopxDuressAuthManager.PIN_LENGTH)
            stringResource(MR.strings.duress_lock_digits_complete, PopopxDuressAuthManager.PIN_LENGTH)
          else
            stringResource(MR.strings.duress_lock_digits_progress, pin.value.length, PopopxDuressAuthManager.PIN_LENGTH),
          style = MaterialTheme.typography.caption,
          color = MaterialTheme.colors.onSurface.copy(alpha = 0.5f)
        )
      }

      if (lockedOut) {
        // The cooldown reads from the schedule's parts and from nowhere else: a second place that assembles numbers
        // is a second place that can disagree with the lock.
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
          Text(
            stringResource(MR.strings.duress_lock_disabled_format, popopxLockoutPhrase(lockedOutFor)),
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
      } else {
        Spacer(Modifier.height(8.dp))
      }

      PopopxLockKeypad(
        pin = pin.value,
        onValueChange = { pin.value = it },
        live = keypadLive,
        onSubmit = { submit() },
        onBiometric = { askBiometrically() },
        biometricAvailable = manager.prefersBiometricUnlock && !lockedOut,
      )
    }

    PopopxPanicWipeConfirm(panic)
  }
}

/** Mounts the keypad over whatever the app was about to show, on the host the shipped passcode modal uses. */
fun showDuressLockScreen(onUnlocked: () -> Unit, onDismiss: () -> Unit) {
  ModalManager.fullscreen.showPasscodeCustomModal(oneTime = false) { close ->
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colors.background.copy(1f)) {
      PopopxDuressLockView(
        onUnlocked = { close(); onUnlocked() },
        onDismiss = { close(); onDismiss() },
      )
    }
  }
}
