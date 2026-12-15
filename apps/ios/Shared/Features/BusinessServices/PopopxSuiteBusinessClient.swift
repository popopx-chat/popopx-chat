//
//  PopopxSuiteBusinessClient.swift
//  POPOPX (iOS)
//
//  The customer-side HTTP client for a connected service-suite merchant: public identity preview, the
//  card feeds (`/catalog`, `/orders`, …) and card actions. Every response card is verified against the
//  session's pinned key and fingerprint before it can reach a view; a refused card is counted, never
//  rendered. The transport is a protocol seam so the whole flow can be tested without a socket.
//

import CryptoKit
import Foundation

// MARK: - Transport seam

protocol PopopxSuiteHTTPTransport: Sendable {
    func request(
        method: String,
        url: URL,
        headers: [String: String],
        body: Data?,
        timeout: TimeInterval
    ) async throws -> (status: Int, data: Data)
}

struct PopopxSuiteURLSessionTransport: PopopxSuiteHTTPTransport {
    func request(
        method: String,
        url: URL,
        headers: [String: String],
        body: Data?,
        timeout: TimeInterval
    ) async throws -> (status: Int, data: Data) {
        var request = URLRequest(url: url, timeoutInterval: timeout)
        request.httpMethod = method
        for (name, value) in headers {
            request.setValue(value, forHTTPHeaderField: name)
        }
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        if body != nil {
            request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        }
        request.httpBody = body
        let (data, response) = try await URLSession.shared.data(for: request)
        guard let http = response as? HTTPURLResponse else { throw URLError(.badServerResponse) }
        return (http.statusCode, data)
    }
}

// MARK: - Public identity preview

struct PopopxBusinessIdentityPreview: Equatable, Sendable {
    let serviceId: String
    let serviceName: String
    let trustLevel: String
    let lifecycleState: String
    let publicKeyBase64URL: String
    let capabilities: [String]
}

enum PopopxBusinessIdentityPreviewParser {
    static func parse(
        data: Data,
        serviceId: String,
        fingerprint: String
    ) -> Result<PopopxBusinessIdentityPreview, PopopxBusinessRedeemFailure> {
        guard let root = try? JSONDecoder().decode(PopopxSuiteJSONValue.self, from: data),
              case let .object(object) = root,
              object["ok"]?.boolValue == true,
              case let .object(service)? = object["service"]
        else { return .failure(.invalidResponse) }
        guard service["service_id"]?.stringValue == serviceId,
              let publicKey = service["public_key"]?.stringValue,
              publicKey.count <= 88,
              let keyData = PopopxBusinessSignature.decodeBase64URL(publicKey),
              keyData.count == 32
        else { return .failure(.identityMismatch) }
        let pinned = fingerprint.lowercased()
        guard PopopxBusinessSignature.isHexFingerprint(pinned) else { return .failure(.identityMismatch) }
        let published = SHA256.hash(data: keyData).map { String(format: "%02x", $0) }.joined()
        guard published == pinned else { return .failure(.identityMismatch) }
        let name = sanitized(service["service_name"]?.stringValue, limit: 160) ?? serviceId
        // The suite publishes `trust_level`; a self-hosted node may sign the same fact as `trust_badge`.
        let trustLevel = sanitized(service["trust_level"]?.stringValue, limit: 64)
            ?? sanitized(service["trust_badge"]?.stringValue, limit: 64)
            ?? ""
        let lifecycleState = sanitized(service["lifecycle_state"]?.stringValue, limit: 64) ?? ""
        let capabilities = (service["capabilities"]?.arrayValue ?? [])
            .compactMap(\.stringValue)
            .filter { !$0.isEmpty && $0.count <= 64 && $0.unicodeScalars.allSatisfy { (0x21...0x7E).contains($0.value) } }
            .prefix(12)
        return .success(PopopxBusinessIdentityPreview(
            serviceId: serviceId,
            serviceName: name,
            trustLevel: trustLevel,
            lifecycleState: lifecycleState,
            publicKeyBase64URL: publicKey,
            capabilities: Array(capabilities)
        ))
    }

    private static func sanitized(_ value: String?, limit: Int) -> String? {
        guard let raw = value?.trimmingCharacters(in: .whitespacesAndNewlines),
              !raw.isEmpty, raw.count <= limit
        else { return nil }
        return raw
    }
}

// MARK: - Outcomes

