package chat.popopx.desktop.localai

import chat.popopx.common.localai.PopopxLocalModel
import chat.popopx.common.localai.PopopxLocalModelFile
import chat.popopx.common.localai.PopopxLocalModelMirrors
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
import java.io.IOException
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.NoRouteToHostException
import java.net.Proxy
import java.net.URI
import java.net.URL
import java.net.UnknownHostException
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * What the engines page shows under a model row after a failed install; mirrors the iOS
 * `PopopxMNNInstallFailure` taxonomy so the three platforms explain a dead download the same way.
 * A user cancellation is not a failure and has no case here.
 */
sealed class PopopxModelInstallFailure {
  /** No bytes flowed: connection refused, DNS failure or timeouts on every candidate. */
  data object Network : PopopxModelInstallFailure()

  /** The server answered with a status that could not deliver the file. */
  data class Http(val status: Int) : PopopxModelInstallFailure()

  /** The volume cannot hold the staging + install copies this download needs. */
  data object NotEnoughSpace : PopopxModelInstallFailure()

  /** Bytes arrived but the pinned size/digest did not match on every candidate. */
  data object Integrity : PopopxModelInstallFailure()

  /** Writing to disk failed for a reason other than space. */
  data object SaveFailed : PopopxModelInstallFailure()

  data object Unexpected : PopopxModelInstallFailure()
}

sealed class PopopxModelInstallResult {
  data object Installed : PopopxModelInstallResult()
  data object Cancelled : PopopxModelInstallResult()
  data class Failed(val cause: PopopxModelInstallFailure) : PopopxModelInstallResult()

  val ok: Boolean get() = this is Installed
}

/**
 * Segmented, resumable model downloader with a whole-file digest gate.
 *
 * Nothing enters the install directory until every byte of a file has arrived *and* the file's
 * SHA-256 equals the pinned digest in [PopopxLocalModel]. Segments and the assembled `.part` live
 * in a sibling `<id>.partial` tree, so a cancelled or crashed download resumes instead of
 * restarting a 1.1 GB transfer.
 *
 * Every file is tried against [PopopxLocalModelMirrors.candidates] in order — the pinned
 * huggingface.co URL first, then `hf-mirror.com` with the same path — followed by the model's
 * [PopopxLocalModel.alternates] (ModelScope, pinned to that host's own revision). The alternate
 * official host only joins when the install targets the real pinned base; a loopback test server
 * never causes a request to the public internet. A host that just failed is demoted for the
 * remaining files of this install, and a connect-class failure aborts all segments of the current
 * file at once, so an unreachable primary costs a bounded number of attempts per install instead
 * of 8 segments × 200 retries per file. The digest gate runs after every host attempt: wrong
 * bytes are a reason to try the next source, never to install them.
 *
 * The installer takes its root and base URL as parameters so tests can drive it against a loopback
 * HTTP server with Range support; the shipped manager binds it to the user's preferences directory
 * and `https://huggingface.co`.
 */
