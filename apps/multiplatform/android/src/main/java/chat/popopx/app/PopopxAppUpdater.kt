package com.popopxchat.popopx

import SectionItemView
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.util.Log
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.core.content.FileProvider
import chat.popopx.common.model.ChatController
import chat.popopx.common.platform.androidAppContext
import chat.popopx.common.updates.*
import chat.popopx.common.views.helpers.AlertManager
import chat.popopx.common.views.helpers.generalGetString
import chat.popopx.common.views.onboarding.OnboardingStage
import chat.popopx.res.*
import com.popopxchat.popopx.MainActivity
import kotlinx.coroutines.*
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.TimeUnit

object PopopxAppUpdater {
  private const val TAG = "POPOPX_UPDATE"
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val mainScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
  private var startupChecked = false
  private var checking = false
  private val rateLimitCooldown by lazy {
    PopopxUpdateRateLimitCooldown(
      clock = { System.currentTimeMillis() },
      loadDeadlineMillis = { ChatController.appPrefs.androidUpdateRateLimitUntil.get() },
      saveDeadlineMillis = { ChatController.appPrefs.androidUpdateRateLimitUntil.set(it) },
    )
  }

  fun startupCheck() {
    if (BuildConfig.PLAY_STORE || startupChecked) return
    startupChecked = true
    if (!popopxUpdaterAllowed(BuildConfig.PLAY_STORE)) return
    val prefs = ChatController.appPrefs
    if (prefs.onboardingStage.get() != OnboardingStage.OnboardingComplete || !prefs.newDatabaseInitialized.get()) return
    checkInternal(manual = false)
  }

  fun checkForUpdate(manual: Boolean) {
    if (!popopxUpdaterAllowed(BuildConfig.PLAY_STORE)) return
    checkInternal(manual)
  }

  private fun checkInternal(manual: Boolean) {
    if (manual && checking) return
    if (checking) return
    checking = true
    if (manual) {
      mainScope.launch {
        AlertManager.shared.showAlertMsgWithProgress(
          generalGetString(MR.strings.app_check_for_updates),
          null,
        )
      }
    }
    scope.launch {
      val result = runCatching {
        popopxCheckForUpdateHttp(
          currentVersionCode = BuildConfig.VERSION_CODE,
          currentVersionName = BuildConfig.VERSION_NAME,
          fetch = ::fetchUpdateHttp,
          cooldown = rateLimitCooldown,
        )
      }.getOrElse {
        Log.e(TAG, "update check failed: ${it::class.simpleName}")
        PopopxUpdateCheckResult.Failed("exception")
      }
      withContext(Dispatchers.Main) {
        checking = false
        if (manual) AlertManager.shared.hideAlert()
        handleCheckResult(result, manual)
      }
    }
  }

  private fun handleCheckResult(result: PopopxUpdateCheckResult, manual: Boolean) {
    when (result) {
      is PopopxUpdateCheckResult.UpToDate -> {
        if (manual) {
          AlertManager.shared.showAlertMsg(
            generalGetString(MR.strings.popopx_update_up_to_date_title),
            generalGetString(MR.strings.popopx_update_up_to_date_body),
            shareText = false,
          )
        }
      }
      is PopopxUpdateCheckResult.Failed -> {
        if (manual) {
          AlertManager.shared.showAlertMsg(
            generalGetString(MR.strings.popopx_update_check_failed_title),
            generalGetString(MR.strings.popopx_update_check_failed_body),
            shareText = false,
          )
        }
      }
      is PopopxUpdateCheckResult.RateLimited -> {
        Log.i(TAG, "update check rate limited; retry after ${result.retryAfterSeconds}s")
        if (manual) {
          AlertManager.shared.showAlertMsg(
            generalGetString(MR.strings.popopx_update_rate_limited_title),
            generalGetString(MR.strings.popopx_update_rate_limited_body),
            shareText = false,
          )
        }
      }
      is PopopxUpdateCheckResult.Available -> {
        val candidate = result.candidate
        val skipped = ChatController.appPrefs.androidSkippedUpdateVersion.get()
        if (!manual && !popopxShouldOfferUpdate(candidate, manual = false, skippedVersion = skipped)) return
        showUpdateDialog(candidate)
      }
    }
  }

