package chat.popopx.common.updates

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

const val POPOPX_UPDATE_PRIMARY_URL = "https://popopx.chat/android/version.json"
const val POPOPX_UPDATE_DEFAULT_APK_URL = "https://popopx.chat/android/popopx-arm64-v8a.apk"
const val POPOPX_UPDATE_GITHUB_LATEST_URL = "https://api.github.com/repos/popopx-chat/popopx-chat/releases/latest"
const val POPOPX_UPDATE_RATE_LIMIT_DEFAULT_COOLDOWN_SECONDS = 60

private val updateJson = Json { ignoreUnknownKeys = true; isLenient = true }
private val sha256Regex = Regex("(?i)sha256:\\s*([0-9a-fA-F]{64})")
private val sha256MarkerRegex = Regex("(?i)sha256:")

enum class PopopxUpdateSource { PRIMARY, GITHUB }

data class PopopxUpdateCandidate(
  val versionCode: Int?,
  val versionName: String,
  val forceUpdate: Boolean,
  val sha256: String?,
  val apkUrl: String,
  val changelog: Map<String, String>,
  val source: PopopxUpdateSource,
)

sealed class PopopxUpdateCheckResult {
  object UpToDate : PopopxUpdateCheckResult()
  data class Available(val candidate: PopopxUpdateCandidate) : PopopxUpdateCheckResult()
  data class Failed(val reason: String) : PopopxUpdateCheckResult()
  data class RateLimited(val retryAfterSeconds: Int) : PopopxUpdateCheckResult()
}

data class PopopxUpdateHttpResponse(
  val statusCode: Int,
  val body: String = "",
  val headers: Map<String, String> = emptyMap(),
) {
  val isSuccessful: Boolean get() = statusCode in 200..299

  fun header(name: String): String? =
    headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
}

class PopopxUpdateRateLimitCooldown(
  private val clock: () -> Long = { System.currentTimeMillis() },
  private val loadDeadlineMillis: () -> Long = { 0L },
  private val saveDeadlineMillis: (Long) -> Unit = {},
) {
  private var loaded = false
  private var deadlineMillis = 0L

  private fun ensureLoaded() {
    if (loaded) return
    deadlineMillis = runCatching { loadDeadlineMillis() }.getOrDefault(0L)
    loaded = true
  }

  fun remainingSeconds(nowMillis: Long = clock()): Int? {
    ensureLoaded()
    if (deadlineMillis <= nowMillis) return null
    return popopxMillisToCeilSeconds(deadlineMillis - nowMillis)
  }

  fun recordCooldown(delaySeconds: Int, nowMillis: Long = clock()): Int {
    ensureLoaded()
    val seconds = delaySeconds.coerceAtLeast(1)
    val deadline = nowMillis + seconds.toLong() * 1000L
    deadlineMillis = deadline
    runCatching { saveDeadlineMillis(deadline) }
    return seconds
  }

  fun clear() {
    ensureLoaded()
    deadlineMillis = 0L
    runCatching { saveDeadlineMillis(0L) }
  }
}

@Serializable
private data class PrimaryManifestDto(
  @SerialName("versionCode") val versionCode: Int? = null,
  @SerialName("versionName") val versionName: String? = null,
  @SerialName("forceUpdate") val forceUpdate: Boolean = false,
  @SerialName("sha256") val sha256: String? = null,
  @SerialName("apkUrl") val apkUrl: String? = null,
  @SerialName("changelog") val changelog: Map<String, String>? = null,
)

@Serializable
private data class GitHubReleaseDto(
  @SerialName("tag_name") val tagName: String = "",
  @SerialName("name") val name: String = "",
  @SerialName("body") val body: String = "",
  val assets: List<GitHubAssetDto> = emptyList(),
)

@Serializable
private data class GitHubAssetDto(
  @SerialName("name") val name: String = "",
  @SerialName("browser_download_url") val browserDownloadUrl: String = "",
)

fun popopxUpdaterAllowed(playStoreBuild: Boolean): Boolean = !playStoreBuild

