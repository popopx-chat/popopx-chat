//
//  PopopxBusinessRedeemClient.swift
//  POPOPX (iOS)
//
//  The suite v1.2.0 redeem join: a scanned `popopx://service/<id>?fp=<sha256-hex>&channel=bct_…` link is
//  exchanged at the Service Suite gateway's `POST /api/v1/business/connect/redeem` for a pairwise
//  connection id, a session token, granted consent scopes and the merchant's signed identity card.
//
//  ### What is verified, and in what order
//  A 200 alone means nothing: the response must carry a `merchant_profile` card whose *signed* claims
//  agree with the fingerprint pinned from the QR. The chain, all of it mandatory:
//
//    1. root `ok == true`, `pairwise_connection_id` non-empty;
//    2. `merchant.service_id == <service_id from the link>`;
//    3. `merchant.service_public_key` decodes to exactly 32 Ed25519 bytes and
//       `sha256(bytes).hex() == <fp from the link>` — the suite publishes the key and its fingerprint
//       side by side, and this equality is what makes the fp in the link mean anything;
//    4. `card.schema == "popopx.business.card.v1"`, `card.card_type == "merchant_profile"`,
//       `card.merchant.service_id` and `card.merchant.fingerprint` equal the link's values;
//    5. the card's `signature` (base64url unpadded, 64 bytes) verifies under `service_public_key` over
//       the canonical JSON of the card **minus** the `signature` key.
//
//  Canonical JSON follows the suite's `commerce.ed25519.canonical_json` byte for byte:
//  `json.dumps(body, sort_keys=True, separators=(",", ":"), ensure_ascii=False)`. On this side that is
//  `JSONSerialization` with `[.sortedKeys, .withoutEscapingSlashes]` — `withoutEscapingSlashes` is not
//  optional, because card action endpoints contain `/`. Identity cards carry only strings, bools and
//  integers; no float formatting divergence can exist.
//
//  ### The nonce, and why it is stable per gateway + service
//  The suite derives the pairwise id as `HMAC(pairwise_key, merchant_id | client_nonce)`. Re-redeeming a
//  fresh token with the *same* nonce reconnects to the same relationship; a random nonce every time would
//  mint a new one and orphan the old consent. The nonce is therefore minted once and kept per
//  (gateway, service_id) in `UserDefaults`, matching the suite's `^[A-Za-z0-9_.:-]{8,128}$` pattern.
//
//  ### The gateway address
//  Nothing production is compiled in. The link may carry `gateway`/`host`; otherwise the user-configured
//  endpoint is used (`popopx.business.gateway` in UserDefaults, then `PopopxBusinessGatewayBaseURL` in
//  Info.plist). With neither, the join refuses with `.noGateway` instead of guessing an address.
//  Addresses are TLS-only; plain `http://` survives solely for loopback test gateways (`127.0.0.1`,
//  `localhost`), never for an arbitrary host.
//

import CryptoKit
import Darwin
import Foundation

// MARK: - Gateway endpoint

enum PopopxBusinessGateway {
    /// Suite v1.2.0 connection tokens all carry this prefix (`gateway/business/merchants.py`, `_TOKEN_PREFIX`).
    static let redeemTokenPrefix = "bct_"

    static let defaultsKey = "popopx.business.gateway"
    static let infoPlistKey = "PopopxBusinessGatewayBaseURL"

    /// The app-configured gateway: the UserDefaults override first, the Info.plist placeholder second.
    /// Both go through the same URL validation, so a malformed configuration is indistinguishable from
    /// an absent one — the join refuses rather than sending a token somewhere half-parsed.
    static func configured(defaults: UserDefaults = .standard, bundle: Bundle = .main) -> String? {
        if let raw = defaults.string(forKey: defaultsKey), let normalized = normalizedBaseURL(raw) {
            return normalized
        }
        if let raw = bundle.object(forInfoDictionaryKey: infoPlistKey) as? String,
           let normalized = normalizedBaseURL(raw) {
            return normalized
        }
        return nil
    }

