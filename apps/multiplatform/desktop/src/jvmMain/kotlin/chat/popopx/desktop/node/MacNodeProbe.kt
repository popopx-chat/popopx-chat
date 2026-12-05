package chat.popopx.desktop.node

import chat.popopx.common.discover.PopopxNodeConsole
import chat.popopx.common.views.helpers.generalGetString
import chat.popopx.res.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import java.awt.Desktop
import java.io.File
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI

/**
 * Loopback probe of the locally installed Mac Node.
 *
 * On a phone 127.0.0.1 is the phone, which is why the shared Discover copy refuses to dial it. This
 * probe only runs in the desktop host, where that address really is the Mac that runs the node.
 * The offer file is written by the node's own pairing flow; when it is absent the port and token
 * fall back to the published contract and $PPX_BRIDGE_SECRET.
 */
object MacNodeProbe {
  enum class State { Running, Unauthorized, NotRunning, Unreachable }

  data class Offer(val token: String?, val port: Int, val pid: Long?, val version: String?)

  data class Status(val state: State, val detail: String, val offer: Offer?) {
    val isRunning: Boolean get() = state == State.Running
  }

  private val json = Json { ignoreUnknownKeys = true }
  private val offerFile = File(
    System.getProperty("user.home"),
    "Library/Application Support/PopopxMacNode/pairing/offer.json",
  )

  fun loadOffer(): Offer? = runCatching {
    if (!offerFile.exists()) return@runCatching null
    parseOffer(offerFile.readText())
  }.getOrNull()

  /** Pure parser for the node's offer file; internal so jvmTest can exercise it without the file. */
  internal fun parseOffer(text: String): Offer? = runCatching {
    val root = json.parseToJsonElement(text).jsonObject
    val flat = flatten(root)
    val token = (flat["token"] ?: flat["bridgeSecret"] ?: flat["secret"])?.contentOrNull
    val port = flat["port"]?.contentOrNull?.toIntOrNull() ?: PopopxNodeConsole.CONSOLE_PORT
    val pid = flat["pid"]?.contentOrNull?.toLongOrNull() ?: flat["pid"]?.let { (it as? JsonPrimitive)?.longOrNull }
    val version = (flat["version"] ?: flat["nodeVersion"])?.contentOrNull
    Offer(token?.ifEmpty { null }, port, pid, version)
  }.getOrNull()

  /** Blocking; call from Dispatchers.IO. */
  fun probe(): Status {
    val offer = loadOffer()
    val port = offer?.port ?: PopopxNodeConsole.CONSOLE_PORT
    val token = offer?.token ?: System.getenv("PPX_BRIDGE_SECRET")?.ifEmpty { null }
    return probe(PopopxNodeConsole.CONSOLE_HOST, port, token, offer)
  }

  /** State-machine core; internal so jvmTest can drive it against a scratch loopback server. */
  internal fun probe(host: String, port: Int, token: String?, offer: Offer?): Status {
    return try {
      Socket().use { socket ->
        socket.connect(InetSocketAddress(host, port), 900)
        socket.soTimeout = 900
        val request = buildString {
          append("GET / HTTP/1.0\r\n")
          append("Host: $host:$port\r\n")
          token?.let { append("${PopopxNodeConsole.CONSOLE_TOKEN_HEADER}: $it\r\n") }
          append("Connection: close\r\n\r\n")
        }
        socket.getOutputStream().apply {
          write(request.toByteArray())
          flush()
        }
        val line = runCatching { socket.getInputStream().bufferedReader().readLine() }.getOrNull()
        val code = line?.split(' ')?.getOrNull(1)?.toIntOrNull()
        when {
          code == null -> Status(State.Running, generalGetString(MR.strings.shell_node_detail_listen), offer)
          code == 401 || code == 403 -> Status(State.Unauthorized, generalGetString(MR.strings.shell_node_detail_denied).format(code), offer)
          else -> Status(State.Running, "HTTP $code · $host:$port", offer)
        }
      }
    } catch (e: ConnectException) {
      Status(State.NotRunning, generalGetString(MR.strings.shell_node_detail_not_running).format(host, port), offer)
    } catch (e: SocketTimeoutException) {
      Status(State.Unreachable, generalGetString(MR.strings.shell_node_detail_timeout).format(host, port), offer)
    } catch (e: Throwable) {
      Status(State.Unreachable, e.message ?: e.toString(), offer)
    }
  }

  fun openConsole(offer: Offer?) {
    val port = offer?.port ?: PopopxNodeConsole.CONSOLE_PORT
    val token = offer?.token
    val url = if (token != null) {
      "http://${PopopxNodeConsole.CONSOLE_HOST}:$port/?${PopopxNodeConsole.CONSOLE_TOKEN_QUERY_ITEM}=$token"
    } else {
      PopopxNodeConsole.consoleDisplayUrl()
    }
    runCatching { Desktop.getDesktop().browse(URI(url)) }
  }

  private fun flatten(obj: JsonObject, prefix: String = ""): Map<String, JsonPrimitive> =
    obj.entries.flatMap { (key, value) ->
      when (value) {
        is JsonObject -> flatten(value, "$prefix$key.").entries.map { it.key to it.value }
        is JsonPrimitive -> listOf(key to value)
        else -> emptyList()
      }
    }.toMap()
}
