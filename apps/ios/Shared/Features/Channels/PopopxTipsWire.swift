//  PopopxTipsWire.swift
//
//  `popopx.tips.v1` — the creator payment profile, the payer's receipt declaration, the relay
//  compute ticket, and the compute-tip power gate. Locked byte-for-byte to Android's
//  `PopopxTipsWire.kt` (`chat.popopx.common.tips`, feat/android-parity):
//
//   * `manifest.json` (`popopx.tips.manifest.v1`) — Ed25519-signed payment routes
//     (BTC address / Lightning address / BTCPay page), TOFU-pinned like the channels feed;
//   * `popopx.tips.receipt.v1` — the payer's canonical declaration sent as an E2E chat message.
//     It carries no signature: sender authenticity is the messaging layer's job;
//   * `popopx.tips.compute.v1` — a relay work record (bytes + window), only mintable above the
//     minimum byte floor;
//   * the compute-tip gate: Wi-Fi required; charging OK; otherwise battery > 50 % needs the
//     user's explicit confirmation, and everything else is refused.
//
//  ⚠️ Xcode project integration: hand-wired into the POPOPX (iOS) target, four insertions.

import Foundation

// MARK: - Types

enum PopopxTipScheme: String, Equatable, Sendable, CaseIterable {
    case btc = "btc"
    case lightning = "lightning"
    case btcpay = "btcpay"
}

struct PopopxCreatorManifest: Equatable, Sendable {
    let schema: String
    let generatedAt: String
    let nodeId: String
    let publicKey: String
    /// On-chain address (base58/bech32 charset), or "".
    let btc: String
    /// lud16 Lightning address (`name@domain`), or "".
    let lightning: String
    /// Creator-chosen https payment page (BTCPay checkout, store POS…), or "".
    let btcpay: String
    /// Unpadded base64url Ed25519 signature over the seven-key body.
    let signature: String

    /// Offered routes in the fixed wire order btc, lightning, btcpay.
    var routes: [PopopxTipScheme] {
        var out: [PopopxTipScheme] = []
        if !btc.isEmpty { out.append(.btc) }
        if !lightning.isEmpty { out.append(.lightning) }
        if !btcpay.isEmpty { out.append(.btcpay) }
        return out
    }

    func address(for scheme: PopopxTipScheme) -> String {
        switch scheme {
        case .btc: return btc
        case .lightning: return lightning
        case .btcpay: return btcpay
        }
    }

    func stringField(_ key: String) -> String? {
        switch key {
        case "btc": return btc
        case "btcpay": return btcpay
        case "generatedAt": return generatedAt
        case "lightning": return lightning
        case "nodeId": return nodeId
        case "publicKey": return publicKey
        case "schema": return schema
        case "signature": return signature
        default: return nil
        }
    }
}

struct PopopxTipsSnapshot: Equatable, Sendable {
    let manifest: PopopxCreatorManifest
    /// Milliseconds since 1970 of the first rotation refusal; survives the refused manifest.
    let keyChangedAtMs: Int64?

    static func fromJSON(_ data: Data) -> PopopxTipsSnapshot? {
        guard let obj = PopopxWireJSON.parseObject(data) else { return nil }
        guard let manifest = PopopxTipsWire.decodeManifest(obj) else { return nil }
        var keyChangedAtMs: Int64?
        if let raw = obj["keyChangedAtMs"] {
            keyChangedAtMs = PopopxWireJSON.strictLong(raw)
        }
        return PopopxTipsSnapshot(manifest: manifest, keyChangedAtMs: keyChangedAtMs)
    }

    func toJSON() -> Data? {
        var object: [String: Any] = [:]
        for key in PopopxTipsWire.manifestKeys {
            object[key] = manifest.stringField(key) ?? ""
        }
        if let keyChangedAtMs { object["keyChangedAtMs"] = keyChangedAtMs }
        return try? JSONSerialization.data(withJSONObject: object, options: [.sortedKeys])
    }
}

