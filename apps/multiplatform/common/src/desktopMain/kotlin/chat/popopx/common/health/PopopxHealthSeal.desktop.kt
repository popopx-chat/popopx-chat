package chat.popopx.common.health

actual fun popopxHealthSeal(alias: String): PopopxHealthSeal = PopopxHealthSealDesktop()

/**
 * The desktop shell has no key store for this ledger yet; it stores the sealed payload as it comes.
 * The AES-256-GCM claim is about the phone build, and the vault mechanics are what the desktop
 * tests exercise around this seam.
 */
private class PopopxHealthSealDesktop : PopopxHealthSeal {
  override fun encrypt(plain: String): Pair<ByteArray, ByteArray> =
    plain.toByteArray(Charsets.UTF_8) to ByteArray(0)

  override fun decrypt(cipherText: ByteArray, iv: ByteArray): String = cipherText.toString(Charsets.UTF_8)

  override fun deleteKey() {}
}