fun parsePopopxPrimaryManifest(jsonText: String): PopopxUpdateCandidate? {
  val dto = runCatching { updateJson.decodeFromString<PrimaryManifestDto>(jsonText) }.getOrNull() ?: return null
  val versionCode = dto.versionCode ?: return null
  val versionName = dto.versionName?.trim()?.takeIf { it.isNotEmpty() } ?: return null
  val digest = dto.sha256?.trim()?.lowercase()?.takeIf { it.matches(Regex("[0-9a-f]{64}")) } ?: return null
  val apkUrl = dto.apkUrl?.trim()?.takeIf { it.isNotEmpty() } ?: POPOPX_UPDATE_DEFAULT_APK_URL
  val changelog = dto.changelog.orEmpty().mapValues { it.value.trim() }
  return PopopxUpdateCandidate(
    versionCode = versionCode,
    versionName = versionName,
    forceUpdate = dto.forceUpdate,
    sha256 = digest,
    apkUrl = apkUrl,
    changelog = changelog,
    source = PopopxUpdateSource.PRIMARY,
  )
}

fun parsePopopxGitHubRelease(jsonText: String): PopopxUpdateCandidate? {
  val dto = runCatching { updateJson.decodeFromString<GitHubReleaseDto>(jsonText) }.getOrNull() ?: return null
  val asset = dto.assets
    .filter { it.name.isNotBlank() && it.browserDownloadUrl.isNotBlank() }
    .firstOrNull { it.name.lowercase().endsWith("-arm64-v8a.apk") }
    ?: dto.assets
      .filter { it.name.isNotBlank() && it.browserDownloadUrl.isNotBlank() }
      .firstOrNull { it.name.lowercase().endsWith(".apk") }
    ?: return null
  val versionName = dto.tagName.trim().removePrefix("v").removePrefix("V").ifBlank { dto.name.trim() }.ifBlank { return null }
  val body = dto.body.trim()
  val digest = if (sha256MarkerRegex.containsMatchIn(body)) {
    extractPopopxGitHubSha256(body) ?: return null
  } else {
    null
  }
  return PopopxUpdateCandidate(
    versionCode = null,
    versionName = versionName,
    forceUpdate = false,
    sha256 = digest,
    apkUrl = asset.browserDownloadUrl,
    changelog = if (body.isEmpty()) emptyMap() else mapOf("en" to body),
    source = PopopxUpdateSource.GITHUB,
  )
}

fun extractPopopxGitHubSha256(body: String): String? =
  sha256Regex.find(body)?.groupValues?.getOrNull(1)?.lowercase()

fun popopxCheckForUpdate(
  currentVersionCode: Int,
  currentVersionName: String,
  fetch: (String) -> String?,
): PopopxUpdateCheckResult =
  popopxCheckForUpdateHttp(
    currentVersionCode = currentVersionCode,
    currentVersionName = currentVersionName,
    fetch = { url ->
      val body = runCatching { fetch(url) }.getOrNull()
      if (body == null) PopopxUpdateHttpResponse(statusCode = 0) else PopopxUpdateHttpResponse(statusCode = 200, body = body)
    },
  )