enum PopopxTipsRefusal: String, Equatable, Sendable {
    case malformedJSON = "MALFORMED_JSON"
    case schema = "SCHEMA"
    case shape = "SHAPE"
    case emptyKey = "EMPTY_KEY"
    case emptySig = "EMPTY_SIG"
    case signature = "SIGNATURE"
    case keyMismatch = "KEY_MISMATCH"
}

enum PopopxTipsVerdict: Equatable, Sendable {
    case accepted(PopopxCreatorManifest)
    case refused(PopopxTipsRefusal)
}

enum PopopxTipsApply: Equatable, Sendable {
    case stored(PopopxTipsSnapshot)
    case refused(PopopxTipsRefusal, PopopxTipsSnapshot?)
}

/// The payer's declaration that a payment was made. `reference` is the id the payer saw next to
/// the address; it matches the DM against the payment the creator received and proves nothing
/// by itself.
struct PopopxTipReceipt: Equatable, Sendable {
    let schema: String
    let reference: String
    let scheme: PopopxTipScheme
    let amountSats: Int64
    let videoId: String
    let claimedAtMs: Int64
}

/// A relay work record over one session window. `kind` is "relay" until transcoding/subtitles
/// exist.
struct PopopxComputeTicket: Equatable, Sendable {
    let schema: String
    let kind: String
    let bytes: Int64
    let startedAtMs: Int64
    let endedAtMs: Int64
}

// MARK: - Wire

enum PopopxTipsWire {
    static let manifestSchemaIdentifier = "popopx.tips.manifest.v1"
    static let receiptSchemaIdentifier = "popopx.tips.receipt.v1"
    static let computeSchemaIdentifier = "popopx.tips.compute.v1"

    static let manifestArtifactFileName = "manifest.json"

    static let maximumManifestBytes: Int64 = 65_536
    static let minimumTicketBytes: Int64 = 1_048_576

    private static let ed25519PublicBytes = 32

    static let manifestBodyKeys = ["btc", "btcpay", "generatedAt", "lightning", "nodeId", "publicKey", "schema"]
    static let manifestKeys = manifestBodyKeys + ["signature"]
    static let receiptBodyKeys = ["amountSats", "claimedAtMs", "reference", "schema", "scheme", "videoId"]
    static let computeBodyKeys = ["bytes", "endedAtMs", "kind", "schema", "startedAtMs"]

    static func isArtifact(fileName: String, byteCount: Int64) -> Bool {
        fileName == manifestArtifactFileName && byteCount > 0 && byteCount <= maximumManifestBytes
    }

    // MARK: Canonical bodies

    static func canonicalManifestBody(_ manifest: PopopxCreatorManifest) -> Data {
        Data(renderManifest(manifest, keys: manifestBodyKeys).utf8)
    }

    static func canonicalReceiptBody(_ receipt: PopopxTipReceipt) -> Data {
        var out = "{"
        for (index, key) in receiptBodyKeys.enumerated() {
            if index > 0 { out.append(",") }
            PopopxWireJSON.appendQuoted(&out, key)
            out.append(":")
            switch key {
            case "amountSats": out.append(String(receipt.amountSats))
            case "claimedAtMs": out.append(String(receipt.claimedAtMs))
            case "reference": PopopxWireJSON.appendQuoted(&out, receipt.reference)
            case "schema": PopopxWireJSON.appendQuoted(&out, receipt.schema)
            case "scheme": PopopxWireJSON.appendQuoted(&out, receipt.scheme.rawValue)
            case "videoId": PopopxWireJSON.appendQuoted(&out, receipt.videoId)
            default: break
            }
        }
        out.append("}")
        return Data(out.utf8)
    }

