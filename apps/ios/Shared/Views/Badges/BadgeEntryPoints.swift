//
//  BadgeEntryPoints.swift
//  POPOPX (iOS)
//
//  What the app still reaches from the badge area after the legacy badge screens were retired:
//  the two product-shape enums the StoreKit manager keys on, and the four entry points other
//  screens call (support alert action, paywall sheet, current/no badge helpers for name rows).
//

import SwiftUI
import POPOPXChat

// MARK: - Product shape

// TODO [badges]: replace with types produced by the badge purchase API when it lands.
enum BadgeLevel: String, CaseIterable, Identifiable {
    case supporter
    case legend

    var id: String { rawValue }

    var badgeType: BadgeType {
        switch self {
        case .supporter: .supporter
        case .legend: .legend
        }
    }
}

// TODO [badges]: replace with types produced by the badge purchase API when it lands.
enum BadgePeriod: String, CaseIterable, Identifiable {
    case oneMonth
    case monthly
    case annual

    var id: String { rawValue }
}

// MARK: - Entry points

var supportPOPOPXAlertAction: UIAlertAction {
    UIAlertAction(title: NSLocalizedString("Support POPOPX", comment: "alert button"), style: .default) { _ in
        openBadgesView()
    }
}

func openBadgesView() {
    showAppSheet {
        NavigationStack {
            PopopxBadgePaywallView()
                .modifier(ThemedBackground())
        }
    }
}

func currentShownBadge() -> BadgeState? {
    guard BadgeModel.shared.userId == ChatModel.shared.currentUser?.userId else { return nil }
    if let badgeState = BadgeModel.shared.badgeState, badgeState.shown { return badgeState }
    return nil
}

// false until the badge state is loaded for the current profile, so a supporter is never pitched to
func noShownBadge() -> Bool {
    BadgeModel.shared.badgeState?.shown != true && BadgeModel.shared.userId == ChatModel.shared.currentUser?.userId
}
