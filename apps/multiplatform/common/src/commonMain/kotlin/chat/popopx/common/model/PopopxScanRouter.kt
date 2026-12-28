package chat.popopx.common.model

import chat.popopx.common.business.PopopxBusinessLink
import chat.popopx.common.embedded.PopopxDevicePairOffer
import chat.popopx.common.health.popopxHealthSyncFromLink
import chat.popopx.common.invite.looksLikePopopxInviteLink
import chat.popopx.common.linking.PopopxLinkOffer
import chat.popopx.common.views.newchat.ConnectTarget
import chat.popopx.meshtastic.hardware.PopopxPairLimits
import chat.popopx.common.views.newchat.strConnectTarget

/** The six routes a scanned or pasted code can take; the twin of `PopopxScannedPayload` in apps/ios. */
enum class PopopxLinkKind { RemoteCtrl, DeviceSync, Connection, Business, Health, Hardware, Invalid }

sealed class PopopxScannedPayload {
  abstract val kind: PopopxLinkKind
  open val text: String get() = ""

  data class RemoteCtrl(override val text: String) : PopopxScannedPayload() {
    override val kind get() = PopopxLinkKind.RemoteCtrl
  }

  data class DeviceLink(override val text: String, val offer: PopopxLinkOffer) : PopopxScannedPayload() {
    override val kind get() = PopopxLinkKind.DeviceSync
  }

  data class PecsPairing(override val text: String, val offer: PopopxDevicePairOffer) : PopopxScannedPayload() {
    override val kind get() = PopopxLinkKind.DeviceSync
  }

  /** `popopx://pair?v=1&p=<base64url(PXQ1)>`: an ESP32 relay node pairing QR. */
  data class HardwarePairing(override val text: String) : PopopxScannedPayload() {
    override val kind get() = PopopxLinkKind.Hardware
  }

  data class ChatLink(override val text: String) : PopopxScannedPayload() {
    override val kind get() = PopopxLinkKind.Connection
  }

  data class ContactName(override val text: String) : PopopxScannedPayload() {
    override val kind get() = PopopxLinkKind.Connection
  }

  /** `popopx://health/sync`: the user's own request for one on-device Health Connect read. */
  data class HealthSync(override val text: String) : PopopxScannedPayload() {
    override val kind get() = PopopxLinkKind.Health
  }

  /** `popopx://service/<id>?fp=…&channel=…`: a merchant join link; [link] is null when it claims
   *  the grammar but fails to parse, so the sheet can say "invalid service code" honestly. */
  data class BusinessLink(override val text: String, val link: PopopxBusinessLink?) : PopopxScannedPayload() {
    override val kind get() = PopopxLinkKind.Business
  }

  object Invalid : PopopxScannedPayload() {
    override val kind get() = PopopxLinkKind.Invalid
  }
}

/**
 * One classifier for every entry that reads attacker-controlled text (`PopopxScanRouter.swift`): the
 * generic scan page, its paste row, and the desktop pairing page. The order is the contract: the
 * sub-protocols are recognised before the plain-link classifier, so a pairing code can never be
 * stolen by the chat flow — the sheets behind them authorize very different things.
 */
object PopopxScanRouter {
  enum class ConnectionShape { Link, Name }

  /**
   * [connectionShape] exists so desktop JVM tests can classify without the native markdown parser;
   * production call sites always use the default, which is `strConnectTarget`.
   */
  fun classify(raw: String, connectionShape: (String) -> ConnectionShape? = ::classifyConnection): PopopxScannedPayload {
    val text = raw.trim().trimStart('\uFEFF', '\u200B')
    if (text.isEmpty()) return PopopxScannedPayload.Invalid
    if (isDesktopPairingInvitation(text)) return PopopxScannedPayload.RemoteCtrl(text)
    // `popopx://pair?v=1&p=` is the ESP32 PXQ1 pairing QR; legacy PECS pairing uses `d=`/`id=`/`pk=`.
    if (isHardwarePairingLink(text)) return PopopxScannedPayload.HardwarePairing(text)
    // The on-demand health sync is its own sub-protocol: recognised before the plain-link
    // classifier so `popopx://health/sync` is a route, never a malformed chat link.
    if (popopxHealthSyncFromLink(text)) return PopopxScannedPayload.HealthSync(text)
    // `popopx://service/<id>` claims the prefix, not the parse: a prefix hit that fails to parse is
    // still a business route ("invalid service code"), never a malformed chat link. The ecosystem's
    // `popopx://service?uri=…` form has no path segment, so the prefix test cannot steal it.
    if (PopopxBusinessLink.claims(text)) {
      return PopopxScannedPayload.BusinessLink(text, PopopxBusinessLink.parse(text))
    }
    PopopxLinkOffer.parse(text)?.let { return PopopxScannedPayload.DeviceLink(text, it) }
    PopopxDevicePairOffer.parse(text)?.let { return PopopxScannedPayload.PecsPairing(text, it) }
    if (looksLikePopopxInviteLink(text)) return PopopxScannedPayload.ChatLink(text)
    return when (connectionShape(text)) {
      ConnectionShape.Link -> PopopxScannedPayload.ChatLink(text)
      ConnectionShape.Name -> PopopxScannedPayload.ContactName(text)
      null -> PopopxScannedPayload.Invalid
    }
  }

  /**
   * The Mac desktop-pairing invitation shape (`xrcp:/<id>@<host>:<port>#/?v=…`), ported from
   * `PopopxScanRouter.swift`. Shape only — the core verifies the signature when it connects.
   */
  /** Exact PXQ1 pairing-QR prefix; a claimed-but-malformed `p=` code stays a hardware route. */
  fun isHardwarePairingLink(text: String): Boolean =
    text.trim().trimStart('\uFEFF', '\u200B').startsWith(PopopxPairLimits.URI_PREFIX)

  fun isDesktopPairingInvitation(text: String): Boolean {
    if (!text.startsWith("xrcp:/")) return false
    val marker = text.indexOf("#/?")
    if (marker < 0) return false
    val authority = text.substring(6, marker)
    if (!authority.contains("@") || !authority.contains(":")) return false
    return text.substring(marker + 3).split("&").any { it.startsWith("v=") }
  }

  /**
   * The `host:port` inside a desktop-pairing invitation, for dialogs that must name the endpoint
   * the phone actually tried ("could not reach the Mac at 192.168.x.x:port"). Gated on the same
   * shape as [isDesktopPairingInvitation], so a string that is not an invitation never yields an
   * address; null means "no endpoint to name".
   */
  fun desktopEndpoint(text: String): String? {
    val t = text.trim()
    if (!isDesktopPairingInvitation(t)) return null
    val host = t.substring(6, t.indexOf("#/?")).substringAfterLast('@', "")
    return host.takeIf { it.isNotBlank() && it.indexOf(':') > 0 }
  }

  private fun classifyConnection(text: String): ConnectionShape? =
    when (strConnectTarget(text)) {
      is ConnectTarget.Link -> ConnectionShape.Link
      is ConnectTarget.Name -> ConnectionShape.Name
      null -> null
    }
}