fun popopxCheckForUpdateHttp(
  currentVersionCode: Int,
  currentVersionName: String,
  fetch: (String) -> PopopxUpdateHttpResponse,
  cooldown: PopopxUpdateRateLimitCooldown = PopopxUpdateRateLimitCooldown(),
  nowMillis: () -> Long = { System.currentTimeMillis() },
): PopopxUpdateCheckResult {
  val now = nowMillis()
  val primaryResponse = runCatching { fetch(POPOPX_UPDATE_PRIMARY_URL) }.getOrNull()
  val primaryText = primaryResponse?.takeIf { it.isSuccessful }?.body?.takeIf { it.isNotBlank() }
  if (primaryText != null) {
    val primary = parsePopopxPrimaryManifest(primaryText)
    if (primary != null) {
      cooldown.clear()
      return if ((primary.versionCode ?: currentVersionCode) > currentVersionCode) {
        PopopxUpdateCheckResult.Available(primary)
      } else {
        PopopxUpdateCheckResult.UpToDate
      }
    }
  }
  cooldown.remainingSeconds(now)?.let { return PopopxUpdateCheckResult.RateLimited(it) }
  val gitHubResponse = runCatching { fetch(POPOPX_UPDATE_GITHUB_LATEST_URL) }.getOrNull()
    ?: return PopopxUpdateCheckResult.Failed("network")
  if (popopxIsGitHubRateLimited(gitHubResponse)) {
    val recorded = cooldown.recordCooldown(popopxRateLimitCooldownSeconds(gitHubResponse, now), now)
    return PopopxUpdateCheckResult.RateLimited(recorded)
  }
  if (!gitHubResponse.isSuccessful) {
    return PopopxUpdateCheckResult.Failed(
      if (gitHubResponse.statusCode <= 0) "network" else "http_${gitHubResponse.statusCode}",
    )
  }
  val gitHubText = gitHubResponse.body
  if (gitHubText.isBlank()) return PopopxUpdateCheckResult.Failed("network")
  val gitHub = parsePopopxGitHubRelease(gitHubText) ?: return PopopxUpdateCheckResult.Failed("parse")
  cooldown.clear()
  val newer = popopxIsNewerCandidate(gitHub, currentVersionCode, currentVersionName)
  return if (newer) PopopxUpdateCheckResult.Available(gitHub) else PopopxUpdateCheckResult.UpToDate
}

private fun popopxIsGitHubRateLimited(response: PopopxUpdateHttpResponse): Boolean {
  if (response.statusCode == 429) return true
  if (response.statusCode != 403) return false
  if (response.header("X-RateLimit-Remaining")?.trim()?.toLongOrNull() == 0L) return true
  val body = response.body
  if (body.contains("rate limit exceeded", ignoreCase = true)) return true
  if (body.contains("secondary rate limit", ignoreCase = true)) return true
  return !response.header("Retry-After").isNullOrBlank()
}

private fun popopxRateLimitCooldownSeconds(response: PopopxUpdateHttpResponse, nowMillis: Long): Int {
  val retryAfter = popopxParseRetryAfterSeconds(response.header("Retry-After"), nowMillis)
  val reset = popopxParseRateLimitResetSeconds(response.header("X-RateLimit-Reset"), nowMillis)
  return listOfNotNull(retryAfter, reset).maxOrNull() ?: POPOPX_UPDATE_RATE_LIMIT_DEFAULT_COOLDOWN_SECONDS
}

private fun popopxParseRetryAfterSeconds(value: String?, nowMillis: Long): Int? {
  val trimmed = value?.trim().orEmpty()
  if (trimmed.isEmpty()) return null
  trimmed.toLongOrNull()?.let { seconds ->
    return seconds.takeIf { it > 0L }?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt()
  }
  val parsedAt = runCatching {
    SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US).apply {
      timeZone = TimeZone.getTimeZone("GMT")
    }.parse(trimmed)?.time
  }.getOrNull() ?: return null
  val delta = parsedAt - nowMillis
  if (delta <= 0L) return null
  return popopxMillisToCeilSeconds(delta)
}

private fun popopxParseRateLimitResetSeconds(value: String?, nowMillis: Long): Int? {
  val resetSeconds = value?.trim()?.toLongOrNull()?.takeIf { it > 0L } ?: return null
  val resetMillis = if (resetSeconds > Long.MAX_VALUE / 1000L) Long.MAX_VALUE else resetSeconds * 1000L
  val delta = resetMillis - nowMillis
  if (delta <= 0L) return null
  return popopxMillisToCeilSeconds(delta)
}

private fun popopxMillisToCeilSeconds(deltaMillis: Long): Int {
  val seconds = (deltaMillis / 1000L) + if (deltaMillis % 1000L == 0L) 0L else 1L
  return seconds.coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
}

