package chat.popopx.common.transport

import chat.popopx.common.model.API
import chat.popopx.common.model.CC
import chat.popopx.common.model.CR
import chat.popopx.common.model.ChatController
import chat.popopx.common.model.ChatModel
import chat.popopx.common.model.CryptoFile
import chat.popopx.common.platform.Log
import chat.popopx.common.platform.appFilesDir
import chat.popopx.common.platform.tmpDir
import chat.popopx.common.views.migration.MigrationFileLinkData
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.UUID

/**
 * Standalone XFTP transfers over the existing chat controller. Data objects are uploaded once and addressed by an
 * opaque XFTP link; the link itself only ever travels inside the end-to-end encrypted SMP carrier, never in UI text
 * or logs. Completion events are keyed by file id because they can arrive before or after the command response.
 */
object PopopxXftpTransferRuntime {
  const val LINK_PREFIX = "popopx-xftp:"
  private const val TAG = "POPOPX_LIVE"
  private const val UPLOAD_TIMEOUT_MS = 120_000L
  private const val DOWNLOAD_TIMEOUT_MS = 180_000L
  // Live segments must fail fast and retry on a later segment instead of stalling the pipeline for minutes.
  const val LIVE_UPLOAD_TIMEOUT_MS = 12_000L
  const val LIVE_DOWNLOAD_TIMEOUT_MS = 10_000L

  private sealed class XftpEvent {
    data class UploadDone(val uris: List<String>) : XftpEvent()
    data class DownloadDone(val targetPath: String) : XftpEvent()
    data class Failed(val reason: String) : XftpEvent()
  }

  private val lock = Any()
  private val pending = HashMap<Long, CompletableDeferred<XftpEvent>>()
  private val orphanEvents = LinkedHashMap<Long, XftpEvent>()
  private val deterministicLocators = LinkedHashMap<String, String>()

  private const val MAX_LOCATOR_BINDINGS = 2048
  private const val MAX_ORPHAN_EVENTS = 32

  /**
   * Binds an HMAC-derived segment address to the opaque XFTP locator the server assigned at upload time. The binding
   * itself is tiny and propagates sealed inside the room's periodic state sync; XFTP still stores the ciphertext.
   */
  fun registerDeterministicLocator(address: String, locator: String) {
    if (address.length != 64 || locator.isBlank()) return
    synchronized(lock) {
      deterministicLocators.remove(address)
      deterministicLocators[address] = locator
      while (deterministicLocators.size > MAX_LOCATOR_BINDINGS) {
        val oldest = deterministicLocators.keys.firstOrNull() ?: break
        deterministicLocators.remove(oldest)
      }
    }
  }

  fun deterministicLocator(address: String): String? = synchronized(lock) { deterministicLocators[address] }

  fun clearDeterministicLocators() {
    synchronized(lock) { deterministicLocators.clear() }
  }

  /** Uploads ciphertext for a derived address and records the address->locator binding. */
  suspend fun uploadBytesAt(
    address: String,
    bytes: ByteArray,
    prefix: String = "seg",
    timeoutMs: Long = LIVE_UPLOAD_TIMEOUT_MS,
  ): String? {
    val locator = uploadBytes(bytes, prefix, timeoutMs).first ?: return null
    registerDeterministicLocator(address, locator)
    return locator
  }

  /** Resolves the address binding learned from state sync and downloads that opaque object from XFTP. */
  suspend fun downloadBytesAt(address: String, timeoutMs: Long = LIVE_DOWNLOAD_TIMEOUT_MS): ByteArray? {
    val locator = deterministicLocator(address) ?: return null
    return downloadBytes(locator, timeoutMs)
  }

  private fun completeEvent(fileId: Long, event: XftpEvent) {
    val waiter = synchronized(lock) {
      val existing = pending.remove(fileId)
      if (existing == null) {
        orphanEvents.remove(fileId)
        orphanEvents[fileId] = event
        while (orphanEvents.size > MAX_ORPHAN_EVENTS) {
          val oldest = orphanEvents.keys.firstOrNull() ?: break
          orphanEvents.remove(oldest)
        }
      }
      existing
    }
    waiter?.complete(event)
  }

