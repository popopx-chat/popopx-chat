//
//  PopopxHardwareProvisioning.swift
//  PopopxMeshKit
//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//
//  PPV1 SMP/XFTP provisioning payload and URI mapping helpers.
//

import CryptoKit
import Foundation

public struct PopopxHardwareSMPConfig: Equatable, Sendable {
    public static let hostMaxBytes = 128
    public static let relayMaxBytes = 512
    public static let queueMaxBytes = 512
    public static let recipientFingerprintMaxBytes = 64
    public static let keyByteCount = 32

    public var port: UInt16
    public var host: String
    public var relayAddress: String
    public var queueID: String
    public var recipientFingerprint: String
    public var recipientKey: Data

    public init(
        port: UInt16,
        host: String,
        relayAddress: String,
        queueID: String,
        recipientFingerprint: String,
        recipientKey: Data
    ) {
        self.port = port
        self.host = host
        self.relayAddress = relayAddress
        self.queueID = queueID
        self.recipientFingerprint = recipientFingerprint
        self.recipientKey = recipientKey
    }

    var isValid: Bool {
        let hostBytes = Data(host.utf8)
        let relayBytes = Data(relayAddress.utf8)
        let queueBytes = Data(queueID.utf8)
        let fingerprintBytes = Data(recipientFingerprint.utf8)
        return !hostBytes.isEmpty
            && hostBytes.count <= Self.hostMaxBytes
            && !hostBytes.contains(0)
            && !relayBytes.isEmpty
            && relayBytes.count <= Self.relayMaxBytes
            && !relayBytes.contains(0)
            && queueBytes.count <= Self.queueMaxBytes
            && !queueBytes.contains(0)
            && fingerprintBytes.count <= Self.recipientFingerprintMaxBytes
            && !fingerprintBytes.contains(0)
            && recipientKey.count == Self.keyByteCount
            && !PopopxHardwareCodec.isZero(recipientKey)
    }
}

public struct PopopxHardwareXFTPConfig: Equatable, Sendable {
    public static let relayMaxBytes = 512
    public static let queueMaxBytes = 512
    public static let keyByteCount = 32

    public var relayAddress: String
    public var queueID: String
    public var recipientKey: Data

    public init(relayAddress: String, queueID: String, recipientKey: Data) {
        self.relayAddress = relayAddress
        self.queueID = queueID
        self.recipientKey = recipientKey
    }

    var isValid: Bool {
        let relayBytes = Data(relayAddress.utf8)
        let queueBytes = Data(queueID.utf8)
        return !relayBytes.isEmpty
            && relayBytes.count <= Self.relayMaxBytes
            && !relayBytes.contains(0)
            && queueBytes.count <= Self.queueMaxBytes
            && !queueBytes.contains(0)
            && recipientKey.count == Self.keyByteCount
            && !PopopxHardwareCodec.isZero(recipientKey)
    }
}

public struct PopopxHardwareProvision: Equatable, Sendable {
    public static let magic = "PPV1"
    public static let version: UInt8 = 1
    public static let maxPacketBytes = 2400
    private static let smpFlag: UInt8 = 0x01
    private static let xftpFlag: UInt8 = 0x02

    public var smp: PopopxHardwareSMPConfig?
    public var xftp: PopopxHardwareXFTPConfig?

    public init(smp: PopopxHardwareSMPConfig? = nil, xftp: PopopxHardwareXFTPConfig? = nil) {
        self.smp = smp
        self.xftp = xftp
    }

