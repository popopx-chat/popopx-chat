package chat.popopx.app.health

import chat.popopx.common.health.POPOPX_HEALTH_SOURCE_CONNECT
import chat.popopx.common.health.POPOPX_HEALTH_SOURCE_MANUAL
import chat.popopx.common.health.PopopxHealthBrief
import chat.popopx.common.health.popopxHealthDecode
import chat.popopx.common.health.popopxHealthEncode
import chat.popopx.common.health.popopxHealthIsStrictDate
import chat.popopx.common.health.popopxHealthSyncFromLink
import chat.popopx.common.health.popopxHealthToday
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

// The brief's promise is zero background collection: Health Connect is read exactly once, only
// after the user taps "Sync health data" (launcher shortcut / scanned code). Code drift can break
// that promise without touching a behaviour test — a merged manifest adding the background
// permission, a worker scheduling a pull, a second reader file. These tripwires scan the sources
// and configuration themselves. Absence scans strip comments first: the manifest and KDoc *talk
// about* the forbidden permission on purpose, and prose must not satisfy or fail a scan.
class PopopxHealthZeroBackgroundTest {
  private fun repoFile(relative: String): File {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      for (candidate in listOf(File(dir, "apps/multiplatform/$relative"), File(dir, relative))) {
        if (candidate.isFile) return candidate
      }
      dir = dir.parentFile
    }
    error("$relative not found walking up from ${System.getProperty("user.dir")}")
  }

  private fun repoDir(relative: String): File {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      for (candidate in listOf(File(dir, "apps/multiplatform/$relative"), File(dir, relative))) {
        if (candidate.isDirectory) return candidate
      }
      dir = dir.parentFile
    }
    error("$relative not found walking up from ${System.getProperty("user.dir")}")
  }

  // Production source roots only: test sources are allowed to name the API under test.
  private val productionRoots = listOf(
    "android/src/main", "android/src/foss", "android/src/google",
    "common/src/commonMain", "common/src/androidMain",
  )

  private fun productionFiles(extension: String): List<File> =
    productionRoots.map { repoDir(it) }
      .filter { it.isDirectory }
      .flatMap { root -> root.walkTopDown().filter { it.isFile && it.extension == extension } .toList() }

  private fun stripXmlComments(text: String): String = text.replace(Regex("<!--[\\s\\S]*?-->"), " ")

  private fun stripKotlinComments(text: String): String = text
    .replace(Regex("/\\*[\\s\\S]*?\\*/"), " ")
    .replace(Regex("//[^\n]*"), " ")

  private fun allManifests(): List<File> =
    (productionRoots + listOf("common/src")).map { repoDir(it) }
      .distinct()
      .flatMap { root -> root.walkTopDown().filter { it.isFile && it.name == "AndroidManifest.xml" }.toList() }

  private val ktFiles = productionFiles("kt")
  private val mainManifestRaw = repoFile("android/src/main/AndroidManifest.xml").readText()
  private val mainManifest = stripXmlComments(mainManifestRaw)

  @Test
  fun manifestDeclaresTheThreeReadPermissionsAndNoBackgroundOne() {
    val manifests = allManifests()
    assertTrue(manifests.size >= 3, "manifest liveness: ${manifests.map { it.path }}")
    // Positive controls: all three read-only permissions must survive manifest-merger rewrites.
    for (permission in listOf(
      "android.permission.health.READ_STEPS",
      "android.permission.health.READ_RESTING_HEART_RATE",
      "android.permission.health.READ_SLEEP",
    )) {
      assertTrue(permission in mainManifest, permission)
    }
    // The denial comment names the background permission, so the raw file must contain it and the
    // stripped file must not — that asymmetry proves the strip (and the scan) actually work.
    assertTrue("READ_HEALTH_DATA_IN_BACKGROUND" in mainManifestRaw)
    for (manifest in manifests) {
      val stripped = stripXmlComments(manifest.readText())
      assertFalse("READ_HEALTH_DATA_IN_BACKGROUND" in stripped, manifest.path)
    }
    // No component may pull health data on its own: no health-named service/receiver/provider.
    val healthComponent = Regex("<(?:service|receiver|provider)\\b[^>]*android:name=\"[^\"]*[Hh]ealth")
    for (manifest in manifests) {
      assertFalse(healthComponent.containsMatchIn(stripXmlComments(manifest.readText())), manifest.path)
    }
    // Scanner control: the component regex is applied to a manifest that does declare components.
    assertTrue("<activity" in mainManifest)
  }

  @Test
  fun noSourceAsksForTheBackgroundHealthPermission() {
    assertTrue(ktFiles.size > 100, "source liveness: ${ktFiles.size}")
    for (file in ktFiles) {
      val code = stripKotlinComments(file.readText())
      assertFalse("READ_HEALTH_DATA_IN_BACKGROUND" in code, file.path)
    }
    // Same guarantee for any manifest that lands outside the standard source roots' walk.
    for (manifest in allManifests()) {
      assertFalse(
        "READ_HEALTH_DATA_IN_BACKGROUND" in stripXmlComments(manifest.readText()),
        manifest.path,
      )
    }
  }

  @Test
  fun healthConnectIsReachableOnlyFromTheOneReaderAndTheActivity() {
    val readers = ktFiles.filter { "HealthConnectClient" in stripKotlinComments(it.readText()) }
      .map { it.name }
      .sorted()
    assertEquals(listOf("MainActivity.kt", "PopopxHealthConnect.kt"), readers)
    // The reader is a single file; a sibling appearing in its directory would be a second pull path.
    val readerDir = repoDir("android/src/main/java/chat/popopx/app/health")
    assertEquals(
      listOf("PopopxHealthConnect.kt"),
      readerDir.listFiles()!!.filter { it.isFile && it.extension == "kt" }.map { it.name }.sorted(),
    )
    // Positive control: the reader really is the Health Connect reader.
    assertTrue("popopxReadHealthConnectBrief" in repoFile(
      "android/src/main/java/chat/popopx/app/health/PopopxHealthConnect.kt",
    ).readText())
  }

  @Test
  fun nothingUnderAHealthNameCanScheduleWork() {
    val healthFiles = ktFiles.filter { "health" in it.path.lowercase() }
    assertTrue(healthFiles.size >= 7, "health-file liveness: ${healthFiles.map { it.path }}")
    val schedulerTokens = listOf(
      "WorkManager", "AlarmManager", "JobScheduler", "JobInfo", "setRepeating",
      "registerReceiver", "schedulePeriodic", "enqueue",
    )
    for (file in healthFiles) {
      val code = stripKotlinComments(file.readText())
      for (token in schedulerTokens) {
        assertFalse(token in code, "${file.name} must not contain '$token'")
      }
    }
    // Scanner control: the app process *does* use WorkManager for the chat service, so the token
    // scan is live — it is only the health-named files that must stay free of it.
    assertTrue("WorkManager" in stripKotlinComments(repoFile(
      "android/src/main/java/chat/popopx/app/PopopxApp.kt",
    ).readText()))
  }

  @Test
  fun theHealthSyncTriggerHasExactlyTheUserFacingCallSites() {
    // The seam declaration, its override, the intent branch and the three classify consumers.
    // A worker or a service among these would be an unattended trigger. Both seam spellings count:
    // the commonMain name (`androidPopopxRequestHealthSync`) and the activity's (`requestPopopxHealthSync`).
    val trigger = Regex("(?:androidPopopxRequestHealthSync|requestPopopxHealthSync)")
    val callSites = ktFiles.filter { trigger.containsMatchIn(stripKotlinComments(it.readText())) }
      .map { it.name }
      .sorted()
    assertEquals(
      listOf(
        "ChatListView.kt", "MainActivity.kt", "NewChatView.kt",
        "Platform.kt", "PopopxApp.kt", "UserPicker.kt",
      ),
      callSites,
    )
    for (name in callSites) {
      assertFalse(
        name.endsWith("Worker.kt") || name.endsWith("Service.kt") || name.endsWith("Receiver.kt"),
        name,
      )
    }
  }

  @Test
  fun theLauncherShortcutOpensTheSyncRoute() {
    val shortcuts = repoFile("android/src/main/res/xml/shortcuts.xml").readText()
    assertTrue("android:shortcutId=\"health_sync\"" in shortcuts)
    assertTrue("popopx://health/sync" in shortcuts)
    assertTrue("android.intent.action.VIEW" in shortcuts)
    assertTrue("android:targetClass=\"com.popopxchat.popopx.MainActivity\"" in shortcuts)
    // The shortcut's labels are plain android resources (static shortcuts cannot read moko).
    val labels = Regex("@string/(shortcut_health_sync_[a-z]+)").findAll(shortcuts)
      .map { it.groupValues[1] }.toSet()
    assertEquals(setOf("shortcut_health_sync_short", "shortcut_health_sync_long"), labels)
    for (relative in listOf(
      "android/src/main/res/values/strings.xml",
      "android/src/main/res/values-zh-rCN/strings.xml",
    )) {
      val strings = repoFile(relative).readText()
      for (label in labels) {
        assertTrue("name=\"$label\"" in strings, "$relative missing $label")
      }
    }
    assertTrue("同步健康数据" in repoFile("android/src/main/res/values-zh-rCN/strings.xml").readText())
    // Both launcher entry points (activity and the MainActivity_default alias) advertise shortcuts.
    assertEquals(2, Regex("android.app.shortcuts").findAll(mainManifest).count())
    assertTrue("@xml/shortcuts" in mainManifest)
  }

  @Test
  fun theSyncRouteMatchingIsStrictAndNeverThrows() {
    assertTrue(popopxHealthSyncFromLink("popopx://health/sync"))
    assertTrue(popopxHealthSyncFromLink("  popopx://health/sync?from=shortcut\n"))
    for (raw in listOf(
      "popopx://health", // no path
      "popopx://health/", // wrong path
      "popopx://health/sync/", // trailing slash
      "popopx://health/syncx", // suffix
      "popopx://healths/sync", // sibling host
      "https://health/sync", // not our scheme
      "xrcp:/health/sync", // not our scheme
      "POPOPX://HEALTH/SYNC", // scheme pre-check is case-sensitive
      "", "   \n\t ",
    )) {
      assertFalse(popopxHealthSyncFromLink(raw), raw.ifBlank { "<blank>" })
    }
    // Hostile text any route is fine; throwing on a scanned QR is not.
    for (raw in listOf(
      "\u0000popopx://health/sync",
      "popopx:" + "a".repeat(8192),
      "popopx://health/sync?%zz",
      "popopx://health/sync\u0000",
    )) {
      popopxHealthSyncFromLink(raw)
    }
  }

  @Test
  fun theSealedLedgerCarriesTheConnectProvenance() {
    val brief = PopopxHealthBrief(
      date = popopxHealthToday(System.currentTimeMillis()),
      steps = 1234,
      restingHrBpm = 61,
      sleepMinutes = 420,
      source = POPOPX_HEALTH_SOURCE_CONNECT,
      importedAtMs = 1L,
    )
    assertTrue(popopxHealthIsStrictDate(brief.date))
    val decoded = popopxHealthDecode(popopxHealthEncode(listOf(brief))).single()
    assertEquals(POPOPX_HEALTH_SOURCE_CONNECT, decoded.source)
    assertEquals(1234, decoded.steps)
    // An unknown source still collapses to manual instead of smuggling a foreign label through.
    val forged = popopxHealthDecode(
      """[{"date":"2026-12-10","steps":10,"source":"background"}]""",
    ).single()
    assertEquals(POPOPX_HEALTH_SOURCE_MANUAL, forged.source)
  }
}
