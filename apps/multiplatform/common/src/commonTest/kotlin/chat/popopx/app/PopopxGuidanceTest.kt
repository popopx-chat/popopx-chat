package chat.popopx.app

import chat.popopx.common.views.helpers.PopopxGuidanceKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Assertions are about the *relations* between the enum's resources, not their names: the test
 * source set generates its own moko `MR` without the app's strings, while the enum itself is
 * compiled against the real catalog. A duplicated title or a kind that forgot the settings button
 * still fails here.
 */
class PopopxGuidanceTest {
  @Test
  fun biometricsUnavailablePointsAtItsOwnExplanationAndTheSettingsButton() {
    val kind = PopopxGuidanceKind.BIOMETRICS_UNAVAILABLE
    assertNotEquals(kind.title, kind.body)
    assertNotEquals(kind.action, kind.title)
    assertNotEquals(kind.action, kind.body)
  }

  @Test
  fun passcodeNotSetHasItsOwnWordsButTheSameSettingsButton() {
    val passcode = PopopxGuidanceKind.PASSCODE_NOT_SET
    val biometrics = PopopxGuidanceKind.BIOMETRICS_UNAVAILABLE
    assertNotEquals(passcode.title, biometrics.title)
    assertNotEquals(passcode.body, biometrics.body)
    assertEquals(biometrics.action, passcode.action)
  }

  @Test
  fun bluetoothUnauthorizedUsesItsOwnWordsAndTheSameSettingsButton() {
    val bluetooth = PopopxGuidanceKind.BLUETOOTH_UNAUTHORIZED
    val others = PopopxGuidanceKind.values().filter { it != bluetooth }
    assertTrue(others.all { it.title != bluetooth.title })
    assertTrue(others.all { it.body != bluetooth.body })
    assertEquals(PopopxGuidanceKind.BIOMETRICS_UNAVAILABLE.action, bluetooth.action)
  }

  @Test
  fun everyKindHasItsOwnTitleAndEndsWithOneSettingsAction() {
    val kinds = PopopxGuidanceKind.values()
    assertTrue(kinds.size >= 3)
    assertEquals(kinds.size, kinds.map { it.title }.toSet().size)
    assertEquals(1, kinds.map { it.action }.toSet().size)
    assertTrue(kinds.all { it.title != it.body })
  }
}
