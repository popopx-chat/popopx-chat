package chat.popopx.common.localai

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URI
import java.net.URL

/**
 * Moves bytes from the catalog's https URLs onto disk — nothing else. Size and SHA-256 are the
 * manager's gates ([PopopxMnnModelManager.install]), exactly as on iOS where the transport only
 * has to answer "did every byte arrive".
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
interface PopopxMnnFileTransport {
  /**
   * Downloads [url] to [destination]. Returns true only when every segment is complete.
   * [onProgress] reports the bytes of THIS file present on disk so far, monotonically.
   */
  fun download(url: String, destination: File, expectedBytes: Long, onProgress: (Long) -> Unit = {}): Boolean
}

class PopopxMnnHttpTransport(
  private val segments: Int = SEGMENTS,
  private val connectTimeoutMs: Int = 15_000,
  private val readTimeoutMs: Int = 30_000,
) : PopopxMnnFileTransport {

  override fun download(url: String, destination: File, expectedBytes: Long, onProgress: (Long) -> Unit): Boolean {
    if (expectedBytes <= 0L) return false
    if (destination.isFile && destination.length() == expectedBytes) return true
    destination.parentFile?.mkdirs()
    val partialDir = File(destination.parentFile, "${destination.name}.partial")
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
            RangeOutcome.DONE -> progressed = true
            RangeOutcome.RANGE_IGNORED -> {
              rangeIgnoredStrikes += 1
              if (rangeIgnoredStrikes >= RANGE_STRIKES) {
                deleteRecursively(partialDir)
                return false
              }
              // Drop the untrusted offsets and start the file over; the next round re-requests
              // every range from zero.
              deleteRecursively(partialDir)
              partialDir.mkdirs()
              progressed = false
              break
            }
            RangeOutcome.FAILED -> {
              onProgress(minOf(present, expectedBytes))
              return false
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
      if (!assemble(partialDir, destination, segmentCount)) return false
      if (destination.length() != expectedBytes) return false
      deleteRecursively(partialDir)
      onProgress(expectedBytes)
      return true
    }
  }

  private enum class RangeOutcome { DONE, RANGE_IGNORED, FAILED }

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
          val location = connection.getHeaderField("Location") ?: return RangeOutcome.FAILED
          if (++hops > MAX_REDIRECTS) return RangeOutcome.FAILED
          target = URI(target).resolve(location).toString()
          connection.disconnect()
          continue
        }
        if (status == HttpURLConnection.HTTP_OK && from > 0L) return RangeOutcome.RANGE_IGNORED
        if (status == HttpURLConnection.HTTP_OK) {
          // A full-body 200 for a from-zero range is a valid answer (servers may decline to say 206).
          streamTo(connection.inputStream, segFile, append = false)
          return RangeOutcome.DONE
        }
        if (status != 206) {
          // 416 means the segment thinks it is further along than the object; drop the offset so
          // the next round re-requests from zero instead of retrying forever.
          if (status == 416 && segFile.length() > 0) segFile.delete()
          return RangeOutcome.FAILED
        }
        streamTo(connection.inputStream, segFile, append = true)
        return RangeOutcome.DONE
      }
    } catch (e: IOException) {
      return RangeOutcome.FAILED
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

  private fun streamTo(input: InputStream, segFile: File, append: Boolean) {
    input.use { stream ->
      FileOutputStream(segFile, append).buffered().use { out ->
        val buffer = ByteArray(BUFFER_BYTES)
        while (true) {
          val read = stream.read(buffer)
          if (read <= 0) break
          out.write(buffer, 0, read)
        }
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
