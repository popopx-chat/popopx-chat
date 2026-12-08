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

/** One roster row exactly as it arrived over `PPXSYNC1`; there is no address, so there is no Contact. */
data class PopopxLinkedRosterRow(
  val kind: PopopxDeviceSync.Kind,
  val id: String,
  val name: String,
  val fullName: String?,
  val active: Boolean,
  val deleted: Boolean,
  val updatedAtMs: Long,
) {
  /** Deleted or explicitly inactive rows stay listed (grayed) so the UI can say "the phone removed this". */
  val listed: Boolean get() = active && !deleted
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
 * The wire rows carry `id`/`name`/`full`/`active`/`deleted` and nothing else — deliberately no SMP
 * addresses — so they cannot be materialised as SimpleX `Contact`s in the chat database: a contact
 * without a connection would be a dead chat row that the core never reconciles. What the Mac *can*
 * truthfully import is the snapshot itself: merged by (kind, id), persisted to
 * `desktop-linked-roster.json`, exposed as Compose state so every list reading it refreshes the
 * moment a frame lands, and wiped on unlink/revoke so a locked Mac keeps no phone names.
 */
class PopopxLinkedRosterStore internal constructor(private val file: File) {
  private val json = Json { ignoreUnknownKeys = true }

  var rows by mutableStateOf(loadRows())
    private set

  /** Merges one envelope; returns true when the row landed (new or updated). */
  fun ingest(kind: PopopxDeviceSync.Kind, payload: Map<String, String>): Boolean {
    val id = payload["id"]?.takeIf { it.isNotBlank() } ?: return false
    val name = payload["name"]?.takeIf { it.isNotBlank() } ?: return false
    val row = PopopxLinkedRosterRow(
      kind = kind,
      id = id,
      name = name,
      fullName = payload["full"]?.takeIf { it.isNotBlank() },
      active = payload["active"]?.toBooleanStrictOrNull() ?: true,
      deleted = payload["deleted"]?.toBooleanStrictOrNull() ?: false,
      updatedAtMs = System.currentTimeMillis(),
    )
    val merged = rows.filterNot { it.kind == kind && it.id == id } + row
    rows = if (merged.size <= MAX_ROWS) merged else merged.sortedByDescending { it.updatedAtMs }.take(MAX_ROWS)
    persist()
    Log.i(TAG, "linked roster: ${kind.name} '$name' merged (${rows.size} rows)")
    return true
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
}
