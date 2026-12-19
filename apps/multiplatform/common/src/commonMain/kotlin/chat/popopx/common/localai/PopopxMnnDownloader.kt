package chat.popopx.common.localai

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URI
import java.net.URL

/** Why a transport could not deliver a file; the manager turns this into the row's failure copy. */
enum class PopopxMnnDownloadFailureKind {
  /** No usable answer at all: connect/read timeout, DNS failure, connection reset. */
  NETWORK,

  /** The server answered, but unusably: non-200/206 status, broken redirect, Range refused. */
  HTTP,

  /** The local side failed: the segment file or the assembled file could not be written. */
  WRITE,

  /** Anything else — an unusable request, a rename that the filesystem refused for another reason. */
  OTHER,
}

sealed class PopopxMnnDownloadResult {
  object Downloaded : PopopxMnnDownloadResult()
  data class Failed(val kind: PopopxMnnDownloadFailureKind) : PopopxMnnDownloadResult()
}

/** The mainland-reachable mirror of Hugging Face, path-for-path (hf-mirror.com). */
const val POPOPX_MNN_MIRROR_HOST = "hf-mirror.com"

/**
 * The per-file source list the manager walks: the catalog URL itself first, then — for Hugging
 * Face URLs — the same path on [POPOPX_MNN_MIRROR_HOST]. The derivation is a pure host swap, so
 * the mirror is asked for the exact object the signed manifest describes; the size and SHA-256
 * gates downstream still have the last word over whatever either host actually serves.
 */
fun popopxMnnDownloadSources(primaryUrl: String): List<String> {
  val parsed = try {
    URI(primaryUrl)
  } catch (e: Exception) {
    return listOf(primaryUrl)
  }
  if (!parsed.host.equals("huggingface.co", ignoreCase = true)) return listOf(primaryUrl)
  val mirror = try {
    URI("https", POPOPX_MNN_MIRROR_HOST, parsed.path ?: "", parsed.query, null).toString()
  } catch (e: Exception) {
    return listOf(primaryUrl)
  }
  return listOf(primaryUrl, mirror)
}

/**
 * The transport's disk layout for one file's resumable state, exposed so the manager can discard
 * it when it abandons one source and starts another — the segments a failed host wrote must never
 * be resumed against a different host.
 */
fun popopxMnnPartialDir(destination: File): File =
  File(destination.parentFile, "${destination.name}.partial")

interface PopopxMnnFileTransport {
  /**
   * Downloads [url] to [destination]. [PopopxMnnDownloadResult.Downloaded] only when every
   * segment is complete; otherwise [PopopxMnnDownloadResult.Failed] carries the reason class.
   * [onProgress] reports the bytes of THIS file present on disk so far, monotonically.
   */
  fun download(url: String, destination: File, expectedBytes: Long, onProgress: (Long) -> Unit = {}): PopopxMnnDownloadResult
}

/**
 * The HTTP transport behind the catalog URLs. Size and SHA-256 are the manager's gates
 * ([PopopxMnnModelManager.install]); this class only has to answer "did every byte arrive" and,
 * when it did not, why — [PopopxMnnDownloadFailureKind].
 *
 * The resumable-download requirement is implemented as SEGMENTED Range requests, ported from the
 * macOS lane's installer: each file is split into up to [SEGMENTS] ranges, each range accumulates
 * in its own `*.partial/seg%02d` file, and a re-run resumes every segment at its recorded offset.
 * That survives the two failure shapes a phone actually sees — the app being killed mid-download
 * and the connection dropping — because an interrupted segment keeps the bytes it already wrote.
 *
 * Redirects are followed manually so the Range header is re-sent on every hop (Hugging Face
 * answers `/resolve/` with a 302 to its CDN; java's automatic redirect would drop the Range).
 * A 200 answer to a ranged request means the server ignored Range: the partial state cannot be
 * trusted and is discarded, and three of those in one download abort instead of looping.
 */
