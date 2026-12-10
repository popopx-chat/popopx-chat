package chat.popopx.desktop.localai

import chat.popopx.common.localai.PopopxLocalModel
import chat.popopx.common.localai.PopopxLocalModelCatalog
import chat.popopx.common.localai.PopopxLocalModelFile
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * Drives [PopopxModelInstaller] against loopback HTTP servers with real Range handling: the
 * descriptors here are generated, not the pinned catalog — the catalog's digests are checked in
 * their own test, and these tests are about the transport, the mirror demotion and the gate.
 */
class PopopxModelInstallerTest {
  private var server: HttpServer? = null
  private val brokenServers = ArrayList<ServerSocket>()
  private val tempRoots = ArrayList<File>()

  @AfterTest
  fun tearDown() {
    server?.stop(0)
    brokenServers.forEach { runCatching { it.close() } }
    tempRoots.forEach { it.deleteRecursively() }
  }

  private fun tempDir(): File =
    kotlin.io.path.createTempDirectory("popopx-installer-test").toFile().also { tempRoots.add(it) }

  private fun sha256(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

  private fun file(name: String, bytes: ByteArray, digestOverride: String? = null) =
    PopopxLocalModelFile(name, bytes.size.toLong(), digestOverride ?: sha256(bytes))

  private fun model(id: String, vararg entries: Pair<PopopxLocalModelFile, ByteArray>): PopopxLocalModel =
    PopopxLocalModel(
      id = id,
      displayName = "Test $id",
      parameters = "test",
      repo = "test/$id",
      commit = "0000",
      files = entries.map { it.first },
    )

  private fun installer(
    root: File,
    segments: Int,
    sources: (String) -> List<String> = { listOf(it) },
  ) = PopopxModelInstaller(root, segments, sources)

  /** A server that honours `Range`; `ignoreRange` flips it into the always-200 mode. */
  private fun serve(
    blobs: Map<String, ByteArray>,
    ignoreRange: Boolean = false,
  ): Pair<String, ServedStats> {
    val stats = ServedStats()
    val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    http.createContext("/") { exchange ->
      val name = exchange.requestURI.path.trimStart('/').substringAfterLast('/')
      val blob = blobs[name]
      if (blob == null) {
        exchange.sendResponseHeaders(404, -1)
        exchange.close()
        return@createContext
      }
      val range = exchange.requestHeaders.getFirst("Range")
      val rangeValue = range?.removePrefix("bytes=")
      val start = rangeValue?.substringBefore('-')?.toLongOrNull()
      val end = rangeValue?.substringAfter('-')?.toLongOrNull()
      val honour = !ignoreRange && rangeValue != null && start != null && end != null
      val body = if (honour) {
        stats.record(start!!, (end!! - start + 1).toInt())
        blob.copyOfRange(start.toInt(), (end + 1).toInt())
      } else {
        stats.record(0, blob.size)
        blob
      }
      exchange.responseHeaders.add("Content-Type", "application/octet-stream")
      if (honour) {
        exchange.responseHeaders.add("Content-Range", "bytes ${start}-${end}/${blob.size}")
        exchange.sendResponseHeaders(206, body.size.toLong())
      } else {
        exchange.sendResponseHeaders(200, body.size.toLong())
      }
      exchange.responseBody.use { it.write(body) }
      exchange.close()
    }
    http.start()
    server = http
    return "http://127.0.0.1:${http.address.port}" to stats
  }

  /** Accepts a TCP connection, then hangs up before any bytes — a black-holed source with a port. */
  private fun brokenSource(): Pair<Int, AtomicInteger> {
    val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    brokenServers += socket
    val accepts = AtomicInteger()
    thread(isDaemon = true) {
      while (!socket.isClosed) {
        runCatching {
          socket.accept().close()
          accepts.incrementAndGet()
        }
      }
    }
    return socket.localPort to accepts
  }

  /** A port with nothing listening: immediate ECONNREFUSED, the true unreachable case. */
  private fun deadPort(): Int = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }

