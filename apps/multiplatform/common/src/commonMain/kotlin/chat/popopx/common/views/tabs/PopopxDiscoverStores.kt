package chat.popopx.common.views.tabs

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.setValue
import chat.popopx.common.discover.PopopxDiscoverFilter
import chat.popopx.common.discover.PopopxMacNodeBinding
import chat.popopx.common.discover.PopopxNodeCapability
import chat.popopx.common.discover.PopopxNodeServiceId
import chat.popopx.common.discover.PopopxSubscriptionEngine

// The Discover tab's two lightweight stores, split out of the screen they serve (the Swift split
// lives at PopopxDiscoverView.swift:38-45 and DiscoverSubscriptionManager.swift:850-926).
// Keeping them apart from `ChatModel` and from the engine is the point: the devices tier and the
// directory tier own their own state, and neither adds observable surface to the model the rest of
// the app already watches.

/**
 * The devices tier's derived summary: what the bonded Mac can do right now. It answers a single
 * question — the union of capabilities behind the services whose cycle is actually running. A
 * lapsed (`expired`) or credit-starved (`awaitingBalance`) subscription is not a mounted
 * capability, because the host will refuse the job.
 *
 * Compose state, not a Flow: the screen reads the fields during composition, and [sync] is
 * signature-gated so calling it after every recomposition re-derives exactly once per change.
 */
object PopopxConnectionStore {
  var binding by mutableStateOf<PopopxMacNodeBinding?>(null)
    private set
  var mounted by mutableStateOf<List<PopopxNodeCapability>>(emptyList())
    private set
  var runningCount by mutableIntStateOf(0)
    private set

  private var syncedSignature = ""

  val isPaired: Boolean get() = binding != null

  val isConnected: Boolean get() = binding?.handshakeConfirmed == true && binding?.contactId != null

  /** The name a person reads for the machine, in the banner's own fallback order. */
  val deviceLabel: String?
    get() {
      val record = binding ?: return null
      if (record.deviceLabel.isNotEmpty()) return record.deviceLabel
      val contact = record.contactDisplayName
      if (contact != null && contact.isNotEmpty()) return contact
      return null
    }

  /** The service ids the capability summary unions over. `Metered` counts: the mesh node has no
   * cycle to lapse, but a bonded engine is a live capability. */
  fun runningServiceIds(engine: PopopxSubscriptionEngine, now: Long = System.currentTimeMillis()): Set<PopopxNodeServiceId> =
    PopopxNodeServiceId.entries.filter { engine.statusFor(it, now).isUsable }.toSet()

  /** Cheap change detector; a binding edit, a fresh activation or a day rolling over each re-derive once. */
  fun signature(engine: PopopxSubscriptionEngine, now: Long = System.currentTimeMillis()): String {
    val record = engine.binding
    val ids = runningServiceIds(engine, now).map { it.rawValue }.sorted().joinToString(",")
    return listOf(
      record?.nodeId ?: "-",
      if (record?.handshakeConfirmed == true) "1" else "0",
      record?.contactId?.toString() ?: "-",
      record?.deviceLabel ?: "-",
      ids,
    ).joinToString("|")
  }

  fun sync(engine: PopopxSubscriptionEngine, now: Long = System.currentTimeMillis()) {
    binding = engine.binding
    val signature = signature(engine, now)
    if (signature == syncedSignature) return
    syncedSignature = signature
    val running = runningServiceIds(engine, now)
    runningCount = running.size
    mounted = PopopxNodeCapability.mounted(running)
  }

  /**
   * One-tap revoke: the caller confirms first, then this forgets the node exactly the way the
   * pairing sheet's slide-to-confirm does — one `unbind`, no second bookkeeping path.
   */
  fun revoke(engine: PopopxSubscriptionEngine) {
    engine.unbind()
    binding = null
    runningCount = 0
    mounted = emptyList()
    syncedSignature = ""
  }
}

/**
 * The directory tier's own state — the category chip and the search line. Split out so the two
 * tiers above (which read the node and the subscriptions) can be reasoned about, and later moved,
 * without carrying this transient state along.
 */
class PopopxDiscoverDirectoryStore {
  var filterIndex by mutableIntStateOf(PopopxDiscoverFilter.ALL.ordinal)
  var searchText by mutableStateOf("")

  val filter: PopopxDiscoverFilter
    get() = PopopxDiscoverFilter.entries.getOrElse(filterIndex) { PopopxDiscoverFilter.ALL }

  companion object {
    /** Survives rotation and process death with the rest of the tab's `rememberSaveable` state. */
    val Saver: Saver<PopopxDiscoverDirectoryStore, Any> = listSaver(
      save = { listOf(it.filterIndex, it.searchText) },
      restore = {
        PopopxDiscoverDirectoryStore().apply {
          filterIndex = it[0] as Int
          searchText = it[1] as String
        }
      },
    )
  }
}
