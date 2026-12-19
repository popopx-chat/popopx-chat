//
//  NtfManager.swift
//  POPOPX
//
//  Created by Evgeny Poberezkin on 08/02/2022.
//  Copyright © 2022 SimpleX Chat. All rights reserved.
//  Modifications Copyright © 2026 POPOPX Chat.
//
// Spec: spec/services/notifications.md

import Foundation
import UserNotifications
import UIKit
import POPOPXChat
import PopopxMeshKit

let ntfActionAcceptContact = "NTF_ACT_ACCEPT_CONTACT"
let ntfActionAcceptCall = "NTF_ACT_ACCEPT_CALL"
let ntfActionRejectCall = "NTF_ACT_REJECT_CALL"

private let ntfTimeInterval: TimeInterval = 1

enum NtfCallAction {
    case accept
    case reject
}

// Spec: spec/services/notifications.md#NtfManager
class NtfManager: NSObject, UNUserNotificationCenterDelegate, ObservableObject {
    static let shared = NtfManager()

    public var navigatingToChat = false
    private var granted = false
    private var prevNtfTime: Dictionary<ChatId, Date> = [:]

    override init() {
        super.init()
        UNUserNotificationCenter.current().delegate = self
    }

    // Handle notification when app is in background
    func userNotificationCenter(_ center: UNUserNotificationCenter,
                                didReceive response: UNNotificationResponse,
                                withCompletionHandler handler: () -> Void) {
        logger.debug("NtfManager.userNotificationCenter: didReceive")
        if appStateGroupDefault.get() == .active {
            processNotificationResponse(response)
        } else {
            logger.debug("NtfManager.userNotificationCenter: remember response in model")
            ChatModel.shared.notificationResponse = response
        }
        handler()
    }

    // Spec: spec/services/notifications.md#processNotificationResponse
    func processNotificationResponse(_ ntfResponse: UNNotificationResponse) {
        let chatModel = ChatModel.shared
        let content = ntfResponse.notification.request.content
        let action = ntfResponse.actionIdentifier
        logger.debug("NtfManager.processNotificationResponse: didReceive: action \(action), categoryIdentifier \(content.categoryIdentifier)")
        if let userId = content.userInfo["userId"] as? Int64,
           userId != chatModel.currentUser?.userId {
            logger.debug("NtfManager.processNotificationResponse changeActiveUser")
            changeActiveUser(userId, viewPwd: nil)
        }
        if content.categoryIdentifier == ntfCategoryContactRequest && action == ntfActionAcceptContact,
           let chatId = content.userInfo["chatId"] as? String {
            if case let .contactRequest(contactRequest) = chatModel.getChat(chatId)?.chatInfo {
                Task { await acceptContactRequest(incognito: false, contactRequestId: contactRequest.apiId) }
            } else {
                chatModel.ntfContactRequest = NTFContactRequest(chatId: chatId)
            }
        } else if let (chatId, ntfAction) = ntfCallAction(content, action) {
            if let invitation = chatModel.callInvitations.removeValue(forKey: chatId) {
                CallController.shared.callAction(invitation: invitation, action: ntfAction)
            } else {
                chatModel.ntfCallInvitationAction = (chatId, ntfAction)
            }
        } else {
            if let chatId = content.targetContentIdentifier {
                self.navigatingToChat = true
                ItemsModel.shared.loadOpenChat(chatId) {
                    self.navigatingToChat = false
                }
            }
        }
    }

    private func ntfCallAction(_ content: UNNotificationContent, _ action: String) -> (ChatId, NtfCallAction)? {
        if content.categoryIdentifier == ntfCategoryCallInvitation,
           let chatId = content.userInfo["chatId"] as? String {
            if action == ntfActionAcceptCall {
                return (chatId, .accept)
            } else if action == ntfActionRejectCall {
                return (chatId, .reject)
            }
        }
        return nil
    }

    // Handle notification when the app is in foreground
    func userNotificationCenter(_ center: UNUserNotificationCenter,
                                willPresent notification: UNNotification,
                                withCompletionHandler handler: (UNNotificationPresentationOptions) -> Void) {
        logger.debug("NtfManager.userNotificationCenter: willPresent")
        handler(presentationOptions(notification.request.content))
    }

