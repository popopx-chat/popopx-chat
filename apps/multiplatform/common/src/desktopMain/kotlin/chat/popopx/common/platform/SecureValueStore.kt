package chat.popopx.common.platform

import com.sun.jna.platform.win32.Crypt32Util
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.Base64
import java.util.concurrent.TimeUnit

/**
 * Per-user custody for small desktop secrets: the AES keys behind the database passphrases, the
 * Ed25519 pairing identity and link-device sync tokens.
 *
 * macOS keeps each value in the login Keychain through `/usr/bin/security`. Windows seals it with
 * DPAPI (CryptProtectData, per-user scope) before the blob is written under the config dir, so no
 * plaintext key reaches disk — [Crypt32Util] comes from the jna-platform dependency desktopMain
 * already carries. Linux asks the Secret Service through `secret-tool` and only falls back to a
 * 0600 file when no keyring daemon answers, the same degraded tier Chromium's basic password
 * store uses; [backend] names which tier actually holds a value.
 */
object SecureValueStore {
  fun read(service: String, account: String, file: File): String? = when {
    desktopPlatform.isMac() -> keychainRead(service, account)
    desktopPlatform.isWindows() -> fileRead(file, resealLegacyWindows = true)
    else -> secretToolRead(service, account) ?: fileRead(file, resealLegacyWindows = false)
  }

  fun write(service: String, account: String, file: File, value: String): Boolean = when {
    desktopPlatform.isMac() -> keychainWrite(service, account, value)
    desktopPlatform.isWindows() ->
      runCatching { writeFile(file, protectWindows(value)) }.getOrDefault(false)
    else -> {
      if (secretToolWrite(service, account, value)) {
        runCatching { file.delete() }
        true
      } else {
        writeFile(file, value)
      }
    }
  }

  fun delete(service: String, account: String, file: File) {
    when {
      desktopPlatform.isMac() -> keychainDelete(service, account)
      desktopPlatform.isWindows() -> runCatching { file.delete() }
      else -> {
        secretToolDelete(service, account)
        runCatching { file.delete() }
      }
    }
  }

  /** Human-readable custody tier for UI. Callers check [read] first; this does not re-check. */
  fun backend(service: String, account: String, file: File): String = when {
    desktopPlatform.isMac() -> "macOS Keychain"
    desktopPlatform.isWindows() -> "Windows DPAPI"
    secretToolRead(service, account) != null -> "Linux Secret Service"
    else -> "local key file (0600)"
  }

  // --- macOS Keychain -------------------------------------------------------------------------

  private fun keychainRead(service: String, account: String): String? =
    runProcess(listOf(SECURITY, "find-generic-password", "-s", service, "-a", account, "-w"), null)
      ?.let { if (it.exit == 0) it.out.trim().ifEmpty { null } else null }

  private fun keychainWrite(service: String, account: String, value: String): Boolean =
    // stdin keeps the value out of the process list; the -i repl loop wants one command line.
    runProcess(listOf(SECURITY, "-i"), "add-generic-password -U -s $service -a $account -w $value\n")
      ?.exit == 0

  private fun keychainDelete(service: String, account: String) {
    runProcess(listOf(SECURITY, "delete-generic-password", "-s", service, "-a", account), null)
  }

  // --- Windows DPAPI --------------------------------------------------------------------------

  private fun protectWindows(value: String): String =
    DPAPI_PREFIX + Base64.getEncoder().encodeToString(Crypt32Util.cryptProtectData(value.toByteArray(StandardCharsets.UTF_8)))

  private fun unprotectWindows(stored: String): String? =
  // A file written before DPAPI custody existed holds the bare value; the next write re-seals it.
    if (!stored.startsWith(DPAPI_PREFIX)) stored
    else runCatching {
      String(
        Crypt32Util.cryptUnprotectData(Base64.getDecoder().decode(stored.removePrefix(DPAPI_PREFIX))),
        StandardCharsets.UTF_8
      )
    }.getOrNull()