struct PopopxSuiteCardSet: Equatable, Sendable {
    let cards: [PopopxSuiteBusinessCard]
    let videoCards: [PopopxSuiteBusinessCard]
    let refused: Int

    static let empty = PopopxSuiteCardSet(cards: [], videoCards: [], refused: 0)
}

struct PopopxSuiteActionResult: Equatable, Sendable {
    let card: PopopxSuiteBusinessCard?
    let cards: [PopopxSuiteBusinessCard]
    let videoCards: [PopopxSuiteBusinessCard]
    let message: String?
    let tree: PopopxSuiteJSONValue
}

enum PopopxSuiteClientError: Error, Equatable, Sendable {
    case missingSession
    case invalidEndpoint
    case invalidGateway
    case gatewayUnavailable
    case invalidResponse
    case unauthorized(code: String?)
    case gatewayRejected(code: String?, status: Int)
    case cardRefused(code: String)

    var code: String {
        switch self {
        case .missingSession: return "session_missing"
        case .invalidEndpoint: return "endpoint_refused"
        case .invalidGateway: return "no_gateway"
        case .gatewayUnavailable: return "network"
        case .invalidResponse: return "gateway_error"
        case let .unauthorized(code): return code ?? "unauthorized"
        case let .gatewayRejected(code, _): return code ?? "gateway_error"
        case let .cardRefused(code): return code
        }
    }

    var isUnauthorized: Bool {
        if case .unauthorized = self { return true }
        return false
    }
}

// MARK: - Client

struct PopopxSuiteBusinessClient: Sendable {
    static let shared = PopopxSuiteBusinessClient()

    var transport: PopopxSuiteHTTPTransport = PopopxSuiteURLSessionTransport()
    var timeout: TimeInterval = 20

    // MARK: Public preview

    func fetchIdentityPreview(
        serviceId: String,
        gateway: String,
        fingerprint: String
    ) async -> Result<PopopxBusinessIdentityPreview, PopopxBusinessRedeemFailure> {
        guard !serviceId.isEmpty, serviceId.count <= PopopxBusinessLimits.maximumServiceIdCharacters,
              let base = PopopxBusinessGateway.normalizedBaseURL(gateway),
              let encoded = serviceId.addingPercentEncoding(withAllowedCharacters: .urlPathAllowed),
              let url = URL(string: base + "/api/v1/suite/identity/services/" + encoded)
        else { return .failure(.invalidResponse) }
        let status: Int
        let data: Data
        do {
            (status, data) = try await transport.request(
                method: "GET", url: url, headers: [:], body: nil, timeout: timeout
            )
        } catch {
            return .failure(.gatewayUnavailable)
        }
        if status >= 500 { return .failure(.gatewayUnavailable) }
        if status != 200 {
            return .failure(.gatewayRejected(code: Self.errorCode(in: data)))
        }
        return PopopxBusinessIdentityPreviewParser.parse(
            data: data, serviceId: serviceId, fingerprint: fingerprint
        )
    }

    func fetchIdentityPreview(
        link: PopopxServiceLink,
        gateway: String? = nil
    ) async -> Result<PopopxBusinessIdentityPreview, PopopxBusinessRedeemFailure> {
        guard let rawGateway = gateway ?? link.gateway ?? PopopxBusinessGateway.configured() else {
            return .failure(.noGateway)
        }
        guard let base = PopopxBusinessGateway.normalizedBaseURL(rawGateway),
              let encoded = link.serviceId.addingPercentEncoding(withAllowedCharacters: .urlPathAllowed),
              let url = URL(string: base + "/api/v1/suite/identity/services/" + encoded)
        else { return .failure(.invalidResponse) }
        let status: Int
        let data: Data
        do {
            (status, data) = try await transport.request(
                method: "GET", url: url, headers: [:], body: nil, timeout: timeout
            )
        } catch {
            return .failure(.gatewayUnavailable)
        }
        if status >= 500 { return .failure(.gatewayUnavailable) }
        if status != 200 {
            return .failure(.gatewayRejected(code: Self.errorCode(in: data)))
        }
        return PopopxBusinessIdentityPreviewParser.parse(
            data: data, serviceId: link.serviceId, fingerprint: link.fingerprint
        )
    }

    // MARK: Card feeds

    func fetchCatalog(session: PopopxBusinessSession) async -> Result<PopopxSuiteCardSet, PopopxSuiteClientError> {
        await fetchCards(session: session, endpoint: "/api/v1/business/catalog", includeVideoCards: true)
    }

