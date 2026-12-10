package chat.popopx.desktop.pairing

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import chat.popopx.common.platform.Log
import chat.popopx.common.platform.TAG
import chat.popopx.common.platform.preferencesDir
import chat.popopx.common.views.helpers.generalGetString
import chat.popopx.res.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.File

/**
 * One roster row exactly as it arrived over `PPXSYNC1`.
 *
 * `address` is the phone's encrypted one-way queue connection link for this contact/group (absent on
 * older senders); `members` is the phone's member list for a group row, either a JSON array of
 * `{"id":…,"name":…}` or `id:name;id:name` pairs. `localChatId` is the binding this Mac made between
 * the phone row and a local chat it connected/joined, so later MESSAGE/HISTORY frames — which carry
 * the PHONE's database id — can resolve to the local chat. `linkAttempted` makes the auto-connect a
 * one-shot per row so a failing link cannot retry on every roster push.
 */
data class PopopxLinkedRosterRow(
  val kind: PopopxDeviceSync.Kind,
  val id: String,
  val name: String,
  val fullName: String?,
  val active: Boolean,
  val deleted: Boolean,
  val updatedAtMs: Long,
  val address: String? = null,
  val members: String? = null,
  val localChatId: Long? = null,
  val linkAttempted: Boolean = false,
) {
  /** Deleted or explicitly inactive rows stay listed (grayed) so the UI can say "the phone removed this". */
  val listed: Boolean get() = active && !deleted

  /** Phone member id → display name, from the `members` payload; empty when the row carries none. */
  fun memberNames(): Map<String, String> {
    val raw = members?.trim()?.takeIf { it.isNotEmpty() } ?: return emptyMap()
    return runCatching {
      val array = Json.parseToJsonElement(raw).jsonArray
      array.mapNotNull { element ->
        val obj = element as? JsonObject ?: return@mapNotNull null
        val id = obj["id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        id to (obj["name"]?.jsonPrimitive?.contentOrNull.orEmpty())
      }.toMap()
    }.getOrElse {
      raw.split(';').mapNotNull { pair ->
        val kv = pair.split(':', limit = 2)
        if (kv.size == 2 && kv[0].isNotBlank()) kv[0].trim() to kv[1].trim() else null
      }.toMap()
    }
  }
}

fun PopopxLinkedRosterRow.kindLabel(): String = generalGetString(
  when (kind) {
    PopopxDeviceSync.Kind.CONTACTS_SNAPSHOT -> MR.strings.chat_list_contacts
    PopopxDeviceSync.Kind.GROUPS_SNAPSHOT -> MR.strings.chat_list_groups
    PopopxDeviceSync.Kind.CHANNELS_SNAPSHOT -> MR.strings.chat_list_channels
    else -> MR.strings.shell_ds_kind_services
  }
)

/**
 * Durable import of the phone's roster envelopes.
 *
 * The original wire rows carried `id`/`name`/`full`/`active`/`deleted` and nothing else, so they could
 * not be materialised as SimpleX `Contact`s. The extended contract adds the contact's one-way queue
 * connection `address` (and a group's `members` list): a row that arrives with an address is
 * auto-connected on this Mac once, and the resulting local chat id is bound back to the row so the
 * phone's id-keyed MESSAGE/HISTORY frames resolve to it. Rows without an address still import
 * truthfully as a snapshot: merged by (kind, id), persisted to `desktop-linked-roster.json`, exposed
 * as Compose state, and wiped on unlink/revoke so a locked Mac keeps no phone names.
 */
class PopopxLinkedRosterStore internal constructor(private val file: File) {
  private val json = Json { ignoreUnknownKeys = true }

  var rows by mutableStateOf(loadRows())
    private set

  /** Merges one envelope; returns true when the row landed (new or updated). */
  fun ingest(kind: PopopxDeviceSync.Kind, payload: Map<String, String>): Boolean {
    val id = payload["id"]?.takeIf { it.isNotBlank() } ?: return false
    val name = payload["name"]?.takeIf { it.isNotBlank() } ?: return false
    val previous = rows.firstOrNull { it.kind == kind && it.id == id }
    val address = (payload["address"] ?: payload["addr"] ?: payload["conn"] ?: payload["link"])
      ?.trim()?.takeIf { it.isNotEmpty() }
      // The phone seals its routing under `route` and sends it once when the desktop session arms;
      // the mirror loop keeps pushing base rows afterwards. Without this carry-over the next plain
      // push would erase the address and re-arm an auto-link that already had its one attempt.
      ?: previous?.address
    val row = PopopxLinkedRosterRow(
      kind = kind,
      id = id,
      name = name,
      fullName = payload["full"]?.takeIf { it.isNotBlank() },
      active = payload["active"]?.toBooleanStrictOrNull() ?: true,
      deleted = payload["deleted"]?.toBooleanStrictOrNull() ?: false,
      updatedAtMs = System.currentTimeMillis(),
      address = address,
      members = payload["members"]?.trim()?.takeIf { it.isNotEmpty() } ?: previous?.members,
      // A binding outlives later pushes of the same row; a NEW address invalidates the old one-shot mark.
      localChatId = previous?.localChatId,
      linkAttempted = previous != null && previous.linkAttempted && previous.address == address,
    )
    val merged = rows.filterNot { it.kind == kind && it.id == id } + row
    rows = if (merged.size <= MAX_ROWS) merged else merged.sortedByDescending { it.updatedAtMs }.take(MAX_ROWS)
    persist()
    Log.i(TAG, "linked roster: ${kind.name} '$name' merged (${rows.size} rows)")
    return true
  }

  fun rowFor(kind: PopopxDeviceSync.Kind, id: String): PopopxLinkedRosterRow? =
    rows.firstOrNull { it.kind == kind && it.id == id }

  /** The local chat id bound to a phone row id (contact/groups/channels/service rows share one namespace). */
  fun localChatIdFor(phoneRowId: Long): Long? {
    val key = phoneRowId.toString()
    return rows.firstOrNull { it.id == key && it.localChatId != null }?.localChatId
  }

  /** The roster row whose binding points at a local chat, for member-name fallbacks. */
  fun rowByLocalChat(localChatId: Long): PopopxLinkedRosterRow? =
    rows.firstOrNull { it.localChatId == localChatId }

  /** Records the phone-row → local-chat binding; persisted with the row. */
  fun bindLocalChat(kind: PopopxDeviceSync.Kind, id: String, localChatId: Long) {
    val index = rows.indexOfFirst { it.kind == kind && it.id == id }
    if (index < 0) return
    rows = rows.toMutableList().also { it[index] = it[index].copy(localChatId = localChatId) }
    persist()
  }

  fun markLinkAttempted(kind: PopopxDeviceSync.Kind, id: String) {
    val index = rows.indexOfFirst { it.kind == kind && it.id == id }
    if (index < 0 || rows[index].linkAttempted) return
    rows = rows.toMutableList().also { it[index] = it[index].copy(linkAttempted = true) }
    persist()
  }

  fun clear() {
    rows = emptyList()
    runCatching { file.delete() }
  }

  private fun persist() {
    runCatching {
      file.parentFile?.mkdirs()
      val body = buildJsonObject {
        put("version", JsonPrimitive(1))
        put("rows", buildJsonArray {
          rows.forEach { row ->
            add(buildJsonObject {
              put("kind", JsonPrimitive(row.kind.name))
              put("id", JsonPrimitive(row.id))
              put("name", JsonPrimitive(row.name))
              row.fullName?.let { put("full", JsonPrimitive(it)) }
              put("active", JsonPrimitive(row.active))
              put("deleted", JsonPrimitive(row.deleted))
              put("updatedAtMs", JsonPrimitive(row.updatedAtMs))
              row.address?.let { put("address", JsonPrimitive(it)) }
              row.members?.let { put("members", JsonPrimitive(it)) }
              row.localChatId?.let { put("localChatId", JsonPrimitive(it)) }
              if (row.linkAttempted) put("linkAttempted", JsonPrimitive(true))
            })
          }
        })
      }
      file.writeText(body.toString())
    }
  }

  private fun loadRows(): List<PopopxLinkedRosterRow> = runCatching {
    if (!file.exists()) return@runCatching emptyList()
    val obj = json.parseToJsonElement(file.readText()) as? JsonObject ?: return@runCatching emptyList()
    val array = obj["rows"]?.jsonArray ?: return@runCatching emptyList()
    array.mapNotNull { element ->
      val entry = element.jsonObject
      val kind = entry["kind"]?.jsonPrimitive?.contentOrNull
        ?.let { runCatching { PopopxDeviceSync.Kind.valueOf(it) }.getOrNull() } ?: return@mapNotNull null
      val id = entry["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
      val name = entry["name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
      PopopxLinkedRosterRow(
        kind = kind,
        id = id,
        name = name,
        fullName = entry["full"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() },
        active = entry["active"]?.jsonPrimitive?.booleanOrNull ?: true,
        deleted = entry["deleted"]?.jsonPrimitive?.booleanOrNull ?: false,
        updatedAtMs = entry["updatedAtMs"]?.jsonPrimitive?.longOrNull ?: 0L,
        address = entry["address"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() },
        members = entry["members"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() },
        localChatId = entry["localChatId"]?.jsonPrimitive?.longOrNull,
        linkAttempted = entry["linkAttempted"]?.jsonPrimitive?.booleanOrNull ?: false,
      )
    }
  }.getOrDefault(emptyList())

  private companion object {
    const val MAX_ROWS = 400
  }
}

/** The app-wide roster mirror; tests construct [PopopxLinkedRosterStore] on a scratch file instead. */
object PopopxLinkedRoster {
  internal var store = PopopxLinkedRosterStore(File(preferencesDir, "desktop-linked-roster.json"))

  val rows: List<PopopxLinkedRosterRow> get() = store.rows

  fun ingest(kind: PopopxDeviceSync.Kind, payload: Map<String, String>): Boolean = store.ingest(kind, payload)

  fun clear() = store.clear()

  fun rowsOf(kinds: Set<PopopxDeviceSync.Kind>): List<PopopxLinkedRosterRow> = store.rows.filter { it.kind in kinds }

  fun rowFor(kind: PopopxDeviceSync.Kind, id: String): PopopxLinkedRosterRow? = store.rowFor(kind, id)

  fun localChatIdFor(phoneRowId: Long): Long? = store.localChatIdFor(phoneRowId)

  fun rowByLocalChat(localChatId: Long): PopopxLinkedRosterRow? = store.rowByLocalChat(localChatId)

  fun bindLocalChat(kind: PopopxDeviceSync.Kind, id: String, localChatId: Long) =
    store.bindLocalChat(kind, id, localChatId)

  fun markLinkAttempted(kind: PopopxDeviceSync.Kind, id: String) = store.markLinkAttempted(kind, id)
}
