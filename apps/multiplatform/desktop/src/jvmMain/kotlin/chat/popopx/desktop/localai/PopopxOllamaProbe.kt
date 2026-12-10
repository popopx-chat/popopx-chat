package chat.popopx.desktop.localai

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * The external-engine probe: a loopback HTTP check against an Ollama install, nothing more.
 *
 * It only ever talks to `127.0.0.1:11434` — never to a host the user did not run themselves — and
 * a non-answer in under a second means "no external engine", which routes to the built-in model.
 */
class PopopxOllamaProbe(private val host: String = "127.0.0.1", private val port: Int = 11_434) {
  data class Status(val running: Boolean, val models: List<String>)

  private val json = Json { ignoreUnknownKeys = true }

  fun probe(): Status = runCatching {
    val connection = URL("http://$host:$port/api/tags").openConnection() as HttpURLConnection
    connection.connectTimeout = 600
    connection.readTimeout = 1_500
    val body = connection.inputStream.bufferedReader().use { it.readText() }
    val root = json.parseToJsonElement(body) as? JsonObject
    val models = (root?.get("models") as? JsonArray).orEmpty().mapNotNull { element ->
      ((element as? JsonObject)?.get("name") as? JsonPrimitive)?.contentOrNull
    }
    Status(running = true, models = models)
  }.getOrDefault(Status(running = false, models = emptyList()))

  suspend fun generate(model: String, prompt: String, maxNewTokens: Int = 320): String? = withContext(Dispatchers.IO) {
    runCatching {
      val connection = URL("http://$host:$port/api/generate").openConnection() as HttpURLConnection
      connection.requestMethod = "POST"
      connection.connectTimeout = 1_500
      connection.readTimeout = 300_000
      connection.doOutput = true
      connection.setRequestProperty("Content-Type", "application/json")
      val payload = buildJsonObject {
        put("model", JsonPrimitive(model))
        put("prompt", JsonPrimitive(prompt))
        put("stream", JsonPrimitive(false))
        // The request-layer half of the Qwen3 guard: think-capable models (qwen3) skip the
        // reasoning block; older servers and other models ignore the unknown field.
        put("think", JsonPrimitive(false))
        put("options", buildJsonObject {
          put("temperature", JsonPrimitive(0.4))
          put("num_predict", JsonPrimitive(maxNewTokens))
        })
      }.toString()
      connection.outputStream.use { out: OutputStream -> out.write(payload.toByteArray()) }
      if (connection.responseCode != 200) return@runCatching null
      val body = connection.inputStream.bufferedReader().use { it.readText() }
      val root = json.parseToJsonElement(body) as? JsonObject
      (root?.get("response") as? JsonPrimitive)?.contentOrNull
    }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() }
  }
}