  // --- Linux Secret Service -------------------------------------------------------------------

  // Probed once: an absent binary throws in ProcessBuilder, a present one answers a lookup with
  // exit 0 (found) or 1 (not found), and an unreachable keyring reports the D-Bus autolaunch
  // failure — only the first two count as usable.
  private val secretToolUsable: Boolean by lazy {
    val probe = runProcess(
      listOf("secret-tool", "lookup", "service", "chat.popopx.probe", "account", "probe"), null
    ) ?: return@lazy false
    val keyringMissing = probe.err.contains("autolaunch", ignoreCase = true) ||
      probe.err.contains("D-Bus", ignoreCase = true)
    !keyringMissing && (probe.exit == 0 || probe.exit == 1)
  }

  private fun secretToolRead(service: String, account: String): String? {
    if (!secretToolUsable) return null
    val result = runProcess(listOf("secret-tool", "lookup", "service", service, "account", account), null)
    return result?.let { if (it.exit == 0) it.out.trim().ifEmpty { null } else null }
  }

  private fun secretToolWrite(service: String, account: String, value: String): Boolean {
    if (!secretToolUsable) return false
    val result = runProcess(
      listOf("secret-tool", "store", "--label", "POPOPX $account", "service", service, "account", account),
      value
    )
    return result?.exit == 0
  }

  private fun secretToolDelete(service: String, account: String) {
    if (!secretToolUsable) return
    runProcess(listOf("secret-tool", "clear", "service", service, "account", account), null)
  }

  // --- files ----------------------------------------------------------------------------------

  private fun fileRead(file: File, resealLegacyWindows: Boolean): String? {
    val stored = runCatching { file.readText(StandardCharsets.UTF_8).trim() }.getOrNull()
      ?.ifEmpty { null } ?: return null
    if (!desktopPlatform.isWindows()) return stored
    val value = unprotectWindows(stored) ?: return null
    if (resealLegacyWindows && !stored.startsWith(DPAPI_PREFIX)) {
      runCatching { writeFile(file, protectWindows(value)) }
    }
    return value
  }

  private fun writeFile(file: File, content: String): Boolean = runCatching {
    file.parentFile?.mkdirs()
    file.writeText(content, StandardCharsets.UTF_8)
    runCatching { Files.setPosixFilePermissions(file.toPath(), PosixFilePermissions.fromString("rw-------")) }
    if (desktopPlatform.isWindows()) {
      // Owner-only ACLs; the DPAPI blob is already sealed, this keeps the file off other accounts.
      runCatching {
        file.setReadable(false, false)
        file.setReadable(true, true)
        file.setWritable(false, false)
        file.setWritable(true, true)
      }
    }
    true
  }.getOrDefault(false)

  // --- process plumbing -----------------------------------------------------------------------

  private class ProcResult(val exit: Int, val out: String, val err: String)

  private fun runProcess(args: List<String>, stdin: String?): ProcResult? = runCatching {
    val process = ProcessBuilder(args).start()
    // These payloads are a few dozen bytes, so drain both pipes before waiting — a full buffer
    // can never stall the child, and the wait below still bounds a wedged backend.
    val outText: String
    val errText: String
    process.outputStream.use { stream -> if (stdin != null) stream.write(stdin.toByteArray(StandardCharsets.UTF_8)) }
    process.inputStream.bufferedReader().use { outText = it.readText() }
    process.errorStream.bufferedReader().use { errText = it.readText() }
    if (!process.waitFor(5, TimeUnit.SECONDS)) {
      process.destroyForcibly()
      ProcResult(-1, outText, errText)
    } else {
      ProcResult(process.exitValue(), outText, errText)
    }
  }.getOrNull()

  private const val SECURITY = "/usr/bin/security"
  private const val DPAPI_PREFIX = "dpapi1:"
}