    public func encoded() throws -> Data {
        guard smp != nil || xftp != nil else { throw PopopxHardwareError.format }
        var flags: UInt8 = 0
        if let smp {
            guard smp.isValid else { throw PopopxHardwareError.format }
            flags |= Self.smpFlag
        }
        if let xftp {
            guard xftp.isValid else { throw PopopxHardwareError.format }
            flags |= Self.xftpFlag
        }
        var writer = PopopxHardwareWriter()
        writer.appendRaw(Array(Self.magic.utf8))
        writer.append(Self.version)
        writer.append(flags)
        if let smp {
            writer.appendUInt16(smp.port)
            try writer.appendCString(smp.host, maxBytes: PopopxHardwareSMPConfig.hostMaxBytes)
            try writer.appendCString(
                smp.relayAddress,
                maxBytes: PopopxHardwareSMPConfig.relayMaxBytes
            )
            try writer.appendCString(
                smp.queueID,
                maxBytes: PopopxHardwareSMPConfig.queueMaxBytes
            )
            try writer.appendCString(
                smp.recipientFingerprint,
                maxBytes: PopopxHardwareSMPConfig.recipientFingerprintMaxBytes
            )
            writer.append(smp.recipientKey)
        }
        if let xftp {
            try writer.appendCString(
                xftp.relayAddress,
                maxBytes: PopopxHardwareXFTPConfig.relayMaxBytes
            )
            try writer.appendCString(
                xftp.queueID,
                maxBytes: PopopxHardwareXFTPConfig.queueMaxBytes
            )
            writer.append(xftp.recipientKey)
        }
        guard writer.data.count <= Self.maxPacketBytes else {
            throw PopopxHardwareError.buffer
        }
        return writer.data
    }

    public init(decoding data: Data) throws {
        let bytes = [UInt8](data)
        guard bytes.count >= 6, bytes.count <= Self.maxPacketBytes else {
            throw PopopxHardwareError.format
        }
        var reader = PopopxHardwareReader(data)
        guard let magic = reader.readBytes(4),
              magic == Data(Self.magic.utf8),
              let version = reader.readByte(),
              let flags = reader.readByte(),
              version == Self.version,
              flags != 0,
              flags & ~(Self.smpFlag | Self.xftpFlag) == 0
        else {
            throw PopopxHardwareError.format
        }
        var smp: PopopxHardwareSMPConfig?
        var xftp: PopopxHardwareXFTPConfig?
        if flags & Self.smpFlag != 0 {
            guard let port = reader.readUInt16(),
                  let host = reader.readCString(maxBytes: PopopxHardwareSMPConfig.hostMaxBytes),
                  let relay = reader.readCString(maxBytes: PopopxHardwareSMPConfig.relayMaxBytes),
                  let queue = reader.readCString(maxBytes: PopopxHardwareSMPConfig.queueMaxBytes),
                  let fingerprint = reader.readCString(
                      maxBytes: PopopxHardwareSMPConfig.recipientFingerprintMaxBytes
                  ),
                  let key = reader.readBytes(PopopxHardwareSMPConfig.keyByteCount)
            else {
                throw PopopxHardwareError.format
            }
            let config = PopopxHardwareSMPConfig(
                port: port,
                host: host,
                relayAddress: relay,
                queueID: queue,
                recipientFingerprint: fingerprint,
                recipientKey: key
            )
            guard !host.isEmpty, !relay.isEmpty,
                  key.count == PopopxHardwareSMPConfig.keyByteCount,
                  !PopopxHardwareCodec.isZero(key)
            else {
                throw PopopxHardwareError.format
            }
            smp = config
        }
        if flags & Self.xftpFlag != 0 {
            guard let relay = reader.readCString(maxBytes: PopopxHardwareXFTPConfig.relayMaxBytes),
                  let queue = reader.readCString(maxBytes: PopopxHardwareXFTPConfig.queueMaxBytes),
                  let key = reader.readBytes(PopopxHardwareXFTPConfig.keyByteCount)
            else {
                throw PopopxHardwareError.format
            }
            let config = PopopxHardwareXFTPConfig(
                relayAddress: relay,
                queueID: queue,
                recipientKey: key
            )
            guard !relay.isEmpty,
                  key.count == PopopxHardwareXFTPConfig.keyByteCount,
                  !PopopxHardwareCodec.isZero(key)
            else {
                throw PopopxHardwareError.format
            }
            xftp = config
        }
        guard reader.remaining == 0 else {
            throw PopopxHardwareError.format
        }
        self.smp = smp
        self.xftp = xftp
    }
}

// MARK: - Relay URI mapping

public struct PopopxHardwareRelayEndpoint: Equatable, Hashable, Sendable {
    public enum Kind: String, Codable, Sendable {
        case smp
        case xftp
    }

    public let kind: Kind
    public let relayAddress: String
    public let host: String
    public let port: UInt16
    public let queueID: String
    public let identity: String?

    public var id: String {
        "\(kind.rawValue)|\(relayAddress)|\(queueID)"
    }
}

public enum PopopxHardwareProvisionMapping {
    public static let defaultPort: UInt16 = 443

