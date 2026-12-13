//
//  CallManager.swift
//  POPOPX (iOS)
//
//  Created by Evgeny on 22/05/2022.
//  Copyright © 2022 SimpleX Chat. All rights reserved.
//  Modifications Copyright © 2026 POPOPX Chat.
//

import Foundation
import POPOPXChat

class CallManager {
    func newOutgoingCall(_ contact: Contact, _ media: CallMediaType) -> String {
        let uuid = UUID().uuidString.lowercased()
        let call = Call(direction: .outgoing, contact: contact, callUUID: uuid, callState: .waitCapabilities, initialCallType: media)
        call.speakerEnabled = media == .video
        ChatModel.shared.activeCall = call
        return uuid
    }

    func startOutgoingCall(callUUID: String) -> Bool {
        let m = ChatModel.shared
        if let call = m.activeCall, call.callUUID == callUUID {
            m.showCallView = true
            Task { await m.callCommand.processCommand(.capabilities(media: call.initialCallType)) }
            scheduleEstablishmentTimeout(callUUID)
            return true
        }
        return false
    }

    // A callee that rejects, or never comes online, sends the caller no signal: the core keeps
    // a reject local (no wire message) and an offline callee obviously cannot answer. A call that
    // negotiated but never connects looks the same - a peer that stalls or fails ICE sends no end
    // either. Without a bound, the "waiting for answer…" / "connecting…" UI would hang forever,
    // so cancel it like a phone.
    private static let establishmentTimeout: TimeInterval = 60

    private func scheduleEstablishmentTimeout(_ callUUID: String) {
        DispatchQueue.main.asyncAfter(deadline: .now() + CallManager.establishmentTimeout) { [weak self] in
            let m = ChatModel.shared
            guard let call = m.activeCall, call.callUUID == callUUID else { return }
            switch call.callState {
            case .waitCapabilities, .invitationSent, .invitationAccepted, .offerSent, .offerReceived, .answerReceived, .negotiated:
                // The state names where the handshake stalled: a `.negotiated` call died in ICE
                // connectivity, an earlier state never got its answer across.
                logger.debug("CallManager: call timed out before connecting (state=\(String(describing: call.callState), privacy: .public))")
                self?.endCall(call: call) {}
            default:
                break
            }
        }
    }

    func answerIncomingCall(callUUID: String) -> Bool {
        if let invitation = getCallInvitation(callUUID) {
            answerIncomingCall(invitation: invitation)
            return true
        }
        return false
    }

    func answerIncomingCall(invitation: RcvCallInvitation) {
        let m = ChatModel.shared
        m.callInvitations.removeValue(forKey: invitation.contact.id)
        let call = Call(
            direction: .incoming,
            contact: invitation.contact,
            callUUID: invitation.callUUID,
            callState: .invitationAccepted,
            initialCallType: invitation.callType.media,
            sharedKey: invitation.sharedKey
        )
        call.speakerEnabled = invitation.callType.media == .video
        let useRelay = UserDefaults.standard.bool(forKey: DEFAULT_WEBRTC_POLICY_RELAY)
        let iceServers = getIceServers()
        logger.debug("answerIncomingCall useRelay: \(useRelay)")
        logger.debug("answerIncomingCall iceServers: \(String(describing: iceServers))")
        // When in active call user wants to accept another call, this can only work after delay (to hide and show activeCallView)
        DispatchQueue.main.asyncAfter(deadline: .now() + (m.activeCall == nil ? 0 : 1)) { [weak self] in
            m.activeCall = call
            m.showCallView = true
            if let callUUID = invitation.callUUID {
                self?.scheduleEstablishmentTimeout(callUUID)
            }

            Task {
                await m.callCommand.processCommand(.start(
                media: invitation.callType.media,
                aesKey: invitation.sharedKey,
                iceServers: iceServers,
                relay: useRelay
                ))
            }
        }
    }

    func enableMedia(source: CallMediaSource, enable: Bool, callUUID: String) -> Bool {
        if let call = ChatModel.shared.activeCall, call.callUUID == callUUID {
            let m = ChatModel.shared
            Task { await m.callCommand.processCommand(.media(source: source, enable: enable)) }
            return true
        }
        return false
    }

    func endCall(callUUID: String, completed: @escaping (Bool) -> Void) {
        if let call = ChatModel.shared.activeCall, call.callUUID == callUUID {
            endCall(call: call) { completed(true) }
        } else if let invitation = getCallInvitation(callUUID) {
            endCall(invitation: invitation) { completed(true) }
        } else {
            completed(false)
        }
    }

    func endCall(call: Call, completed: @escaping () -> Void) {
        let m = ChatModel.shared
        if case .ended = call.callState {
            logger.debug("CallManager.endCall: call ended")
            m.activeCall = nil
            m.activeCallViewIsCollapsed = false
            m.showCallView = false
            completed()
        } else {
            logger.debug("CallManager.endCall: ending call...")
            Task {
                await m.callCommand.processCommand(.end)
                await MainActor.run {
                    m.activeCall = nil
                    m.activeCallViewIsCollapsed = false
                    m.showCallView = false
                    completed()
                }
                do {
                    try await apiEndCall(call.contact)
                } catch {
                    logger.error("CallController.provider apiEndCall error: \(responseError(error))")
                }
            }
        }
    }

    func endCall(invitation: RcvCallInvitation, completed: @escaping () -> Void) {
        ChatModel.shared.callInvitations.removeValue(forKey: invitation.contact.id)
        Task {
            // The core keeps a rejection local (APIRejectCall sends nothing), so the caller would keep
            // ringing until our own unanswered timeout. XCallEnd is the only end signal the caller
            // understands; it has to go first, as ending the call removes it from the current calls.
            do {
                try await apiEndCall(invitation.contact)
            } catch {
                logger.debug("CallManager.endCall(invitation:) apiEndCall error: \(responseError(error))")
            }
            do {
                try await apiRejectCall(invitation.contact)
            } catch {
                logger.error("CallController.provider apiRejectCall error: \(responseError(error))")
            }
            completed()
        }
    }

    private func getCallInvitation(_ callUUID: String) -> RcvCallInvitation? {
        if let (_, invitation) = ChatModel.shared.callInvitations.first(where: { (_, inv) in inv.callUUID == callUUID }) {
            return invitation
        }
        return nil
    }
}
