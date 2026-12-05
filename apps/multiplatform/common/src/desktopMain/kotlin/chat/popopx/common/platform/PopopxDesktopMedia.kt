package chat.popopx.common.platform

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * macOS camera / QR boundary. AVFoundation and Vision are not callable from the JVM, so the desktop
 * client ships `MediaHelper` next to the BLE and EventKit helpers and speaks its one-line JSON
 * protocol. Development runs find `desktop/build/media/MediaHelper`; packaged runs find
 * `POPOPX.app/Contents/Helpers/MediaHelper`.
 *
 * Calls are lazy: nothing here touches the camera or spawns a process until the user asks for it.
 */
object PopopxDesktopMedia {
  private val json = Json { ignoreUnknownKeys = true }

  val helperPath: File? by lazy { resolve() }
  val available: Boolean get() = helperPath != null

  /** Returns null on success, otherwise a reason the caller can show. */
  suspend fun capturePhoto(target: File): String? = withContext(Dispatchers.IO) {
    val helper = helperPath ?: return@withContext "camera-helper-missing"
    target.parentFile?.mkdirs()
    val reply = runHelper(helper, listOf("capture", target.absolutePath), timeoutSeconds = 90)
      ?: return@withContext "camera-helper-no-reply"
    val obj = parse(reply) ?: return@withContext "camera-helper-bad-reply"
    if (obj["status"]?.jsonPrimitive?.contentOrNull == "ok" && target.isFile) {
      null
    } else {
      obj["message"]?.jsonPrimitive?.contentOrNull ?: "camera-capture-failed"
    }
  }

  suspend fun scanQr(image: File): List<String> = withContext(Dispatchers.IO) {
    val helper = helperPath ?: return@withContext emptyList()
    val reply = runHelper(helper, listOf("scan", image.absolutePath), timeoutSeconds = 30)
      ?: return@withContext emptyList()
    val obj = parse(reply) ?: return@withContext emptyList()
    if (obj["status"]?.jsonPrimitive?.contentOrNull != "ok") return@withContext emptyList()
    obj["payloads"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: emptyList()
  }

  private fun runHelper(helper: File, arguments: List<String>, timeoutSeconds: Long): String? = runCatching {
    val process = ProcessBuilder(listOf(helper.absolutePath) + arguments)
      .redirectErrorStream(false)
      .start()
    val stdout = process.inputStream.bufferedReader().use { it.readText() }
    if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
      process.destroyForcibly()
      return@runCatching null
    }
    if (process.exitValue() != 0 && stdout.isBlank()) return@runCatching null
    stdout.lineSequence().lastOrNull { it.trimStart().startsWith("{") }
  }.getOrNull()

  private fun parse(reply: String): JsonObject? =
    runCatching { json.parseToJsonElement(reply) as? JsonObject }.getOrNull()

  private fun resolve(): File? {
    packagedCandidate()?.let { return it }
    return devCandidates().firstOrNull { it.isFile && it.canExecute() }
  }

  private fun packagedCandidate(): File? {
    var dir: File? = System.getProperty("java.home")?.let { File(it) }
    repeat(7) {
      val current = dir ?: return null
      val candidate = File(current, "Helpers/MediaHelper")
      if (candidate.isFile && candidate.canExecute()) return candidate
      dir = current.parentFile
    }
    return null
  }

  private fun devCandidates(): List<File> {
    val list = mutableListOf<File>()
    System.getProperty("compose.application.resources.dir")?.let { dir ->
      val resources = File(dir)
      list += File(resources, "Helpers/MediaHelper")
      list += File(resources, "MediaHelper")
      resources.parentFile?.let { app -> list += File(app, "Helpers/MediaHelper") }
    }
    list += File("build/media/MediaHelper")
    list += File("desktop/build/media/MediaHelper")
    list += File("../desktop/build/media/MediaHelper")
    return list
  }
}