    /// Extracts the percent-decoded `smp=` or `xftp=` parameter from an address/contact link.
    public static func addressParameter(
        named name: String,
        fromContactLink rawLink: String
    ) -> String? {
        let link = rawLink.trimmingCharacters(in: .whitespacesAndNewlines)
        let marker = name + "="
        guard let markerRange = link.range(of: marker) else { return nil }
        let remainder = link[markerRange.upperBound...]
        let end = remainder.firstIndex(where: { $0 == "&" || $0 == "#" }) ?? remainder.endIndex
        let encoded = String(remainder[..<end])
        guard let decoded = encoded.removingPercentEncoding?
            .trimmingCharacters(in: .whitespacesAndNewlines),
              !decoded.isEmpty
        else {
            return nil
        }
        return decoded
    }

    public static func parseEndpoint(
        _ rawAddress: String,
        expectedKind: PopopxHardwareRelayEndpoint.Kind? = nil,
        defaultPort: UInt16 = defaultPort
    ) -> PopopxHardwareRelayEndpoint? {
        guard let endpoint = parseBaseEndpoint(
            rawAddress,
            expectedKind: expectedKind,
            defaultPort: defaultPort
        ) else {
            return nil
        }
        if endpoint.kind == .smp, endpoint.queueID.isEmpty { return nil }
        return endpoint
    }

    public static func parseBaseEndpoint(
        _ rawAddress: String,
        expectedKind: PopopxHardwareRelayEndpoint.Kind? = nil,
        defaultPort: UInt16 = defaultPort
    ) -> PopopxHardwareRelayEndpoint? {
        let trimmed = rawAddress.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty,
              !trimmed.contains("\0"),
              Data(trimmed.utf8).count <= PopopxHardwareSMPConfig.relayMaxBytes
        else {
            return nil
        }
        let kind: PopopxHardwareRelayEndpoint.Kind
        let scheme: String
        if trimmed.hasPrefix("smp://") {
            kind = .smp
            scheme = "smp://"
        } else if trimmed.hasPrefix("xftp://") {
            kind = .xftp
            scheme = "xftp://"
        } else {
            return nil
        }
        if let expectedKind, expectedKind != kind { return nil }
        guard let parsed = parseAuthorityAndPath(trimmed, scheme: scheme, defaultPort: defaultPort)
        else {
            return nil
        }
        guard Data(parsed.host.utf8).count <= PopopxHardwareSMPConfig.hostMaxBytes else {
            return nil
        }
        return PopopxHardwareRelayEndpoint(
            kind: kind,
            relayAddress: trimmed,
            host: parsed.host,
            port: parsed.port,
            queueID: parsed.queueID,
            identity: parsed.identity
        )
    }

    public static func isValidFullRelayAddress(
        _ rawAddress: String,
        expectedKind: PopopxHardwareRelayEndpoint.Kind? = nil
    ) -> Bool {
        let trimmed = rawAddress.trimmingCharacters(in: .whitespacesAndNewlines)
        guard trimmed == rawAddress,
              !trimmed.isEmpty,
              !trimmed.contains("\0"),
              !trimmed.contains("?"),
              !trimmed.contains("#"),
              Data(trimmed.utf8).count <= PopopxHardwareSMPConfig.relayMaxBytes
        else {
            return false
        }
        let kind: PopopxHardwareRelayEndpoint.Kind
        let scheme: String
        if trimmed.hasPrefix("smp://") {
            kind = .smp
            scheme = "smp://"
        } else if trimmed.hasPrefix("xftp://") {
            kind = .xftp
            scheme = "xftp://"
        } else {
            return false
        }
        if let expectedKind, expectedKind != kind { return false }
        let afterScheme = trimmed.dropFirst(scheme.count)
        let components = afterScheme.split(separator: "/", omittingEmptySubsequences: false)
        guard components.count == 2 else { return false }
        let authority = String(components[0])
        let queueID = String(components[1])
        guard authorityContainsExplicitPort(authority),
              isValidStrictQueue(queueID),
              let endpoint = parseEndpoint(trimmed, expectedKind: kind),
              let identity = endpoint.identity,
              isValidRelayIdentity(identity),
              endpoint.queueID == queueID
        else {
            return false
        }
        return true
    }