class PopopxModelInstaller(
  private val root: File,
  private val segments: Int = 8,
  /** Ordered sources for one URL; injectable so tests can point a "mirror" at loopback. */
  private val sources: (String) -> List<String> = PopopxLocalModelMirrors::candidates,
) {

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
   * Downloads and installs [model]. [isCancelled] is polled between read chunks; a cancelled run
   * leaves resumable part files. The result is typed: the manager renders network / HTTP status /
   * disk-space / integrity / write failures as distinct reasons.
   */
  suspend fun install(
    model: PopopxLocalModel,
    baseUrl: String = PopopxLocalModel.POPOPX_HF_BASE,
    isCancelled: () -> Boolean = { false },
    onProgress: (Long, Long) -> Unit = { _, _ -> },
  ): PopopxModelInstallResult = withContext(Dispatchers.IO) {
    root.mkdirs()
    val target = dir(model)
    val partial = partialDir(model)
    partial.mkdirs()

    // Peak usage during a run is the staging segments plus the assembled copy; on a reinstall the
    // previous sealed copy is still on disk, so the install side is max(new, existing). Mirrors
    // iOS `PopopxMNNStorageBudget`.
    val partialBytes = model.files.sumOf { file ->
      segmentDir(partial, file.name).listFiles()?.sumOf { it.length() } ?: 0L
    }
    val installedBytes = model.files.sumOf { file ->
      File(target, file.name).takeIf { it.isFile }?.length() ?: 0L
    }
    val required = model.totalBytes + maxOf(model.totalBytes, installedBytes) + STORAGE_HEADROOM_BYTES
    val usable = runCatching { root.usableSpace }.getOrNull()
    if (usable != null && usable < required) {
      Log.e(TAG, "local model ${model.id}: needs $required B, volume has $usable B")
      return@withContext PopopxModelInstallResult.Failed(PopopxModelInstallFailure.NotEnoughSpace)
    }

    val doneBytes = AtomicLong(partialBytes)

    val ticker = launch {
      while (true) {
        onProgress(doneBytes.get().coerceAtMost(model.totalBytes), model.totalBytes)
        delay(300)
      }
    }
    try {
      // A host that just failed is tried last for the remaining files, so one unreachable
      // primary costs one timeout per install, not one per file (iOS parity).
      val failedHosts = mutableSetOf<String>()
      for (file in model.files) {
        if (isCancelled()) return@withContext PopopxModelInstallResult.Cancelled
        val existing = File(target, file.name)
        if (existing.isFile && existing.length() == file.bytes && sha256(existing).equals(file.sha256, ignoreCase = true)) {
          continue
        }
        when (val fetched = fetchFile(model, file, baseUrl, partial, failedHosts, isCancelled, doneBytes)) {
          FetchOutcome.Ok -> Unit
          FetchOutcome.Cancelled -> return@withContext PopopxModelInstallResult.Cancelled
          is FetchOutcome.HostFailed -> return@withContext PopopxModelInstallResult.Failed(fetched.cause)
          is FetchOutcome.Fatal -> return@withContext PopopxModelInstallResult.Failed(fetched.cause)
        }
      }
      if (isCancelled()) return@withContext PopopxModelInstallResult.Cancelled
      // Everything verified in the partial tree; move the verified files into place. A file that
      // was already installed and digest-checked above has no `.verified` marker and stays put.
      try {
        target.mkdirs()
        for (file in model.files) {
          val verified = File(partial, "${file.name}.verified")
          val destination = File(target, file.name)
          if (!verified.isFile) {
            if (!(destination.isFile && destination.length() == file.bytes)) {
              return@withContext PopopxModelInstallResult.Failed(PopopxModelInstallFailure.SaveFailed)
            }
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
      } catch (e: Throwable) {
        Log.e(TAG, "local model ${model.id}: cannot move verified files: ${e.message}")
        return@withContext PopopxModelInstallResult.Failed(
          if (e.isOutOfSpace()) PopopxModelInstallFailure.NotEnoughSpace else PopopxModelInstallFailure.SaveFailed,
        )
      }
      onProgress(model.totalBytes, model.totalBytes)
      PopopxModelInstallResult.Installed
    } finally {
      ticker.cancel()
    }
  }

  fun uninstall(model: PopopxLocalModel) {
    runCatching { dir(model).deleteRecursively() }
    runCatching { partialDir(model).deleteRecursively() }
  }

  // ---------------------------------------------------------------- internals

  private sealed class FetchOutcome {
    data object Ok : FetchOutcome()
    data object Cancelled : FetchOutcome()
    data class HostFailed(val cause: PopopxModelInstallFailure) : FetchOutcome()
    data class Fatal(val cause: PopopxModelInstallFailure) : FetchOutcome()
  }

  /** One candidate host's attempt: shared across its parallel segments, so a dead host stops all of them. */
  private class HostAttempt {
    val dead = AtomicBoolean(false)

    @Volatile var cause: PopopxModelInstallFailure? = null

    @Volatile var fatal: PopopxModelInstallFailure? = null

    fun fail(cause: PopopxModelInstallFailure) {
      if (this.cause == null) this.cause = cause
      dead.set(true)
    }

    fun abortFatal(cause: PopopxModelInstallFailure) {
      fatal = cause
      dead.set(true)
    }
  }

  private fun segmentDir(partial: File, name: String) = File(partial, "$name.segments")

  /**
   * Ordered sources for one file: the primary with its host-swapped mirror first, then the
   * model's second official host (ModelScope). Alternates are only reachable on a real install —
   * a loopback base URL must never fall through to the public internet.
   */
  internal fun candidateUrls(model: PopopxLocalModel, file: PopopxLocalModelFile, baseUrl: String): List<String> {
    val primary = sources(model.fileUrl(file, baseUrl))
    val alternates = if (baseUrl == PopopxLocalModel.POPOPX_HF_BASE) model.alternateFileUrls(file) else emptyList()
    return (primary + alternates).distinct()
  }

  /** Demotion key: scheme+host+port. `huggingface.co` and `hf-mirror.com` never share one. */
  private fun sourceKey(url: String): String =
    runCatching { URI(url).rawAuthority ?: url }.getOrDefault(url)

  private suspend fun fetchFile(
    model: PopopxLocalModel,
    file: PopopxLocalModelFile,
    baseUrl: String,
    partial: File,
    failedHosts: MutableSet<String>,
    isCancelled: () -> Boolean,
    doneBytes: AtomicLong,
  ): FetchOutcome {
    val verified = File(partial, "${file.name}.verified")
    if (verified.isFile && verified.length() == file.bytes && sha256(verified).equals(file.sha256, ignoreCase = true)) {
      return FetchOutcome.Ok
    }
    verified.delete()

    val candidates = candidateUrls(model, file, baseUrl)
    val ordered = candidates.filter { sourceKey(it) !in failedHosts } + candidates.filter { sourceKey(it) in failedHosts }
    var lastCause: PopopxModelInstallFailure = PopopxModelInstallFailure.Network
    for (candidate in ordered) {
      if (isCancelled()) return FetchOutcome.Cancelled
      when (val attempt = fetchFromHost(candidate, file.name, file.bytes, partial, file.sha256, isCancelled, doneBytes)) {
        FetchOutcome.Ok -> return FetchOutcome.Ok
        FetchOutcome.Cancelled -> return FetchOutcome.Cancelled
        is FetchOutcome.HostFailed -> {
          lastCause = attempt.cause
          failedHosts += sourceKey(candidate)
          Log.e(TAG, "local model ${model.id}/${file.name}: ${sourceKey(candidate)} failed (${attempt.cause})")
        }
        is FetchOutcome.Fatal -> return attempt
      }
    }
    return FetchOutcome.HostFailed(lastCause)
  }

  private suspend fun fetchFromHost(
    url: String,
    name: String,
    size: Long,
    partial: File,
    digest: String,
    isCancelled: () -> Boolean,
    doneBytes: AtomicLong,
  ): FetchOutcome {
    val per = (size + segments - 1) / segments
    val segDir = segmentDir(partial, name)
    segDir.mkdirs()
    val host = HostAttempt()
    var segmentsOk = true
    coroutineScope {
      (0 until segments).mapNotNull { index ->
        val start = index * per
        if (start >= size) return@mapNotNull null
        val end = minOf(size - 1, start + per - 1)
        async(Dispatchers.IO) { fetchSegment(url, segDir, index, start, end, isCancelled, doneBytes, host) }
      }.awaitAll().let { results ->
        segmentsOk = results.all { it }
      }
    }
    if (isCancelled()) return FetchOutcome.Cancelled
    host.fatal?.let { return FetchOutcome.Fatal(it) }
    if (!segmentsOk || host.dead.get()) {
      return FetchOutcome.HostFailed(host.cause ?: PopopxModelInstallFailure.Network)
    }
    // All segments complete: assemble, then gate on the whole-file digest. Wrong bytes from one
    // source are a reason to try the next source, not to fail the install.
    val assembled = File(partial, "$name.part")
    try {
      assembled.delete()
      assembled.outputStream().use { out ->
        for (index in 0 until segments) {
          val start = index * per
          if (start >= size) break
          val segment = File(segDir, "seg%03d".format(index))
          if (!segment.isFile) return FetchOutcome.HostFailed(PopopxModelInstallFailure.Integrity)
          segment.inputStream().use { it.copyTo(out, 1 shl 16) }
        }
      }
    } catch (e: Throwable) {
      Log.e(TAG, "local model file $name: cannot assemble: ${e.message}")
      assembled.delete()
      segDir.deleteRecursively()
      return FetchOutcome.Fatal(
        if (e.isOutOfSpace()) PopopxModelInstallFailure.NotEnoughSpace else PopopxModelInstallFailure.SaveFailed,
      )
    }
    if (assembled.length() == size && sha256(assembled).equals(digest, ignoreCase = true)) {
      assembled.renameTo(verifiedFile(partial, name))
      segDir.deleteRecursively()
      return FetchOutcome.Ok
    }
    Log.e(TAG, "local model file $name failed assembly digest")
    assembled.delete()
    segDir.deleteRecursively()
    return FetchOutcome.HostFailed(PopopxModelInstallFailure.Integrity)
  }

  private fun verifiedFile(partial: File, name: String) = File(partial, "$name.verified")

  private fun fetchSegment(
    url: String,
    segDir: File,
    index: Int,
    start: Long,
    end: Long,
    isCancelled: () -> Boolean,
    doneBytes: AtomicLong,
    host: HostAttempt,
  ): Boolean {
    val target = File(segDir, "seg%03d".format(index))
    val want = end - start + 1
    var attempts = 0
    var rangeIgnored = 0
    while (attempts < MAX_SEGMENT_ATTEMPTS) {
      if (isCancelled() || host.dead.get()) return false
      val have = if (target.isFile) target.length() else 0L
      if (have >= want) return true
      var connection: HttpURLConnection? = null
      try {
        val conn = openFollowingRedirects(url, start + have, end)
        connection = conn
        val code = conn.responseCode
        if (code == 200 && start + have > 0) {
          // The server ignored Range. Treating this as bytes-from-zero would splice a duplicate
          // prefix into the segment; three refusals in a row demote this host for the file.
          rangeIgnored++
          if (rangeIgnored >= 3) {
            host.fail(PopopxModelInstallFailure.Integrity)
            return false
          }
          attempts++
          sleepQuietly(RETRY_DELAY_MS)
          continue
        }
        if (code != 206 && code != 200) {
          Log.e(TAG, "local model segment $index: HTTP $code")
          val retryable = code == 408 || code == 429 || code in 500..599
          if (!retryable || attempts + 1 >= MAX_SEGMENT_ATTEMPTS) {
            host.fail(PopopxModelInstallFailure.Http(code))
            return false
          }
          attempts++
          sleepQuietly(RETRY_DELAY_MS)
          continue
        }
        var copied = 0L
        val completed = target.appendBytes { out ->
          val buffer = ByteArray(1 shl 16)
          while (true) {
            if (isCancelled() || host.dead.get()) return@appendBytes false
            val read = conn.inputStream.read(buffer)
            if (read < 0) break
            out.write(buffer, 0, read)
            copied += read
            doneBytes.addAndGet(read.toLong())
            if (have + copied >= want) break
          }
          true
        }
        if (completed && target.isFile && target.length() >= want) return true
        // A short or broken body resumes from the new offset on the next attempt.
        attempts++
        if (attempts >= MAX_SEGMENT_ATTEMPTS) {
          host.fail(PopopxModelInstallFailure.Network)
          return false
        }
        sleepQuietly(RETRY_DELAY_MS)
      } catch (e: Throwable) {
        if (isCancelled()) return false
        if (host.dead.get()) return false
        if (e.isOutOfSpace()) {
          host.abortFatal(PopopxModelInstallFailure.NotEnoughSpace)
          return false
        }
        Log.e(TAG, "local model segment $index: ${e.message}")
        attempts++
        if (e is UnknownHostException || e is ConnectException || e is NoRouteToHostException) {
          host.fail(PopopxModelInstallFailure.Network)
          return false
        }
        if (attempts >= MAX_SEGMENT_ATTEMPTS) {
          host.fail(PopopxModelInstallFailure.Network)
          return false
        }
        sleepQuietly(RETRY_DELAY_MS)
      } finally {
        runCatching { connection?.disconnect() }
      }
    }
    if (!host.dead.get()) host.fail(PopopxModelInstallFailure.Network)
    return false
  }

  private fun Throwable.isOutOfSpace(): Boolean =
    message?.contains("No space left", ignoreCase = true) == true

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
        // The same 10 s idle budget iOS uses: a black-holed primary demotes to the mirror after
        // one timeout, not after a segment's retry budget.
        connectTimeout = CONNECT_TIMEOUT_MS
        readTimeout = READ_TIMEOUT_MS
        instanceFollowRedirects = false
        setRequestProperty("Range", "bytes=$rangeFrom-$rangeTo")
        setRequestProperty("User-Agent", "POPOPX-macOS/1.2")
      }
      val code = connection.responseCode
      if (code in 300..399) {
        val location = connection.getHeaderField("Location")
        connection.disconnect()
        if (location.isNullOrBlank()) throw IOException("redirect without Location")
        current = URL(current, location)
      } else {
        return connection
      }
    }
    throw IOException("too many redirects")
  }

  private fun sleepQuietly(millis: Long) {
    runCatching { Thread.sleep(millis) }
  }

  companion object {
    /** Staging segments + assembled copy side by side, same budget as iOS `PopopxMNNStorageBudget`. */
    private const val STORAGE_HEADROOM_BYTES = 64L * 1024 * 1024

    private const val MAX_SEGMENT_ATTEMPTS = 4
    private const val RETRY_DELAY_MS = 2_000L
    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 60_000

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