    /// `https://host[:port][/path]`. Plain `http://` is accepted only for local-network gateways
    /// (loopback, RFC 1918 private IPv4, IPv6 ULA/link-local and `.local` names); every other cleartext
    /// host, scheme or hostless URL is refused. Credentials, query and fragment are refused — the base
    /// URL is concatenated with the redeem path, and anything that could change where that path lands
    /// must not survive. Trailing slashes are dropped.
    static func normalizedBaseURL(_ raw: String) -> String? {
        let text = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !text.isEmpty, text.count <= PopopxBusinessLimits.maximumGatewayCharacters else { return nil }
        guard let components = URLComponents(string: text),
              let scheme = components.scheme?.lowercased(),
              let host = components.host, !host.isEmpty,
              components.user == nil, components.password == nil,
              components.query == nil, components.fragment == nil
        else { return nil }
        // `URLComponents.host` keeps the brackets around an IPv6 literal; strip them for validation
        // and rebuild the authority in its bracketed form below.
        let bareHost = host.hasPrefix("[") && host.hasSuffix("]")
            ? String(host.dropFirst().dropLast())
            : host
        guard !bareHost.isEmpty,
              scheme == "https" || (scheme == "http" && isLocalNetworkHost(bareHost))
        else { return nil }
        var path = components.path
        while path.hasSuffix("/") { path.removeLast() }
        let hostPart = bareHost.contains(":") ? "[\(bareHost)]" : bareHost
        var rebuilt = "\(scheme)://\(hostPart)"
        if let port = components.port { rebuilt += ":\(port)" }
        rebuilt += path
        return rebuilt
    }

    /// The only hosts plain `http://` may name: local-network destinations and nothing else. Public IP
    /// literals and non-`.local` names are refused, so the allowance cannot be pointed at the internet.
    private static func isLocalNetworkHost(_ host: String) -> Bool {
        let lowered = host.lowercased()
        if lowered == "localhost" { return true }
        if lowered.hasSuffix(".local"), lowered.count > ".local".count,
           lowered.dropLast(".local".count).allSatisfy({ $0.isLetter || $0.isNumber || $0 == "-" || $0 == "." }) {
            return true
        }
        return isLoopbackOrPrivateIPv4(lowered) || isLocalIPv6(lowered)
    }

    private static func isLoopbackOrPrivateIPv4(_ host: String) -> Bool {
        var address = in_addr()
        guard inet_pton(AF_INET, host, &address) == 1 else { return false }
        let octets = withUnsafeBytes(of: address.s_addr) { Array($0) }
        // `s_addr` is network byte order; on little-endian hosts the bytes are already in wire order.
        let first = octets[0]
        let second = octets[1]
        switch first {
        case 10, 127:
            return true
        case 169:
            return second == 254
        case 172:
            return (16...31).contains(second)
        case 192:
            return second == 168
        default:
            return false
        }
    }

    private static func isLocalIPv6(_ host: String) -> Bool {
        var address = in6_addr()
        guard inet_pton(AF_INET6, host, &address) == 1 else { return false }
        let bytes = withUnsafeBytes(of: address) { Array($0) }
        guard bytes.count == 16 else { return false }
        if bytes[0...14].allSatisfy({ $0 == 0 }), bytes[15] == 1 { return true } // ::1
        if (bytes[0] & 0xFE) == 0xFC { return true } // fc00::/7 unique local
        if bytes[0] == 0xFE, (bytes[1] & 0xC0) == 0x80 { return true } // fe80::/10 link-local
        return false
    }

    static func redeemURL(base: String) -> URL? {
        URL(string: base + "/api/v1/business/connect/redeem")
    }
}

// MARK: - Transport seam

protocol PopopxBusinessHTTPTransport: Sendable {
    func post(url: URL, body: Data, timeout: TimeInterval) async throws -> (status: Int, data: Data)
}

struct PopopxBusinessURLSessionTransport: PopopxBusinessHTTPTransport {
    func post(url: URL, body: Data, timeout: TimeInterval) async throws -> (status: Int, data: Data) {
        var request = URLRequest(url: url, timeoutInterval: timeout)
        request.httpMethod = "POST"
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        request.httpBody = body
        let (data, response) = try await URLSession.shared.data(for: request)
        guard let http = response as? HTTPURLResponse else { throw URLError(.badServerResponse) }
        return (http.statusCode, data)
    }
}

// MARK: - Outcome

struct PopopxBusinessRedeemReceipt: Equatable, Sendable {
    let serviceId: String
    let displayName: String
    let operatorRaw: String
    /// The pinned fingerprint, normalized lowercase hex.
    let fingerprint: String
    let pairwiseConnectionID: String
    let sessionToken: String?
    let scopes: [String]
    /// The gateway base URL the redeem was actually sent to (carried by the link or configured).
    let gateway: String
    /// The merchant's Ed25519 public key (unpadded base64url of the 32 bytes), pinned by fingerprint.
    let servicePublicKey: String
    /// Identity-card facts for the desk/profile surface.
    let descriptionText: String?
    let industry: String?
    let certificationStatus: String?
    let identityCard: PopopxSuiteBusinessCard?

