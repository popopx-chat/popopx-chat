package chat.popopx.desktop.localai

import chat.popopx.common.localai.PopopxLocalModel
import chat.popopx.common.platform.Log
import chat.popopx.common.platform.TAG
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicLong

/**
 * Segmented, resumable model downloader with a whole-file digest gate.
 *
 * Nothing enters the install directory until every byte of a file has arrived *and* the file's
 * SHA-256 equals the pinned digest in [PopopxLocalModel]. Segments and the assembled `.part` live
 * in a sibling `<id>.partial` tree, so a cancelled or crashed download resumes instead of
 * restarting a 1.1 GB transfer.
 *
 * The installer takes its root and base URL as parameters so tests can drive it against a loopback
 * HTTP server with Range support; the shipped manager binds it to the user's preferences directory
 * and `https://huggingface.co`.
 */
class PopopxModelInstaller(private val root: File, private val segments: Int = 8) {

  fun dir(model: PopopxLocalModel): File = File(root, model.id)

  fun partialDir(model: PopopxLocalModel): File = File(root, "${model.id}.partial")

  fun expectedDir(model: PopopxLocalModel): File = File(root, "${model.id}.expected")

  /** Cheap install check: every file present at its exact byte size. Digests are checked by [verify]. */
  fun isInstalled(model: PopopxLocalModel): Boolean =
    isInstalled(dir(model), model)

  fun isInstalled(directory: File, model: PopopxLocalModel): Boolean =
    model.files.all { file ->
      val candidate = File(directory, file.name)
      candidate.isFile && candidate.length() == file.bytes
    }

  /** Full SHA-256 verification, reporting progress only for files that pass. */
  fun verify(model: PopopxLocalModel, onProgress: (Long, Long) -> Unit = { _, _ -> }): Boolean {
    val total = model.totalBytes
    var done = 0L
    for (file in model.files) {
      val candidate = File(dir(model), file.name)
      if (!candidate.isFile || candidate.length() != file.bytes) return false
      if (!sha256(candidate).equals(file.sha256, ignoreCase = true)) {
        Log.e(TAG, "local model ${model.id}/${file.name} failed its digest")
        return false
      }
      done += file.bytes
      onProgress(done, total)
    }
    return true
  }

  /**
   * Downloads and installs [model]. Returns true only when the whole model verifies.
   * [isCancelled] is polled between read chunks; a cancelled run leaves resumable part files.
   */
  suspend fun install(
    model: PopopxLocalModel,
    baseUrl: String = PopopxLocalModel.POPOPX_HF_BASE,
    isCancelled: () -> Boolean = { false },
    onProgress: (Long, Long) -> Unit = { _, _ -> },
  ): Boolean = withContext(Dispatchers.IO) {
    root.mkdirs()
    val target = dir(model)
    val partial = partialDir(model)
    partial.mkdirs()
    val doneBytes = AtomicLong(0)

    // Count what an interrupted run already brought in, so the bar starts where the last run ended.
    model.files.forEach { file ->
      doneBytes.addAndGet(segmentDir(partial, file.name).listFiles()?.sumOf { it.length() } ?: 0L)
    }

    val ticker = launch {
      while (true) {
        onProgress(doneBytes.get().coerceAtMost(model.totalBytes), model.totalBytes)
        delay(300)
      }
    }
    try {
      for (file in model.files) {
        if (isCancelled()) return@withContext false
        val existing = File(target, file.name)
        if (existing.isFile && existing.length() == file.bytes && sha256(existing).equals(file.sha256, ignoreCase = true)) {
          continue
        }
        val fetched = fetchFile(model.fileUrl(file, baseUrl), file.name, file.bytes, partial, file.sha256, isCancelled, doneBytes)
        if (!fetched) return@withContext false
      }
      if (isCancelled()) return@withContext false
      // Everything verified in the partial tree; move the verified files into place. A file that
      // was already installed and digest-checked above has no `.verified` marker and stays put.
      target.mkdirs()
      for (file in model.files) {
        val verified = File(partial, "${file.name}.verified")
        val destination = File(target, file.name)
        if (!verified.isFile) {
          if (!(destination.isFile && destination.length() == file.bytes)) return@withContext false
          continue
        }
        if (!destination.exists() || destination.length() != file.bytes) {
          if (destination.exists()) destination.delete()
          if (!verified.renameTo(destination)) {
            verified.copyTo(destination, overwrite = true)
            verified.delete()
          }
        } else {
          verified.delete()
        }
      }
      partial.deleteRecursively()
      onProgress(model.totalBytes, model.totalBytes)
      true
    } finally {
      ticker.cancel()
    }
  }

  fun uninstall(model: PopopxLocalModel) {
    runCatching { dir(model).deleteRecursively() }
    runCatching { partialDir(model).deleteRecursively() }
  }

  // ---------------------------------------------------------------- internals

  private fun segmentDir(partial: File, name: String) = File(partial, "$name.segments")