  private fun showUpdateDialog(candidate: PopopxUpdateCandidate) {
    val localeTag = Locale.getDefault().toLanguageTag()
    val changelog = popopxSelectChangelog(candidate.changelog, localeTag)
    val text = buildString {
      if (candidate.forceUpdate) {
        append(generalGetString(MR.strings.popopx_update_force_note))
        if (changelog.isNotEmpty()) append("\n\n")
      }
      if (changelog.isNotEmpty()) {
        append(changelog)
      } else {
        append("v${candidate.versionName}")
      }
    }
    val title = generalGetString(MR.strings.app_check_for_updates_update_available).format(candidate.versionName)
    AlertManager.shared.showAlertDialogButtonsColumn(
      title = title,
      text = text,
      textAlign = TextAlign.Start,
      dismissible = !candidate.forceUpdate,
      parseHtml = false,
      buttons = {
        Column {
          SectionItemView({
            AlertManager.shared.hideAlert()
            startDownload(candidate)
          }) {
            Text(
              generalGetString(MR.strings.popopx_update_download_install),
              Modifier.fillMaxWidth(),
              textAlign = TextAlign.Center,
              color = MaterialTheme.colors.primary,
            )
          }
          if (!candidate.forceUpdate) {
            SectionItemView({
              AlertManager.shared.hideAlert()
              ChatController.appPrefs.androidSkippedUpdateVersion.set(candidate.versionName)
            }) {
              Text(
                generalGetString(MR.strings.app_check_for_updates_button_skip),
                Modifier.fillMaxWidth(),
                textAlign = TextAlign.Center,
                color = MaterialTheme.colors.primary,
              )
            }
            SectionItemView({
              AlertManager.shared.hideAlert()
            }) {
              Text(
                generalGetString(MR.strings.app_check_for_updates_button_remind_later),
                Modifier.fillMaxWidth(),
                textAlign = TextAlign.Center,
                color = MaterialTheme.colors.primary,
              )
            }
          }
        }
      },
    )
  }

  private fun startDownload(candidate: PopopxUpdateCandidate) {
    if (BuildConfig.PLAY_STORE) return
    mainScope.launch {
      AlertManager.shared.showAlertMsgWithProgress(
        generalGetString(MR.strings.popopx_update_downloading_title),
        generalGetString(MR.strings.popopx_update_downloading_body),
      )
    }
    scope.launch {
      val outcome = runCatching { downloadPackage(candidate) }.getOrElse {
        Log.e(TAG, "download failed: ${it::class.simpleName}")
        DownloadOutcome.Failed
      }
      withContext(Dispatchers.Main) {
        AlertManager.shared.hideAlert()
        when (outcome) {
          is DownloadOutcome.Verified -> installOrRequestPermission(outcome.file)
          DownloadOutcome.VerificationFailed -> AlertManager.shared.showAlertMsg(
            generalGetString(MR.strings.popopx_update_verify_failed_title),
            generalGetString(MR.strings.popopx_update_verify_failed_body),
            shareText = false,
          )
          DownloadOutcome.Failed -> AlertManager.shared.showAlertMsg(
            generalGetString(MR.strings.popopx_update_download_failed_title),
            generalGetString(MR.strings.popopx_update_download_failed_body),
            shareText = false,
          )
        }
      }
    }
  }

  private sealed class DownloadOutcome {
    data class Verified(val file: File) : DownloadOutcome()
    object VerificationFailed : DownloadOutcome()
    object Failed : DownloadOutcome()
  }

  private fun downloadPackage(candidate: PopopxUpdateCandidate): DownloadOutcome {
    val updatesDir = File(androidAppContext.cacheDir, "updates").apply { mkdirs() }
    val rawName = candidate.apkUrl.substringBefore('?').substringAfterLast('/')
    val safeName = rawName.takeIf { it.endsWith(".apk", ignoreCase = true) && it.matches(Regex("[A-Za-z0-9._-]+")) }
      ?: "popopx-${candidate.versionName.replace(Regex("[^A-Za-z0-9._-]"), "_")}-arm64-v8a.apk"
    val target = File(updatesDir, safeName)
    if (!target.canonicalPath.startsWith(updatesDir.canonicalPath + File.separator)) return DownloadOutcome.Failed
    val part = File(updatesDir, "$safeName.part")
    part.delete()
    val connection = (URL(candidate.apkUrl).openConnection() as? HttpURLConnection) ?: return DownloadOutcome.Failed
    try {
      connection.connectTimeout = TimeUnit.SECONDS.toMillis(15).toInt()
      connection.readTimeout = TimeUnit.SECONDS.toMillis(30).toInt()
      connection.instanceFollowRedirects = true
      connection.setRequestProperty("User-Agent", "Popopx-Android/${BuildConfig.VERSION_NAME}")
      connection.setRequestProperty("Accept", "application/vnd.android.package-archive, application/octet-stream, */*")
      if (connection.responseCode !in 200..299) return DownloadOutcome.Failed
      connection.inputStream.use { input ->
        part.outputStream().use { output -> input.copyTo(output) }
      }
      if (target.exists()) target.delete()
      if (!part.renameTo(target)) {
        part.copyTo(target, overwrite = true)
        part.delete()
      }
    } catch (e: Exception) {
      Log.e(TAG, "downloadPackage error: ${e::class.simpleName}")
      part.delete()
      return DownloadOutcome.Failed
    } finally {
      connection.disconnect()
      part.delete()
    }
    if (!target.isFile) return DownloadOutcome.Failed
    if (popopxShouldVerifyDigest(candidate)) {
      val verified = popopxVerifyUpdateFile(candidate, target, deleteOnMismatch = true)
      if (!verified) {
        target.delete()
        Log.w(TAG, "update package digest mismatch; file deleted")
        return DownloadOutcome.VerificationFailed
      }
    }
    return DownloadOutcome.Verified(target)
  }

