package chat.popopx.common.tips

/** Desktop has no relay duty and no battery: the gate stays honestly ineligible here. */
actual fun popopxComputeTipDeviceStatus(): PopopxComputeTipDeviceStatus =
  PopopxComputeTipDeviceStatus(onWifi = false, charging = false, batteryPercent = null)
