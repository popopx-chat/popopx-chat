package chat.popopx.app.updater

import chat.popopx.common.updates.*
import java.io.File
import java.net.SocketTimeoutException
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PopopxAndroidUpdateTest {
  private val validDigest = "a".repeat(64)
  private val primaryJson = """
    {
      "versionCode": 395,
      "versionName": "1.2.1",
      "forceUpdate": true,
      "sha256": "$validDigest",
      "apkUrl": "https://popopx.chat/android/popopx-1.2.1-arm64-v8a.apk",
      "changelog": {
        "zh-Hans": "修复与改进",
        "en": "Fixes and improvements",
        "ar": "إصلاحات"
      }
    }
  """.trimIndent()

  private fun gitHubJson(
    tag: String = "v1.3.0",
    body: String = "Release notes\nsha256: ${"b".repeat(64)}",
    assets: String = """[
      {"name": "popopx-arm64-v8a.apk", "browser_download_url": "https://relay1.example.invalid/arm64.apk"},
      {"name": "popopx-armeabi-v7a.apk", "browser_download_url": "https://relay1.example.invalid/arm32.apk"},
      {"name": "notes.txt", "browser_download_url": "https://relay1.example.invalid/notes.txt"}
    ]""",
  ): String = """
    {
      "tag_name": "$tag",
      "name": "POPOPX $tag",
      "body": ${kotlinx.serialization.json.JsonPrimitive(body)},
      "assets": $assets
    }
  """.trimIndent()

  @Test
  fun primaryManifestParsesAllFieldsAndDefaultsApkUrl() {
    val parsed = parsePopopxPrimaryManifest(primaryJson)
    assertNotNull(parsed)
    assertEquals(395, parsed.versionCode)
    assertEquals("1.2.1", parsed.versionName)
    assertTrue(parsed.forceUpdate)
    assertEquals(validDigest, parsed.sha256)
    assertEquals("https://popopx.chat/android/popopx-1.2.1-arm64-v8a.apk", parsed.apkUrl)
    assertEquals(PopopxUpdateSource.PRIMARY, parsed.source)

    val noUrl = parsePopopxPrimaryManifest("""{"versionCode": 396, "versionName": "1.2.2", "sha256": "$validDigest"}""")
    assertNotNull(noUrl)
    assertEquals(POPOPX_UPDATE_DEFAULT_APK_URL, noUrl.apkUrl)
    assertFalse(noUrl.forceUpdate)
  }

  @Test
  fun primaryManifestRejectsInvalidDigestOrMissingVersion() {
    assertNull(parsePopopxPrimaryManifest("""{"versionCode": 1, "versionName": "1.0.0", "sha256": "abc"}"""))
    assertNull(parsePopopxPrimaryManifest("""{"versionName": "1.0.0", "sha256": "$validDigest"}"""))
    assertNull(parsePopopxPrimaryManifest("not json"))
  }

  @Test
  fun primaryUpdateUsesVersionCodeAndPrimaryFailureFallsBackToGitHub() {
    val ok = popopxCheckForUpdate(394, "1.2.0") { url ->
      if (url == POPOPX_UPDATE_PRIMARY_URL) primaryJson else null
    }
    assertTrue(ok is PopopxUpdateCheckResult.Available)
    val primaryCandidate = (ok as PopopxUpdateCheckResult.Available).candidate
    assertEquals(PopopxUpdateSource.PRIMARY, primaryCandidate.source)
    assertTrue(primaryCandidate.forceUpdate)

    val same = popopxCheckForUpdate(395, "1.2.1") { url ->
      if (url == POPOPX_UPDATE_PRIMARY_URL) primaryJson else error("fallback must not be called when primary is valid")
    }
    assertTrue(same is PopopxUpdateCheckResult.UpToDate)

    val fallback = popopxCheckForUpdate(394, "1.2.0") { url ->
      if (url == POPOPX_UPDATE_PRIMARY_URL) throw RuntimeException("timeout")
      else if (url == POPOPX_UPDATE_GITHUB_LATEST_URL) gitHubJson()
      else null
    }
    assertTrue(fallback is PopopxUpdateCheckResult.Available)
    val gitHubCandidate = (fallback as PopopxUpdateCheckResult.Available).candidate
    assertEquals(PopopxUpdateSource.GITHUB, gitHubCandidate.source)
    assertEquals("1.3.0", gitHubCandidate.versionName)
    assertEquals("https://relay1.example.invalid/arm64.apk", gitHubCandidate.apkUrl)
    assertEquals("b".repeat(64), gitHubCandidate.sha256)
    assertNull(gitHubCandidate.versionCode)
  }

  @Test
  fun gitHubFallbackSelectsArm64ThenAnyApkAndParsesOptionalSha256() {
    val preferred = parsePopopxGitHubRelease(gitHubJson())
    assertNotNull(preferred)
    assertEquals("https://relay1.example.invalid/arm64.apk", preferred.apkUrl)

    val anyApk = parsePopopxGitHubRelease(gitHubJson(
      assets = """[{"name": "popopx-universal.apk", "browser_download_url": "https://relay1.example.invalid/universal.apk"}]""",
      body = "notes without digest",
    ))
    assertNotNull(anyApk)
    assertEquals("https://relay1.example.invalid/universal.apk", anyApk.apkUrl)
    assertNull(anyApk.sha256)
    assertFalse(popopxShouldVerifyDigest(anyApk))

    val malformed = parsePopopxGitHubRelease(gitHubJson(body = "sha256: not-a-digest"))
    assertNull(malformed)

    val noApk = parsePopopxGitHubRelease(gitHubJson(assets = """[{"name": "notes.txt", "browser_download_url": "https://relay1.example.invalid/n.txt"}]"""))
    assertNull(noApk)
  }

  @Test
  fun checkFailedWhenBothChannelsFail() {
    val failed = popopxCheckForUpdate(394, "1.2.0") { null }
    assertTrue(failed is PopopxUpdateCheckResult.Failed)
  }

  @Test
  fun primaryTimeoutWithGitHub403RateLimitReturnsRateLimited() {
    val now = 1_700_000_000_000L
    val resetEpochSeconds = now / 1000L + 120L
    val cooldown = PopopxUpdateRateLimitCooldown(clock = { now })
    val calls = mutableListOf<String>()
    val result = popopxCheckForUpdateHttp(
      currentVersionCode = 394,
      currentVersionName = "1.2.0",
      fetch = { url ->
        calls += url
        when (url) {
          POPOPX_UPDATE_PRIMARY_URL -> throw SocketTimeoutException("mock primary timeout")
          POPOPX_UPDATE_GITHUB_LATEST_URL -> PopopxUpdateHttpResponse(
            statusCode = 403,
            body = """{"message":"API rate limit exceeded"}""",
            headers = mapOf(
              "X-RateLimit-Remaining" to "0",
              "X-RateLimit-Reset" to resetEpochSeconds.toString(),
            ),
          )
          else -> error("unexpected URL: $url")
        }
      },
      cooldown = cooldown,
      nowMillis = { now },
    )
    assertTrue(result is PopopxUpdateCheckResult.RateLimited)
    assertEquals(120, (result as PopopxUpdateCheckResult.RateLimited).retryAfterSeconds)
    assertEquals(120, cooldown.remainingSeconds(now))
    assertEquals(listOf(POPOPX_UPDATE_PRIMARY_URL, POPOPX_UPDATE_GITHUB_LATEST_URL), calls)
  }

  @Test
  fun github429CooldownShortCircuitsSecondSilentCheck() {
    var now = 1_700_000_000_000L
    var persistedDeadline = 0L
    var primaryCalls = 0
    var gitHubCalls = 0
    val fetch: (String) -> PopopxUpdateHttpResponse = { url ->
      when (url) {
        POPOPX_UPDATE_PRIMARY_URL -> {
          primaryCalls++
          throw SocketTimeoutException("mock primary timeout")
        }
        POPOPX_UPDATE_GITHUB_LATEST_URL -> {
          gitHubCalls++
          PopopxUpdateHttpResponse(
            statusCode = 429,
            body = """{"message":"API rate limit exceeded"}""",
            headers = mapOf("Retry-After" to "120"),
          )
        }
        else -> error("unexpected URL: $url")
      }
    }
    val first = popopxCheckForUpdateHttp(
      currentVersionCode = 394,
      currentVersionName = "1.2.0",
      fetch = fetch,
      cooldown = PopopxUpdateRateLimitCooldown(
        clock = { now },
        loadDeadlineMillis = { persistedDeadline },
        saveDeadlineMillis = { persistedDeadline = it },
      ),
      nowMillis = { now },
    )
    assertTrue(first is PopopxUpdateCheckResult.RateLimited)
    assertEquals(120, (first as PopopxUpdateCheckResult.RateLimited).retryAfterSeconds)
    assertEquals(now + 120_000L, persistedDeadline)

    now += 10_000L
    val relaunchedCooldown = PopopxUpdateRateLimitCooldown(
      clock = { now },
      loadDeadlineMillis = { persistedDeadline },
      saveDeadlineMillis = { persistedDeadline = it },
    )
    val second = popopxCheckForUpdateHttp(
      currentVersionCode = 394,
      currentVersionName = "1.2.0",
      fetch = fetch,
      cooldown = relaunchedCooldown,
      nowMillis = { now },
    )
    assertTrue(second is PopopxUpdateCheckResult.RateLimited)
    assertEquals(110, (second as PopopxUpdateCheckResult.RateLimited).retryAfterSeconds)
    assertEquals(2, primaryCalls)
    assertEquals(1, gitHubCalls)
  }

  @Test
  fun primaryRecoveryResumesUpdateCheckImmediatelyDuringCooldown() {
    val now = 1_700_000_000_000L
    var primaryRecovered = false
    var gitHubCalls = 0
    val cooldown = PopopxUpdateRateLimitCooldown(clock = { now })
    val fetch: (String) -> PopopxUpdateHttpResponse = { url ->
      when (url) {
        POPOPX_UPDATE_PRIMARY_URL -> if (primaryRecovered) {
          PopopxUpdateHttpResponse(statusCode = 200, body = primaryJson)
        } else {
          throw SocketTimeoutException("mock primary timeout")
        }
        POPOPX_UPDATE_GITHUB_LATEST_URL -> {
          gitHubCalls++
          PopopxUpdateHttpResponse(
            statusCode = 429,
            body = """{"message":"API rate limit exceeded"}""",
            headers = mapOf("Retry-After" to "300"),
          )
        }
        else -> error("unexpected URL: $url")
      }
    }
    val limited = popopxCheckForUpdateHttp(
      currentVersionCode = 394,
      currentVersionName = "1.2.0",
      fetch = fetch,
      cooldown = cooldown,
      nowMillis = { now },
    )
    assertTrue(limited is PopopxUpdateCheckResult.RateLimited)
    assertNotNull(cooldown.remainingSeconds(now))

    primaryRecovered = true
    val recovered = popopxCheckForUpdateHttp(
      currentVersionCode = 394,
      currentVersionName = "1.2.0",
      fetch = fetch,
      cooldown = cooldown,
      nowMillis = { now },
    )
    assertTrue(recovered is PopopxUpdateCheckResult.Available)
    val candidate = (recovered as PopopxUpdateCheckResult.Available).candidate
    assertEquals(PopopxUpdateSource.PRIMARY, candidate.source)
    assertEquals("1.2.1", candidate.versionName)
    assertTrue(popopxShouldOfferUpdate(candidate, manual = false, skippedVersion = null))
    assertEquals(1, gitHubCalls)
    assertNull(cooldown.remainingSeconds(now))
  }

  @Test
  fun changelogSelectsRequestedLocaleAndFallsBackToEnglish() {
    val map = mapOf("zh-Hans" to "中文", "en" to "English", "zh-TW" to "繁體")
    assertEquals("中文", popopxSelectChangelog(map, "zh-CN"))
    assertEquals("繁體", popopxSelectChangelog(map, "zh-TW"))
    assertEquals("English", popopxSelectChangelog(map, "fr-FR"))
    assertEquals("中文", popopxSelectChangelog(map, "zh-Hans"))
  }

  @Test
  fun versionNameComparisonHandlesNumericSegments() {
    assertTrue(popopxCompareVersionNames("1.10.0", "1.9.9") > 0)
    assertTrue(popopxCompareVersionNames("v1.2.0", "1.2.0") == 0)
    assertTrue(popopxCompareVersionNames("1.2.0", "1.2.1") < 0)
  }

  @Test
  fun sha256VerificationRejectsTamperedPackageAndDeletesIt() {
    val dir = Files.createTempDirectory("popopx-update-test").toFile()
    val file = File(dir, "popopx.apk")
    file.writeBytes("original package bytes".toByteArray())
    val digest = popopxSha256Hex(file)
    assertEquals(64, digest.length)
    assertEquals(digest, popopxSha256Hex("original package bytes".toByteArray()))
    assertTrue(popopxVerifyUpdateFile(file, digest, deleteOnMismatch = true))
    assertTrue(file.isFile)

    val bytes = file.readBytes()
    bytes[bytes.size / 2] = (bytes[bytes.size / 2].toInt() xor 0x5A).toByte()
    file.writeBytes(bytes)
    assertFalse(popopxVerifyUpdateFile(file, digest, deleteOnMismatch = true))
    assertFalse(file.exists(), "tampered package must be removed")
    file.parentFile?.delete()
  }

  @Test
  fun skipPolicyHonoursForceUpdateAndManualChecks() {
    val candidate = parsePopopxPrimaryManifest(primaryJson)!!
    assertTrue(popopxShouldOfferUpdate(candidate, manual = false, skippedVersion = null))
    assertTrue(popopxShouldOfferUpdate(candidate, manual = false, skippedVersion = "1.2.0"))
    assertTrue(popopxShouldOfferUpdate(candidate, manual = false, skippedVersion = "1.2.1"))
    assertTrue(popopxShouldOfferUpdate(candidate, manual = true, skippedVersion = "1.2.1"))

    val optional = candidate.copy(forceUpdate = false)
    assertFalse(popopxShouldOfferUpdate(optional, manual = false, skippedVersion = "1.2.1"))
  }

  @Test
  fun updaterIsDisabledOnPlayStoreBuilds() {
    assertTrue(popopxUpdaterAllowed(playStoreBuild = false))
    assertFalse(popopxUpdaterAllowed(playStoreBuild = true))
  }
}