class PopopxMnnHttpTransport(
  private val segments: Int = SEGMENTS,
  private val connectTimeoutMs: Int = 10_000,
  private val readTimeoutMs: Int = 30_000,
) : PopopxMnnFileTransport {

  override fun download(url: String, destination: File, expectedBytes: Long, onProgress: (Long) -> Unit): PopopxMnnDownloadResult {
    if (expectedBytes <= 0L) return PopopxMnnDownloadResult.Failed(PopopxMnnDownloadFailureKind.OTHER)
    if (destination.isFile && destination.length() == expectedBytes) return PopopxMnnDownloadResult.Downloaded
    destination.parentFile?.mkdirs()
    val partialDir = popopxMnnPartialDir(destination)
    partialDir.mkdirs()

    val segmentCount = minOf(segments, maxOf(1, (expectedBytes / MIN_SEGMENT_BYTES).toInt()))
    val segmentSize = expectedBytes / segmentCount
    var rangeIgnoredStrikes = 0
    while (true) {
      var progressed = true
      while (progressed) {
        progressed = false
        var present = 0L
        for (index in 0 until segmentCount) {
          val start = index * segmentSize
          val end = if (index == segmentCount - 1) expectedBytes - 1 else start + segmentSize - 1
          val segFile = File(partialDir, "seg%02d".format(index))
          val target = end - start + 1
          val have = if (segFile.isFile) segFile.length().coerceAtMost(target) else 0L
          present += have
          if (have == target) continue
          val outcome = fetchRange(url, segFile, start + have, end)
          when (outcome) {
            RangeOutcome.Done -> progressed = true
            RangeOutcome.RangeIgnored -> {
              rangeIgnoredStrikes += 1
              if (rangeIgnoredStrikes >= RANGE_STRIKES) {
                deleteRecursively(partialDir)
                return PopopxMnnDownloadResult.Failed(PopopxMnnDownloadFailureKind.HTTP)
              }
              // Drop the untrusted offsets and start the file over; the next round re-requests
              // every range from zero.
              deleteRecursively(partialDir)
              partialDir.mkdirs()
              progressed = false
              break
            }
            is RangeOutcome.Failed -> {
              onProgress(minOf(present, expectedBytes))
              return PopopxMnnDownloadResult.Failed(outcome.kind)
            }
          }
          present += (segFile.length() - have)
          onProgress(minOf(present, expectedBytes))
        }
      }
      // One verification pass over the assembled-by-segments state before committing.
      var complete = true
      for (index in 0 until segmentCount) {
        val start = index * segmentSize
        val end = if (index == segmentCount - 1) expectedBytes - 1 else start + segmentSize - 1
        val segFile = File(partialDir, "seg%02d".format(index))
        if (!segFile.isFile || segFile.length() != end - start + 1) {
          complete = false
          break
        }
      }
      if (!complete) continue
      if (!assemble(partialDir, destination, segmentCount)) {
        // Assembly writes and renames the local file; a failure here is a disk failure.
        return PopopxMnnDownloadResult.Failed(PopopxMnnDownloadFailureKind.WRITE)
      }
      deleteRecursively(partialDir)
      onProgress(expectedBytes)
      return PopopxMnnDownloadResult.Downloaded
    }
  }

  private sealed class RangeOutcome {
    object Done : RangeOutcome()
    object RangeIgnored : RangeOutcome()
    data class Failed(val kind: PopopxMnnDownloadFailureKind) : RangeOutcome()
  }

  /** One ranged GET. Appends to [segFile]; resumes from wherever the body starts. */
  private fun fetchRange(url: String, segFile: File, from: Long, endExclusiveInclusive: Long): RangeOutcome {
    var target = url
    var hops = 0
    var connection: HttpURLConnection? = null
    try {
      while (true) {
        connection = open(target).apply {
          setRequestProperty("Range", "bytes=$from-$endExclusiveInclusive")
          setRequestProperty("User-Agent", USER_AGENT)
          setRequestProperty("Accept-Encoding", "identity")
          connectTimeout = this@PopopxMnnHttpTransport.connectTimeoutMs
          readTimeout = this@PopopxMnnHttpTransport.readTimeoutMs
          instanceFollowRedirects = false
        }
        val status = connection.responseCode
        if (status in 300..399) {
          val location = connection.getHeaderField("Location")
            ?: return RangeOutcome.Failed(PopopxMnnDownloadFailureKind.HTTP)
          if (++hops > MAX_REDIRECTS) return RangeOutcome.Failed(PopopxMnnDownloadFailureKind.HTTP)
          target = URI(target).resolve(location).toString()
          connection.disconnect()
          continue
        }
        if (status == HttpURLConnection.HTTP_OK && from > 0L) return RangeOutcome.RangeIgnored
        if (status == HttpURLConnection.HTTP_OK) {
          // A full-body 200 for a from-zero range is a valid answer (servers may decline to say 206).
          streamTo(connection.inputStream, segFile, append = false)
          return RangeOutcome.Done
        }
        if (status != 206) {
          // 416 means the segment thinks it is further along than the object; drop the offset so
          // the next round re-requests from zero instead of retrying forever.
          if (status == 416 && segFile.length() > 0) segFile.delete()
          return RangeOutcome.Failed(PopopxMnnDownloadFailureKind.HTTP)
        }
        streamTo(connection.inputStream, segFile, append = true)
        return RangeOutcome.Done
      }
    } catch (e: WriteFailure) {
      // A local write that failed (full disk, read-only storage, closed descriptor) is a disk
      // problem with its own reason — it must not masquerade as a network timeout.
      return RangeOutcome.Failed(PopopxMnnDownloadFailureKind.WRITE)
    } catch (e: IOException) {
      return RangeOutcome.Failed(PopopxMnnDownloadFailureKind.NETWORK)
    } finally {
      connection?.disconnect()
    }
  }

  private fun open(url: String): HttpURLConnection {
    val parsed = URL(url)
    val proxy = proxyFor(parsed)
    return if (proxy != null) parsed.openConnection(proxy) as HttpURLConnection else parsed.openConnection() as HttpURLConnection
  }

  /**
   * The dev machine's `https_proxy` convention, honored for non-loopback hosts — the same rule
   * the macOS installer documents. Android devices have no env proxy; this is a debugging seam.
   */
  private fun proxyFor(url: URL): Proxy? {
    if (url.host == "127.0.0.1" || url.host == "localhost") return null
    val raw = System.getenv("https_proxy") ?: System.getenv("HTTPS_PROXY") ?: return null
    return try {
      val uri = URI(raw)
      val port = if (uri.port > 0) uri.port else 80
      Proxy(Proxy.Type.HTTP, java.net.InetSocketAddress(uri.host, port))
    } catch (e: Exception) {
      null
    }
  }

  /** Thrown for failures of the LOCAL side of the copy; [fetchRange] maps it to WRITE. */
  private class WriteFailure(cause: IOException) : IOException(cause)

  private fun streamTo(input: InputStream, segFile: File, append: Boolean) {
    val out = try {
      FileOutputStream(segFile, append).buffered()
    } catch (e: IOException) {
      throw WriteFailure(e)
    }
    try {
      input.use { stream ->
        val buffer = ByteArray(BUFFER_BYTES)
        while (true) {
          // Read errors are the network's; write errors are the disk's.
          val read = stream.read(buffer)
          if (read <= 0) break
          try {
            out.write(buffer, 0, read)
          } catch (e: IOException) {
            throw WriteFailure(e)
          }
        }
      }
      try {
        out.flush()
      } catch (e: IOException) {
        throw WriteFailure(e)
      }
    } finally {
      try {
        out.close()
      } catch (e: IOException) {
        // The bytes were flushed above; a close failure cannot undo them.
      }
    }
  }

  private fun assemble(partialDir: File, destination: File, segmentCount: Int): Boolean {
    return try {
      val tmp = File(destination.parentFile, "${destination.name}.assembling")
      FileOutputStream(tmp).buffered().use { out ->
        for (index in 0 until segmentCount) {
          File(partialDir, "seg%02d".format(index)).inputStream().use { it.copyTo(out) }
        }
      }
      if (destination.exists() && !destination.delete()) {
        false
      } else {
        tmp.renameTo(destination)
      }
    } catch (e: IOException) {
      false
    }
  }

  private fun deleteRecursively(file: File) {
    if (file.isDirectory) file.listFiles()?.forEach(::deleteRecursively)
    file.delete()
  }

  companion object {
    private const val SEGMENTS = 8
    private const val MIN_SEGMENT_BYTES = 1L shl 20
    private const val BUFFER_BYTES = 128 * 1024
    private const val MAX_REDIRECTS = 8
    private const val RANGE_STRIKES = 3
    private const val USER_AGENT = "popopx-mnn-downloader/1"
  }
}