    func fetchOrders(session: PopopxBusinessSession) async -> Result<PopopxSuiteCardSet, PopopxSuiteClientError> {
        let result = await fetchCards(session: session, endpoint: "/api/v1/business/orders", includeVideoCards: false)
        // A direct self-hosted node serves video/catalog feeds only and answers /orders with 404 not_found.
        if case let .failure(error) = result,
           case let .gatewayRejected(code, status) = error,
           status == 404, code == "not_found" {
            return .success(.empty)
        }
        return result
    }

    func fetchCards(
        session: PopopxBusinessSession,
        endpoint: String,
        includeVideoCards: Bool
    ) async -> Result<PopopxSuiteCardSet, PopopxSuiteClientError> {
        guard PopopxSuiteBusinessCard.endpointAllowed(endpoint) else { return .failure(.invalidEndpoint) }
        let response: PopopxSuiteJSONValue
        switch await requestTree(session: session, method: "GET", endpoint: endpoint, queryItems: [], body: nil) {
        case let .success(tree): response = tree
        case let .failure(error): return .failure(error)
        }
        guard case let .object(root) = response else { return .failure(.invalidResponse) }
        var cards: [PopopxSuiteBusinessCard] = []
        var videoCards: [PopopxSuiteBusinessCard] = []
        var refused = 0
        for value in root["cards"]?.arrayValue ?? [] {
            switch verify(value: value, session: session) {
            case let .success(card): cards.append(card)
            case .failure: refused += 1
            }
        }
        if includeVideoCards {
            for value in root["video_cards"]?.arrayValue ?? [] {
                switch verify(value: value, session: session) {
                case let .success(card): videoCards.append(card)
                case .failure: refused += 1
                }
            }
        }
        return .success(PopopxSuiteCardSet(cards: cards, videoCards: videoCards, refused: refused))
    }

    func fetchMine(session: PopopxBusinessSession) async -> Result<PopopxSuiteJSONValue, PopopxSuiteClientError> {
        await requestTree(session: session, method: "GET", endpoint: "/api/v1/business/mine", queryItems: [], body: nil)
    }

    // MARK: Actions

    func perform(
        session: PopopxBusinessSession,
        endpoint: String,
        payload: PopopxSuiteJSONValue? = nil,
        queryItems: [URLQueryItem] = []
    ) async -> Result<PopopxSuiteActionResult, PopopxSuiteClientError> {
        guard PopopxSuiteBusinessCard.endpointAllowed(endpoint) else { return .failure(.invalidEndpoint) }
        let method = payload == nil ? "GET" : "POST"
        let body: Data?
        if let payload {
            guard JSONSerialization.isValidJSONObject(payload.foundationObject),
                  let encoded = try? JSONSerialization.data(withJSONObject: payload.foundationObject)
            else { return .failure(.invalidResponse) }
            body = encoded
        } else {
            body = nil
        }
        let tree: PopopxSuiteJSONValue
        switch await requestTree(
            session: session, method: method, endpoint: endpoint, queryItems: queryItems, body: body
        ) {
        case let .success(value): tree = value
        case let .failure(error): return .failure(error)
        }
        guard case let .object(root) = tree else { return .failure(.invalidResponse) }
        var replyCard: PopopxSuiteBusinessCard?
        if let cardValue = root["card"], cardValue != .null {
            switch verify(value: cardValue, session: session) {
            case let .success(card): replyCard = card
            case let .failure(error): return .failure(error)
            }
        }
        var resultCards: [PopopxSuiteBusinessCard] = []
        for value in root["cards"]?.arrayValue ?? [] {
            switch verify(value: value, session: session) {
            case let .success(card): resultCards.append(card)
            case let .failure(error): return .failure(error)
            }
        }
        var resultVideoCards: [PopopxSuiteBusinessCard] = []
        for value in root["video_cards"]?.arrayValue ?? [] {
            switch verify(value: value, session: session) {
            case let .success(card): resultVideoCards.append(card)
            case let .failure(error): return .failure(error)
            }
        }
        let message = root["message"]?.stringValue
        return .success(PopopxSuiteActionResult(
            card: replyCard, cards: resultCards, videoCards: resultVideoCards, message: message, tree: tree
        ))
    }

