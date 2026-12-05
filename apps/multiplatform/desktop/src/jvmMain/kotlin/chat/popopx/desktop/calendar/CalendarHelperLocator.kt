package chat.popopx.desktop.calendar

import java.io.File

/**
 * Resolves the bundled Swift CalendarHelper: `POPOPX.app/Contents/Helpers/CalendarHelper` when
 * packaged, `desktop/build/calendar/CalendarHelper` in development. Same discovery shape as
 * [chat.popopx.desktop.ble.BleHelperLocator] and for the same reason — one place that knows the
 * layout, and nothing discovering binaries by accident.
 */
object CalendarHelperLocator {
  val helperPath: File? by lazy { resolve() }

  private fun resolve(): File? {
    packagedCandidate()?.let { return it }
    return devCandidates().firstOrNull { it.isFile && it.canExecute() }
  }

  private fun packagedCandidate(): File? {
    var dir: File? = System.getProperty("java.home")?.let { File(it) }
    repeat(7) {
      val current = dir ?: return null
      val candidate = File(current, "Helpers/CalendarHelper")
      if (candidate.isFile && candidate.canExecute()) return candidate
      dir = current.parentFile
    }
    return null
  }

  private fun devCandidates(): List<File> {
    val list = mutableListOf<File>()
    System.getProperty("compose.application.resources.dir")?.let { dir ->
      val resources = File(dir)
      list += File(resources, "Helpers/CalendarHelper")
      list += File(resources, "CalendarHelper")
      resources.parentFile?.let { app -> list += File(app, "Helpers/CalendarHelper") }
    }
    list += File("build/calendar/CalendarHelper")
    list += File("desktop/build/calendar/CalendarHelper")
    list += File("../desktop/build/calendar/CalendarHelper")
    return list
  }
}
