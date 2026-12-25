package chat.popopx.common.localai

import chat.popopx.common.crypto.randomBytes
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * The on-disk container for one model file, byte-compatible with the iOS `PopopxMNNSealer`
 * (apps/ios/Shared/Model/Coordination/PopopxMNNModelManager.swift, "Chunked AEAD"):
 *
 *   header: magic "PPXMNN1"(7) ‖ u32le chunkBytes ‖ u32le chunkCount ‖ u64le plainBytes ‖ noncePrefix(8)
 *   chunk:  u32le(sealedLength) ‖ nonce(12) ‖ ciphertext ‖ tag(16)
 *   nonce = noncePrefix ‖ u32be(index)
 *   AAD   = "popopx-mnn-chunk-v1|{modelId}|{filePath}|{index}"
 *
 * The chunking exists for the same reason it does on iOS: a weight file is gigabytes, and one
 * GCM invocation over all of it would need it all in memory. Each chunk is an independent
 * AES-GCM box — the AAD binds it to this model, this file and this index, so chunks cannot be
 * swapped between files or models even though they share a key.
 *
 * One call per chunk, deliberately: the health-ledger bug on this device showed Conscrypt's GCM
 * emits ciphertext from update(), and discarding update()'s return leaves a 16-byte tag with no
 * ciphertext behind it. `doFinal(plain)` is the only call made on the encrypt path.
 */
