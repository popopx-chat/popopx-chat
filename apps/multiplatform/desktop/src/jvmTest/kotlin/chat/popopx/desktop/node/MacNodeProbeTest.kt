package chat.popopx.desktop.node

import chat.popopx.common.views.helpers.generalGetString
import chat.popopx.res.*
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MacNodeProbeTest {
  private val loopback = InetAddress.getLoopbackAddress()

  private fun withServer(handler: (Socket) -> Unit, block: (Int) -> Unit) {
    val server = ServerSocket(0, 50, loopback)
    thread(isDaemon = true) {
      runCatching { server.accept().use(handler) }
    }
    try {
      block(server.localPort)
    } finally {
      runCatching { server.close() }
    }
  }

  private fun readRequest(socket: Socket) {
    val reader = socket.getInputStream().bufferedReader()
    while (true) {
      val line = reader.readLine() ?: break
      if (line.isEmpty()) break
    }
  }

  @Test
  fun http200IsRunning() = withServer({ socket ->
    readRequest(socket)
    socket.getOutputStream().apply {
      write("HTTP/1.0 200 OK\r\nContent-Length: 0\r\n\r\n".toByteArray())
      flush()
    }
  }) { port ->
    val status = MacNodeProbe.probe(loopback.hostAddress, port, null, null)
    assertEquals(MacNodeProbe.State.Running, status.state)
    assertTrue(status.detail.contains("HTTP 200"), status.detail)
  }

  @Test
  fun http401IsUnauthorized() = withServer({ socket ->
    readRequest(socket)
    socket.getOutputStream().apply {
      write("HTTP/1.0 401 Unauthorized\r\n\r\n".toByteArray())
      flush()
    }
  }) { port ->
    val status = MacNodeProbe.probe(loopback.hostAddress, port, "bad-token", null)
    assertEquals(MacNodeProbe.State.Unauthorized, status.state)
  }

  @Test
  fun nonHttpResponseStillCountsAsListening() = withServer({ socket ->
    readRequest(socket)
    socket.getOutputStream().apply {
      write("GARBAGE\r\n".toByteArray())
      flush()
    }
  }) { port ->
    val status = MacNodeProbe.probe(loopback.hostAddress, port, null, null)
    assertEquals(MacNodeProbe.State.Running, status.state)
    assertEquals(generalGetString(MR.strings.shell_node_detail_listen), status.detail)
  }

  @Test
  fun silentServerReadsAsListeningWithoutHttp() = withServer({ socket ->
    readRequest(socket)
    Thread.sleep(3_000)
  }) { port ->
    val status = MacNodeProbe.probe(loopback.hostAddress, port, null, null)
    // The probe's read timeout is swallowed by the readLine guard on purpose: a bound port that
    // does not speak HTTP is still a listening node, and the detail string says so.
    assertEquals(MacNodeProbe.State.Running, status.state)
    assertEquals(generalGetString(MR.strings.shell_node_detail_listen), status.detail)
  }

  @Test
  fun closedPortIsNotRunning() {
    val port = ServerSocket(0, 50, loopback).let { it.localPort.also { _ -> it.close() } }
    val status = MacNodeProbe.probe(loopback.hostAddress, port, null, null)
    assertEquals(MacNodeProbe.State.NotRunning, status.state)
  }

  @Test
  fun offerParsesNestedAndFlatJson() {
    val nested = MacNodeProbe.parseOffer(
      """{"bridge":{"token":"t0k","port":42001},"pid":123,"nodeVersion":"1.2.3"}"""
    )
    assertEquals("t0k", nested?.token)
    assertEquals(42001, nested?.port)
    assertEquals(123L, nested?.pid)
    assertEquals("1.2.3", nested?.version)

    val flat = MacNodeProbe.parseOffer("""{"bridgeSecret":"s3cret","port":"42002"}""")
    assertEquals("s3cret", flat?.token)
    assertEquals(42002, flat?.port)

    val emptyToken = MacNodeProbe.parseOffer("""{"token":""}""")
    assertNull(emptyToken?.token)
  }

  @Test
  fun offerDefaultsAndGarbage() {
    assertEquals(18_920, MacNodeProbe.parseOffer("""{"token":"x"}""")?.port)
    assertNull(MacNodeProbe.parseOffer("not json"))
    assertNull(MacNodeProbe.parseOffer("[1,2,3]"))
  }
}