    private func presentationOptions(_ content: UNNotificationContent) -> UNNotificationPresentationOptions {
        let model = ChatModel.shared
        if UIApplication.shared.applicationState == .active {
            switch content.categoryIdentifier {
            case ntfCategoryMessageReceived:
                let recent = recentInTheSameChat(content)
                let userId = content.userInfo["userId"] as? Int64
                if let userId = userId, let user = model.getUser(userId), !user.showNotifications {
                    // ... inactive user with disabled notifications
                    return []
                } else if model.chatId == nil {
                    // in the chat list...
                    if model.currentUser?.userId == userId {
                        // ... of the active user
                        return recent ? [] : [.sound, .list]
                    } else {
                        // ... of inactive user
                        return recent ? [.banner] : [.sound, .banner, .list]
                    }
                } else if model.chatId == content.targetContentIdentifier {
                    // in the current chat
                    return recent ? [] : [.sound, .list]
                } else {
                    // in another chat
                    return recent ? [.banner, .list] : [.sound, .banner, .list]
                }
                // this notification is deliverd from the notifications server
                // when the app is in foreground it does not need to be shown
            case ntfCategoryCheckMessage: return []
            case ntfCategoryCallInvitation: return []
            default: return [.sound, .banner, .list]
            }
        } else {
            return content.categoryIdentifier == ntfCategoryCheckMessage ? [] : [.sound, .banner, .list]
        }
    }

    private func recentInTheSameChat(_ content: UNNotificationContent) -> Bool {
        let now = Date.now
        if let chatId = content.targetContentIdentifier {
            var res: Bool = false
            if let t = prevNtfTime[chatId] { res = t.distance(to: now) < 30 }
            prevNtfTime[chatId] = now
            return res
        }
        return false
    }

    // Spec: spec/services/notifications.md#registerCategories
    func registerCategories() {
        logger.debug("NtfManager.registerCategories")
        UNUserNotificationCenter.current().setNotificationCategories([
            UNNotificationCategory(
                identifier: ntfCategoryContactRequest,
                actions: [
                    UNNotificationAction(
                        identifier: ntfActionAcceptContact,
                        title: NSLocalizedString("Accept", comment: "accept contact request via notification"),
                        options: .foreground
                    )
                ],
                intentIdentifiers: [],
                hiddenPreviewsBodyPlaceholder: NSLocalizedString("New contact request", comment: "notification")
            ),
            UNNotificationCategory(
                identifier: ntfCategoryContactConnected,
                actions: [],
                intentIdentifiers: [],
                hiddenPreviewsBodyPlaceholder: NSLocalizedString("Contact is connected", comment: "notification")
            ),
            UNNotificationCategory(
                identifier: ntfCategoryMessageReceived,
                actions: [],
                intentIdentifiers: [],
                hiddenPreviewsBodyPlaceholder: NSLocalizedString("New message", comment: "notification")
            ),
            UNNotificationCategory(
                identifier: ntfCategoryCallInvitation,
                actions: [
                    UNNotificationAction(
                        identifier: ntfActionAcceptCall,
                        title: NSLocalizedString("Accept", comment: "accept incoming call via notification"),
                        options: .foreground
                    ),
                    UNNotificationAction(
                        identifier: ntfActionRejectCall,
                        title: NSLocalizedString("Reject", comment: "reject incoming call via notification")
                    )
                ],
                intentIdentifiers: [],
                hiddenPreviewsBodyPlaceholder: NSLocalizedString("Incoming call", comment: "notification")
            ),
            UNNotificationCategory(
                identifier: ntfCategoryConnectionEvent,
                actions: [],
                intentIdentifiers: [],
                hiddenPreviewsBodyPlaceholder: NSLocalizedString("POPOPX encrypted message or connection event", comment: "notification")
            ),
            UNNotificationCategory(
                identifier: ntfCategoryManyEvents,
                actions: [],
                intentIdentifiers: [],
                hiddenPreviewsBodyPlaceholder: NSLocalizedString("New events", comment: "notification")
            )
        ])
    }

    // Spec: spec/services/notifications.md#requestAuthorization
    func requestAuthorization(onDeny denied: (()-> Void)? = nil, onAuthorized authorized: (()-> Void)? = nil, whenDone: (() -> Void)? = nil) {
        logger.debug("NtfManager.requestAuthorization")
        let center = UNUserNotificationCenter.current()
        center.getNotificationSettings { settings in
            switch settings.authorizationStatus {
            case .denied:
                denied?()
                whenDone?()
            case .authorized:
                self.granted = true
                authorized?()
                whenDone?()
            default:
                center.requestAuthorization(options: [.alert, .sound, .badge]) { granted, error in
                    if let error = error {
                        logger.error("NtfManager.requestAuthorization error \(error.localizedDescription)")
                    } else {
                        self.granted = granted
                        authorized?()
                    }
                    whenDone?()
                }
            }
        }
    }

