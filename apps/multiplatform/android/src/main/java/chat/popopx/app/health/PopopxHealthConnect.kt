package com.popopxchat.popopx.health

import android.content.Context
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.RestingHeartRateRecord
import androidx.health.connect.client.records.SleepSessionRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.request.AggregateRequest
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import chat.popopx.common.health.POPOPX_HEALTH_MAX_SLEEP_MINUTES
import chat.popopx.common.health.POPOPX_HEALTH_MAX_STEPS
import chat.popopx.common.health.POPOPX_HEALTH_MIN_HR
import chat.popopx.common.health.POPOPX_HEALTH_MAX_HR
import chat.popopx.common.health.POPOPX_HEALTH_SOURCE_CONNECT
import chat.popopx.common.health.PopopxHealthBrief
import chat.popopx.common.health.popopxHealthToday
import chat.popopx.common.platform.Log
import java.time.Duration
import java.time.Instant
import java.time.ZoneId

private const val TAG = "POPOPX-HEALTH"

/** The three read-only metrics the sync understands. There is no background/write/extension scope
 *  anywhere in this file on purpose: the app never subscribes to health updates. */
val POPOPX_HEALTH_CONNECT_PERMISSIONS: Set<String> = setOf(
  HealthPermission.getReadPermission(StepsRecord::class),
  HealthPermission.getReadPermission(RestingHeartRateRecord::class),
  HealthPermission.getReadPermission(SleepSessionRecord::class),
)

/**
 * ONE user-triggered read of Health Connect, mapped onto the same briefing row the import channels
 * produce: today's steps so far, the latest resting heart rate of the past week, and sleep recorded
 * in the past 36 hours. Called exactly once per explicit user invocation (launcher shortcut,
 * popopx://health/sync, scanned code) — never from a worker, alarm, service or boot path.
 *
 * Each metric is read only when its permission is in [granted] and failures are isolated, so a
 * partial grant degrades to fewer numbers instead of an error; a read that yields nothing returns
 * null and the caller says so. Values outside the briefing's believable bounds are dropped here,
 * the same rejection the link parser applies.
 */
suspend fun popopxReadHealthConnectBrief(
  context: Context,
  granted: Set<String>,
  nowMs: Long = System.currentTimeMillis(),
): PopopxHealthBrief? {
  val client = HealthConnectClient.getOrCreate(context)
  val now = Instant.ofEpochMilli(nowMs)
  val zone = ZoneId.systemDefault()
  val dayStart = now.atZone(zone).toLocalDate().atStartOfDay(zone).toInstant()

  val steps = if (HealthPermission.getReadPermission(StepsRecord::class) in granted) {
    try {
      val response = client.aggregate(
        AggregateRequest(
          metrics = setOf(StepsRecord.COUNT_TOTAL),
          timeRangeFilter = TimeRangeFilter.between(dayStart, now),
        )
      )
      response[StepsRecord.COUNT_TOTAL]?.toInt()?.takeIf { it in 1..POPOPX_HEALTH_MAX_STEPS }
    } catch (e: Exception) {
      Log.w(TAG, "health sync: steps read failed (${e.javaClass.simpleName})")
      null
    }
  } else null

  val restingHrBpm = if (HealthPermission.getReadPermission(RestingHeartRateRecord::class) in granted) {
    try {
      val records = client.readRecords(
        ReadRecordsRequest(
          recordType = RestingHeartRateRecord::class,
          timeRangeFilter = TimeRangeFilter.between(now.minus(Duration.ofDays(7)), now),
          ascendingOrder = false,
        )
      ).records
      records.firstOrNull()?.beatsPerMinute?.toInt()?.takeIf { it in POPOPX_HEALTH_MIN_HR..POPOPX_HEALTH_MAX_HR }
    } catch (e: Exception) {
      Log.w(TAG, "health sync: resting heart rate read failed (${e.javaClass.simpleName})")
      null
    }
  } else null

  val sleepMinutes = if (HealthPermission.getReadPermission(SleepSessionRecord::class) in granted) {
    try {
      val records = client.readRecords(
        ReadRecordsRequest(
          recordType = SleepSessionRecord::class,
          timeRangeFilter = TimeRangeFilter.between(now.minus(Duration.ofHours(36)), now),
        )
      ).records
      records.sumOf { Duration.between(it.startTime, it.endTime).toMinutes() }
        .toInt()
        .takeIf { it in 1..POPOPX_HEALTH_MAX_SLEEP_MINUTES }
    } catch (e: Exception) {
      Log.w(TAG, "health sync: sleep read failed (${e.javaClass.simpleName})")
      null
    }
  } else null

  if (steps == null && restingHrBpm == null && sleepMinutes == null) return null
  return PopopxHealthBrief(
    date = popopxHealthToday(nowMs),
    steps = steps,
    restingHrBpm = restingHrBpm,
    sleepMinutes = sleepMinutes,
    source = POPOPX_HEALTH_SOURCE_CONNECT,
    importedAtMs = nowMs,
  )
}
