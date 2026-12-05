package chat.popopx.desktop.ble

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import kotlin.concurrent.thread

/**
 * Process bridge to the bundled Swift CoreBluetooth helper.
 *
 * The helper speaks JSON lines on stdout: `{"type":"state","central":"poweredOn","advertising":true,
 * "devices":2}`. Only presence and health are consumed here; payload relay stays on the SMP mesh.
 */
object BleHelperBridge {
  data class State(
    val running: Boolean = false,
    val central: String = "unknown",
    val advertising: Boolean = false,
    val nearby: Int = 0,
    val lastLine: String = "",
    val error: String? = null,
  )

  private val json = Json { ignoreUnknownKeys = true }

  var state by mutableStateOf(State())
    private set

  private var process: Process? = null

  fun helperPath(): File? = candidates().firstOrNull { it.isFile && it.canExecute() }

  fun start() {
    if (process?.isAlive == true) return
    val helper = helperPath() ?: run {
      state = state.copy(error = "未找到 BleHelper（开发构建请先运行 :desktop:buildBleHelper）")
      return
    }
    runCatching {
      val started = ProcessBuilder(helper.absolutePath)
        .redirectErrorStream(true)
        .start()
      process = started
      state = State(running = true)
      thread(isDaemon = true, name = "ble-helper-stdout") {
        started.inputStream.bufferedReader().forEachLine { line ->
          if (line.isNotBlank()) handle(line.trim())
        }
        if (process === started) {
          process = null
          state = state.copy(running = false)
        }
      }
    }.onFailure {
      process = null
      state = state.copy(running = false, error = it.message ?: it.toString())
    }
  }

  fun stop() {
    runCatching { process?.destroy() }
    process = null
    state = state.copy(running = false)
  }

  private fun handle(line: String) {
    if (!line.startsWith("{")) {
      state = state.copy(lastLine = line)
      return
    }
    runCatching {
      val obj = json.parseToJsonElement(line).jsonObject
      val central = obj["central"]?.jsonPrimitive?.contentOrNull
      val devices = obj["devices"]?.jsonPrimitive?.intOrNull
      val advertising = obj["advertising"]?.jsonPrimitive?.booleanOrNull
      val error = obj["error"]?.jsonPrimitive?.contentOrNull
      state = state.copy(
        central = central ?: state.central,
        nearby = devices ?: state.nearby,
        advertising = advertising ?: state.advertising,
        lastLine = line,
        error = error,
      )
    }.onFailure {
      state = state.copy(lastLine = line)
    }
  }

  private fun candidates(): List<File> {
    val list = mutableListOf<File>()
    System.getProperty("compose.application.resources.dir")?.let { dir ->
      val resources = File(dir)
      list += File(resources, "BleHelper")
      list += File(resources, "Helpers/BleHelper")
      resources.parentFile?.let { app ->
        list += File(app, "Helpers/BleHelper")
        app.parentFile?.let { contents -> list += File(contents, "Helpers/BleHelper") }
      }
    }
    list += File("build/ble/BleHelper")
    list += File("desktop/build/ble/BleHelper")
    list += File("../desktop/build/ble/BleHelper")
    return list
  }
}
