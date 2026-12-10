package chat.popopx.common.localai

/**
 * The three built-in models, pinned to an immutable revision each.
 *
 * Every file is identified by its exact byte size and SHA-256. Those numbers are not decoration:
 * the weight file is mmapped by the inference engine and executed, so a truncated or replaced
 * download is refused before it can be loaded ([PopopxLocalModelFile.matches]). The digests were
 * measured from the repositories' file listings (Hugging Face LFS metadata, ModelScope's file
 * table) and the small files were re-hashed locally at the commits below — changing a revision
 * means re-measuring every line here.
 *
 * All repositories are Apache-2.0, as is MNN itself.
 */
data class PopopxLocalModelFile(val name: String, val bytes: Long, val sha256: String) {
  /** Size first (a truncated file cannot hash to the expected value), then the digest. */
  fun matches(actualBytes: Long, actualSha256: String): Boolean =
    actualBytes == bytes && actualSha256.equals(sha256, ignoreCase = true)
}

data class PopopxLocalModel(
  val id: String,
  val displayName: String,
  val parameters: String,
  val repo: String,
  val commit: String,
  val files: List<PopopxLocalModelFile>,
  /** Product copy for the size annotation; download, progress and digest math always use [totalBytes]. */
  val sizeLabel: String? = null,
  /** The card's badge slot; the models page maps each case to its localized copy. */
  val badge: PopopxLocalModelBadge? = null,
  /** Second official hosts serving identical bytes (ModelScope); the pinned digests remain the authority. */
  val alternates: List<PopopxLocalModelRepo> = emptyList(),
) {
  val totalBytes: Long get() = files.sumOf { it.bytes }

  fun fileUrl(file: PopopxLocalModelFile, base: String = POPOPX_HF_BASE): String =
    "${base.trimEnd('/')}/$repo/resolve/$commit/${file.name}"

  fun alternateFileUrls(file: PopopxLocalModelFile): List<String> = alternates.map { it.fileUrl(file) }

  companion object {
    /** Overridable so the downloader can be proven against a loopback server. */
    const val POPOPX_HF_BASE = "https://huggingface.co"
  }
}

/**
 * A second official host for the same model bytes. [revision] is that host's own immutable commit;
 * the host is tried after the pinned primary and its mirror, and the pinned size + SHA-256 stay the
 * single authority on what may be installed.
 */
data class PopopxLocalModelRepo(val base: String, val repo: String, val revision: String) {
  fun fileUrl(file: PopopxLocalModelFile): String =
    "${base.trimEnd('/')}/$repo/resolve/$revision/${file.name}"
}

/** Badge slots rendered next to a model name; the copy lives in `MR.strings`. */
enum class PopopxLocalModelBadge { FASTEST_LIGHTWEIGHT }

/**
 * Ordered download sources for one catalog file, mirroring iOS `PopopxMNNMirrors`.
 *
 * The pinned URL names huggingface.co; `hf-mirror.com` serves the same path on networks where the
 * primary is a black hole. A mirror cannot change what is installed: the pinned byte size and
 * SHA-256 are still enforced on whatever source finally delivered the file.
 */
object PopopxLocalModelMirrors {
  val alternativeHosts: List<String> = listOf("hf-mirror.com")

  fun candidates(url: String): List<String> {
    val primary = "https://${PopopxLocalModel.POPOPX_HF_BASE.removePrefix("https://")}/"
    if (!url.startsWith(primary)) return listOf(url)
    val path = url.removePrefix(primary)
    val result = mutableListOf(url)
    for (host in alternativeHosts) {
      val mirror = "https://$host/$path"
      if (mirror !in result) result += mirror
    }
    return result
  }
}

object PopopxLocalModelCatalog {
  const val POCKET03_ID = "mnn-pocket-0.3b"
  const val QWEN17_ID = "qwen3-1.7b-int4"
  const val QWEN4B_ID = "qwen3-4b-int4"