  class ServedStats {
    val requests: MutableList<Pair<Long, Int>> = Collections.synchronizedList(ArrayList())
    private val served = java.util.concurrent.atomic.AtomicLong(0)
    val bytes: Long get() = served.get()

    fun record(start: Long, len: Int) {
      requests.add(start to len)
      served.addAndGet(len.toLong())
    }
  }

  @Test
  fun installsThroughRangesAndPassesTheDigestGate() = runBlocking {
    val alpha = Random(1).nextBytes(160_000)
    val beta = Random(2).nextBytes(40_000)
    val model = model(
      "demo",
      file("alpha.bin", alpha) to alpha,
      file("beta.bin", beta) to beta,
    )
    val (base, stats) = serve(mapOf("alpha.bin" to alpha, "beta.bin" to beta))
    val root = tempDir()
    val installer = installer(root, segments = 4)

    val result = installer.install(model, baseUrl = base)

    assertTrue(result.ok, "install must succeed against a range-capable server")
    assertTrue(installer.isInstalled(model))
    assertTrue(installer.verify(model))
    assertTrue(File(installer.dir(model), "alpha.bin").readBytes().contentEquals(alpha))
    assertFalse(installer.partialDir(model).exists(), "partial tree must be cleaned up")
    assertEquals(alpha.size + beta.size, stats.bytes.toInt(), "each byte must be fetched exactly once")
  }

  @Test
  fun digestMismatchInstallsNothingAndReportsIntegrity() = runBlocking {
    val bytes = Random(3).nextBytes(64_000)
    val badDigest = "0".repeat(64)
    val model = model("bad", file("data.bin", bytes, digestOverride = badDigest) to bytes)
    val (base, _) = serve(mapOf("data.bin" to bytes))
    val root = tempDir()
    val installer = installer(root, segments = 2)

    val result = installer.install(model, baseUrl = base)

    assertEquals(
      PopopxModelInstallResult.Failed(PopopxModelInstallFailure.Integrity),
      result,
      "wrong bytes from every source are an integrity failure, not a transport one",
    )
    assertFalse(installer.isInstalled(model), "nothing may enter the install directory")
    assertFalse(File(installer.dir(model), "data.bin").exists())
    assertFalse(installer.verify(model))
  }

  @Test
  fun resumesFromPartialSegmentsWithoutRefetchingThem() = runBlocking {
    val bytes = Random(4).nextBytes(100_000)
    val model = model("resume", file("part.bin", bytes) to bytes)
    val (base, stats) = serve(mapOf("part.bin" to bytes))
    val root = tempDir()
    val installer = installer(root, segments = 2)

    // Simulate an interrupted run: segment 0 complete (50 000 B), segment 1 half done (20 000 B).
    val segDir = File(installer.partialDir(model), "part.bin.segments").apply { mkdirs() }
    File(segDir, "seg000").writeBytes(bytes.copyOfRange(0, 50_000))
    File(segDir, "seg001").writeBytes(bytes.copyOfRange(50_000, 70_000))

    val result = installer.install(model, baseUrl = base)

    assertTrue(result.ok)
    assertTrue(installer.verify(model))
    assertEquals(30_000L, stats.bytes, "only the missing tail may be fetched")
    assertTrue(stats.requests.any { it.first == 70_000L }, "resume must ask from the first missing byte")
  }

  @Test
  fun ignoredRangeFailsInsteadOfSplicingAPrefix() = runBlocking {
    val bytes = Random(5).nextBytes(20_000)
    val model = model("norange", file("x.bin", bytes) to bytes)
    val (base, _) = serve(mapOf("x.bin" to bytes), ignoreRange = true)
    val root = tempDir()
    val installer = installer(root, segments = 2)

    val result = installer.install(model, baseUrl = base)

    assertEquals(
      PopopxModelInstallResult.Failed(PopopxModelInstallFailure.Integrity),
      result,
      "a server that ignores Range must not yield a corrupt install",
    )
    assertFalse(File(installer.dir(model), "x.bin").exists())
  }