    public static func canonicalRelayAddress(
        from base: PopopxHardwareRelayEndpoint,
        queueID: String
    ) -> String? {
        guard !base.relayAddress.contains("?"),
              !base.relayAddress.contains("#"),
              let identity = base.identity,
              isValidRelayIdentity(identity),
              let host = canonicalStrictHost(base.host),
              base.port > 0,
              isValidStrictQueue(queueID)
        else {
            return nil
        }
        let renderedHost = host.contains(":") ? "[\(host)]" : host
        let candidate = "\(base.kind.rawValue)://\(identity)@\(renderedHost):\(base.port)/\(queueID)"
        guard Data(candidate.utf8).count <= PopopxHardwareSMPConfig.relayMaxBytes,
              isValidFullRelayAddress(candidate, expectedKind: base.kind),
              let parsed = parseEndpoint(candidate, expectedKind: base.kind),
              parsed.identity == identity,
              parsed.host == host,
              parsed.port == base.port,
              parsed.queueID == queueID
        else {
            return nil
        }
        return candidate
    }

    public static func bootstrapRelayBase(fromOfficialLink rawLink: String) -> String? {
        let link = rawLink.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !link.isEmpty,
              !link.contains("\0"),
              !link.contains("$("),
              Data(link.utf8).count <= 1024,
              link.hasPrefix("https://")
        else {
            return nil
        }
        let afterScheme = link.dropFirst("https://".count)
        guard let hashIndex = afterScheme.firstIndex(of: "#") else { return nil }
        let beforeHash = afterScheme[..<hashIndex]
        let fragment = String(afterScheme[afterScheme.index(after: hashIndex)...])
        guard let slashIndex = beforeHash.firstIndex(of: "/") else { return nil }
        let host = String(beforeHash[..<slashIndex]).lowercased()
        var route = String(beforeHash[beforeHash.index(after: slashIndex)...])
        if route.hasSuffix("/") { route.removeLast() }
        guard isValidBootstrapHost(host),
              route.count == 1,
              let routeScalar = route.unicodeScalars.first,
              isASCIIAlpha(routeScalar.value)
        else {
            return nil
        }
        guard let queryIndex = fragment.firstIndex(of: "?") else { return nil }
        let fragmentID = String(fragment[..<queryIndex])
        let query = String(fragment[fragment.index(after: queryIndex)...])
        guard isValidBootstrapFragmentID(fragmentID),
              query.unicodeScalars.allSatisfy({ scalar in
                  isASCIIAlpha(scalar.value) || isASCIIDigit(scalar.value)
                      || scalar == "_" || scalar == "=" || scalar == "."
                      || scalar == "&" || scalar == "%" || scalar == "-"
              })
        else {
            return nil
        }
        let params = query.split(separator: "&", omittingEmptySubsequences: true).compactMap { pair -> (String, String)? in
            let parts = pair.split(separator: "=", maxSplits: 1, omittingEmptySubsequences: false)
            guard parts.count == 2 else { return nil }
            return (String(parts[0]), String(parts[1]))
        }
        guard let rawKey = params.first(where: { $0.0 == "c" })?.1 else { return nil }
        let identity: String
        if rawKey.count == 43, isURLSafeKey(rawKey) {
            identity = rawKey + "="
        } else if rawKey.count == 44, rawKey.hasSuffix("="), isURLSafeKey(String(rawKey.dropLast())) {
            identity = rawKey
        } else {
            return nil
        }
        var port: UInt16 = defaultPort
        if let rawPort = params.first(where: { $0.0 == "p" })?.1,
           let parsedPort = UInt16(rawPort),
           parsedPort > 0 {
            port = parsedPort
        }
        return "smp://\(identity)@\(host):\(port)"
    }

    public static func nodeRecipientFingerprint(nodeID: String) -> String {
        let normalized = nodeID.trimmingCharacters(in: .whitespacesAndNewlines)
        let digest = SHA256.hash(data: Data(normalized.utf8))
        return PopopxHardwareCodec.hex(Data(digest.prefix(16)))
    }

    public static func fingerprint(queueID: String) -> String {
        let bytes = Data(queueID.utf8)
        if !bytes.isEmpty, bytes.count <= PopopxHardwareSMPConfig.recipientFingerprintMaxBytes {
            return queueID
        }
        let digest = SHA256.hash(data: bytes)
        return PopopxHardwareCodec.hex(Data(digest.prefix(16)))
    }

