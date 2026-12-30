package chat.popopx.common.commerce

import chat.popopx.common.platform.androidAppContext

actual fun popopxHwTestSeedCreditsIfNeeded() {
  if (!androidAppContext.packageName.endsWith(".hwtestdebug")) return
  runCatching {
    val manager = PopopxCreditsManager.shared
    if (manager.balance < 100) {
      manager.claimRedPacket("hwtest.seed.v1", 500, "hwtest seed")
    }
  }
}