  @Test
  fun uninstallRemovesInstallAndPartialTrees() = runBlocking {
    val bytes = Random(6).nextBytes(30_000)
    val model = model("drop", file("y.bin", bytes) to bytes)
    val (base, _) = serve(mapOf("y.bin" to bytes))
    val root = tempDir()
    val installer = installer(root, segments = 2)
    assertTrue(installer.install(model, baseUrl = base).ok)

    installer.uninstall(model)

    assertFalse(installer.dir(model).exists())
    assertFalse(installer.partialDir(model).exists())
    assertFalse(installer.isInstalled(model))
  }

  @Test
  fun cancelledRunInstallsNothingAndRetriesCleanly() = runBlocking {
    val bytes = Random(7).nextBytes(48_000)
    val model = model("cancel", file("z.bin", bytes) to bytes)
    val (base, _) = serve(mapOf("z.bin" to bytes))
    val root = tempDir()
    val installer = installer(root, segments = 2)

    val cancelled = installer.install(model, baseUrl = base, isCancelled = { true })
    assertEquals(PopopxModelInstallResult.Cancelled, cancelled, "a user cancel is not a failure")
    assertFalse(installer.isInstalled(model))

    val result = installer.install(model, baseUrl = base)
    assertTrue(result.ok)
    assertTrue(installer.verify(model))
  }

  @Test
  fun unreachableSourcesFailWithTheNetworkCause() = runBlocking {
    val bytes = Random(8).nextBytes(10_000)
    val model = model("unreachable", file("n.bin", bytes) to bytes)
    val root = tempDir()
    val port = deadPort()
    val installer = PopopxModelInstaller(root, segments = 2) { url ->
      listOf(url, url.replace(Regex("127\\.0\\.0\\.1:\\d+"), "127.0.0.1:$port"))
    }

    val result = installer.install(model, baseUrl = "http://127.0.0.1:${deadPort()}")

    assertEquals(PopopxModelInstallResult.Failed(PopopxModelInstallFailure.Network), result)
  }

  @Test
  fun httpStatusFailureCarriesTheCode() = runBlocking {
    val model = model("missing", file("absent.bin", Random(9).nextBytes(200)) to ByteArray(200))
    val (base, stats) = serve(emptyMap())
    val root = tempDir()
    val installer = installer(root, segments = 2)

    val result = installer.install(model, baseUrl = base)

    assertEquals(PopopxModelInstallResult.Failed(PopopxModelInstallFailure.Http(404)), result)
    assertTrue(stats.bytes == 0L, "a 404 delivers no bytes")
  }

  @Test
  fun diskPreflightRefusesBeforeAnyByteMoves() = runBlocking {
    val fake = PopopxLocalModelFile("huge.bin", 5_000_000_000_000_000, "0".repeat(64))
    val model = PopopxLocalModel("huge", "Huge", "1T", "test/huge", "0000", listOf(fake))
    val (base, stats) = serve(mapOf("huge.bin" to ByteArray(8)))
    val root = tempDir()
    val installer = installer(root, segments = 2)

    val result = installer.install(model, baseUrl = base)

    assertEquals(PopopxModelInstallResult.Failed(PopopxModelInstallFailure.NotEnoughSpace), result)
    assertEquals(0L, stats.bytes, "the budget must refuse before the network is touched")
  }