fun popopxIsNewerCandidate(candidate: PopopxUpdateCandidate, currentVersionCode: Int, currentVersionName: String): Boolean =
  candidate.versionCode?.let { it > currentVersionCode }
    ?: (popopxCompareVersionNames(candidate.versionName, currentVersionName) > 0)

fun popopxCompareVersionNames(a: String, b: String): Int {
  fun parts(value: String): List<Int> = value.trim().removePrefix("v").removePrefix("V")
    .split(Regex("[.\\-_+]"))
    .map { part -> Regex("^\\d+").find(part)?.value?.toIntOrNull() ?: 0 }
  val left = parts(a)
  val right = parts(b)
  val count = maxOf(left.size, right.size)
  for (i in 0 until count) {
    val l = left.getOrNull(i) ?: 0
    val r = right.getOrNull(i) ?: 0
    if (l != r) return l.compareTo(r)
  }
  return 0
}

fun popopxSelectChangelog(changelog: Map<String, String>, localeTag: String): String {
  val normalized = localeTag.trim().replace('_', '-').lowercase()
  val language = normalized.substringBefore('-')
  val candidates = when {
    language == "zh" && (normalized.contains("tw") || normalized.contains("hk") || normalized.contains("mo") || normalized.contains("hant")) ->
      listOf("zh-TW", "zh-Hant", "zh-Hans", "zh-CN", "zh", "en")
    language == "zh" -> listOf("zh-Hans", "zh-CN", "zh", "zh-TW", "en")
    language == "pt" -> listOf("pt-BR", "pt", "en")
    language == "ar" -> listOf("ar", "en")
    language == "ko" -> listOf("ko", "en")
    else -> listOf("en")
  }
  val byLower = changelog.entries.associate { it.key.lowercase() to it.value }
  for (candidate in candidates) {
    val value = byLower[candidate.lowercase()]?.trim()
    if (!value.isNullOrEmpty()) return value
  }
  return changelog.values.firstOrNull { it.isNotBlank() }?.trim().orEmpty()
}

fun popopxShouldOfferUpdate(candidate: PopopxUpdateCandidate, manual: Boolean, skippedVersion: String?): Boolean =
  manual || candidate.forceUpdate || skippedVersion.isNullOrBlank() || skippedVersion != candidate.versionName

fun popopxShouldVerifyDigest(candidate: PopopxUpdateCandidate): Boolean =
  candidate.source == PopopxUpdateSource.PRIMARY || !candidate.sha256.isNullOrBlank()

fun popopxSha256Hex(bytes: ByteArray): String {
  val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
  val out = StringBuilder(digest.size * 2)
  for (b in digest) out.append(String.format("%02x", b.toInt() and 0xFF))
  return out.toString()
}

fun popopxSha256Hex(file: File): String {
  val digest = MessageDigest.getInstance("SHA-256")
  file.inputStream().use { input ->
    val buffer = ByteArray(64 * 1024)
    while (true) {
      val read = input.read(buffer)
      if (read <= 0) break
      digest.update(buffer, 0, read)
    }
  }
  val bytes = digest.digest()
  val out = StringBuilder(bytes.size * 2)
  for (b in bytes) out.append(String.format("%02x", b.toInt() and 0xFF))
  return out.toString()
}

fun popopxVerifyUpdateFile(
  file: File,
  expectedSha256: String?,
  deleteOnMismatch: Boolean = true,
): Boolean {
  val expected = expectedSha256?.trim()?.lowercase().orEmpty()
  if (!file.isFile || expected.length != 64) {
    if (deleteOnMismatch && file.exists()) file.delete()
    return false
  }
  val actual = popopxSha256Hex(file)
  val ok = actual == expected
  if (!ok && deleteOnMismatch) file.delete()
  return ok
}

fun popopxVerifyUpdateFile(candidate: PopopxUpdateCandidate, file: File, deleteOnMismatch: Boolean = true): Boolean {
  if (!popopxShouldVerifyDigest(candidate)) return file.isFile
  return popopxVerifyUpdateFile(file, candidate.sha256, deleteOnMismatch)
}