  private suspend fun fetchFile(
    url: String,
    name: String,
    size: Long,
    partial: File,
    digest: String,
    isCancelled: () -> Boolean,
    doneBytes: AtomicLong,
  ): Boolean {
    val verified = File(partial, "$name.verified")
    if (verified.isFile && verified.length() == size && sha256(verified).equals(digest, ignoreCase = true)) return true
    verified.delete()

    val per = (size + segments - 1) / segments
    val segDir = segmentDir(partial, name)
    segDir.mkdirs()
    coroutineScope {
      (0 until segments).mapNotNull { index ->
        val start = index * per
        if (start >= size) return@mapNotNull null
        val end = minOf(size - 1, start + per - 1)
        async(Dispatchers.IO) { fetchSegment(url, segDir, index, start, end, isCancelled, doneBytes) }
      }.awaitAll().let { results ->
        if (results.any { !it }) return@coroutineScope
      }
      // All segments complete: assemble, then gate on the whole-file digest.
      val assembled = File(partial, "$name.part")
      assembled.delete()
      assembled.outputStream().use { out ->
        for (index in 0 until segments) {
          val start = index * per
          if (start >= size) break
          val segment = File(segDir, "seg%03d".format(index))
          if (!segment.isFile) return@coroutineScope
          segment.inputStream().use { it.copyTo(out, 1 shl 16) }
        }
      }
      if (assembled.length() == size && sha256(assembled).equals(digest, ignoreCase = true)) {
        assembled.renameTo(verified)
        segDir.deleteRecursively()
      } else {
        Log.e(TAG, "local model file $name failed assembly digest")
        assembled.delete()
        segDir.deleteRecursively()
      }
    }
    return verified.isFile && verified.length() == size
  }

  private fun fetchSegment(
    url: String,
    segDir: File,
    index: Int,
    start: Long,
    end: Long,
    isCancelled: () -> Boolean,
    doneBytes: AtomicLong,
  ): Boolean {
    val target = File(segDir, "seg%03d".format(index))
    val want = end - start + 1
    var attempts = 0
    var rangeIgnored = 0
    while (attempts < 200) {
      if (isCancelled()) return false
      val have = if (target.isFile) target.length() else 0L
      if (have >= want) return true
      var connection: HttpURLConnection? = null
      try {
        connection = openFollowingRedirects(url, start + have, end)
        val code = connection.responseCode
        if (code == 200 && start + have > 0) {
          // The server ignored Range. Treating this as bytes-from-zero would splice a duplicate
          // prefix into the segment; abort this attempt instead and let the retry budget decide.
          throw java.io.IOException("server ignored the Range header")
        }
        if (code != 206 && code != 200) {
          Log.e(TAG, "local model segment $index: HTTP $code")
          attempts++
          sleepQuietly(2_000)
          continue
        }
        var copied = 0L
        connection.inputStream.use { input ->
          target.appendBytes { out ->
            val buffer = ByteArray(1 shl 16)
            while (true) {
              if (isCancelled()) return@appendBytes false
              val read = input.read(buffer)
              if (read < 0) break
              out.write(buffer, 0, read)
              copied += read
              doneBytes.addAndGet(read.toLong())
              if (have + copied >= want) break
            }
            true
          }
        }
        attempts = 0
      } catch (e: Throwable) {
        Log.e(TAG, "local model segment $index: ${e.message}")
        if (e.message == "server ignored the Range header") {
          // No retry can teach a server to honour ranges; three refusals in a row are final.
          rangeIgnored++
          if (rangeIgnored >= 3) return false
        }
        attempts++
        sleepQuietly(2_000)
      } finally {
        runCatching { connection?.disconnect() }
      }
    }
    return target.isFile && target.length() >= want
  }

  private fun File.appendBytes(block: (java.io.OutputStream) -> Boolean): Boolean =
    runCatching { appendOutputStream().use { out -> block(out) } }.getOrDefault(false)

  private fun File.appendOutputStream() = java.io.FileOutputStream(this, true)

  /**
   * Redirects are followed by hand rather than by `HttpURLConnection`, because the built-in
   * follower does not resend `Range` reliably: a redirect that dropped it would return the file
   * from byte zero into a segment that starts in the middle.
   */
  private fun openFollowingRedirects(url: String, rangeFrom: Long, rangeTo: Long): HttpURLConnection {
    var current = URL(url)
    for (hop in 0 until 6) {
      val proxy = if (current.host in loopbackHosts) Proxy.NO_PROXY else proxyFromEnvironment()
      val connection = (current.openConnection(proxy) as HttpURLConnection).apply {
        connectTimeout = 20_000
        readTimeout = 60_000
        instanceFollowRedirects = false
        setRequestProperty("Range", "bytes=$rangeFrom-$rangeTo")
        setRequestProperty("User-Agent", "POPOPX-macOS/1.2")
      }
      val code = connection.responseCode
      if (code in 300..399) {
        val location = connection.getHeaderField("Location")
        connection.disconnect()
        if (location.isNullOrBlank()) throw java.io.IOException("redirect without Location")
        current = URL(current, location)
      } else {
        return connection
      }
    }
    throw java.io.IOException("too many redirects")
  }

  private fun sleepQuietly(millis: Long) {
    runCatching { Thread.sleep(millis) }
  }

  companion object {
    private val loopbackHosts = setOf("127.0.0.1", "localhost", "[::1]", "::1")

    fun sha256(file: File): String {
      val digest = MessageDigest.getInstance("SHA-256")
      file.inputStream().use { input ->
        val buffer = ByteArray(1 shl 20)
        while (true) {
          val read = input.read(buffer)
          if (read < 0) break
          digest.update(buffer, 0, read)
        }
      }
      return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** `https_proxy`/`HTTPS_PROXY` for users behind a proxy; loopback tests set neither. */
    fun proxyFromEnvironment(): Proxy {
      val raw = System.getenv("https_proxy") ?: System.getenv("HTTPS_PROXY") ?: return Proxy.NO_PROXY
      val value = raw.trim().removePrefix("http://").removePrefix("https://").trimEnd('/')
      val host = value.substringBefore(':')
      val port = value.substringAfter(':', "80").toIntOrNull() ?: return Proxy.NO_PROXY
      if (host.isEmpty()) return Proxy.NO_PROXY
      return Proxy(Proxy.Type.HTTP, InetSocketAddress(host, port))
    }
  }
}
