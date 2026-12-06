package chat.popopx.common.media

import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import chat.popopx.common.platform.appPlatform
import chat.popopx.common.views.helpers.getFileName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.File
import java.net.URI
import java.util.concurrent.ConcurrentHashMap

/**
 * Pick-time attachment preparation, so the composer can state per attachment what actually happened to it
 * *before* the send button is pressed — `PopopxMediaStatus` exists because the old blanket sentence
 * ("compressing & stripping metadata") was false for three real paths, and a truthful per-attachment claim
 * needs the engine to have run.
 *
 * Shape on iOS (`PopopxOutgoingMediaInterceptor` + the capsule): each picked attachment is prepared once, the
 * capsule reports progress, and the send reuses what was prepared. This cache is the Android "reuse" half:
 * [prepare] warms an entry at pick time, [popopxOutgoingFile] takes it at send time instead of re-running the
 * engine, and [statusOf] feeds the badge.
 *
 * Bookkeeping rules, each with its failure mode named:
 * - Entries are keyed by content URI string; `take` removes the entry, so a send owns its files.
 * - [retainOnly] (called on every pick) drops entries whose URI is no longer in the preview, so removing a
 *   thumbnail before sending releases its staged file.
 * - [MAX_AGE_MS] bounds the rest (a preview abandoned by a chat switch, a prepare that finished after the
 *   send fell back to its own path): a background file may outlive the preview by minutes, not forever.
 * - [version] is bumped on every mutation and read by the badge composable, because the prepare finishes on
 *   a background thread long after the pick composable returned.
 */
object PopopxOutgoingMediaCache {
  private const val MAX_AGE_MS = 5 * 60 * 1000L

  class Entry(
    val staged: File,
    val attachment: PopopxOutgoingAttachment,
    val createdAt: Long,
  ) {
    val status: PopopxMediaStatus
      get() = PopopxMediaStatus.resolve(attachment.blocked, attachment.compressed, attachment.kind)

    fun deleteFiles() {
      if (attachment.file != staged) attachment.file.delete()
      staged.delete()
    }
  }

  private val entries = ConcurrentHashMap<String, Entry>()

  /** Compose-observable mutation counter; read it in composition to recompose when a prepare completes. */
  var version by mutableIntStateOf(0)
    private set

  fun isEnabled(): Boolean = appPlatform.isAndroid && PopopxMediaSettings.shared.isEngineEnabled

  /**
   * Fire-and-forget preparation for one accepted pick. The group ceiling is deliberately **not** applied
   * here: the member count belongs to the conversation the bytes go to, which the pick flow does not know
   * (an inline reply aims at a different chat than the open one). [popopxOutgoingFile] applies the ceiling
   * at send time from the prepared result, exactly as the uncached path always did.
   */
  fun prepare(uri: URI, maxBytes: Long) {
    if (!isEnabled()) return
    val key = uri.toString()
    if (entries.containsKey(key)) return
    CoroutineScope(Dispatchers.IO).launch {
      val displayName = getFileName(uri) ?: return@launch
      val staged = popopxCopyToSandbox(uri, displayName, maxBytes) ?: return@launch
      val attachment = try {
        PopopxOutgoingMediaInterceptor.shared.prepareOne(staged, 0)
      } catch (e: Exception) {
        staged.delete()
        return@launch
      }
      val entry = Entry(staged, attachment, System.currentTimeMillis())
      val previous = entries.put(key, entry)
      previous?.deleteFiles()
      version += 1
    }
  }

  /** The status to display for one preview thumbnail, or null while nothing is known yet. */
  fun statusOf(uri: URI): PopopxMediaStatus? {
    pruneExpired()
    return entries[uri.toString()]?.status
  }

  /** Send-time hand-over: the entry and its files now belong to the caller. */
  fun take(uri: URI): Entry? {
    pruneExpired()
    val entry = entries.remove(uri.toString()) ?: return null
    version += 1
    return entry
  }

  /** A thumbnail left the preview: its staged bytes have no future. */
  fun discard(uri: URI) {
    val entry = entries.remove(uri.toString()) ?: return
    entry.deleteFiles()
    version += 1
  }

  /** Keep only the URIs still previewed. */
  fun retainOnly(uris: Collection<URI>) {
    val keep = uris.map { it.toString() }.toSet()
    var dropped = false
    for (key in entries.keys) {
      if (key in keep) continue
      val entry = entries.remove(key) ?: continue
      entry.deleteFiles()
      dropped = true
    }
    if (dropped) version += 1
  }

  private fun pruneExpired() {
    val cutoff = System.currentTimeMillis() - MAX_AGE_MS
    var dropped = false
    for ((key, entry) in entries) {
      if (entry.createdAt >= cutoff) continue
      if (entries.remove(key, entry)) {
        entry.deleteFiles()
        dropped = true
      }
    }
    if (dropped) version += 1
  }
}