    static func canonicalTicketBody(_ ticket: PopopxComputeTicket) -> Data {
        var out = "{"
        for (index, key) in computeBodyKeys.enumerated() {
            if index > 0 { out.append(",") }
            PopopxWireJSON.appendQuoted(&out, key)
            out.append(":")
            switch key {
            case "bytes": out.append(String(ticket.bytes))
            case "endedAtMs": out.append(String(ticket.endedAtMs))
            case "kind": PopopxWireJSON.appendQuoted(&out, ticket.kind)
            case "schema": PopopxWireJSON.appendQuoted(&out, ticket.schema)
            case "startedAtMs": out.append(String(ticket.startedAtMs))
            default: break
            }
        }
        out.append("}")
        return Data(out.utf8)
    }

    private static func renderManifest(_ manifest: PopopxCreatorManifest, keys: [String]) -> String {
        var out = "{"
        for (index, key) in keys.enumerated() {
            if index > 0 { out.append(",") }
            PopopxWireJSON.appendQuoted(&out, key)
            out.append(":")
            PopopxWireJSON.appendQuoted(&out, manifest.stringField(key) ?? "")
        }
        out.append("}")
        return out
    }

    // MARK: Parsing and verification

    static func parse(_ bytes: Data) -> PopopxTipsVerdict {
        if bytes.count > Int(maximumManifestBytes) { return .refused(.malformedJSON) }
        guard let obj = PopopxWireJSON.parseObject(bytes) else { return .refused(.malformedJSON) }
        guard let schema = PopopxWireJSON.strictText(obj, "schema") else { return .refused(.schema) }
        if schema != manifestSchemaIdentifier { return .refused(.schema) }
        if Set(obj.keys) != Set(manifestKeys) { return .refused(.shape) }
        guard let manifest = decodeManifest(obj) else { return .refused(.shape) }
        return .accepted(manifest)
    }

    /// Shape gate for one manifest object; shared by `parse` and the stored snapshot's decoder.
    static func decodeManifest(_ obj: [String: Any]) -> PopopxCreatorManifest? {
        guard let schema = PopopxWireJSON.strictText(obj, "schema") else { return nil }
        if schema != manifestSchemaIdentifier { return nil }
        guard let generatedAt = PopopxWireJSON.strictText(obj, "generatedAt") else { return nil }
        if generatedAt.isEmpty || generatedAt.count > 40 || PopopxWireInstant.millis(generatedAt) == nil {
            return nil
        }
        guard let nodeId = PopopxWireJSON.strictText(obj, "nodeId") else { return nil }
        if nodeId.isEmpty || nodeId.count > 100 { return nil }
        guard let publicKey = PopopxWireJSON.strictText(obj, "publicKey") else { return nil }
        if keyBytes(publicKey) == nil { return nil }
        guard let signature = PopopxWireJSON.strictText(obj, "signature") else { return nil }
        if signature.isEmpty { return nil }
        guard let btc = PopopxWireJSON.strictText(obj, "btc") else { return nil }
        if !btc.isEmpty && !validBtcAddress(btc) { return nil }
        guard let lightning = PopopxWireJSON.strictText(obj, "lightning") else { return nil }
        if !lightning.isEmpty && !validLightningAddress(lightning) { return nil }
        guard let btcpay = PopopxWireJSON.strictText(obj, "btcpay") else { return nil }
        if !btcpay.isEmpty && !validBtcpayURL(btcpay) { return nil }
        if btc.isEmpty && lightning.isEmpty && btcpay.isEmpty { return nil }
        return PopopxCreatorManifest(
            schema: schema, generatedAt: generatedAt, nodeId: nodeId, publicKey: publicKey,
            btc: btc, lightning: lightning, btcpay: btcpay, signature: signature
        )
    }

