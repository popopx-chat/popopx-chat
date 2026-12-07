//
//  PopopxAppleFoundationEngine.swift
//  POPOPX (iOS)
//
//  Tier 2 of the ladder: Apple's on-device foundation model. Two gates, both silent: the SDK
//  must carry FoundationModels (`#if canImport`) and the runtime must be iOS 26+. Below either,
//  the rung reports why and the router moves on — degradation here is a display state, never
//  an alert.
//
//  Availability is re-read on every call instead of cached: Apple Intelligence can be switched
//  on in Settings while the app is alive, and `SystemLanguageModel.default.availability` is the
//  only source that knows the model finished preparing.
//

import Foundation
#if canImport(FoundationModels)
import FoundationModels
#endif

struct PopopxAppleFoundationEngine: PopopxLocalTextEngine {
    let tier: PopopxLocalAITier = .appleNative

    func state() async -> PopopxLocalAIEngineState {
        #if canImport(FoundationModels)
        if #available(iOS 26.0, *) {
            switch SystemLanguageModel.default.availability {
            case .available:
                return .ready(note: nil)
            case let .unavailable(reason):
                return .unavailable(reason: Self.describe(reason))
            }
        } else {
            return .unavailable(
                reason: NSLocalizedString("This system version has no Apple Foundation Models.", comment: "local AI tier state")
            )
        }
        #else
        return .unavailable(
            reason: NSLocalizedString("Apple Foundation Models are not in this build.", comment: "local AI tier state")
        )
        #endif
    }

    func complete(_ completion: PopopxLocalAICompletion) async -> String? {
        #if canImport(FoundationModels)
        if #available(iOS 26.0, *) {
            do {
                let session = LanguageModelSession(model: SystemLanguageModel.default)
                let response = try await session.respond(to: completion.prompt)
                return response.content
            } catch {
                return nil
            }
        }
        #endif
        return nil
    }

    #if canImport(FoundationModels)
    @available(iOS 26.0, *)
    private static func describe(_ reason: SystemLanguageModel.Availability.UnavailableReason) -> String {
        switch reason {
        case .deviceNotEligible:
            NSLocalizedString("This device does not support Apple Intelligence.", comment: "local AI tier state")
        case .appleIntelligenceNotEnabled:
            NSLocalizedString("Apple Intelligence is turned off in Settings.", comment: "local AI tier state")
        case .modelNotReady:
            NSLocalizedString("The Apple model is still preparing. Try again shortly.", comment: "local AI tier state")
        @unknown default:
            NSLocalizedString("Apple Intelligence is unavailable on this device.", comment: "local AI tier state")
        }
    }
    #endif
}