class PopopxMnnSealer(
  private val key: ByteArray,
  chunkBytes: Int = DEFAULT_CHUNK_BYTES,
) {
  init {
    require(key.size == KEY_BYTES) { "the MNN master key is ${key.size} bytes, expected $KEY_BYTES" }
  }

  private val chunkBytes: Int = chunkBytes.coerceIn(MIN_CHUNK_BYTES, MAX_CHUNK_BYTES)

  /**
   * Streams [plain] into [sealed]: header first with placeholder counts, chunk records appended,
   * then the header rewritten with the real `chunkCount`/`plainBytes`. The sealed file only
   * becomes valid at that final rewrite — a torn write leaves counts that disagree with the
   * chunk total, which [openToFile] refuses.
   */
  fun sealToFile(plain: File, sealed: File, fileAAD: String, onBytes: (Long) -> Unit = {}): Long {
    val prefix = randomBytes(NONCE_PREFIX_BYTES)
    var total = 0L
    var index = 0
    plain.inputStream().use { input ->
      sealed.outputStream().buffered().use { out ->
        out.write(MAGIC)
        out.write(headerBytes(chunkBytes, 0, 0L, prefix))
        val buffer = ByteArray(chunkBytes)
        while (true) {
          val read = readFully(input, buffer)
          if (read <= 0) break
          val nonce = chunkNonce(prefix, index)
          val body = encryptChunk(buffer, read, nonce, chunkAAD(fileAAD, index))
          out.write(u32le(body.size))
          out.write(nonce)
          out.write(body)
          total += read
          index += 1
          onBytes(total)
        }
      }
    }
    RandomAccessFile(sealed, "rw").use { fixed ->
      fixed.seek(MAGIC.size.toLong())
      fixed.write(headerBytes(chunkBytes, index, total, prefix))
    }
    return total
  }

  /**
   * Opens [sealed] into [plain]. Fails closed on every malformed shape: bad magic, a chunk size
   * this build does not seal with, counts that disagree with each other, a nonce that is not the
   * derived one, any chunk whose tag does not open, and a plain total that differs from the
   * header. Partial plaintext is removed by the caller's staging discipline — the manager deletes
   * the working copy on any failure.
   */
  fun openToFile(sealed: File, plain: File, fileAAD: String, onBytes: (Long) -> Unit = {}): Long {
    var total = 0L
    var expectedPlain = 0L
    sealed.inputStream().buffered().use { input ->
      val magic = ByteArray(MAGIC.size)
      readExactly(input, magic)
      if (!magic.contentEquals(MAGIC)) throw PopopxMnnSealFailure("not a PPXMNN1 container")
      val storedChunkBytes = readU32le(input)
      val chunkCount = readU32le(input)
      expectedPlain = readU64le(input)
      val prefix = ByteArray(NONCE_PREFIX_BYTES)
      readExactly(input, prefix)
      if (storedChunkBytes != chunkBytes) {
        throw PopopxMnnSealFailure("chunk size $storedChunkBytes unsupported")
      }
      val expectedChunks = if (expectedPlain == 0L) 0 else ((expectedPlain + chunkBytes - 1) / chunkBytes).toInt()
      if (chunkCount != expectedChunks) {
        throw PopopxMnnSealFailure("chunk count $chunkCount != $expectedChunks")
      }
      plain.outputStream().buffered().use { out ->
        for (index in 0 until chunkCount) {
          val sealedLength = readU32le(input)
          if (sealedLength < AEAD_TAG_BYTES) throw PopopxMnnSealFailure("chunk $index is short")
          val storedNonce = ByteArray(NONCE_BYTES)
          readExactly(input, storedNonce)
          if (!storedNonce.contentEquals(chunkNonce(prefix, index))) {
            throw PopopxMnnSealFailure("chunk $index nonce mismatch")
          }
          val body = ByteArray(sealedLength)
          readExactly(input, body)
          val opened = decryptChunk(body, storedNonce, chunkAAD(fileAAD, index))
            ?: throw PopopxMnnSealFailure("chunk $index failed authentication")
          out.write(opened)
          total += opened.size
          onBytes(total)
        }
      }
    }
    if (total != expectedPlain) throw PopopxMnnSealFailure("plain size $total != $expectedPlain")
    return total
  }

  private fun encryptChunk(plain: ByteArray, length: Int, nonce: ByteArray, aad: ByteArray): ByteArray {
    val cipher = Cipher.getInstance(TRANSFORMATION)
    cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(AEAD_TAG_BYTES * 8, nonce))
    cipher.updateAAD(aad)
    // One call; see the header comment for why update() is never used.
    return cipher.doFinal(plain, 0, length)
  }

  private fun decryptChunk(body: ByteArray, nonce: ByteArray, aad: ByteArray): ByteArray? = try {
    val cipher = Cipher.getInstance(TRANSFORMATION)
    cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(AEAD_TAG_BYTES * 8, nonce))
    cipher.updateAAD(aad)
    // A plaintext larger than one chunk can only come from a malformed record; cap the buffer so
    // a corrupted length field cannot make us allocate on its word.
    val out = ByteArray(chunkBytes + AEAD_TAG_BYTES)
    val written = cipher.doFinal(body, 0, body.size, out, 0)
    if (written > chunkBytes) null else out.copyOf(written)
  } catch (e: Exception) {
    null
  }

  companion object {
    const val DEFAULT_CHUNK_BYTES = 1 shl 20
    private const val MIN_CHUNK_BYTES = 1024
    private const val MAX_CHUNK_BYTES = 16 shl 20
    private const val KEY_BYTES = 32
    private const val AEAD_TAG_BYTES = 16
    private const val NONCE_BYTES = 12
    private const val NONCE_PREFIX_BYTES = 8
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private val MAGIC = "PPXMNN1".toByteArray(Charsets.US_ASCII)
    private const val AAD_PREFIX = "popopx-mnn-chunk-v1|"

    fun sealedFilenameFor(path: String): String = "$path.ppxseal"

    fun chunkAAD(fileAAD: String, index: Int): ByteArray =
      "$AAD_PREFIX$fileAAD|$index".toByteArray(Charsets.UTF_8)

    private fun chunkNonce(prefix: ByteArray, index: Int): ByteArray {
      val nonce = ByteArray(NONCE_BYTES)
      System.arraycopy(prefix, 0, nonce, 0, NONCE_PREFIX_BYTES)
      nonce[8] = (index ushr 24).toByte()
      nonce[9] = (index ushr 16).toByte()
      nonce[10] = (index ushr 8).toByte()
      nonce[11] = index.toByte()
      return nonce
    }

    private fun headerBytes(chunkBytes: Int, chunkCount: Int, plainBytes: Long, prefix: ByteArray): ByteArray {
      val out = ByteArrayOutputStream(HEADER_BYTES - MAGIC.size)
      out.write(u32le(chunkBytes))
      out.write(u32le(chunkCount))
      out.write(u64le(plainBytes))
      out.write(prefix)
      return out.toByteArray()
    }

    private fun u32le(value: Int): ByteArray =
      byteArrayOf(value.toByte(), (value ushr 8).toByte(), (value ushr 16).toByte(), (value ushr 24).toByte())

    private fun u64le(value: Long): ByteArray =
      ByteArray(8) { index -> (value ushr (index * 8)).toByte() }

    private fun readU32le(input: InputStream): Int {
      val bytes = ByteArray(4)
      readExactly(input, bytes)
      return (bytes[0].toInt() and 0xff) or
        ((bytes[1].toInt() and 0xff) shl 8) or
        ((bytes[2].toInt() and 0xff) shl 16) or
        ((bytes[3].toInt() and 0xff) shl 24)
    }

    private fun readU64le(input: InputStream): Long {
      val bytes = ByteArray(8)
      readExactly(input, bytes)
      var value = 0L
      for (index in 7 downTo 0) value = (value shl 8) or (bytes[index].toLong() and 0xff)
      return value
    }

    private fun readExactly(input: InputStream, into: ByteArray) {
      var offset = 0
      while (offset < into.size) {
        val read = input.read(into, offset, into.size - offset)
        if (read <= 0) throw EOFException("the sealed container ended early")
        offset += read
      }
    }

    private fun readFully(input: InputStream, buffer: ByteArray): Int {
      var offset = 0
      while (offset < buffer.size) {
        val read = input.read(buffer, offset, buffer.size - offset)
        if (read <= 0) break
        offset += read
      }
      return offset
    }

    private const val HEADER_BYTES = 7 + 4 + 4 + 8 + 8
  }
}

class PopopxMnnSealFailure(message: String) : Exception(message)