  /**
   * The pocket build: same MNN package layout as the Qwen exports, five files instead of six
   * (no `llm.mnn.json`; its compute graph rides in `llm.mnn`). ModelScope pins its own commit —
   * a different git object id from the Hugging Face one — yet both hosts carry byte-identical
   * files; every digest below was measured on both sides.
   */
  val pocket03: PopopxLocalModel = PopopxLocalModel(
    id = POCKET03_ID,
    displayName = "MNN-Pocket-0.3B",
    parameters = "0.3B",
    repo = "taobao-mnn/MNN-Pocket-0.3B-MNN",
    commit = "05e05fd35206c6b1f9c662e7c8e56af21cd6b836",
    files = listOf(
      PopopxLocalModelFile("config.json", 502, "801311d0461dceffb4fe06f71a38b8ffb9616022626109537d3343ecc747619f"),
      PopopxLocalModelFile("llm_config.json", 3_237, "64e1b9fc5905fc9e91a8b2007c225b70dc82ffb183ecdb4bfc28e01ac42adc45"),
      PopopxLocalModelFile("tokenizer.mtok", 1_710_861, "9f806cad88e8be82e0ca3868903f3528eb1ffcbe4de1437e20549b94fccb4440"),
      PopopxLocalModelFile("llm.mnn", 953_112, "d42a7d9c7152b45b2b6805f9a5ab6dd95c485ad718be88ec723087d4f5d71d7c"),
      PopopxLocalModelFile("llm.mnn.weight", 171_481_330, "c9e0f2950718c057aeb2c20e5b8dd669cd02477c6c355b46d153256a312a248d"),
    ),
    // Decimal rendering of the measured 174 149 042 bytes ("~173 MB" is the model card's
    // binary-ish rounding; the cross-platform list follows the decimal figure instead).
    sizeLabel = "174 MB",
    badge = PopopxLocalModelBadge.FASTEST_LIGHTWEIGHT,
    alternates = listOf(
      PopopxLocalModelRepo(
        base = "https://modelscope.cn/models",
        repo = "MNN/MNN-Pocket-0.3B-MNN",
        revision = "92aaad61ae9ecc5a560402a70d1583c08f1c6442",
      ),
    ),
  )

  val qwen17: PopopxLocalModel = PopopxLocalModel(
    id = QWEN17_ID,
    displayName = "Qwen3 1.7B (INT4)",
    parameters = "1.7B",
    repo = "taobao-mnn/Qwen3-1.7B-MNN",
    commit = "23550bd77ebc02e9d3ec94ab5fa75b0e20c75329",
    files = listOf(
      PopopxLocalModelFile("config.json", 457, "10d7ed81ce99ca30ffe2058c7c7c97db144d266c418ff0cea4a38d7d90a67c71"),
      PopopxLocalModelFile("llm_config.json", 4_867, "780169eadf2af9c338b6cb4d9c63dbd36b4822a936abd829c7fcb03d59a1d3e9"),
      PopopxLocalModelFile("tokenizer.mtok", 4_111_426, "259f6da772b8c3535a778455f3820f529d8ed8cc8c854d14b799917ed8d319d0"),
      PopopxLocalModelFile("llm.mnn", 1_285_272, "5fc641eb7abd8a884e4697ce121bdd8bd70c03bb86215771776a35bcb3b79fed"),
      PopopxLocalModelFile("llm.mnn.json", 3_083_331, "79986f076e2970b128047b32c4e581019ec0095cd35b598aab5dbe759493c08f"),
      PopopxLocalModelFile("llm.mnn.weight", 1_124_274_658, "0c7e119293d3f50ddc88d6854e3da61e44cfab10f696ea05552a6b03e53dfeb0"),
    ),
  )

  val qwen4b: PopopxLocalModel = PopopxLocalModel(
    id = QWEN4B_ID,
    displayName = "Qwen3 4B (INT4)",
    parameters = "4B",
    repo = "taobao-mnn/Qwen3-4B-MNN",
    commit = "45f4d179ae327afa7c2492a6813eb700ae860390",
    files = listOf(
      PopopxLocalModelFile("config.json", 407, "50603741dcb3cd5f2fb9ec3c637c944c116bf1ef2c1340fd339f0d218249b977"),
      PopopxLocalModelFile("llm_config.json", 4_868, "b16a9f9bf8676ade66d9aa460757b0389879310d42f0181b580a7954539e8e67"),
      PopopxLocalModelFile("tokenizer.mtok", 4_111_426, "259f6da772b8c3535a778455f3820f529d8ed8cc8c854d14b799917ed8d319d0"),
      PopopxLocalModelFile("llm.mnn", 1_337_752, "bfab33873bc63f001723f8afb050cfd196598afba2bde4f4a57da55dd287564f"),
      PopopxLocalModelFile("llm.mnn.json", 3_175_434, "9e926989a0abfbdbe58c69bfc034a057deaf8ea9041ce5674b0c91486214de96"),
      PopopxLocalModelFile("llm.mnn.weight", 2_458_506_930, "bb16914912693ea9df12347880c37e8554a831fcd7031dae2d351762257b340a"),
    ),
  )

  /** Declaration order is the picker order: smallest first, because 4B needs ~4 GB free RAM at load. */
  val all: List<PopopxLocalModel> = listOf(pocket03, qwen17, qwen4b)

  fun byId(id: String): PopopxLocalModel? = all.firstOrNull { it.id == id }

  /** Human byte text, base-1000 so a store page and Finder agree at a glance. Tenths, no Locale. */
  fun formatBytes(bytes: Long): String {
    if (bytes < 1_000) return "$bytes B"
    val units = listOf("KB", "MB", "GB", "TB")
    var tenths = bytes * 10 / 1_000
    var unit = 0
    while (tenths >= 10_000 && unit < units.lastIndex) {
      tenths /= 1_000
      unit++
    }
    val whole = tenths / 10
    val tenth = tenths % 10
    return if (whole >= 100 || tenth == 0L) "$whole ${units[unit]}" else "$whole.$tenth ${units[unit]}"
  }
}