  /** Called by the API receiver before the regular response branches; only standalone file events are claimed. */
  fun onApiMessage(msg: API) {
    val r = msg.result ?: return
    when (r) {
      is CR.SndStandaloneFileComplete -> {
        Log.w(TAG, "xftp_event upload_complete file=${r.fileTransferMeta.fileId} uris=${r.rcvURIs.size}")
        completeEvent(r.fileTransferMeta.fileId, XftpEvent.UploadDone(r.rcvURIs))
      }
      is CR.RcvStandaloneFileComplete -> {
        Log.w(TAG, "xftp_event download_complete file=${r.rcvFileTransfer.fileId}")
        completeEvent(r.rcvFileTransfer.fileId, XftpEvent.DownloadDone(r.targetPath))
      }
      is CR.SndFileError -> {
        Log.w(TAG, "xftp_event upload_error file=${r.fileTransferMeta.fileId}")
        completeEvent(r.fileTransferMeta.fileId, XftpEvent.Failed("upload failed"))
      }
      is CR.RcvFileError -> {
        Log.w(TAG, "xftp_event download_error file=${r.rcvFileTransfer.fileId}")
        completeEvent(r.rcvFileTransfer.fileId, XftpEvent.Failed("download failed"))
      }
      is CR.SndFileProgressXFTP -> if (r.chatItem_ == null) Log.i(TAG, "xftp_progress file=${r.fileTransferMeta.fileId} sent=${r.sentSize}/${r.totalSize}")
      is CR.RcvFileProgressXFTP -> if (r.chatItem_ == null) Log.i(TAG, "xftp_progress file=${r.rcvFileTransfer.fileId} received=${r.receivedSize}/${r.totalSize}")
      else -> Unit
    }
  }

  private suspend fun awaitEvent(fileId: Long, timeoutMs: Long): XftpEvent? {
    val deferred = CompletableDeferred<XftpEvent>()
    synchronized(lock) {
      val orphan = orphanEvents.remove(fileId)
      if (orphan != null) {
        deferred.complete(orphan)
      } else {
        pending[fileId] = deferred
      }
    }
    return try {
      withTimeoutOrNull(timeoutMs) { deferred.await() }
    } finally {
      synchronized(lock) {
        if (pending[fileId] === deferred) pending.remove(fileId)
      }
    }
  }

  private suspend fun cancelTransfer(fileId: Long) {
    withContext(NonCancellable) {
      val ok = runCatching {
        withTimeoutOrNull(2_000L) {
          val r = ChatController.sendCmd(null, CC.CancelFile(fileId), ChatController.getChatCtrl(), log = false)
          r is API.Result && (r.res is CR.SndFileCancelled || r.res is CR.RcvFileCancelled)
        } ?: false
      }.getOrDefault(false)
      Log.w(TAG, "xftp_cancel file=$fileId ok=$ok")
    }
  }

  private fun linkWithNetworkData(raw: String): String {
    if (raw.contains("&data=")) return raw
    return try {
      val cfg = ChatController.getNetCfg()
      val proxy = if (ChatController.appPrefs.networkUseSocksProxy.get()) {
        ChatController.appPrefs.networkProxy.get()
      } else null
      val data = MigrationFileLinkData(
        networkConfig = MigrationFileLinkData.NetworkConfig(
          legacySocksProxy = null,
          networkProxy = proxy,
          hostMode = cfg.hostMode,
          requiredHostMode = cfg.requiredHostMode,
        ),
      )
      data.addToLink(raw)
    } catch (_: Throwable) {
      raw
    }
  }