    public static func smpConfig(
        from endpoint: PopopxHardwareRelayEndpoint,
        recipientKey: Data
    ) throws -> PopopxHardwareSMPConfig {
        try smpConfig(
            from: endpoint,
            recipientKey: recipientKey,
            recipientFingerprint: fingerprint(queueID: endpoint.queueID)
        )
    }

    public static func smpConfig(
        from endpoint: PopopxHardwareRelayEndpoint,
        recipientKey: Data,
        recipientFingerprint: String
    ) throws -> PopopxHardwareSMPConfig {
        guard endpoint.kind == .smp, !endpoint.queueID.isEmpty else {
            throw PopopxHardwareError.format
        }
        let fpBytes = Data(recipientFingerprint.utf8)
        guard !fpBytes.isEmpty,
              fpBytes.count <= PopopxHardwareSMPConfig.recipientFingerprintMaxBytes,
              !fpBytes.contains(0)
        else {
            throw PopopxHardwareError.format
        }
        let config = PopopxHardwareSMPConfig(
            port: endpoint.port,
            host: endpoint.host,
            relayAddress: endpoint.relayAddress,
            queueID: endpoint.queueID,
            recipientFingerprint: recipientFingerprint,
            recipientKey: recipientKey
        )
        guard config.isValid else { throw PopopxHardwareError.format }
        return config
    }

    public static func xftpConfig(
        from endpoint: PopopxHardwareRelayEndpoint,
        recipientKey: Data
    ) throws -> PopopxHardwareXFTPConfig {
        guard endpoint.kind == .xftp else { throw PopopxHardwareError.format }
        let config = PopopxHardwareXFTPConfig(
            relayAddress: endpoint.relayAddress,
            queueID: endpoint.queueID,
            recipientKey: recipientKey
        )
        guard config.isValid else { throw PopopxHardwareError.format }
        return config
    }

    public static func smpConfig(
        fromContactLink rawLink: String,
        recipientKey: Data,
        recipientFingerprint: String
    ) throws -> PopopxHardwareSMPConfig? {
        guard let address = addressParameter(named: "smp", fromContactLink: rawLink),
              let endpoint = parseEndpoint(address, expectedKind: .smp),
              !endpoint.queueID.isEmpty
        else {
            return nil
        }
        return try smpConfig(
            from: endpoint,
            recipientKey: recipientKey,
            recipientFingerprint: recipientFingerprint
        )
    }

    public static func smpConfig(
        fromContactLink rawLink: String,
        recipientKey: Data
    ) throws -> PopopxHardwareSMPConfig? {
        guard let address = addressParameter(named: "smp", fromContactLink: rawLink),
              let endpoint = parseEndpoint(address, expectedKind: .smp),
              !endpoint.queueID.isEmpty
        else {
            return nil
        }
        return try smpConfig(from: endpoint, recipientKey: recipientKey)
    }

    public static func xftpConfig(
        fromContactLink rawLink: String,
        recipientKey: Data
    ) throws -> PopopxHardwareXFTPConfig? {
        guard let address = addressParameter(named: "xftp", fromContactLink: rawLink),
              let endpoint = parseEndpoint(address, expectedKind: .xftp)
        else {
            return nil
        }
        return try xftpConfig(from: endpoint, recipientKey: recipientKey)
    }

    public static func provision(
        fromContactLink rawLink: String,
        recipientKey: Data,
        recipientFingerprint: String
    ) throws -> PopopxHardwareProvision? {
        let smp = try smpConfig(
            fromContactLink: rawLink,
            recipientKey: recipientKey,
            recipientFingerprint: recipientFingerprint
        )
        let xftp = try xftpConfig(fromContactLink: rawLink, recipientKey: recipientKey)
        guard smp != nil || xftp != nil else { return nil }
        return PopopxHardwareProvision(smp: smp, xftp: xftp)
    }