    init(
        serviceId: String,
        displayName: String,
        operatorRaw: String,
        fingerprint: String,
        pairwiseConnectionID: String,
        sessionToken: String?,
        scopes: [String],
        gateway: String,
        servicePublicKey: String = "",
        descriptionText: String? = nil,
        industry: String? = nil,
        certificationStatus: String? = nil,
        identityCard: PopopxSuiteBusinessCard? = nil
    ) {
        self.serviceId = serviceId
        self.displayName = displayName
        self.operatorRaw = operatorRaw
        self.fingerprint = fingerprint
        self.pairwiseConnectionID = pairwiseConnectionID
        self.sessionToken = sessionToken
        self.scopes = scopes
        self.gateway = gateway
        self.servicePublicKey = servicePublicKey
        self.descriptionText = descriptionText
        self.industry = industry
        self.certificationStatus = certificationStatus
        self.identityCard = identityCard
    }
}

enum PopopxBusinessRedeemFailure: Error, Equatable, Sendable {
    /// Neither the link nor the app configuration names a usable gateway.
    case noGateway
    /// The token is unknown, inactive, expired or already spent (`connection_token_invalid` family).
    case tokenInvalid
    /// The gateway answered `ok:false` with some other code, or a non-2xx status that is not a token error.
    case gatewayRejected(code: String?)
    /// Transport failure (no network, TLS, timeout) or a 5xx from the gateway.
    case gatewayUnavailable
    /// A 200 whose body is not the documented redeem envelope.
    case invalidResponse
    /// The card or key does not agree with the fingerprint pinned from the QR, or its signature is bad.
    /// Nothing may be stored when this is returned.
    case identityMismatch
}

// MARK: - Client

struct PopopxBusinessRedeemClient {
    static let shared = PopopxBusinessRedeemClient()

    var transport: PopopxBusinessHTTPTransport = PopopxBusinessURLSessionTransport()
    var defaults: UserDefaults = .standard
    /// The configured-endpoint resolution, injectable so tests never depend on the host app's defaults.
    var configuredGateway: () -> String? = { PopopxBusinessGateway.configured() }

    static let timeout: TimeInterval = 20

    /// Exchanges `link.redeemToken` for the merchant's verified identity. Returns the receipt the router
    /// stores, or a typed failure that maps 1:1 to one user-facing sentence.
    func redeem(
        link: PopopxServiceLink,
        gateway: String? = nil
    ) async -> Result<PopopxBusinessRedeemReceipt, PopopxBusinessRedeemFailure> {
        guard let token = link.redeemToken else { return .failure(.tokenInvalid) }
        guard let rawGateway = gateway ?? link.gateway ?? configuredGateway(),
              let base = PopopxBusinessGateway.normalizedBaseURL(rawGateway),
              let url = PopopxBusinessGateway.redeemURL(base: base)
        else { return .failure(.noGateway) }

        var body: Data
        do {
            body = try JSONSerialization.data(withJSONObject: [
                "token": token,
                "client_nonce": nonce(for: base, serviceId: link.serviceId),
            ])
        } catch {
            return .failure(.invalidResponse)
        }

        let status: Int
        let data: Data
        do {
            (status, data) = try await transport.post(url: url, body: body, timeout: Self.timeout)
        } catch {
            return .failure(.gatewayUnavailable)
        }

        guard let root = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else {
            return .failure(status >= 500 ? .gatewayUnavailable : .invalidResponse)
        }

        if (root["ok"] as? Bool) != true {
            return .failure(failure(for: root, status: status))
        }
        guard status == 200 else { return .failure(.gatewayUnavailable) }
        return verify(root: root, link: link, gateway: base)
    }

    // MARK: Failure mapping

    private static let tokenErrorCodes: Set<String> = [
        "connection_token_invalid",
        "connection_token_expired",
        "connection_token_used",
        "connection_revoked",
    ]

    private func failure(for root: [String: Any], status: Int) -> PopopxBusinessRedeemFailure {
        let code = root["error"] as? String
        if let code, Self.tokenErrorCodes.contains(code) { return .tokenInvalid }
        if status == 401 || status == 403 || status == 404 || status == 410 { return .tokenInvalid }
        if status >= 500 { return .gatewayUnavailable }
        return .gatewayRejected(code: code)
    }

    // MARK: Verification chain