  private fun installOrRequestPermission(file: File) {
    val canInstall = androidAppContext.packageManager.canRequestPackageInstalls()
    if (!canInstall) {
      AlertManager.shared.showAlertDialogButtonsColumn(
        title = generalGetString(MR.strings.popopx_update_permission_title),
        text = generalGetString(MR.strings.popopx_update_permission_body),
        buttons = {
          Column {
            SectionItemView({
              AlertManager.shared.hideAlert()
              openUnknownSourcesSettings()
            }) {
              Text(
                generalGetString(MR.strings.popopx_update_open_settings),
                Modifier.fillMaxWidth(),
                textAlign = TextAlign.Center,
                color = MaterialTheme.colors.primary,
              )
            }
            SectionItemView({
              AlertManager.shared.hideAlert()
            }) {
              Text(
                generalGetString(MR.strings.popopx_update_cancel),
                Modifier.fillMaxWidth(),
                textAlign = TextAlign.Center,
                color = MaterialTheme.colors.primary,
              )
            }
          }
        },
      )
      return
    }
    try {
      val uri = FileProvider.getUriForFile(androidAppContext, "${androidAppContext.packageName}.provider", file)
      val intent = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(uri, "application/vnd.android.package-archive")
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
      }
      androidAppContext.startActivity(intent)
    } catch (e: Exception) {
      Log.e(TAG, "installer launch failed: ${e::class.simpleName}")
      AlertManager.shared.showAlertMsg(
        generalGetString(MR.strings.popopx_update_install_failed_title),
        generalGetString(MR.strings.popopx_update_install_failed_body),
        shareText = false,
      )
    }
  }

  private fun openUnknownSourcesSettings() {
    val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${androidAppContext.packageName}"))
      .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    runCatching { androidAppContext.startActivity(intent) }.onFailure {
      Log.e(TAG, "unknown sources settings failed: ${it::class.simpleName}")
    }
  }

  private fun fetchUpdateHttp(url: String): PopopxUpdateHttpResponse {
    val connection = (URL(url).openConnection() as? HttpURLConnection) ?: return PopopxUpdateHttpResponse(0)
    return try {
      connection.connectTimeout = TimeUnit.SECONDS.toMillis(10).toInt()
      connection.readTimeout = TimeUnit.SECONDS.toMillis(15).toInt()
      connection.instanceFollowRedirects = true
      connection.setRequestProperty("Accept", "application/json")
      connection.setRequestProperty("User-Agent", "Popopx-Android/${BuildConfig.VERSION_NAME}")
      val statusCode = connection.responseCode
      val headers = linkedMapOf<String, String>()
      for (name in listOf("X-RateLimit-Remaining", "X-RateLimit-Reset", "Retry-After")) {
        connection.getHeaderField(name)?.let { headers[name] = it }
      }
      val body = runCatching {
        val stream = if (statusCode in 200..299) connection.inputStream else connection.errorStream
        stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
      }.getOrDefault("")
      PopopxUpdateHttpResponse(statusCode = statusCode, body = body, headers = headers)
    } catch (e: Exception) {
      Log.w(TAG, "fetchUpdateHttp failed: ${e::class.simpleName}")
      PopopxUpdateHttpResponse(0)
    } finally {
      connection.disconnect()
    }
  }
}