    private static func parseAuthorityAndPath(
        _ raw: String,
        scheme: String,
        defaultPort: UInt16
    ) -> (identity: String?, host: String, port: UInt16, queueID: String)? {
        let afterScheme = raw.dropFirst(scheme.count)
        let endOfAuthority = afterScheme.firstIndex(where: { $0 == "/" || $0 == "?" || $0 == "#" })
            ?? afterScheme.endIndex
        let authority = String(afterScheme[..<endOfAuthority])
        guard !authority.isEmpty else { return nil }
        let identity: String?
        let hostPort: String
        if let at = authority.lastIndex(of: "@") {
            let rawIdentity = String(authority[..<at])
            guard isValidRelayIdentity(rawIdentity) else { return nil }
            identity = rawIdentity
            hostPort = String(authority[authority.index(after: at)...])
        } else {
            identity = nil
            hostPort = authority
        }
        guard !hostPort.isEmpty else { return nil }
        let host: String
        let port: UInt16
        if hostPort.hasPrefix("[") {
            guard let close = hostPort.firstIndex(of: "]") else { return nil }
            let inside = String(hostPort[hostPort.index(after: hostPort.startIndex)..<close])
            guard !inside.isEmpty else { return nil }
            host = inside
            let rest = hostPort[hostPort.index(after: close)...]
            if rest.isEmpty {
                port = defaultPort
            } else {
                guard rest.hasPrefix(":"),
                      let parsed = UInt16(rest.dropFirst()),
                      parsed > 0
                else {
                    return nil
                }
                port = parsed
            }
        } else {
            let parts = hostPort.split(separator: ":", omittingEmptySubsequences: false)
            guard parts.count == 1 || parts.count == 2 else { return nil }
            host = String(parts[0])
            if parts.count == 2 {
                guard let parsed = UInt16(parts[1]), parsed > 0 else { return nil }
                port = parsed
            } else {
                port = defaultPort
            }
        }
        guard !host.isEmpty, !host.contains(where: \.isWhitespace) else { return nil }
        let withoutFragment = raw.split(separator: "#", maxSplits: 1, omittingEmptySubsequences: false)[0]
        let withoutQuery = withoutFragment.split(
            separator: "?",
            maxSplits: 1,
            omittingEmptySubsequences: false
        )[0]
        var queueID = ""
        if let schemeRange = withoutQuery.range(of: scheme),
           let slash = withoutQuery[schemeRange.upperBound...].firstIndex(of: "/") {
            let path = withoutQuery[withoutQuery.index(after: slash)...]
            if let last = path.split(separator: "/").last {
                let decoded = String(last).removingPercentEncoding?
                    .trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
                queueID = decoded
            }
        }
        guard Data(queueID.utf8).count <= PopopxHardwareSMPConfig.queueMaxBytes,
              !queueID.contains("\0")
        else {
            return nil
        }
        return (identity, host, port, queueID)
    }

    private static func isValidRelayIdentity(_ raw: String) -> Bool {
        let bytes = Data(raw.utf8)
        guard !bytes.isEmpty,
              bytes.count <= PopopxHardwareSMPConfig.hostMaxBytes,
              !bytes.contains(0)
        else {
            return false
        }
        return raw.unicodeScalars.allSatisfy { scalar in
            isASCIIAlpha(scalar.value) || isASCIIDigit(scalar.value)
                || scalar == "-" || scalar == "." || scalar == "_" || scalar == "~"
                || scalar == "%" || scalar == "!" || scalar == "$" || scalar == "&"
                || scalar == "'" || scalar == "(" || scalar == ")" || scalar == "*"
                || scalar == "+" || scalar == "," || scalar == ";" || scalar == "="
        }
    }

    private static func isValidStrictQueue(_ queue: String) -> Bool {
        let bytes = Data(queue.utf8)
        guard !bytes.isEmpty,
              bytes.count <= PopopxHardwareSMPConfig.queueMaxBytes,
              !bytes.contains(0)
        else {
            return false
        }
        return queue.unicodeScalars.allSatisfy { scalar in
            isASCIIAlpha(scalar.value) || isASCIIDigit(scalar.value)
                || scalar == "-" || scalar == "." || scalar == "_" || scalar == "~"
                || scalar == "=" || scalar == "+"
        }
    }