    private func verify(
        root: [String: Any],
        link: PopopxServiceLink,
        gateway: String
    ) -> Result<PopopxBusinessRedeemReceipt, PopopxBusinessRedeemFailure> {
        guard let pairwise = root["pairwise_connection_id"] as? String,
              !pairwise.isEmpty, pairwise.count <= 128
        else { return .failure(.invalidResponse) }

        let sessionToken = (root["session_token"] as? String).flatMap { token -> String? in
            guard !token.isEmpty, token.count <= 512 else { return nil }
            return token
        }
        var scopes: [String] = []
        if let consent = root["consent"] as? [String: Any], let raw = consent["scopes"] as? [String] {
            scopes = Array(raw.prefix(PopopxBusinessLimits.maximumScopes)).filter { scope in
                !scope.isEmpty && scope.count <= 64
                    && scope.utf8.allSatisfy { $0 >= 0x20 && $0 <= 0x7E }
            }
        }

        guard let merchant = root["merchant"] as? [String: Any],
              let merchantService = merchant["service_id"] as? String,
              merchantService == link.serviceId,
              let publicKeyB64 = merchant["service_public_key"] as? String,
              let publicKey = PopopxBusinessSignature.decodeBase64URL(publicKeyB64),
              publicKey.count == 32
        else { return .failure(.identityMismatch) }
        // If the response repeats the fingerprint beside the key, it must agree too — a second copy of
        // the identity fact may never contradict the first.
        if let merchantFP = merchant["fingerprint"] as? String, merchantFP.lowercased() != link.fingerprint {
            return .failure(.identityMismatch)
        }

        let pinned = link.fingerprint.lowercased()
        let published = SHA256.hash(data: publicKey).map { String(format: "%02x", $0) }.joined()
        guard published == pinned else { return .failure(.identityMismatch) }

        guard let card = root["card"] as? [String: Any],
              card["schema"] as? String == PopopxBusinessSchema.identifier,
              card["card_type"] as? String == "merchant_profile",
              let cardId = card["card_id"] as? String,
              !cardId.isEmpty, cardId.count <= PopopxBusinessLimits.maximumCardIdCharacters,
              let cardMerchant = card["merchant"] as? [String: Any],
              cardMerchant["service_id"] as? String == link.serviceId,
              (cardMerchant["fingerprint"] as? String)?.lowercased() == pinned,
              let signatureB64 = card["signature"] as? String,
              let signature = PopopxBusinessSignature.decodeBase64URL(signatureB64),
              signature.count == 64,
              let canonical = Self.canonicalCardBytes(card),
              let key = try? Curve25519.Signing.PublicKey(rawRepresentation: publicKey),
              key.isValidSignature(signature, for: canonical)
        else { return .failure(.identityMismatch) }

        // The strict suite gate must agree with the legacy check above: shape, compliance and the full
        // Ed25519 signature under the pinned key. A card that only one reader accepts is refused.
        guard let cardData = try? JSONSerialization.data(withJSONObject: card),
              case let .success(identityCard) = PopopxSuiteBusinessCard.decode(
                  jsonData: cardData,
                  publicKeyBase64URL: publicKeyB64,
                  expectedFingerprint: pinned
              ),
              identityCard.merchant.serviceId == link.serviceId
        else { return .failure(.identityMismatch) }

        let displayName = Self.text(merchant["display_name"])
            ?? Self.text(cardMerchant["display_name"])
            ?? link.serviceId
        let operatorRaw = Self.text(merchant["operator"])
            ?? Self.text(cardMerchant["operator"])
            ?? ""

        return .success(PopopxBusinessRedeemReceipt(
            serviceId: link.serviceId,
            displayName: displayName,
            operatorRaw: operatorRaw,
            fingerprint: pinned,
            pairwiseConnectionID: pairwise,
            sessionToken: sessionToken,
            scopes: scopes,
            gateway: gateway,
            servicePublicKey: publicKeyB64,
            descriptionText: identityCard.descriptionText,
            industry: identityCard.industry,
            certificationStatus: identityCard.certificationStatus,
            identityCard: identityCard
        ))
    }

    private static func text(_ value: Any?) -> String? {
        guard let text = value as? String else { return nil }
        let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, trimmed.count <= PopopxBusinessLimits.maximumTitleCharacters else { return nil }
        return trimmed
    }

    /// The exact bytes the suite signs: canonical JSON of the card without its `signature` key.
    static func canonicalCardBytes(_ card: [String: Any]) -> Data? {
        var unsigned = card
        unsigned.removeValue(forKey: "signature")
        guard JSONSerialization.isValidJSONObject(unsigned) else { return nil }
        return try? JSONSerialization.data(
            withJSONObject: unsigned,
            options: [.sortedKeys, .withoutEscapingSlashes]
        )
    }

    // MARK: Nonce

    /// Stable per (gateway, service): the suite reconnects the same pairwise relationship on re-redeem
    /// exactly when the nonce repeats. The value is a lowercase UUID, which satisfies the suite's
    /// `^[A-Za-z0-9_.:-]{8,128}$` pattern.
    func nonce(for gateway: String, serviceId: String) -> String {
        let key = "popopx.business.redeemNonce.\(gateway)|\(serviceId)"
        if let existing = defaults.string(forKey: key), Self.isValidNonce(existing) {
            return existing
        }
        let fresh = UUID().uuidString.lowercased()
        defaults.set(fresh, forKey: key)
        return fresh
    }

    static func isValidNonce(_ value: String) -> Bool {
        let allowed = CharacterSet(charactersIn: "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789_.:-")
        guard (8...128).contains(value.count) else { return false }
        return value.unicodeScalars.allSatisfy(allowed.contains)
    }
}
