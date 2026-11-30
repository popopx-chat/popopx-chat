package chat.popopx.common.views.schedule

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import chat.popopx.common.copilot.PopopxAndroidCalendar
import chat.popopx.common.copilot.PopopxCalendarPrivacy
import chat.popopx.common.copilot.PopopxEcoBusySlot
import chat.popopx.res.*
import dev.icerock.moko.resources.compose.stringResource

/**
 * Android's half of the schedule feature's calendar seam, built on the same [PopopxAndroidCalendar]
 * the copilot uses — one implementation, so a permission grant and a timezone conversion cannot
 * disagree between the two features.
 *
 * The privacy rule is the copilot's rule, unchanged: [PopopxAndroidCalendar.rawEvents] returns rows
 * whose text columns never leave this class, and what crosses back out of [freeWindows] is free
 * intervals only. The agreed-slot write takes a locally generated title.
 */
class PopopxAndroidScheduleCalendarBridge(private val context: Context) : PopopxScheduleCalendarBridge {
  private val calendar = PopopxAndroidCalendar(context)

  override fun permissionsGranted(): Boolean = calendar.permissionsGranted()

  override suspend fun freeWindows(windowStartMinutes: Long, windowEndMinutes: Long): List<PopopxEcoBusySlot> {
    val events = calendar.rawEvents(windowStartMinutes, windowEndMinutes)
    return PopopxCalendarPrivacy.freeSlots(events, windowStartMinutes, windowEndMinutes)
  }

  override suspend fun insert(startEpochMinutes: Long, endEpochMinutes: Long, title: String): PopopxCalendarInsert =
    calendar.insertOutcome(title, startEpochMinutes, endEpochMinutes)

  @Composable
  override fun PermissionRow(onResult: (Boolean) -> Unit) {
    // Same contract as the copilot row: a partial grant is a denial for this feature, because a read
    // without write means a card that cannot be confirmed.
    val launcher = rememberLauncherForActivityResult(contract = ActivityResultContracts.RequestMultiplePermissions()) { results ->
      onResult(results.values.all { it })
    }
    Row(
      Modifier
        .fillMaxWidth()
        .padding(horizontal = 4.dp, vertical = 2.dp),
      verticalAlignment = Alignment.CenterVertically
    ) {
      Column(Modifier.weight(1f)) {
        Text(
          stringResource(MR.strings.copilot_permission_title),
          fontSize = 12.sp,
          color = MaterialTheme.colors.secondary
        )
        Text(
          stringResource(MR.strings.copilot_permission_body),
          fontSize = 11.sp,
          color = MaterialTheme.colors.secondary,
          modifier = Modifier.padding(top = 2.dp)
        )
      }
      Spacer(Modifier.width(8.dp))
      Text(
        stringResource(MR.strings.copilot_permission_action),
        fontSize = 13.sp,
        color = MaterialTheme.colors.primary,
        modifier = Modifier
          .clip(RoundedCornerShape(8.dp))
          .clickable { launcher.launch(PopopxAndroidCalendar.POPOPX_CALENDAR_PERMISSIONS) }
          .padding(horizontal = 8.dp, vertical = 6.dp)
      )
    }
    // After a permanent denial the system stops showing the dialog; the app's settings page is the
    // only route left, offered rather than opened.
    if (!permissionsGranted()) {
      Text(
        stringResource(MR.strings.copilot_permission_settings),
        fontSize = 12.sp,
        color = MaterialTheme.colors.primary,
        modifier = Modifier
          .padding(horizontal = 4.dp, vertical = 4.dp)
          .clickable { openScheduleAppSettings() }
      )
    }
  }
}

/** Installs the calendar behind the seam the cards and the composer read. Called from `PopopxApp`. */
fun installPopopxScheduleCalendar(context: Context) {
  PopopxScheduleCalendarHost.bridge = PopopxAndroidScheduleCalendarBridge(context.applicationContext)
}

private fun openScheduleAppSettings() {
  val context = chat.popopx.common.platform.AppContextProvider.getApplicationContext() ?: return
  val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
    data = Uri.fromParts("package", context.packageName, null)
    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
  }
  runCatching { context.startActivity(intent) }
}