    private static func canonicalStrictHost(_ raw: String) -> String? {
        let host = raw.lowercased()
        let bytes = Data(host.utf8)
        guard !bytes.isEmpty,
              bytes.count <= PopopxHardwareSMPConfig.hostMaxBytes,
              !bytes.contains(0)
        else {
            return nil
        }
        if host.contains(":") {
            let valid = host.unicodeScalars.allSatisfy { scalar in
                isHexDigit(scalar.value) || scalar == ":" || scalar == "."
            }
            return valid ? host : nil
        }
        let valid = host.unicodeScalars.allSatisfy { scalar in
            isASCIIAlpha(scalar.value) || isASCIIDigit(scalar.value)
                || scalar == "-" || scalar == "."
        }
        return valid ? host : nil
    }

    private static func authorityContainsExplicitPort(_ authority: String) -> Bool {
        guard let at = authority.lastIndex(of: "@") else { return false }
        let hostPort = authority[authority.index(after: at)...]
        if hostPort.hasPrefix("[") {
            guard let close = hostPort.firstIndex(of: "]") else { return false }
            let rest = hostPort[hostPort.index(after: close)...]
            return rest.hasPrefix(":") && rest.count > 1
        }
        guard let colon = hostPort.lastIndex(of: ":") else { return false }
        let hostPart = hostPort[..<colon]
        let portPart = hostPort[hostPort.index(after: colon)...]
        return !hostPart.isEmpty && !portPart.isEmpty && portPart.allSatisfy(\.isNumber)
    }

    private static func isValidBootstrapHost(_ host: String) -> Bool {
        let bytes = Data(host.utf8)
        guard !bytes.isEmpty,
              bytes.count <= PopopxHardwareSMPConfig.hostMaxBytes,
              !bytes.contains(0)
        else {
            return false
        }
        let validChars = host.unicodeScalars.allSatisfy { scalar in
            isASCIIAlpha(scalar.value) || isASCIIDigit(scalar.value)
                || scalar == "-" || scalar == "."
        }
        guard validChars,
              host != "localhost",
              !host.hasSuffix(".example.invalid"),
              !host.hasSuffix(".onion")
        else {
            return false
        }
        return true
    }

    private static func isValidBootstrapFragmentID(_ value: String) -> Bool {
        let parts = value.split(separator: "/", omittingEmptySubsequences: false)
        guard (1...2).contains(parts.count) else { return false }
        return parts.allSatisfy { part in
            !part.isEmpty && part.unicodeScalars.allSatisfy { scalar in
                isASCIIAlpha(scalar.value) || isASCIIDigit(scalar.value)
                    || scalar == "_" || scalar == "-"
            }
        }
    }

    private static func isURLSafeKey(_ value: String) -> Bool {
        value.unicodeScalars.allSatisfy { scalar in
            isASCIIAlpha(scalar.value) || isASCIIDigit(scalar.value)
                || scalar == "_" || scalar == "-"
        }
    }

    private static func isASCIIAlpha(_ value: UInt32) -> Bool {
        (0x41...0x5A).contains(value) || (0x61...0x7A).contains(value)
    }

    private static func isASCIIDigit(_ value: UInt32) -> Bool {
        (0x30...0x39).contains(value)
    }

    private static func isHexDigit(_ value: UInt32) -> Bool {
        isASCIIDigit(value) || (0x41...0x46).contains(value) || (0x61...0x66).contains(value)
    }
}

// MARK: - One-tap cloud relay provisioning

public struct PopopxHardwareActiveRelayConfig: Equatable, Sendable {
    public var smpServers: [String]
    public var xftpServers: [String]

    public init(smpServers: [String], xftpServers: [String]) {
        self.smpServers = smpServers
        self.xftpServers = xftpServers
    }
}

public enum PopopxHardwareOneTapProvisioning {
    public static let queueByteCount = 12

