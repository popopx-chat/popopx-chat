package chat.popopx.common.views.helpers

import chat.popopx.common.duress.PopopxDuressSetupError
import chat.popopx.res.*

/**
 * One mapping from a setup failure to the sentence the user reads, shared by the settings sheet and the overlay's
 * mnemonic reset. Keeping it in one place is what stops a new [PopopxDuressSetupError.Kind] from being handled by one
 * surface and falling through to a generic "try again" on the other.
 */
fun popopxDuressSetupErrorMessage(kind: PopopxDuressSetupError.Kind): String = generalGetString(
  when (kind) {
    PopopxDuressSetupError.Kind.MalformedPin -> MR.strings.duress_error_malformed_pin
    PopopxDuressSetupError.Kind.PinConfirmMismatch -> MR.strings.duress_error_pin_confirm_mismatch
    PopopxDuressSetupError.Kind.PinsMustDiffer -> MR.strings.duress_error_pins_must_differ
    PopopxDuressSetupError.Kind.NormalPinRequiredFirst -> MR.strings.duress_error_normal_required
    PopopxDuressSetupError.Kind.EntryPinRequired -> MR.strings.duress_error_entry_required
    PopopxDuressSetupError.Kind.EntryPinIncorrect -> MR.strings.duress_error_entry_incorrect
    PopopxDuressSetupError.Kind.NativePasscodeRequired -> MR.strings.duress_error_native_passcode_required
    PopopxDuressSetupError.Kind.NativePasscodeIncorrect -> MR.strings.duress_error_native_passcode_incorrect
    PopopxDuressSetupError.Kind.NativeSelfDestructCodeRequired -> MR.strings.duress_error_self_destruct_required
    PopopxDuressSetupError.Kind.NativeSelfDestructCodeIncorrect -> MR.strings.duress_error_self_destruct_incorrect
    PopopxDuressSetupError.Kind.DuressSwitchOff -> MR.strings.duress_error_switch_off
    PopopxDuressSetupError.Kind.KeychainWriteFailed -> MR.strings.duress_error_write_failed
    PopopxDuressSetupError.Kind.BiometricDenied -> MR.strings.duress_error_biometric_denied
    PopopxDuressSetupError.Kind.MnemonicMissing -> MR.strings.duress_error_mnemonic_missing
    PopopxDuressSetupError.Kind.MnemonicMalformed -> MR.strings.duress_error_mnemonic_malformed
    PopopxDuressSetupError.Kind.MnemonicIncorrect -> MR.strings.duress_error_mnemonic_incorrect
    PopopxDuressSetupError.Kind.LockedOut -> MR.strings.duress_error_locked_out
  }
)
