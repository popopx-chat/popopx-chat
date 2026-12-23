package com.popopxchat.popopx

import SectionItemView
import android.annotation.SuppressLint
import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.*
import android.provider.Settings
import android.util.Log
import androidx.compose.foundation.layout.*
import androidx.compose.material.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.work.*
import chat.popopx.common.model.ChatController
import chat.popopx.common.model.ChatModel
import chat.popopx.common.mesh.PopopxMeshFusePhase
import chat.popopx.common.mesh.PopopxMeshKillSwitch
import chat.popopx.common.platform.getWorkManagerInstance
import chat.popopx.common.views.helpers.AlertManager
import chat.popopx.common.views.helpers.generalGetString
import chat.popopx.res.*
import java.util.concurrent.TimeUnit

/**
 * Low-memory resident companion service: keeps SMP online and the Bluetooth relay ready while the
 * UI is gone. The notification mirrors both states and offers a one-tap turn-off; WorkManager and
 * network restoration recover the service if the system stops it.
 */
class PopopxMeshKeepAliveService : Service() {
  private var statusHandler: Handler? = null
  private var statusRunnable: Runnable? = null
  private var lastStatus: String? = null

  override fun onCreate() {
    super.onCreate()
    isRunning = true
    createNotificationChannel(this)
    startForegroundCompat()
    startStatusUpdates()
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    if (intent?.action == ACTION_STOP || !isEnabled(this)) {
      if (intent?.action == ACTION_STOP) {
        ChatController.appPrefs.meshKeepAliveEnabled.set(false)
        cancelGuard(this)
      }
      stopForegroundCompat()
      stopSelf()
      return START_NOT_STICKY
    }
    startForegroundCompat()
    startStatusUpdates()
    updateNotification(force = true)
    return START_STICKY
  }

  override fun onDestroy() {
    statusHandler?.removeCallbacksAndMessages(null)
    statusRunnable?.let { statusHandler?.removeCallbacks(it) }
    statusRunnable = null
    statusHandler = null
    isRunning = false
    if (isEnabled(this)) scheduleGuard(this)
    super.onDestroy()
  }

  override fun onBind(intent: Intent): IBinder? = null

  private fun startForegroundCompat() {
    try {
      ServiceCompat.startForeground(this, KEEPALIVE_NOTIFICATION_ID, buildNotification(this), foregroundServiceType())
    } catch (e: Exception) {
      Log.e(TAG, "keepalive startForeground failed: ${e::class.simpleName}")
      isRunning = false
      stopSelf()
    }
  }

  @Suppress("DEPRECATION")
  private fun stopForegroundCompat() {
    runCatching { stopForeground(true) }
  }

