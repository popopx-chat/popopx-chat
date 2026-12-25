package chat.popopx.common.tips

//
//  PopopxComputeTipGate.kt
//  commonMain
//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//
//  The user's rule, verbatim: compute tipping runs only on Wi-Fi AND charging, or on Wi-Fi with battery
//  above 50% after an explicit confirmation. The decision is a pure function of the three device facts so
//  the truth table is testable on the JVM; the device facts themselves are the platform actuals below.
//

/** The three facts the gate needs, read fresh every time the sheet or a duty cycle asks. */
data class PopopxComputeTipDeviceStatus(
  val onWifi: Boolean,
  val charging: Boolean,
  /** 0..100, or null when the platform cannot say. */
  val batteryPercent: Int?,
)

enum class PopopxComputeTipDecision {
  ELIGIBLE,
  NEEDS_CONFIRMATION,
  INELIGIBLE,
}

enum class PopopxComputeTipBlocker {
  NOT_ON_WIFI,
  NOT_CHARGING,
}

data class PopopxComputeTipGate(
  val decision: PopopxComputeTipDecision,
  val blocker: PopopxComputeTipBlocker?,
)

fun popopxComputeTipDecision(
  status: PopopxComputeTipDeviceStatus,
  confirmedLowBattery: Boolean,
): PopopxComputeTipGate {
  if (!status.onWifi) {
    return PopopxComputeTipGate(PopopxComputeTipDecision.INELIGIBLE, PopopxComputeTipBlocker.NOT_ON_WIFI)
  }
  if (status.charging) return PopopxComputeTipGate(PopopxComputeTipDecision.ELIGIBLE, null)
  val percent = status.batteryPercent
  if (percent != null && percent > 50) {
    return if (confirmedLowBattery) {
      PopopxComputeTipGate(PopopxComputeTipDecision.ELIGIBLE, null)
    } else {
      PopopxComputeTipGate(PopopxComputeTipDecision.NEEDS_CONFIRMATION, null)
    }
  }
  return PopopxComputeTipGate(PopopxComputeTipDecision.INELIGIBLE, PopopxComputeTipBlocker.NOT_CHARGING)
}

expect fun popopxComputeTipDeviceStatus(): PopopxComputeTipDeviceStatus

/** Human size for the relay ledger line: "812 KB", "2.3 MB". */
fun popopxRelaySizeText(bytes: Long): String {
  if (bytes < 1024L) return "$bytes B"
  if (bytes < 1_048_576L) return "${bytes / 1024L} KB"
  val tenths = bytes * 10L / 1_048_576L
  return "${tenths / 10L}.${tenths % 10L} MB"
}
