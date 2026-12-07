package chat.popopx.desktop.health

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import chat.popopx.common.localai.PopopxHealthSnapshot
import chat.popopx.common.localai.PopopxLocalAiResult
import chat.popopx.common.platform.preferencesDir
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import java.io.File

/** The last deep analysis for one brief day, so reopening the panel does not re-run the model. */
data class PopopxHealthAnalysis(
  val day: String,
  val text: String,
  val routeKind: String,
  val routeLabel: String,
  val atMs: Long,
)

/**
 * The Mac's copy of the phone's daily health briefs, bounded to two weeks and stored as plain JSON
 * in the same preferences directory as the rest of the desktop ledger.
 *
 * The file is plain on purpose: it lives in the user's own account like every other desktop
 * preference, and the records it holds are exactly the numbers the phone already displays. The
 * analysis text is a local model's output over those numbers and is erased with them.
 *
 * The class takes its file so tests drive it against a temp path; [PopopxHealthBriefStore] is the
 * process-wide instance bound to the user's preferences directory.
 */
class PopopxHealthBriefLedger(private val file: File) {
  private val json = Json { ignoreUnknownKeys = true }

  var snapshots by mutableStateOf<List<PopopxHealthSnapshot>>(emptyList())
    private set
  var analyses by mutableStateOf<List<PopopxHealthAnalysis>>(emptyList())
    private set

  /** The newest day on file, which is the one the Me card and the panel show. */
  val latest: PopopxHealthSnapshot? get() = snapshots.maxByOrNull { it.day }

  fun analysisFor(day: String?): PopopxHealthAnalysis? = day?.let { d -> analyses.firstOrNull { it.day == d } }

  init {
    load()
  }

  /**
   * Keeps the newest reading per day. A frame for a day that is already stored only wins when its
   * `updatedAtMs` is strictly newer; an exact replay is a no-op and says so.
   */
  @Synchronized
  fun accept(snapshot: PopopxHealthSnapshot): Boolean {
    val clean = snapshot.normalized() ?: return false
    val existing = snapshots.firstOrNull { it.day == clean.day }
    if (existing != null && existing.updatedAtMs >= clean.updatedAtMs) return false
    snapshots = (snapshots.filterNot { it.day == clean.day } + clean)
      .sortedByDescending { it.day }
      .take(MAX_DAYS)
    // A new reading invalidates the analysis that was written over the old numbers.
    analyses = analyses.filterNot { it.day == clean.day }
    save()
    return true
  }

  @Synchronized
  fun recordAnalysis(day: String, result: PopopxLocalAiResult) {
    analyses = (analyses.filterNot { it.day == day } + PopopxHealthAnalysis(
      day = day,
      text = result.text,
      routeKind = result.route.kind.name,
      routeLabel = result.route.label,
      atMs = System.currentTimeMillis(),
    )).take(MAX_DAYS)
    save()
  }

  @Synchronized
  fun clear() {
    snapshots = emptyList()
    analyses = emptyList()
    save()
  }

  private fun load() {
    runCatching {
      if (!file.exists()) return@runCatching
      val root = json.parseToJsonElement(file.readText()) as? JsonObject ?: return@runCatching
      val loadedSnapshots = (root["snapshots"] as? JsonArray).orEmpty().mapNotNull { element ->
        PopopxHealthSnapshot.fromJson(element.toString())
      }
      val loadedAnalyses = (root["analyses"] as? JsonArray).orEmpty().mapNotNull { element ->
        val obj = element as? JsonObject ?: return@mapNotNull null
        val day = (obj["day"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
        val text = (obj["text"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
        PopopxHealthAnalysis(
          day = day,
          text = text,
          routeKind = (obj["routeKind"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
          routeLabel = (obj["routeLabel"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
          atMs = (obj["atMs"] as? JsonPrimitive)?.longOrNull ?: 0L,
        )
      }
      snapshots = loadedSnapshots.sortedByDescending { it.day }.take(MAX_DAYS)
      analyses = loadedAnalyses.take(MAX_DAYS)
    }
  }

  private fun save() {
    runCatching {
      file.parentFile?.mkdirs()
      val root = buildJsonObject {
        put("snapshots", buildJsonArray {
          snapshots.forEach { add(json.parseToJsonElement(it.toJson())) }
        })
        put("analyses", buildJsonArray {
          analyses.forEach { analysis ->
            add(buildJsonObject {
              put("day", JsonPrimitive(analysis.day))
              put("text", JsonPrimitive(analysis.text))
              put("routeKind", JsonPrimitive(analysis.routeKind))
              put("routeLabel", JsonPrimitive(analysis.routeLabel))
              put("atMs", JsonPrimitive(analysis.atMs))
            })
          }
        })
      }
      file.writeText(root.toString())
    }
  }

  private companion object {
    const val MAX_DAYS = 14
  }
}

/** The process-wide ledger, bound to the user's preferences directory. */
object PopopxHealthBriefStore {
  private val ledger = PopopxHealthBriefLedger(File(preferencesDir, "desktop-health.json"))

  val snapshots: List<PopopxHealthSnapshot> get() = ledger.snapshots
  val analyses: List<PopopxHealthAnalysis> get() = ledger.analyses
  val latest: PopopxHealthSnapshot? get() = ledger.latest

  fun analysisFor(day: String?): PopopxHealthAnalysis? = ledger.analysisFor(day)
  fun accept(snapshot: PopopxHealthSnapshot): Boolean = ledger.accept(snapshot)
  fun recordAnalysis(day: String, result: PopopxLocalAiResult) = ledger.recordAnalysis(day, result)
  fun clear() = ledger.clear()
}
