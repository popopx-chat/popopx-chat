package chat.popopx.common.updates

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.security.MessageDigest

const val POPOPX_UPDATE_PRIMARY_URL = "https://popopx.chat/android/version.json"
const val POPOPX_UPDATE_DEFAULT_APK_URL = "https://popopx.chat/android/popopx-arm64-v8a.apk"
const val POPOPX_UPDATE_GITHUB_LATEST_URL = "https://api.github.com/repos/popopx-chat/popopx-chat/releases/latest"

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
): PopopxUpdateCheckResult {
  val primaryText = runCatching { fetch(POPOPX_UPDATE_PRIMARY_URL) }.getOrNull()
  if (!primaryText.isNullOrBlank()) {
    val primary = parsePopopxPrimaryManifest(primaryText)
    if (primary != null) {
      return if ((primary.versionCode ?: currentVersionCode) > currentVersionCode) {
        PopopxUpdateCheckResult.Available(primary)
      } else {
        PopopxUpdateCheckResult.UpToDate
      }
    }
  }
  val gitHubText = runCatching { fetch(POPOPX_UPDATE_GITHUB_LATEST_URL) }.getOrNull()
  if (gitHubText.isNullOrBlank()) return PopopxUpdateCheckResult.Failed("network")
  val gitHub = parsePopopxGitHubRelease(gitHubText) ?: return PopopxUpdateCheckResult.Failed("parse")
  val newer = popopxIsNewerCandidate(gitHub, currentVersionCode, currentVersionName)
  return if (newer) PopopxUpdateCheckResult.Available(gitHub) else PopopxUpdateCheckResult.UpToDate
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
