package chat.popopx.common.localai

import chat.popopx.common.platform.filesDir
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.io.File
import java.security.MessageDigest

/**
 * Installs, seals, opens and purges the downloadable MNN models — the Android port of the iOS
 * `PopopxMNNModelManager`, with the same two load-bearing disciplines:
 *
 *  1. **The manifest write is the commit point.** A failure anywhere earlier removes the partial
 *     model directory, so a broken install can never be selected by the engine; and the entry is
 *     only trusted when it equals the SIGNED catalog entry it came from (`trusted == entry`),
 *     which is why [install] takes the entry the caller saw and re-verifies it against the pin.
 *  2. **Only verified bytes are sealed.** Download → size → SHA-256 → seal, per file; the sealed
 *     directory is removed as a unit when any step fails.
 *
 * Layout under [rootDirectory]: `installed.json` (manifest), `models/<id>/<path>.ppxseal` (sealed
 * weights), `work/` (the single live decrypted copy the runtime loads). Purge erases the whole
 * root and burns the key; the key lives OUTSIDE the root (see [PopopxMnnSecrets]) so deleting
 * files and burning the key are independent, and either one alone leaves nothing readable.
 */
@Serializable
data class PopopxMnnInstalledFile(
  val path: String,
  val sha256: String,
  val bytes: Long,
)

@Serializable
data class PopopxMnnInstalledModel(
  val id: String,
  val displayName: String,
  val files: List<PopopxMnnInstalledFile>,
  val sealedAtMs: Long,
) {
  val totalBytes: Long get() = files.sumOf { it.bytes }
}

enum class PopopxMnnError {
  CATALOG_UNAVAILABLE,
  INVALID_PATH,
  NOT_ENOUGH_SPACE,
  DOWNLOAD_FAILED,
  DOWNLOAD_NETWORK,
  DOWNLOAD_HTTP,
  WRITE_FAILED,
  SIZE_MISMATCH,
  DIGEST_MISMATCH,
  SEAL_FAILED,
  KEY_UNAVAILABLE,
  MANIFEST_UNREADABLE,
  NOT_INSTALLED,
}

/**
 * True when the installed record already equals the catalog's latest for this model — same file
 * set, same sizes, same SHA-256 for every path. The catalog carries no per-model version number
 * (the envelope's `version` describes the manifest format), so the file set IS the version: a
 * republished model necessarily changes at least one digest or size.
 */
fun popopxMnnModelUpToDate(installed: PopopxMnnInstalledModel, entry: PopopxMnnModelEntry): Boolean {
  if (installed.id != entry.id) return false
  if (installed.files.size != entry.files.size) return false
  val installedByPath = installed.files.associateBy { it.path }
  return entry.files.all { file ->
    val have = installedByPath[file.path] ?: return@all false
    have.bytes == file.bytes && have.sha256.lowercase() == file.sha256.lowercase()
  }
}

class PopopxMnnFailure(val error: PopopxMnnError, message: String? = null) : Exception(message ?: error.name)

