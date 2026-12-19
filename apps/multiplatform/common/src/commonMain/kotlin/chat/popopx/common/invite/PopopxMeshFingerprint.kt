package chat.popopx.common.invite

import chat.popopx.common.mesh.PopopxMeshEngine
import chat.popopx.common.mesh.PopopxMeshIdentity

data class PopopxInviteMeshFingerprintResult(
  val cleanURI: String,
  val meshFingerprintHex: String?,
)

/**
 * The optional `mesh_fp` query extension on connection links. Old links without it parse exactly as
 * before; new links carry the static mesh public-key digest so the recipient can bind both channels
 * on first connect. The parameter is removed before the SMP core ever sees the link.
 */
object PopopxInviteMeshFingerprint {
  const val PARAM: String = "mesh_fp"
  const val parameterName: String = PARAM

  private data class QueryRange(val start: Int, val end: Int)

  fun attach(to: String, meshFingerprintHex: String?): String {
    if (to.isBlank()) return to
    val raw = meshFingerprintHex?.trim()?.lowercase() ?: return to
    if (!PopopxMeshIdentity.isValidMeshFingerprint(raw)) return to
    val range = activeQueryRange(to) ?: run {
      val separator = if (to.contains('?')) "&" else "?"
      return "${to}${separator}${parameterName}=${raw}"
    }
    val query = to.substring(range.start, range.end)
    val filtered = query.split('&').filter { it.isNotEmpty() }.filter { !isMeshFingerprintItem(it) }
    val joined = (filtered + "${parameterName}=${raw}").joinToString("&")
    return to.substring(0, range.start) + joined + to.substring(range.end)
  }

  fun extract(from: String): PopopxInviteMeshFingerprintResult {
    val range = activeQueryRange(from)
      ?: return PopopxInviteMeshFingerprintResult(from, null)
    val query = from.substring(range.start, range.end)
    val items = query.split('&').filter { it.isNotEmpty() }
    var fingerprint: String? = null
    val kept = ArrayList<String>()
    for (item in items) {
      if (isMeshFingerprintItem(item)) {
        if (fingerprint == null) fingerprint = value(of = item)
      } else {
        kept.add(item)
      }
    }
    val prefix = from.substring(0, range.start)
    val suffix = from.substring(range.end)
    val clean = if (kept.isEmpty()) {
      val cleanPrefix = if (prefix.endsWith("?")) prefix.dropLast(1) else prefix
      cleanPrefix + suffix
    } else {
      prefix + kept.joinToString("&") + suffix
    }
    return PopopxInviteMeshFingerprintResult(clean, fingerprint)
  }

  fun stripping(from: String): String = extract(from = from).cleanURI

  private fun activeQueryRange(uri: String): QueryRange? {
    val hash = uri.indexOf('#')
    if (hash >= 0) {
      val fragment = uri.substring(hash + 1)
      val fragmentMark = fragment.indexOf('?')
      if (fragmentMark >= 0) {
        val start = hash + 1 + fragmentMark + 1
        return QueryRange(start, uri.length)
      }
      val mainMark = uri.substring(0, hash).indexOf('?')
      if (mainMark >= 0) return QueryRange(mainMark + 1, hash)
      return null
    }
    val mark = uri.indexOf('?')
    if (mark >= 0) return QueryRange(mark + 1, uri.length)
    return null
  }

  private fun isMeshFingerprintItem(item: String): Boolean =
    item == parameterName || item.startsWith("$parameterName=")

  private fun value(of: String): String? {
    val eq = of.indexOf('=')
    if (eq < 0) return null
    val raw = of.substring(eq + 1).trim().lowercase()
    return if (PopopxMeshIdentity.isValidMeshFingerprint(raw)) raw else null
  }
}

/**
 * Where QR generation reads this device's mesh fingerprint. Production reads the mounted engine's
 * fingerprint, or the persisted mesh identity once it has been minted.
 */
object PopopxInviteMeshAttachment {
  @Volatile
  var local: () -> String? = ::defaultLocalFingerprint

  fun current(): String? {
    val raw = local()?.trim()?.lowercase() ?: return null
    return raw.takeIf { PopopxMeshIdentity.isValidMeshFingerprint(it) }
  }

  private fun defaultLocalFingerprint(): String? {
    val engine = PopopxMeshEngine.current
    if (engine != null) return engine.localMeshFingerprintHex
    return try {
      PopopxMeshEngine.localMeshFingerprintHex()
    } catch (e: Throwable) {
      null
    }
  }
}

/** Compatibility facade used by older call sites; behavior is the canonical parser above. */
object PopopxMeshFingerprint {
  const val PARAM: String = PopopxInviteMeshFingerprint.parameterName

  fun normalize(raw: String?): String? {
    val candidate = raw?.trim()?.lowercase() ?: return null
    return candidate.takeIf { PopopxMeshIdentity.isValidMeshFingerprint(it) }
  }

  fun extract(uri: String): String? = PopopxInviteMeshFingerprint.extract(from = uri).meshFingerprintHex

  fun strip(uri: String): Pair<String, String?> {
    val result = PopopxInviteMeshFingerprint.extract(from = uri)
    return result.cleanURI to result.meshFingerprintHex
  }

  fun attach(uri: String, fingerprint: String?): String =
    PopopxInviteMeshFingerprint.attach(to = uri, meshFingerprintHex = fingerprint)
}
