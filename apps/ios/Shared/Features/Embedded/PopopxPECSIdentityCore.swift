import Foundation
import PopopxPECSCore

/// Strategy 2 identity eligibility. The verdict is produced by the pinned
/// Embedded C Core (`popopx_ed25519_public_key_eligible`); no Swift
/// re-implementation and no CryptoKit fallback exists on this path.
enum PopopxPECSIdentityReason: Equatable {
    case invalidArgument
    case invalidLength
    case nonCanonical
    case invalidPoint
    case identity
    case smallOrder
    case notPrimeOrder
    case internalError
    case unknown(UInt32)

    init(rawReason: UInt32) {
        switch rawReason {
        case POPOPX_ED25519_KEY_INVALID_ARGUMENT.rawValue: self = .invalidArgument
        case POPOPX_ED25519_KEY_INVALID_LENGTH.rawValue: self = .invalidLength
        case POPOPX_ED25519_KEY_NON_CANONICAL.rawValue: self = .nonCanonical
        case POPOPX_ED25519_KEY_INVALID_POINT.rawValue: self = .invalidPoint
        case POPOPX_ED25519_KEY_IDENTITY.rawValue: self = .identity
        case POPOPX_ED25519_KEY_SMALL_ORDER.rawValue: self = .smallOrder
        case POPOPX_ED25519_KEY_NOT_PRIME_ORDER.rawValue: self = .notPrimeOrder
        case POPOPX_ED25519_KEY_INTERNAL.rawValue: self = .internalError
        default: self = .unknown(rawReason)
        }
    }
}

enum PopopxPECSIdentityVerdict: Equatable {
    case eligible
    case ineligible(PopopxPECSIdentityReason)
    /// The shared core could not reach a verdict. Callers must treat this as a
    /// rejection; it never permits an identity.
    case unavailable
}

protocol PopopxPECSIdentityProviding {
    func verdict(for publicKey: Data) -> PopopxPECSIdentityVerdict
}

struct PopopxPECSCoreIdentityProvider: PopopxPECSIdentityProviding {
    /// `Data.withUnsafeBytes` yields a nil `baseAddress` for empty data, which
    /// the C core would classify as INVALID_ARGUMENT. The corpus's zero-byte
    /// row is a zero-length key and expects INVALID_LENGTH, so empty input is
    /// passed through a stable non-nil byte.
    private static let emptyKeyPointer: UnsafePointer<UInt8> = {
        let buffer = UnsafeMutablePointer<UInt8>.allocate(capacity: 1)
        buffer.initialize(to: 0)
        return UnsafePointer(buffer)
    }()

    func verdict(for publicKey: Data) -> PopopxPECSIdentityVerdict {
        var reason = popopx_ed25519_key_reason(rawValue: 255)
        let rc = publicKey.withUnsafeBytes { (raw: UnsafeRawBufferPointer) -> Int32 in
            let base = raw.bindMemory(to: UInt8.self).baseAddress ?? Self.emptyKeyPointer
            return popopx_ed25519_public_key_eligible(base, raw.count, &reason)
        }
        // The status codes are an anonymous C enum, imported as `Int`, while
        // the predicate returns `int` (`Int32`). Pattern matching needs the
        // same type on both sides; `==` would not.
        switch Int(rc) {
        case POPOPX_OK:
            guard reason.rawValue == POPOPX_ED25519_KEY_OK.rawValue else { return .unavailable }
            return .eligible
        case POPOPX_ERR_ARG, POPOPX_ERR_AUTH:
            guard reason.rawValue <= POPOPX_ED25519_KEY_INTERNAL.rawValue else { return .unavailable }
            return .ineligible(PopopxPECSIdentityReason(rawReason: reason.rawValue))
        default:
            return .unavailable
        }
    }
}

enum PopopxPECSIdentityGate {
    private static let lock = NSLock()
    private static let coreProvider: PopopxPECSIdentityProviding = PopopxPECSCoreIdentityProvider()
    private static var injectedProvider: PopopxPECSIdentityProviding?

    static func verdict(for publicKey: Data) -> PopopxPECSIdentityVerdict {
        lock.lock()
        let provider = injectedProvider ?? coreProvider
        lock.unlock()
        return provider.verdict(for: publicKey)
    }

    static func isEligible(_ publicKey: Data) -> Bool {
        verdict(for: publicKey) == .eligible
    }

    /// Test-only seam. Production code cannot install a provider; `nil`
    /// restores the shared core. Never call while another thread depends on
    /// an injected verdict.
    static func withProvider<T>(_ provider: PopopxPECSIdentityProviding?, _ body: () throws -> T) rethrows -> T {
        lock.lock()
        let previous = injectedProvider
        injectedProvider = provider
        lock.unlock()
        defer {
            lock.lock()
            injectedProvider = previous
            lock.unlock()
        }
        return try body()
    }
}

/// Raised by the store's persistence boundary when it is handed an ineligible
/// identity directly. UI intake (QR, deep link, GATT offer) cannot reach this
/// state because `PopopxPECSPairRequest` gates the key at parse time.
struct PopopxPECSIneligibleIdentityError: Error, Equatable {}