    public static func generate(
        nodeID: String,
        active: PopopxHardwareActiveRelayConfig,
        randomBytes: (Int) -> Data
    ) -> PopopxHardwareProvision? {
        let nodePart = sanitizedNodePart(nodeID)
        let recipientFingerprint = PopopxHardwareProvisionMapping.nodeRecipientFingerprint(nodeID: nodeID)
        let smpQueue = queueID(nodePart: nodePart, randomBytes: randomBytes)
        let xftpQueue = queueID(nodePart: nodePart, randomBytes: randomBytes)
        let smpBase = firstBase(
            in: active.smpServers,
            kind: .smp,
            queueID: smpQueue
        )
        let xftpBase = firstBase(
            in: active.xftpServers,
            kind: .xftp,
            queueID: xftpQueue
        )
        guard smpBase != nil || xftpBase != nil else { return nil }
        var key = randomBytes(PopopxHardwareSMPConfig.keyByteCount)
        guard key.count == PopopxHardwareSMPConfig.keyByteCount else {
            zero(&key)
            return nil
        }
        if PopopxHardwareCodec.isZero(key) {
            key[0] = 1
        }
        var smp: PopopxHardwareSMPConfig?
        var xftp: PopopxHardwareXFTPConfig?
        do {
            if let smpBase {
                guard let address = PopopxHardwareProvisionMapping.canonicalRelayAddress(
                    from: smpBase,
                    queueID: smpQueue
                ),
                      let endpoint = PopopxHardwareProvisionMapping.parseEndpoint(
                          address,
                          expectedKind: .smp
                      )
                else {
                    wipe(smp: &smp, xftp: &xftp, key: &key)
                    return nil
                }
                smp = try PopopxHardwareProvisionMapping.smpConfig(
                    from: endpoint,
                    recipientKey: key,
                    recipientFingerprint: recipientFingerprint
                )
            }
            if let xftpBase {
                guard let address = PopopxHardwareProvisionMapping.canonicalRelayAddress(
                    from: xftpBase,
                    queueID: xftpQueue
                ),
                      let endpoint = PopopxHardwareProvisionMapping.parseEndpoint(
                          address,
                          expectedKind: .xftp
                      )
                else {
                    wipe(smp: &smp, xftp: &xftp, key: &key)
                    return nil
                }
                xftp = try PopopxHardwareProvisionMapping.xftpConfig(
                    from: endpoint,
                    recipientKey: key
                )
            }
            let provision = PopopxHardwareProvision(smp: smp, xftp: xftp)
            var encoded = try provision.encoded()
            zero(&encoded)
            zero(&key)
            return provision
        } catch {
            wipe(smp: &smp, xftp: &xftp, key: &key)
            return nil
        }
    }

    public static func wipe(_ provision: inout PopopxHardwareProvision?) {
        guard var current = provision else { return }
        wipe(&current)
        provision = current
    }

    public static func wipe(_ provision: inout PopopxHardwareProvision) {
        if var smp = provision.smp {
            zero(&smp.recipientKey)
            provision.smp = smp
        }
        if var xftp = provision.xftp {
            zero(&xftp.recipientKey)
            provision.xftp = xftp
        }
    }

    private static func sanitizedNodePart(_ nodeID: String) -> String {
        let filtered = nodeID.trimmingCharacters(in: .whitespacesAndNewlines).filter { character in
            character.isLetter || character.isNumber || character == "-" || character == "_"
        }
        return String(filtered.prefix(16))
    }

    private static func queueID(nodePart: String, randomBytes: (Int) -> Data) -> String {
        let token = PopopxHardwareCodec.hex(randomBytes(queueByteCount))
        return nodePart.isEmpty ? "hw-\(token)" : "hw-\(nodePart)-\(token)"
    }

    private static func firstBase(
        in servers: [String],
        kind: PopopxHardwareRelayEndpoint.Kind,
        queueID: String
    ) -> PopopxHardwareRelayEndpoint? {
        for server in servers {
            guard let base = PopopxHardwareProvisionMapping.parseBaseEndpoint(
                server,
                expectedKind: kind
            ) else {
                continue
            }
            if PopopxHardwareProvisionMapping.canonicalRelayAddress(from: base, queueID: queueID) != nil {
                return base
            }
        }
        return nil
    }

    private static func wipe(
        smp: inout PopopxHardwareSMPConfig?,
        xftp: inout PopopxHardwareXFTPConfig?,
        key: inout Data
    ) {
        if var smpConfig = smp {
            zero(&smpConfig.recipientKey)
            smp = smpConfig
        }
        if var xftpConfig = xftp {
            zero(&xftpConfig.recipientKey)
            xftp = xftpConfig
        }
        zero(&key)
    }

    private static func zero(_ data: inout Data) {
        guard !data.isEmpty else { return }
        data.withUnsafeMutableBytes { buffer in
            guard let base = buffer.bindMemory(to: UInt8.self).baseAddress else { return }
            for index in 0..<buffer.count {
                base[index] = 0
            }
        }
    }
}
