package chat.popopx.common.views.localauth

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import chat.popopx.common.duress.PopopxDuressAuthManager
import chat.popopx.common.duress.PopopxLockoutSchedule
import chat.popopx.common.views.helpers.generalGetString
import chat.popopx.res.*
import dev.icerock.moko.resources.compose.stringResource

/**
 * The passcode keypad shared by every lock surface: the duress lock screen and the anti-theft overlay.
 *
 * One copy on purpose: the two screens must be indistinguishable to the person holding the phone (the wiping code
 * and the ordinary code get word-for-word the same prompts), so any drift between two keypads is a tell. iOS draws
 * both surfaces from `PopopxLockView`'s atoms for the same reason.
 */

internal const val POPOPX_KEY_SIZE = 76

/**
 * The dot row. [busy] is the "breathing" stage: iOS keeps the dots static and moves only opacity and scale, because
 * a progress shape that changes while the answer is computed would tell the user which branch was taken.
 */
@Composable
internal fun PopopxLockPinDots(filled: Int, busy: Boolean) {
  Row(horizontalArrangement = Arrangement.spacedBy(11.dp)) {
    for (i in 0 until PopopxDuressAuthManager.PIN_LENGTH) {
      Box(
        Modifier
          .size(12.dp)
          .clip(CircleShape)
          .background(
            when {
              busy -> MaterialTheme.colors.primary.copy(alpha = 0.45f)
              i < filled -> MaterialTheme.colors.primary
              else -> MaterialTheme.colors.onSurface.copy(alpha = 0.22f)
            }
          )
      )
    }
  }
}

/**
 * The 3×4 grid plus the optional rows underneath.
 *
 * [mnemonicLabel] renders the "forgot the passcode" door; pass null where the door does not exist or must stay shut
 * (a cooldown, an unconfigured mnemonic). [biometricLabel] overrides the platform wording; the default is the shared
 * duress sentence.
 */
@Composable
internal fun PopopxLockKeypad(
  pin: String,
  onValueChange: (String) -> Unit,
  live: Boolean,
  onSubmit: () -> Unit,
  onBiometric: () -> Unit,
  biometricAvailable: Boolean,
  biometricLabel: String? = null,
  mnemonicLabel: String? = null,
  onMnemonic: (() -> Unit)? = null,
) {
  // Sizes are fixed, not derived from the box: this column is unbounded in one axis on a phone, so
  // `minOf(maxWidth, maxHeight)` can be infinite. iOS's floor is the real constraint — `minHitTarget` (44) plus one
  // spacing step (PopopxLockLayout.keySide) — and the action keys are the same size as the digits or delete is the
  // one key a thumb misses.
  Column(
    Modifier
      .fillMaxWidth()
      .padding(bottom = 26.dp)
      .semantics { contentDescription = generalGetString(MR.strings.duress_lock_keypad) },
    horizontalAlignment = Alignment.CenterHorizontally
  ) {
    DigitRow(1, 2, 3, pin, live, onValueChange)
    Spacer(Modifier.height(14.dp))
    DigitRow(4, 5, 6, pin, live, onValueChange)
    Spacer(Modifier.height(14.dp))
    DigitRow(7, 8, 9, pin, live, onValueChange)
    Spacer(Modifier.height(14.dp))
    Row(verticalAlignment = Alignment.CenterVertically) {
      ActionKey(generalGetString(MR.strings.duress_lock_delete), live && pin.isNotEmpty()) {
        onValueChange(pin.dropLast(1))
      }
      Spacer(Modifier.width(POPOPX_KEY_SIZE.dp))
      ActionKey(
        generalGetString(MR.strings.duress_lock_send),
        live && PopopxDuressAuthManager.isValidPin(pin),
        emphasise = true,
        action = onSubmit
      )
    }
    Spacer(Modifier.height(16.dp))
    // The one biometric shortcut, and it is rendered only while the routing rule still allows it. Refusing to render
    // it during a cooldown is not decoration: a prompt that can unlock is how a cooldown would be bypassed.
    if (biometricAvailable) {
      val label = biometricLabel ?: generalGetString(MR.strings.duress_lock_biometric)
      Text(
        label,
        color = MaterialTheme.colors.primary,
        modifier = Modifier
          .clickable(enabled = live, onClickLabel = label, role = Role.Button) { onBiometric() }
          .padding(12.dp)
      )
    } else {
      Spacer(Modifier.height(20.dp))
    }
    if (mnemonicLabel != null && onMnemonic != null) {
      Text(
        mnemonicLabel,
        style = MaterialTheme.typography.caption,
        color = MaterialTheme.colors.onSurface.copy(alpha = 0.6f),
        modifier = Modifier
          .clickable(enabled = live, onClickLabel = mnemonicLabel, role = Role.Button) { onMnemonic() }
          .padding(horizontal = 24.dp, vertical = 8.dp)
      )
    }
  }
}