    /// KEY_MISMATCH first (identity), then the signature over the canonical body. No recency gate:
    /// replaying an old manifest names the same addresses; rotation is what the pin is for, and
    /// rotation always refuses.
    static func verify(manifest: PopopxCreatorManifest, trustedPublicKey: String?) -> PopopxTipsVerdict {
        if let trustedPublicKey, trustedPublicKey != manifest.publicKey {
            return .refused(.keyMismatch)
        }
        guard let key = keyBytes(manifest.publicKey) else { return .refused(.emptyKey) }
        if !verifySignature(manifest.signature, canonicalManifestBody(manifest), key) {
            return .refused(.signature)
        }
        return .accepted(manifest)
    }

    static func verify(bytes: Data, trustedPublicKey: String?) -> PopopxTipsVerdict {
        switch parse(bytes) {
        case let .refused(reason): return .refused(reason)
        case let .accepted(manifest): return verify(manifest: manifest, trustedPublicKey: trustedPublicKey)
        }
    }

    /// TOFU pin + rotation refusal; the same state-side chain as the channels feed's `ingest`.
    static func ingest(data: Data, current: PopopxTipsSnapshot?, nowMs: Int64) -> PopopxTipsApply {
        switch verify(bytes: data, trustedPublicKey: current?.manifest.publicKey) {
        case let .accepted(manifest):
            return .stored(PopopxTipsSnapshot(manifest: manifest, keyChangedAtMs: current?.keyChangedAtMs))
        case let .refused(reason):
            if reason != .keyMismatch || current == nil || current?.keyChangedAtMs != nil {
                return .refused(reason, current)
            }
            guard let current else { return .refused(reason, nil) }
            return .refused(reason, PopopxTipsSnapshot(manifest: current.manifest, keyChangedAtMs: nowMs))
        }
    }

    // MARK: Builders the app side owns

    /// The id the payer sees next to the address; uppercase hex, 8 characters. A match key, not a
    /// nonce.
    static func newReceiptReference() -> String {
        var generator = SystemRandomNumberGenerator()
        let digits: [Character] = Array("0123456789ABCDEF")
        var out = ""
        out.reserveCapacity(8)
        for _ in 0..<8 {
            out.append(digits[Int.random(in: 0..<16, using: &generator)])
        }
        return out
    }

    static func receipt(
        reference: String,
        scheme: PopopxTipScheme,
        amountSats: Int64,
        videoId: String,
        claimedAtMs: Int64
    ) -> PopopxTipReceipt {
        PopopxTipReceipt(
            schema: receiptSchemaIdentifier, reference: reference, scheme: scheme,
            amountSats: amountSats, videoId: videoId, claimedAtMs: claimedAtMs
        )
    }

    /// Nil below the byte floor or for a non-positive window: a ticket must record real work.
    static func relayTicket(bytes: Int64, seconds: Int64, endedAtMs: Int64) -> PopopxComputeTicket? {
        if bytes < minimumTicketBytes || seconds <= 0 || endedAtMs <= 0 { return nil }
        let startedAtMs = endedAtMs - seconds * 1_000
        if startedAtMs <= 0 { return nil }
        return PopopxComputeTicket(
            schema: computeSchemaIdentifier, kind: "relay", bytes: bytes,
            startedAtMs: startedAtMs, endedAtMs: endedAtMs
        )
    }

    /// BIP21 amount text: sats to BTC decimals without floating point — 1000 is "0.00001".
    static func bip21AmountText(sats: Int64) -> String {
        let whole = sats / 100_000_000
        var fraction = String(sats % 100_000_000)
        fraction = String(repeating: "0", count: 8 - fraction.count) + fraction
        while fraction.hasSuffix("0") { fraction.removeLast() }
        return fraction.isEmpty ? String(whole) : "\(whole).\(fraction)"
    }

    /// Human relay volume: bytes under 1 KiB, whole KiB under 1 MiB, else tenths of a MiB.
    static func relaySizeText(bytes: Int64) -> String {
        if bytes < 1_024 { return "\(bytes) B" }
        let mebibyte = Int64(1_048_576)
        if bytes < mebibyte { return "\(bytes / 1_024) KB" }
        let tenths = bytes * 10 / mebibyte
        return "\(tenths / 10).\(tenths % 10) MB"
    }

