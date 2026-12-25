package chat.popopx.common.localai

/** Desktop lane: no ActivityManager, so the memory gates treat the host as unmeasurable. */
actual fun popopxMemorySnapshot(): PopopxMemorySnapshot = PopopxMemorySnapshot.unknown