class PopopxMnnModelManager(
  val rootDirectory: File,
  private val secrets: PopopxMnnSecrets,
  private val transport: PopopxMnnFileTransport,
  private val envelopeJson: () -> String = { PopopxMnnCatalog.envelopeJson },
  private val verifier: PopopxMnnCatalogVerifier = PopopxMnnCatalogVerifier(),
  private val chunkBytes: Int = PopopxMnnSealer.DEFAULT_CHUNK_BYTES,
  private val nowMs: () -> Long = { System.currentTimeMillis() },
  /** Tests inject the key so the seal machinery runs without a keystore; production leaves it null. */
  private val keyOverride: ByteArray? = null,
) {
  private val lock = Any()
  private var workingDirectory: File? = null
  private var workingModelId: String? = null

  // MARK: Catalog

  fun catalog(): Result<List<PopopxMnnModelEntry>> = try {
    verifier.verify(envelopeJson())
  } catch (e: Exception) {
    Result.failure(PopopxMnnFailure(PopopxMnnError.CATALOG_UNAVAILABLE))
  }

  // MARK: Installed state

  fun installed(): Map<String, PopopxMnnInstalledModel> = try {
    readManifest()
  } catch (e: Exception) {
    // A manifest that cannot be parsed is a manifest that trusts nothing; the sealed bytes stay
    // on disk until the user removes or reinstalls, and the engine simply sees nothing installed.
    emptyMap()
  }

  fun installedModel(id: String): PopopxMnnInstalledModel? = installed()[id]

  fun modelDirectory(id: String): File = File(File(rootDirectory, MODELS_DIR), id)

  // MARK: Install

  /**
   * Downloads, verifies, seals and records one catalog entry. [onProgress] reports 0..1 over the
   * entry's total bytes. Throws [PopopxMnnFailure]; the sealed directory and staging area never
   * survive a failure.
   */
  fun install(entry: PopopxMnnModelEntry, onProgress: (Double) -> Unit = {}): PopopxMnnInstalledModel {
    val trusted = catalog().getOrNull()?.firstOrNull { it.id == entry.id && it == entry }
      ?: throw PopopxMnnFailure(PopopxMnnError.CATALOG_UNAVAILABLE)
    for (file in trusted.files) {
      if (file.path.isEmpty() || file.path.startsWith("/") || file.path.contains("..")) {
        throw PopopxMnnFailure(PopopxMnnError.INVALID_PATH, file.path)
      }
    }
    rootDirectory.mkdirs()
    checkCapacity(trusted.totalBytes + CAPACITY_HEADROOM_BYTES)

    val staging = File(rootDirectory, "staging-${System.nanoTime()}")
    staging.mkdirs()
    try {
      val total = maxOf(trusted.totalBytes, 1L)
      var completed = 0L
      for (file in trusted.files) {
        val destination = File(staging, file.path)
        destination.parentFile?.mkdirs()
        val doneBefore = completed
        // Every source from [popopxMnnDownloadSources] is tried in order; each attempt is judged
        // on its own bytes (size, then SHA-256), so a mirror is accepted only if it serves the
        // exact object the signed manifest describes. The failure kept for the UI is the LAST
        // source's, which is the one that actually ended the install.
        var failure: PopopxMnnError? = null
        for ((index, source) in popopxMnnDownloadSources(file.url).withIndex()) {
          if (index > 0) {
            // The partial bytes a failed host wrote must never be resumed against another host.
            destination.delete()
            popopxMnnPartialDir(destination).deleteRecursively()
          }
          val outcome = transport.download(source, destination, file.bytes) { written ->
            val fraction = (doneBefore + minOf(written, file.bytes)).toDouble() / total.toDouble()
            onProgress(fraction.coerceIn(0.0, 1.0))
          }
          failure = when (outcome) {
            is PopopxMnnDownloadResult.Failed -> when (outcome.kind) {
              PopopxMnnDownloadFailureKind.NETWORK -> PopopxMnnError.DOWNLOAD_NETWORK
              PopopxMnnDownloadFailureKind.HTTP -> PopopxMnnError.DOWNLOAD_HTTP
              PopopxMnnDownloadFailureKind.WRITE -> PopopxMnnError.WRITE_FAILED
              PopopxMnnDownloadFailureKind.OTHER -> PopopxMnnError.DOWNLOAD_FAILED
            }
            PopopxMnnDownloadResult.Downloaded ->
              if (destination.length() != file.bytes) {
                PopopxMnnError.SIZE_MISMATCH
              } else if (sha256HexOfFile(destination) != file.sha256.lowercase()) {
                PopopxMnnError.DIGEST_MISMATCH
              } else {
                null
              }
          }
          if (failure == null) break
        }
        failure?.let { throw PopopxMnnFailure(it, file.path) }
        completed += file.bytes
      }

      // The replacement is atomic from the model's point of view: every byte is downloaded,
      // size-checked and SHA-256-checked in staging first, the new sealed tree is assembled
      // BESIDE the old one, and two renames swap it in. The previously installed model is only
      // ever touched after the new one is complete, so a failure mid-upgrade cannot destroy it.
      val modelsDir = File(rootDirectory, MODELS_DIR)
      modelsDir.mkdirs()
      cleanSealDebris(modelsDir, trusted.id)
      val stagingSeal = File(modelsDir, "${trusted.id}.staging-${System.nanoTime()}")
      stagingSeal.mkdirs()
      try {
        val key = masterKey()
        val sealer = PopopxMnnSealer(key, chunkBytes)
        for (file in trusted.files) {
          val plain = File(staging, file.path)
          val sealed = File(stagingSeal, PopopxMnnSealer.sealedFilenameFor(file.path))
          sealed.parentFile?.mkdirs()
          sealer.sealToFile(plain, sealed, fileAAD(trusted.id, file.path))
        }
      } catch (e: Exception) {
        stagingSeal.deleteRecursively()
        if (e is PopopxMnnFailure) throw e
        throw PopopxMnnFailure(PopopxMnnError.SEAL_FAILED, trusted.id)
      }
      replaceSealedDirectory(stagingSeal, modelDirectory(trusted.id))

      val record = PopopxMnnInstalledModel(
        id = trusted.id,
        displayName = trusted.displayName,
        files = trusted.files.map { PopopxMnnInstalledFile(it.path, it.sha256, it.bytes) },
        sealedAtMs = nowMs(),
      )
      val manifest = readManifest().toMutableMap()
      manifest[trusted.id] = record
      writeManifest(manifest)
      onProgress(1.0)
      return record
    } finally {
      staging.deleteRecursively()
    }
  }

  /** Removes one installed model and its sealed bytes; also clears the working copy if it was that model. Idempotent. */
  fun remove(id: String) {
    if (synchronized(lock) { workingModelId == id }) releaseWorkingDirectory()
    modelDirectory(id).deleteRecursively()
    val manifest = readManifest().toMutableMap()
    if (manifest.remove(id) != null) writeManifest(manifest)
  }

  // MARK: Working copy

  /**
   * Decrypts an installed model into `work/` and returns that directory. There is exactly one
   * live decrypted copy per process: the previous one is erased first. The runtime loads
   * `config.json` from here.
   */
  fun prepareWorkingDirectory(id: String): File {
    val installed = installed()[id] ?: throw PopopxMnnFailure(PopopxMnnError.NOT_INSTALLED, id)
    val work = File(rootDirectory, WORK_DIR)
    synchronized(lock) { work.deleteRecursively() }
    work.mkdirs()
    try {
      val key = masterKey()
      val sealer = PopopxMnnSealer(key, chunkBytes)
      for (file in installed.files) {
        val sealed = File(modelDirectory(id), PopopxMnnSealer.sealedFilenameFor(file.path))
        val plain = File(work, file.path)
        plain.parentFile?.mkdirs()
        sealer.openToFile(sealed, plain, fileAAD(id, file.path))
      }
    } catch (e: Exception) {
      work.deleteRecursively()
      if (e is PopopxMnnFailure) throw e
      throw PopopxMnnFailure(PopopxMnnError.SEAL_FAILED, id)
    }
    synchronized(lock) {
      workingDirectory = work
      workingModelId = id
    }
    return work
  }

  fun releaseWorkingDirectory() {
    val dir = synchronized(lock) {
      val current = workingDirectory
      workingDirectory = null
      workingModelId = null
      current
    }
    dir?.deleteRecursively()
  }

  val hasWorkingDirectory: Boolean
    get() = synchronized(lock) { workingDirectory != null }

  // MARK: Purge

  /**
   * The emergency path: erase the decrypted copy, every sealed file, the manifest — and burn the
   * key. The key outlives the files on purpose (it is what makes a forensic recovery of a sealed
   * blob useless), so both halves run, and each is independently idempotent.
   */
  fun purge() {
    releaseWorkingDirectory()
    rootDirectory.deleteRecursively()
    secrets.burnKey()
  }

  // MARK: Plumbing

  /** The rename-swap; the old tree is moved aside first and restored if the new one cannot take its place. */
  private fun replaceSealedDirectory(newDir: File, target: File) {
    val backup = File(target.parentFile, "${target.name}.backup-${System.nanoTime()}")
    val hadOld = target.exists()
    if (hadOld && !target.renameTo(backup)) {
      newDir.deleteRecursively()
      throw PopopxMnnFailure(PopopxMnnError.SEAL_FAILED, target.name)
    }
    if (!newDir.renameTo(target)) {
      if (hadOld) backup.renameTo(target)
      newDir.deleteRecursively()
      throw PopopxMnnFailure(PopopxMnnError.SEAL_FAILED, target.name)
    }
    backup.deleteRecursively()
  }

  /**
   * A kill mid-swap leaves `<id>.staging-*` / `<id>.backup-*` beside the model directory. They are
   * debris, never state — the model directory and the manifest are the only things read — so the
   * next install sweeps them.
   */
  private fun cleanSealDebris(modelsDir: File, id: String) {
    modelsDir.listFiles()?.forEach { sibling ->
      if (sibling.name.startsWith("$id.staging-") || sibling.name.startsWith("$id.backup-")) {
        sibling.deleteRecursively()
      }
    }
  }

  private fun masterKey(): ByteArray =
    keyOverride ?: secrets.acquireKey() ?: throw PopopxMnnFailure(PopopxMnnError.KEY_UNAVAILABLE)

  private fun checkCapacity(required: Long) {
    rootDirectory.mkdirs()
    val usable = rootDirectory.usableSpace
    if (usable > 0 && usable < required) {
      throw PopopxMnnFailure(PopopxMnnError.NOT_ENOUGH_SPACE, "need $required, have $usable")
    }
  }

  private fun manifestFile(): File = File(rootDirectory, MANIFEST_NAME)

  private fun readManifest(): Map<String, PopopxMnnInstalledModel> {
    val file = manifestFile()
    if (!file.isFile) return emptyMap()
    return try {
      Json.decodeFromString(MANIFEST_SERIALIZER, file.readText())
    } catch (e: Exception) {
      throw PopopxMnnFailure(PopopxMnnError.MANIFEST_UNREADABLE)
    }
  }

  private fun writeManifest(manifest: Map<String, PopopxMnnInstalledModel>) {
    rootDirectory.mkdirs()
    val text = Json.encodeToString(MANIFEST_SERIALIZER, manifest)
    // Write-then-rename: a manifest torn by a kill mid-write must not be the one that reads back.
    val tmp = File(rootDirectory, "$MANIFEST_NAME.tmp")
    tmp.writeText(text)
    val target = manifestFile()
    if (target.exists()) target.delete()
    if (!tmp.renameTo(target)) {
      target.writeText(text)
      tmp.delete()
    }
  }

  companion object {
    private const val MANIFEST_NAME = "installed.json"
    private const val MODELS_DIR = "models"
    private const val WORK_DIR = "work"

    /** iOS asks for total + 64 MiB; the same headroom for manifest, staging rename and the work copy of the manifest itself. */
    private const val CAPACITY_HEADROOM_BYTES = 64L * 1024 * 1024

    private val MANIFEST_SERIALIZER =
      MapSerializer(String.serializer(), PopopxMnnInstalledModel.serializer())

    fun fileAAD(modelId: String, path: String): String = "$modelId|$path"

    /** Whole-file SHA-256, streamed in 4 MiB chunks; lowercase hex. */
    fun sha256HexOfFile(file: File): String {
      val digest = MessageDigest.getInstance("SHA-256")
      file.inputStream().buffered().use { input ->
        val buffer = ByteArray(4 * 1024 * 1024)
        while (true) {
          val read = input.read(buffer)
          if (read <= 0) break
          digest.update(buffer, 0, read)
        }
      }
      return chat.popopx.common.crypto.hexEncode(digest.digest())
    }
  }
}

/**
 * The one manager the app uses. Constructed lazily so importing the localai package in a test
 * that injects its own manager never touches the real secrets or the real root.
 */
object PopopxMnnModels {
  fun rootDirectory(): File = File(filesDir, "popopx_models")

  val manager: PopopxMnnModelManager by lazy {
    PopopxMnnModelManager(
      rootDirectory = rootDirectory(),
      secrets = popopxMnnSecrets(),
      transport = PopopxMnnHttpTransport(),
    )
  }

  /** The panic-wipe hook: erase everything, burn the key. */
  fun purge() = manager.purge()
}