  suspend fun uploadBytes(
    bytes: ByteArray,
    prefix: String = "live",
    timeoutMs: Long = UPLOAD_TIMEOUT_MS,
  ): Pair<String?, String?> = withContext(Dispatchers.IO) {
    if (!ChatController.hasChatCtrl()) return@withContext null to "controller not ready"
    val user = ChatModel.currentUser.value ?: return@withContext null to "no active user"
    val dir = appFilesDir
    if (!dir.isDirectory) dir.mkdirs()
    val name = "ppx_${prefix}_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(8)}.bin"
    val file = File(dir, name)
    var fileId: Long? = null
    var settled = false
    try {
      file.writeBytes(bytes)
      val (meta, error) = ChatController.uploadStandaloneFile(
        user,
        CryptoFile.plain(name),
        ChatController.getChatCtrl(),
      )
      if (meta == null) {
        Log.w(TAG, "xftp_upload_start_failed prefix=$prefix error=${error?.take(80) ?: "none"}")
        return@withContext null to (error ?: "upload start failed")
      }
      fileId = meta.fileId
      Log.w(TAG, "xftp_upload_started prefix=$prefix file=${meta.fileId} bytes=${bytes.size}")
      val event = awaitEvent(meta.fileId, timeoutMs)
      settled = event != null
      when (event) {
        is XftpEvent.UploadDone -> {
          val raw = event.uris.firstOrNull()
          if (raw.isNullOrBlank()) {
            Log.w(TAG, "xftp_upload_no_uri file=${meta.fileId}")
            null to "upload produced no locator"
          } else {
            val opaque = LINK_PREFIX + linkWithNetworkData(raw)
            Log.w(TAG, "xftp_upload_ok file=${meta.fileId} bytes=${bytes.size}")
            opaque to null
          }
        }
        is XftpEvent.Failed -> {
          Log.w(TAG, "xftp_upload_failed file=${meta.fileId}")
          null to event.reason
        }
        is XftpEvent.DownloadDone, null -> {
          Log.w(TAG, "xftp_upload_timeout file=${meta.fileId} timeout_ms=$timeoutMs")
          null to "upload timed out"
        }
      }
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      Log.w(TAG, "xftp_upload_error reason=${e::class.simpleName}")
      null to (e::class.simpleName ?: "upload error")
    } finally {
      if (!settled) fileId?.let { cancelTransfer(it) }
      runCatching { file.delete() }
    }
  }

  suspend fun downloadBytes(
    locator: String,
    timeoutMs: Long = DOWNLOAD_TIMEOUT_MS,
  ): ByteArray? = withContext(Dispatchers.IO) {
    if (!ChatController.hasChatCtrl()) return@withContext null
    val user = ChatModel.currentUser.value ?: return@withContext null
    val link = locator.removePrefix(LINK_PREFIX)
    if (link.isBlank()) return@withContext null
    val dir = File(tmpDir, "popopx_live_transfer")
    if (!dir.isDirectory) dir.mkdirs()
    val target = File(dir, "dl_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(8)}.bin")
    var fileId: Long? = null
    var settled = false
    try {
      val (transfer, error) = ChatController.downloadStandaloneFile(
        user,
        link,
        CryptoFile.plain(target.absolutePath),
        ChatController.getChatCtrl(),
      )
      if (transfer == null) {
        Log.w(TAG, "xftp_download_start_failed error=${error?.take(80) ?: "none"}")
        return@withContext null
      }
      fileId = transfer.fileId
      val event = awaitEvent(transfer.fileId, timeoutMs)
      settled = event != null
      if (event is XftpEvent.DownloadDone) {
        val path = event.targetPath.ifBlank { target.absolutePath }
        val downloaded = File(if (File(path).isAbsolute) path else File(appFilesDir, path).absolutePath)
        val bytes = runCatching { if (downloaded.isFile) downloaded.readBytes() else null }.getOrNull()
        runCatching { downloaded.delete() }
        if (bytes != null && bytes.isNotEmpty()) {
          Log.i(TAG, "xftp_download_ok file=${transfer.fileId} bytes=${bytes.size}")
          bytes
        } else {
          Log.w(TAG, "xftp_download_empty file=${transfer.fileId}")
          null
        }
      } else {
        Log.w(TAG, "xftp_download_failed file=${transfer.fileId} event=${event?.let { it::class.simpleName } ?: "timeout"} timeout_ms=$timeoutMs")
        null
      }
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      Log.w(TAG, "xftp_download_error reason=${e::class.simpleName}")
      null
    } finally {
      if (!settled) fileId?.let { cancelTransfer(it) }
      runCatching { target.delete() }
    }
  }
}
