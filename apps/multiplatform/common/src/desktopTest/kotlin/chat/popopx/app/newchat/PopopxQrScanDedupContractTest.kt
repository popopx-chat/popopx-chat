package chat.popopx.app.newchat

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

// The scanner sees the same QR code in many consecutive frames. Admitting one scan atomically,
// detaching the analyzer before the parse callback runs and showing the parsing overlay while it
// is in flight is what keeps the "add friend" dialog from popping twice; a refusal, timeout or
// failure must release the lock and re-attach the analyzer.

class PopopxQrScanDedupContractTest {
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

  /** Drops comments but leaves string literals intact (a MIME type containing a slash-star is not a comment). */
  private fun stripKotlinComments(text: String): String {
    val out = StringBuilder(text.length)
    var i = 0
    while (i < text.length) {
      val ch = text[i]
      if (ch == '"' || ch == '\u0027') {
        val quote = ch
        out.append(ch)
        i += 1
        while (i < text.length) {
          val c = text[i]
          out.append(c)
          i += 1
          if (c == '\\' && i < text.length) {
            out.append(text[i])
            i += 1
          } else if (c == quote) {
            break
          }
        }
      } else if (ch == '/' && i + 1 < text.length && text[i + 1] == '/') {
        i += 2
        while (i < text.length && text[i] != '\n') i += 1
        out.append(' ')
      } else if (ch == '/' && i + 1 < text.length && text[i + 1] == '*') {
        i += 2
        while (i + 1 < text.length && !(text[i] == '*' && text[i + 1] == '/')) i += 1
        i = minOf(text.length, i + 2)
        out.append(' ')
      } else {
        out.append(ch)
        i += 1
      }
    }
    return out.toString()
  }

  private fun stripped(relative: String): String =
    stripKotlinComments(repoFile(relative).readText())

  private fun normalized(code: String): String = code.replace(Regex("\\s+"), " ")

  /** Balanced-parenthesis extraction of every `QRCodeScanner(...)` argument list. */
  private fun qrScannerArgumentLists(code: String): List<String> {
    val out = mutableListOf<String>()
    val marker = Regex("(?<![A-Za-z0-9_])QRCodeScanner\\s*\\(")
    var cursor = 0
    while (true) {
      val match = marker.find(code, cursor) ?: break
      val open = code.indexOf('(', match.range.first)
      var depth = 0
      var i = open
      var inString = false
      var escaped = false
      var closed = -1
      while (i < code.length) {
        val ch = code[i]
        if (inString) {
          if (escaped) escaped = false
          else if (ch == '\\') escaped = true
          else if (ch == '"') inString = false
        } else {
          if (ch == '"') inString = true
          else if (ch == '(') depth += 1
          else if (ch == ')') {
            depth -= 1
            if (depth == 0) {
              closed = i
              break
            }
          }
        }
        i += 1
      }
      if (closed < 0) break
      out.add(code.substring(open + 1, closed))
      cursor = closed + 1
    }
    return out
  }

