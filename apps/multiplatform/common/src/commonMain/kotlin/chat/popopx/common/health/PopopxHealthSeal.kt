package chat.popopx.common.health

// The ledger's own key, deliberately NOT the shared `cryptor` database key: 「清除全部简报」 must
// delete exactly this alias, and nothing about the chat database may depend on the health data
// existing. The Android actual uses the AndroidKeyStore-backed AES-256-GCM described in the
// briefing; the desktop actual is a passthrough because this build's claim is about the phone.
interface PopopxHealthSeal {
  fun encrypt(plain: String): Pair<ByteArray, ByteArray>?

  fun decrypt(cipherText: ByteArray, iv: ByteArray): String?

  fun deleteKey()
}

expect fun popopxHealthSeal(alias: String): PopopxHealthSeal