  private fun foregroundServiceType(): Int =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
      ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
    } else {
      0
    }

  private fun startStatusUpdates() {
    if (statusRunnable != null) return
    val handler = statusHandler ?: Handler(Looper.getMainLooper()).also { statusHandler = it }
    val runnable = object : Runnable {
      override fun run() {
        if (!isRunning) return
        updateNotification(force = false)
        handler.postDelayed(this, STATUS_POLL_MS)
      }
    }
    statusRunnable = runnable
    handler.post(runnable)
  }

  private fun updateNotification(force: Boolean) {
    if (!isRunning) return
    val status = currentStatusKey()
    if (!force && status == lastStatus) return
    lastStatus = status
    val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
    runCatching { manager.notify(KEEPALIVE_NOTIFICATION_ID, buildNotification(this)) }
  }

  private fun currentStatusKey(): String {
    val online = ChatModel.networkInfo.value.online
    val relay = PopopxMeshKillSwitch.shared.isEnabled.value &&
      PopopxMeshKillSwitch.shared.phase.value == PopopxMeshFusePhase.ON
    return "$online|$relay"
  }

  companion object {
    const val TAG = "POPOPX_KEEPALIVE"
    const val KEEPALIVE_NOTIFICATION_ID = 6790
    const val GUARD_INTERVAL_MINUTES = 15L
    private const val CHANNEL_ID = "com.popopxchat.popopx.POPOPX_KEEPALIVE"
    private const val ACTION_START = "com.popopxchat.popopx.keepalive.START"
    private const val ACTION_STOP = "com.popopxchat.popopx.keepalive.STOP"
    private const val WORK_NAME_GUARD = "PopopxMeshKeepAliveGuardPeriodic"
    private const val WORK_NAME_ONCE = "PopopxMeshKeepAliveStartOnce"
    private const val STATUS_POLL_MS = 2_000L

    @Volatile var isRunning: Boolean = false

    fun isEnabled(context: Context): Boolean = ChatController.appPrefs.meshKeepAliveEnabled.get()

    fun setEnabled(context: Context, enabled: Boolean) {
      ChatController.appPrefs.meshKeepAliveEnabled.set(enabled)
      if (enabled) {
        start(context)
        scheduleGuard(context)
        if (!isIgnoringBatteryOptimizations(context)) showBatteryOptimizationAlert()
      } else {
        cancelGuard(context)
        stop(context)
      }
    }

    fun onAppStart(context: Context) {
      if (!isEnabled(context)) return
      scheduleGuard(context)
      start(context)
    }

    fun onNetworkRestored(context: Context) {
      if (!isEnabled(context)) return
      if (!isRunning) {
        scheduleGuard(context)
        start(context)
      }
    }

    fun start(context: Context, retry: Boolean = true) {
      if (!isEnabled(context)) return
      try {
        val intent = Intent(context, PopopxMeshKeepAliveService::class.java).setAction(ACTION_START)
        ContextCompat.startForegroundService(context, intent)
      } catch (e: Exception) {
        Log.e(TAG, "keepalive start failed: ${e::class.simpleName}")
        if (retry) scheduleStartOnce(context)
      }
    }

    fun stop(context: Context) {
      runCatching { context.stopService(Intent(context, PopopxMeshKeepAliveService::class.java)) }
    }

    fun scheduleGuard(context: Context) {
      val request = PeriodicWorkRequest.Builder(KeepAliveGuardWorker::class.java, GUARD_INTERVAL_MINUTES, TimeUnit.MINUTES)
        .addTag(TAG)
        .build()
      context.getWorkManagerInstance().enqueueUniquePeriodicWork(WORK_NAME_GUARD, ExistingPeriodicWorkPolicy.UPDATE, request)
    }

    fun cancelGuard(context: Context) {
      context.getWorkManagerInstance().cancelUniqueWork(WORK_NAME_GUARD)
    }

    private fun scheduleStartOnce(context: Context) {
      val request = OneTimeWorkRequest.Builder(KeepAliveStartWorker::class.java).addTag(TAG).build()
      context.getWorkManagerInstance().enqueueUniqueWork(WORK_NAME_ONCE, ExistingWorkPolicy.REPLACE, request)
    }

    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
      val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
      return powerManager.isIgnoringBatteryOptimizations(context.packageName)
    }

    @SuppressLint("BatteryLife")
    fun requestIgnoreBatteryOptimizations(context: Context) {
      val request = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${context.packageName}"))
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      try {
        context.startActivity(request)
      } catch (e: Exception) {
        Log.e(TAG, "battery optimization settings failed: ${e::class.simpleName}")
        runCatching {
          context.startActivity(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
              .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
          )
        }
      }
    }

    private fun showBatteryOptimizationAlert() {
      val show = {
        AlertManager.shared.showAlert {
          AlertDialog(
            onDismissRequest = AlertManager.shared::hideAlert,
            title = { Text(generalGetString(MR.strings.popopx_keepalive_battery_alert_title), fontWeight = FontWeight.Bold) },
            text = { Text(generalGetString(MR.strings.popopx_keepalive_battery_alert_body)) },
            confirmButton = {
              TextButton(onClick = {
                AlertManager.shared.hideAlert()
                requestIgnoreBatteryOptimizations(PopopxApp.context)
              }) { Text(generalGetString(MR.strings.popopx_keepalive_battery_open_settings)) }
            },
            dismissButton = {
              TextButton(onClick = AlertManager.shared::hideAlert) { Text(generalGetString(MR.strings.popopx_update_cancel)) }
            },
            shape = androidx.compose.foundation.shape.RoundedCornerShape(corner = androidx.compose.foundation.shape.CornerSize(25.dp)),
          )
        }
      }
      if (Looper.myLooper() == Looper.getMainLooper()) show() else Handler(Looper.getMainLooper()).post { show() }
    }

    private fun createNotificationChannel(context: Context) {
      if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
      val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
      val channel = NotificationChannel(
        CHANNEL_ID,
        generalGetString(MR.strings.popopx_keepalive_channel_name),
        NotificationManager.IMPORTANCE_LOW,
      ).apply {
        setShowBadge(false)
        setSound(null, null)
        enableVibration(false)
      }
      manager.createNotificationChannel(channel)
    }

    private fun buildNotification(context: Context): Notification {
      val online = ChatModel.networkInfo.value.online
      val relay = PopopxMeshKillSwitch.shared.isEnabled.value &&
        PopopxMeshKillSwitch.shared.phase.value == PopopxMeshFusePhase.ON
      val onlineText = generalGetString(if (online) MR.strings.popopx_keepalive_status_online else MR.strings.popopx_keepalive_status_offline)
      val relayText = generalGetString(if (relay) MR.strings.popopx_keepalive_status_active else MR.strings.popopx_keepalive_status_inactive)
      val text = String.format(generalGetString(MR.strings.popopx_keepalive_notification_text), onlineText, relayText)
      val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
      val openIntent = PendingIntent.getActivity(
        context, 0, Intent(context, MainActivity::class.java), flags
      )
      val stopIntent = PendingIntent.getService(
        context, 1,
        Intent(context, PopopxMeshKeepAliveService::class.java).setAction(ACTION_STOP),
        flags,
      )
      return NotificationCompat.Builder(context, CHANNEL_ID)
        .setSmallIcon(R.drawable.ntf_service_icon)
        .setColor(0x88FFFF)
        .setContentTitle(generalGetString(MR.strings.popopx_keepalive_notification_title))
        .setContentText(text)
        .setContentIntent(openIntent)
        .setSilent(true)
        .setShowWhen(false)
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .addAction(0, generalGetString(MR.strings.popopx_keepalive_action_turn_off), stopIntent)
        .build()
    }
  }
}

class KeepAliveGuardWorker(private val context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
  override suspend fun doWork(): Result {
    if (PopopxMeshKeepAliveService.isEnabled(applicationContext) && !PopopxMeshKeepAliveService.isRunning) {
      PopopxMeshKeepAliveService.start(applicationContext, retry = false)
    }
    return Result.success()
  }
}

class KeepAliveStartWorker(private val context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
  override suspend fun doWork(): Result {
    if (PopopxMeshKeepAliveService.isEnabled(applicationContext)) {
      PopopxMeshKeepAliveService.start(applicationContext, retry = false)
    }
    return Result.success()
  }
}
