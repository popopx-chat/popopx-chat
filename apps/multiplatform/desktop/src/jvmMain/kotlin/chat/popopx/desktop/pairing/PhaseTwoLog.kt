package chat.popopx.desktop.pairing

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date

/**
 * Durable append log for the phase-two guidance loop. Desktop builds silence [chat.popopx.common.platform.Log]
 * unless developer tools are enabled, and an `open`-launched app has no readable stdout, so each
 * decision of the scan-gate → QR → session flow writes one line here instead. Booleans and small
 * counters only — never names, addresses or codes.
 */
internal object PhaseTwoLog {
  private val file = File(System.getProperty("user.home"), ".config/popopx/phase-two.log")
  private val stamp = SimpleDateFormat("MM-dd HH:mm:ss.SSS")

  @Synchronized
  fun write(message: String) {
    runCatching {
      file.parentFile?.mkdirs()
      if (file.length() > 64 * 1024) file.delete()
      file.appendText("${stamp.format(Date())} $message\n")
    }
  }
}
