package chat.popopx.common.localai

/**
 * Where the 32-byte master key for the sealed model weights lives.
 *
 * A seam rather than a direct Keystore call for the same reason [chat.popopx.common.health.PopopxHealthSeal]
 * is one: the desktop tests must exercise the seal/install/purge machinery without a phone
 * keystore, and the panic wipe must be able to burn exactly this key while leaving every other
 * alias alone.
 *
 * The Android actual wraps a random data key with an AndroidKeyStore KEK and keeps only the
 * wrapped blob in settings — bulk AES-GCM over gigabytes runs in-process on the unwrapped key,
 * because Keystore-backed ciphers push every byte through the keystore daemon (tens of MB/s at
 * best, minutes per model). The desktop actual keeps a 0600 key file; the phone claim is about
 * the phone.
 */
interface PopopxMnnSecrets {
  /** The 32-byte master key, minted on first use. Null when this host cannot hold keys at all. */
  fun acquireKey(): ByteArray?

  /** Deletes the key material permanently. Idempotent, and safe with nothing ever created. */
  fun burnKey()
}

expect fun popopxMnnSecrets(): PopopxMnnSecrets