  @Test
  fun theAndroidScannerAdmitsOneScanAtomicallyAndPausesFramesBeforeParsing() {
    val scanner = stripped("common/src/androidMain/kotlin/chat/popopx/common/views/newchat/QRCodeScanner.android.kt")
    val flat = normalized(scanner)

    for (token in listOf(
      "val isProcessing = AtomicBoolean(false)",
      "val session = AtomicLong(0L)",
      "val rejectedCode = AtomicReference<String?>(null)",
      "runtime.isProcessing.compareAndSet(false, true)",
      "if (runtime.analysis !== analysis || runtime.isProcessing.get()) return@Analyzer",
      "runCatching { analysis.clearAnalyzer() }",
      "scope.launch { processScannedCode(code, sessionAtDetection) }",
      "withTimeoutOrNull(POPOPX_ASYNC_ACTION_TIMEOUT_MS)",
      "if (runtime.session.get() != sessionAtDetection) return",
      "runtime.isProcessing.set(false)",
      "runtime.rejectedCode.set(code)",
      "if (showQRCodeScanner.value) runtime.resumeAnalyzer?.invoke()",
      "showQRCodeScanner.value = false",
      "qr_parse_timeout_title",
      "qr_parse_failed_title",
      "runtime.isProcessing.compareAndSet(false, true)",
    )) {
      assertTrue(token in flat, "Android scanner missing dedup token: $token")
    }

    val detach = flat.indexOf("runCatching { analysis.clearAnalyzer() }")
    val parse = flat.indexOf("scope.launch { processScannedCode(code, sessionAtDetection) }")
    assertTrue(detach >= 0 && parse > detach, "analyzer must be detached before the parse callback starts")

    val refused = flat.indexOf("QrScanOutcome.Refused, QrScanOutcome.TimedOut, QrScanOutcome.Failed ->")
    val unlock = flat.indexOf("runtime.isProcessing.set(false)", refused)
    val resume = flat.indexOf("runtime.resumeAnalyzer?.invoke()", refused)
    assertTrue(refused >= 0 && unlock > refused && resume > unlock, "failed parses must unlock then resume frames")

    val gallery = flat.indexOf("ActivityResultContracts.GetContent()")
    val galleryCas = flat.indexOf("runtime.isProcessing.compareAndSet(false, true)", gallery)
    val galleryClear = flat.indexOf("it.clearAnalyzer()", gallery)
    assertTrue(gallery >= 0 && galleryCas > gallery && galleryClear > galleryCas, "gallery decode must share the same lock")

    assertTrue(Regex("enabled\\s*=\\s*!processing").containsMatchIn(scanner), "gallery picker must disable while parsing")
  }

  @Test
  fun aTranslucentParsingOverlayCoversTheViewfinderWhileProcessing() {
    val scanner = normalized(
      stripped("common/src/androidMain/kotlin/chat/popopx/common/views/newchat/QRCodeScanner.android.kt"),
    )
    for (token in listOf(
      "if (processing) {",
      ".matchParentSize()",
      ".background(Color.Black.copy(alpha = 0.45f))",
      "LiquidGlassSurface(",
      "material = LiquidGlassMaterial.Frosted",
      "CircularProgressIndicator(color = MaterialTheme.colors.primary, strokeWidth = 3.dp)",
      "stringResource(MR.strings.qr_parsing)",
    )) {
      assertTrue(token in scanner, "scanner overlay missing token: $token")
    }
  }

  @Test
  fun everyScannerCallSiteHandlesItsOwnFailureSoOnlyTheScannerAlertsOnce() {
    val probe = "QRCodeScanner(showQRCodeScanner = remember { mutableStateOf(true) }, showFailureAlert = false) { text -> }"
    assertEquals(1, qrScannerArgumentLists(probe).size)
    assertTrue(Regex("\\bshowFailureAlert\\s*=\\s*false\\b").containsMatchIn(qrScannerArgumentLists(probe).single()))

    val files = repoDir("common/src/commonMain").walkTopDown()
      .filter { it.isFile && it.extension == "kt" && it.name != "QRCodeScanner.kt" }
      .toList()
    val calls = files.flatMap { file ->
      val code = stripKotlinComments(file.readText())
      qrScannerArgumentLists(code).map { file.name to it }
    }
    assertEquals(9, calls.size, "every Android QR entry point must be audited: ${calls.map { it.first }}")
    for ((name, args) in calls) {
      assertTrue(
        Regex("\\bshowFailureAlert\\s*=\\s*false\\b").containsMatchIn(args),
        "$name must keep the scanner's own failure alert off and handle errors locally",
      )
    }
  }

  @Test
  fun parsingProgressAndFailureCopyExistsInEveryLocale() {
    for (locale in listOf("base", "zh-rCN", "ar", "ko", "pt-rBR")) {
      val xml = repoFile("common/src/commonMain/moko-resources/$locale/strings.xml").readText()
      for (key in listOf(
        "qr_parsing", "qr_parse_failed_title", "qr_parse_failed_text",
        "qr_parse_timeout_title", "qr_parse_timeout_text",
      )) {
        assertTrue(Regex("<string name=\"$key\">[^<]+</string>").containsMatchIn(xml), "$locale missing $key")
      }
    }
    val zh = repoFile("common/src/commonMain/moko-resources/zh-rCN/strings.xml").readText()
    assertTrue("正在解析二维码" in zh)
  }
}
