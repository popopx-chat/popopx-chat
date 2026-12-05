package chat.popopx.desktop.ble

import java.io.File

/**
 * Resolves the bundled Swift CoreBluetooth helper, once, and tells the common mesh layer where it is.
 *
 * The common factory (`popopxBLETransport`) reads the `popopx.blehelper` system property; it has no
 * discovery logic of its own on purpose, so `desktopTest` can never start a radio just because a
 * binary happens to sit in a build directory. This object is the one place that does the discovery,
 * and the launcher calls [install] before any screen can mount the mesh engine.
 *
 * Packaged layout: `POPOPX.app/Contents/Helpers/BleHelper`, with `java.home` at
 * `Contents/runtime/Contents/Home` — hence the bounded walk up, which also covers a runtime path
 * jpackage might nest differently. Development: the Gradle `buildBleHelper` task writes
 * `desktop/build/ble/BleHelper`, and `run` starts in the desktop project directory.
 */
object BleHelperLocator {
  val helperPath: File? by lazy { resolve() }

  fun install() {
    helperPath?.let { System.setProperty("popopx.blehelper", it.absolutePath) }
  }

  private fun resolve(): File? {
    packagedCandidate()?.let { return it }
    return devCandidates().firstOrNull { it.isFile && it.canExecute() }
  }

  private fun packagedCandidate(): File? {
    var dir: File? = System.getProperty("java.home")?.let { File(it) }
    repeat(7) {
      val current = dir ?: return null
      val candidate = File(current, "Helpers/BleHelper")
      if (candidate.isFile && candidate.canExecute()) return candidate
      dir = current.parentFile
    }
    return null
  }

  private fun devCandidates(): List<File> {
    val list = mutableListOf<File>()
    System.getProperty("compose.application.resources.dir")?.let { dir ->
      val resources = File(dir)
      list += File(resources, "Helpers/BleHelper")
      list += File(resources, "BleHelper")
      resources.parentFile?.let { app -> list += File(app, "Helpers/BleHelper") }
    }
    list += File("build/ble/BleHelper")
    list += File("desktop/build/ble/BleHelper")
    list += File("../desktop/build/ble/BleHelper")
    return list
  }
}