    // Spec: spec/services/notifications.md#notifyContactRequest
    func notifyContactRequest(_ user: any UserLike, _ contactRequest: UserContactRequest) {
        logger.debug("NtfManager.notifyContactRequest")
        addNotification(createContactRequestNtf(user, contactRequest, 0))
    }

    func notifyContactConnected(_ user: any UserLike, _ contact: Contact) {
        logger.debug("NtfManager.notifyContactConnected")
        // A redemption's one-time connection is background machinery: the temporary contact's chat row is
        // hidden by `PopopxEphemeralChatRegistry`, and a "contact connected" banner for a stranger the user
        // never added would be the same leak in notification form.
        if PopopxEphemeralChatRegistry.contains(contactId: contact.contactId) { return }
        // A blind-relay temporary route or a minted one-time return connection is background
        // machinery: its contact is hidden everywhere and deleted on settle, so it never banners.
        if PopopxBlindRelayHiddenRoutes.shared.hides(contactId: contact.contactId) { return }
        if let connId = contact.activeConn?.connId,
           PopopxBlindRelayHiddenRoutes.shared.hides(connectionId: connId) { return }
        addNotification(createContactConnectedNtf(user, contact, 0))
    }

    // Spec: spec/services/notifications.md#notifyMessageReceived
    @MainActor
    func notifyMessageReceived(_ user: any UserLike, _ cInfo: ChatInfo, _ cItem: ChatItem) {
        logger.debug("NtfManager.notifyMessageReceived")
        // Silent signalling in the compute-points economy must not wake the user: this line is never rendered in the session anyway, and the
        // notification goes out before this device deletes the row, so the banner is the only moment it can ever be seen. The test shares `PopopxSysMarker` with the rendering layer (whole-string equality).
        if PopopxSysMarker.isSignalText(cItem.content.msgContent?.text ?? "") { return }
        // A redundant copy of a mesh-routed reply must not banner from the duplicate contact: the banner
        // belongs to the chat the bridge routed the reply into, which is what the ledger records.
        if PopopxDuplicateInboundFilter.shared.hides(cInfo, cItem) { return }
        // The configuration channel never banners, whichever conversation its delivery lands in: the
        // shared identity gate runs before the per-chat ntfs check, so it also covers a channel whose
        // settings write failed (typed ref unwritten) or that was reached by another route.
        if PopopxSystemChatFilter.hides(cInfo, refs: ChatModel.shared.systemConfigChatRefs()) { return }
        // The Mac node's two deliveries, for the reason at `DiscoverSubscriptionManager.suppressesNotification`: the artifact is already
        // in the Discover data source and the card is answered in the session. This is a main-actor method now because answering
        // "is this the bonded Mac's file" needs the binding, and both call sites already did main-actor work for this row before
        // notifying, so the banner cannot overtake the row it belongs to.
        if DiscoverSubscriptionManager.shared.suppressesNotification(cInfo, cItem) { return }
        if cInfo.ntfsEnabled(chatItem: cItem) {
            addNotification(createMessageReceivedNtf(user, cInfo, cItem, 0))
        }
    }

    // Spec: spec/services/notifications.md#notifyCallInvitation
    func notifyCallInvitation(_ invitation: RcvCallInvitation) {
        logger.debug("NtfManager.notifyCallInvitation")
        addNotification(createCallInvitationNtf(invitation, 0))
    }

    // Spec: spec/services/notifications.md#setNtfBadgeCount
    func setNtfBadgeCount(_ count: Int) {
        ntfBadgeCountGroupDefault.set(count)
        Task { try? await UNUserNotificationCenter.current().setBadgeCount(count) }
    }

    // Spec: spec/services/notifications.md#changeNtfBadgeCount
    func changeNtfBadgeCount(by count: Int = 1) {
        setNtfBadgeCount(max(0, ntfBadgeCountGroupDefault.get() + count))
    }

    private func addNotification(_ content: UNMutableNotificationContent) {
        if !granted { return }
        let trigger = UNTimeIntervalNotificationTrigger(timeInterval: ntfTimeInterval, repeats: false)
        let request = UNNotificationRequest(identifier: appNotificationId, content: content, trigger: trigger)
        UNUserNotificationCenter.current().add(request) { error in
            if let error = error { logger.error("addNotification error: \(error.localizedDescription)") }
        }
    }

    func removeAllNotifications() async {
        let nc = UNUserNotificationCenter.current()
        let settings = await nc.notificationSettings()
        if settings.authorizationStatus == .authorized {
            nc.removeAllPendingNotificationRequests()
            nc.removeAllDeliveredNotifications()
        }
    }
}
