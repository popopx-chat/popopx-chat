package chat.popopx.desktop.localai

import chat.popopx.common.localai.PopopxLocalModel
import chat.popopx.common.localai.PopopxLocalModelFile
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.util.Collections
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * Drives [PopopxModelInstaller] against a loopback HTTP server with real Range handling: the
 * descriptors here are generated, not the pinned catalog — the catalog's digests are checked in
 * their own test, and these tests are about the transport and the gate.
 */
class PopopxModelInstallerTest {
  private var server: HttpServer? = null
  private val tempRoots = ArrayList<File>()

  @AfterTest
  fun tearDown() {
    server?.stop(0)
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
    val installer = PopopxModelInstaller(root, segments = 4)

    val installed = installer.install(model, baseUrl = base)

    assertTrue(installed, "install must succeed against a range-capable server")
    assertTrue(installer.isInstalled(model))
    assertTrue(installer.verify(model))
    assertTrue(File(installer.dir(model), "alpha.bin").readBytes().contentEquals(alpha))
    assertFalse(installer.partialDir(model).exists(), "partial tree must be cleaned up")
    assertEquals(alpha.size + beta.size, stats.bytes.toInt(), "each byte must be fetched exactly once")
  }

  @Test
  fun digestMismatchInstallsNothing() = runBlocking {
    val bytes = Random(3).nextBytes(64_000)
    val badDigest = "0".repeat(64)
    val model = model("bad", file("data.bin", bytes, digestOverride = badDigest) to bytes)
    val (base, _) = serve(mapOf("data.bin" to bytes))
    val root = tempDir()
    val installer = PopopxModelInstaller(root, segments = 2)

    val installed = installer.install(model, baseUrl = base)

    assertFalse(installed)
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
    val installer = PopopxModelInstaller(root, segments = 2)

    // Simulate an interrupted run: segment 0 complete (50 000 B), segment 1 half done (20 000 B).
    val segDir = File(installer.partialDir(model), "part.bin.segments").apply { mkdirs() }
    File(segDir, "seg000").writeBytes(bytes.copyOfRange(0, 50_000))
    File(segDir, "seg001").writeBytes(bytes.copyOfRange(50_000, 70_000))

    val installed = installer.install(model, baseUrl = base)

    assertTrue(installed)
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
    val installer = PopopxModelInstaller(root, segments = 2)

    val installed = installer.install(model, baseUrl = base)

    assertFalse(installed, "a server that ignores Range must not yield a corrupt install")
    assertFalse(File(installer.dir(model), "x.bin").exists())
  }

  @Test
  fun uninstallRemovesInstallAndPartialTrees() = runBlocking {
    val bytes = Random(6).nextBytes(30_000)
    val model = model("drop", file("y.bin", bytes) to bytes)
    val (base, _) = serve(mapOf("y.bin" to bytes))
    val root = tempDir()
    val installer = PopopxModelInstaller(root, segments = 2)
    assertTrue(installer.install(model, baseUrl = base))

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
    val installer = PopopxModelInstaller(root, segments = 2)

    val cancelled = installer.install(model, baseUrl = base, isCancelled = { true })
    assertFalse(cancelled)
    assertFalse(installer.isInstalled(model))

    val installed = installer.install(model, baseUrl = base)
    assertTrue(installed)
    assertTrue(installer.verify(model))
  }
}