/** The cooldown duration in words, from the one reduction [chat.popopx.common.duress.PopopxLockoutSchedule] exposes. */
@Composable
internal fun popopxLockoutPhrase(seconds: Double): String {
  val remaining = PopopxLockoutSchedule.remaining(seconds)
  return when {
    remaining.hours > 0L && remaining.showsMinutesWithHours ->
      stringResource(MR.strings.duress_lockout_hours_minutes, remaining.hours, remaining.minutes)
    remaining.hours > 0L -> stringResource(MR.strings.duress_lockout_hours, remaining.hours)
    remaining.showsSecondsWithMinutes ->
      stringResource(MR.strings.duress_lockout_minutes_seconds, remaining.minutes, remaining.seconds)
    remaining.minutes > 0L -> stringResource(MR.strings.duress_lockout_minutes, remaining.minutes)
    else -> stringResource(MR.strings.duress_lockout_seconds, remaining.seconds)
  }
}

@Composable
private fun DigitRow(a: Int, b: Int, c: Int, pin: String, live: Boolean, onValueChange: (String) -> Unit) {
  Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
    DigitKey(a, pin, live, onValueChange)
    DigitKey(b, pin, live, onValueChange)
    DigitKey(c, pin, live, onValueChange)
  }
}

@Composable
private fun DigitKey(digit: Int, pin: String, live: Boolean, onValueChange: (String) -> Unit) {
  Key(live, digit.toString(), action = {
    // The cap is the engine's own length rather than a UI preference: there is no auto-submit, so a seventh digit
    // would silently change what the confirm key then sends.
    if (pin.length < PopopxDuressAuthManager.PIN_LENGTH) onValueChange(pin + digit.toString())
  }, label = {
    Text(digit.toString(), fontSize = 28.sp, fontWeight = FontWeight.Normal, color = MaterialTheme.colors.onSurface)
  })
}

@Composable
private fun ActionKey(label: String, enabled: Boolean, emphasise: Boolean = false, action: () -> Unit) {
  Key(enabled, label, emphasise, action) {
    Text(
      label,
      fontSize = 15.sp,
      color = if (enabled) MaterialTheme.colors.primary else MaterialTheme.colors.onSurface.copy(alpha = 0.3f)
    )
  }
}

@Composable
private fun Key(
  enabled: Boolean,
  onClickLabel: String,
  emphasise: Boolean = false,
  action: () -> Unit,
  label: @Composable () -> Unit,
) {
  Box(
    Modifier
      .size(POPOPX_KEY_SIZE.dp)
      .clip(RoundedCornerShape(50))
      .background(if (emphasise && enabled) MaterialTheme.colors.primary.copy(alpha = 0.14f) else Color.Transparent)
      .clickable(enabled = enabled, onClickLabel = onClickLabel, role = Role.Button) { action() },
    contentAlignment = Alignment.Center
  ) {
    label()
  }
}