    // MARK: Primitives

    static func keyBytes(_ text: String) -> Data? {
        guard isUnpaddedBase64URL(text), let raw = PopopxWireBase64.decodeURL(text),
              raw.count == ed25519PublicBytes else { return nil }
        return raw
    }

    static func verifySignature(_ signature: String, _ body: Data, _ key: Data) -> Bool {
        guard isUnpaddedBase64URL(signature), let raw = PopopxWireBase64.decodeURL(signature) else { return false }
        return PopopxWireCrypto.ed25519Verify(publicKey: key, message: body, signature: raw)
    }

    static func isUnpaddedBase64URL(_ text: String) -> Bool {
        PopopxWireBase64.isUnpaddedBase64URL(text)
    }

    static func instantMillis(_ text: String) -> Int64? {
        PopopxWireInstant.millis(text)
    }

    private static func validBtcAddress(_ text: String) -> Bool {
        guard text.count >= 14 && text.count <= 100 else { return false }
        return text.unicodeScalars.allSatisfy { scalar in
            let value = scalar.value
            let isUpper = value >= 65 && value <= 90
            let isLower = value >= 97 && value <= 122
            let isDigit = value >= 48 && value <= 57
            return isUpper || isLower || isDigit
        }
    }

    private static func validLightningAddress(_ text: String) -> Bool {
        guard text.count >= 3 && text.count <= 200 else { return false }
        let characters = Array(text)
        guard let at = characters.firstIndex(of: "@"), at > 0, at < characters.count - 1 else { return false }
        if characters[(at + 1)...].contains("@") { return false }
        return text.unicodeScalars.allSatisfy { $0.value >= 0x21 && $0.value <= 0x7E }
    }

    private static func validBtcpayURL(_ text: String) -> Bool {
        guard text.count >= 9 && text.count <= 300, text.hasPrefix("https://") else { return false }
        return text.unicodeScalars.allSatisfy { $0.value >= 0x21 && $0.value <= 0x7E }
    }
}

// MARK: - Compute tip gate

struct PopopxComputeTipDeviceStatus: Equatable, Sendable {
    let onWifi: Bool
    let charging: Bool
    /// 0...100, or nil when unknown (simulator, missing battery API).
    let batteryPercent: Int?
}

enum PopopxComputeTipDecision: Equatable, Sendable {
    case eligible
    case needsConfirmation
    case ineligible
}

enum PopopxComputeTipBlocker: String, Equatable, Sendable {
    case notOnWiFi = "NOT_ON_WIFI"
    case notCharging = "NOT_CHARGING"
}

struct PopopxComputeTipGateResult: Equatable, Sendable {
    let decision: PopopxComputeTipDecision
    let blocker: PopopxComputeTipBlocker?
}

/// The one gate every relay path consults:
///   * no Wi-Fi → ineligible (NOT_ON_WIFI), whatever the battery says;
///   * charging → eligible;
///   * battery > 50 % → needs the user's explicit confirmation, then eligible;
///   * anything else → ineligible (NOT_CHARGING).
func popopxComputeTipDecision(
    status: PopopxComputeTipDeviceStatus,
    confirmedLowBattery: Bool
) -> PopopxComputeTipGateResult {
    if !status.onWifi {
        return PopopxComputeTipGateResult(decision: .ineligible, blocker: .notOnWiFi)
    }
    if status.charging {
        return PopopxComputeTipGateResult(decision: .eligible, blocker: nil)
    }
    if let percent = status.batteryPercent, percent > 50 {
        if confirmedLowBattery {
            return PopopxComputeTipGateResult(decision: .eligible, blocker: nil)
        }
        return PopopxComputeTipGateResult(decision: .needsConfirmation, blocker: nil)
    }
    return PopopxComputeTipGateResult(decision: .ineligible, blocker: .notCharging)
}