  @Test
  fun finalizeWriteFailureIsTyped() = runBlocking {
    val bytes = Random(10).nextBytes(32_000)
    val model = model("blocked", file("w.bin", bytes) to bytes)
    val (base, _) = serve(mapOf("w.bin" to bytes))
    val root = tempDir()
    val installer = installer(root, segments = 2)
    // The install directory cannot exist: a plain file occupies its path, so the finalize move fails.
    installer.dir(model).apply { parentFile.mkdirs(); writeText("occupied") }

    val result = installer.install(model, baseUrl = base)

    assertEquals(PopopxModelInstallResult.Failed(PopopxModelInstallFailure.SaveFailed), result)
  }

  @Test
  fun aDeadPrimaryDemotesToTheMirrorWithinABoundedNumberOfAttempts() = runBlocking {
    val alpha = Random(11).nextBytes(90_000)
    val beta = Random(12).nextBytes(30_000)
    val model = model(
      "mirror",
      file("alpha.bin", alpha) to alpha,
      file("beta.bin", beta) to beta,
    )
    val (good, stats) = serve(mapOf("alpha.bin" to alpha, "beta.bin" to beta))
    val (brokenPort, accepts) = brokenSource()
    val root = tempDir()
    val installer = PopopxModelInstaller(root, segments = 2) { url ->
      listOf(url.replace(Regex("127\\.0\\.0\\.1:\\d+"), "127.0.0.1:$brokenPort"), url)
    }

    val result = installer.install(model, baseUrl = good)

    assertTrue(result.ok, "the second source must deliver the same pinned bytes")
    assertTrue(installer.verify(model))
    assertEquals(alpha.size + beta.size, stats.bytes.toInt())
    // 2 segments × 4 bounded attempts = 8 request attempts; HttpURLConnection retries an idempotent
    // GET once on a corrupt connection, so the socket sees up to 16. The demotion means the second
    // file never touches the dead host at all — without it the count would double again.
    assertTrue(
      accepts.get() <= 20,
      "a dead source must cost a bounded number of connections, saw ${accepts.get()}",
    )
  }

  @Test
  fun aPocketInstallTriesPrimaryThenMirrorThenTheSecondOfficialHost() {
    val installer = PopopxModelInstaller(tempDir())
    val pocket = PopopxLocalModelCatalog.pocket03
    val weight = pocket.files.last()
    val commit = pocket.commit
    assertEquals(
      listOf(
        "https://huggingface.co/taobao-mnn/MNN-Pocket-0.3B-MNN/resolve/$commit/llm.mnn.weight",
        "https://hf-mirror.com/taobao-mnn/MNN-Pocket-0.3B-MNN/resolve/$commit/llm.mnn.weight",
        "https://modelscope.cn/models/MNN/MNN-Pocket-0.3B-MNN/resolve/92aaad61ae9ecc5a560402a70d1583c08f1c6442/llm.mnn.weight",
      ),
      installer.candidateUrls(pocket, weight, PopopxLocalModel.POPOPX_HF_BASE),
      "primary first, its host-swapped mirror next, then ModelScope on its own pinned revision",
    )
  }

  @Test
  fun aLoopbackBaseNeverFallsThroughToThePublicAlternates() {
    val installer = PopopxModelInstaller(tempDir())
    val pocket = PopopxLocalModelCatalog.pocket03
    val weight = pocket.files.last()
    assertEquals(
      listOf("http://127.0.0.1:9/taobao-mnn/MNN-Pocket-0.3B-MNN/resolve/${pocket.commit}/llm.mnn.weight"),
      installer.candidateUrls(pocket, weight, "http://127.0.0.1:9"),
      "a test or custom base must not reach the public internet through the alternates",
    )
  }

  @Test
  fun resultTypesStayDistinct() {
    assertIs<PopopxModelInstallResult.Failed>(PopopxModelInstallResult.Failed(PopopxModelInstallFailure.Unexpected))
    assertFalse(PopopxModelInstallResult.Cancelled.ok)
    assertFalse(PopopxModelInstallResult.Failed(PopopxModelInstallFailure.Network).ok)
    assertTrue(PopopxModelInstallResult.Installed.ok)
  }
}
