package chat.popopx.app

import chat.popopx.common.views.helpers.AlertManager
import java.io.File
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AlertManagerPinnedTest {
  private fun repoFile(relative: String): File {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      for (candidate in listOf(File(dir, "apps/multiplatform/$relative"), File(dir, relative))) {
        if (candidate.isFile) return candidate
      }
      dir = dir.parentFile
    }
    error("$relative not found walking up from ${System.getProperty("user.dir")}")
  }

  @Test
  fun pinnedAlertSurvivesStackOperationsAndClearsOnlyExplicitly() {
    val manager = AlertManager()
    assertFalse(manager.hasAlertsShown())
    manager.showAlert { }
    manager.showPinnedAlert { }
    assertTrue(manager.hasAlertsShown())
    manager.hideAlert()
    assertTrue(manager.hasAlertsShown())
    manager.hidePinnedAlert()
    assertFalse(manager.hasAlertsShown())
    manager.showAlert { }
    manager.showPinnedAlert { }
    manager.hideAllAlerts()
    assertFalse(manager.hasAlertsShown())
  }

  @Test
  fun openChatConfirmAlertIsPinnedAndIgnoresSystemDismiss() {
    val source = repoFile("common/src/commonMain/kotlin/chat/popopx/common/views/helpers/AlertManager.kt")
      .readText()
      .replace(Regex("\\s+"), " ")
    val start = source.indexOf("fun showOpenChatAlert(")
    assertTrue(start >= 0)
    val end = source.indexOf("@Composable fun showInView", start)
    assertTrue(end > start)
    val body = source.substring(start, end)
    assertTrue("showPinnedAlert { AlertDialog(" in body)
    assertTrue("onDismissRequest = {}, buttons =" in body)
    assertTrue(body.contains("hidePinnedAlert()"))
    assertFalse(body.contains("hideAlert()"))
    assertFalse(body.contains("onDismissRequest = { onDismiss"))
  }
}