    func disconnect(
        session: PopopxBusinessSession
    ) async -> Result<PopopxSuiteJSONValue, PopopxSuiteClientError> {
        switch await perform(
            session: session,
            endpoint: "/api/v1/business/connect/disconnect",
            payload: .object(["reason": .string("user_initiated")])
        ) {
        case let .success(result): return .success(result.tree)
        case let .failure(error): return .failure(error)
        }
    }

    // MARK: Wire helpers

    private struct RequestContext {
        let base: String
        let headers: [String: String]
    }

    private static func context(for session: PopopxBusinessSession) -> Result<RequestContext, PopopxSuiteClientError> {
        guard let rawGateway = session.gateway,
              let base = PopopxBusinessGateway.normalizedBaseURL(rawGateway)
        else { return .failure(.invalidGateway) }
        guard let token = session.sessionToken, !token.isEmpty, token.count <= 512,
              !session.pairwiseConnectionID.isEmpty, session.pairwiseConnectionID.count <= 128,
              !session.serviceId.isEmpty
        else { return .failure(.missingSession) }
        let headers = [
            "X-Business-Pairwise": session.pairwiseConnectionID,
            "X-Business-Session": token,
            "X-Business-Merchant": session.serviceId,
        ]
        return .success(RequestContext(base: base, headers: headers))
    }

    private func requestTree(
        session: PopopxBusinessSession,
        method: String,
        endpoint: String,
        queryItems: [URLQueryItem],
        body: Data?
    ) async -> Result<PopopxSuiteJSONValue, PopopxSuiteClientError> {
        guard PopopxSuiteBusinessCard.endpointAllowed(endpoint) else { return .failure(.invalidEndpoint) }
        let context: RequestContext
        switch Self.context(for: session) {
        case let .success(value): context = value
        case let .failure(error): return .failure(error)
        }
        guard var components = URLComponents(string: context.base + endpoint) else {
            return .failure(.invalidGateway)
        }
        if !queryItems.isEmpty {
            components.queryItems = (components.queryItems ?? []) + queryItems
        }
        guard let url = components.url else { return .failure(.invalidGateway) }

        let status: Int
        let data: Data
        do {
            (status, data) = try await transport.request(
                method: method, url: url, headers: context.headers, body: body, timeout: timeout
            )
        } catch {
            return .failure(.gatewayUnavailable)
        }
        if data.count > PopopxSuiteLimits.maximumResponseCharacters {
            return .failure(.invalidResponse)
        }
        if status >= 500 { return .failure(.gatewayUnavailable) }

        guard let parsed = try? JSONDecoder().decode(PopopxSuiteJSONValue.self, from: data),
              case let .object(root) = parsed
        else { return .failure(status >= 200 && status < 300 ? .invalidResponse : .gatewayRejected(code: nil, status: status)) }

        let ok = root["ok"]?.boolValue
        let code = root["error"]?.stringValue
        if status == 401 || status == 403 {
            return .failure(.unauthorized(code: code))
        }
        if !(200...299).contains(status) || ok == false {
            return .failure(.gatewayRejected(code: code, status: status))
        }
        return .success(parsed)
    }

    private func verify(
        value: PopopxSuiteJSONValue,
        session: PopopxBusinessSession
    ) -> Result<PopopxSuiteBusinessCard, PopopxSuiteClientError> {
        guard let publicKey = session.servicePublicKey, !publicKey.isEmpty else {
            return .failure(.missingSession)
        }
        let data: Data
        switch value {
        case let .string(text):
            data = Data(text.utf8)
        default:
            guard JSONSerialization.isValidJSONObject(value.foundationObject),
                  let encoded = try? JSONSerialization.data(withJSONObject: value.foundationObject)
            else { return .failure(.cardRefused(code: "card_unparseable")) }
            data = encoded
        }
        switch PopopxSuiteBusinessCard.decode(
            jsonData: data,
            publicKeyBase64URL: publicKey,
            expectedFingerprint: session.fingerprint
        ) {
        case let .success(card):
            guard card.merchant.serviceId == session.serviceId else {
                return .failure(.cardRefused(code: "card_service_mismatch"))
            }
            return .success(card)
        case let .failure(refusal):
            return .failure(.cardRefused(code: refusal.code))
        }
    }

    private static func errorCode(in data: Data) -> String? {
        guard let root = try? JSONDecoder().decode(PopopxSuiteJSONValue.self, from: data),
              case let .object(object) = root
        else { return nil }
        guard let code = object["error"]?.stringValue, !code.isEmpty, code.count <= 64 else { return nil }
        return code
    }
}
