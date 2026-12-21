//
//  WhatsNewView.swift
//  POPOPX (iOS)
//
//  Created by Evgeny on 24/12/2022.
//  Copyright © 2022 SimpleX Chat. All rights reserved.
//  Modifications Copyright © 2026 POPOPX Chat.
//
// Spec: spec/client/navigation.md

import SwiftUI

private struct VersionDescription {
    var version: String
    var features: [Description]
}

private struct Description: Identifiable {
    let icon: String?
    let title: LocalizedStringKey
    let description: LocalizedStringKey?

    var id: LocalizedStringKey { title }
}

private let versionDescriptions: [VersionDescription] = [
    VersionDescription(
        version: "v1.2.0",
        features: [
            Description(
                icon: "checkmark.shield",
                title: "End-to-end encrypted",
                description: "Private messaging with no account and no user IDs."
            ),
            Description(
                icon: "person.2.slash",
                title: "No user IDs",
                description: "No phone number, no email, no global public key. Nothing links your contacts to each other, and each anonymous identity stays separate."
            ),
            Description(
                icon: "antenna.radiowaves.left.and.right",
                title: "Cabin offline mesh",
                description: "When the internet is down, messages hop over nearby devices, up to 7 hops, with no server. Pair face to face with UWB or a tap."
            ),
            Description(
                icon: "network.badge.shield.half.filled",
                title: "Private routing",
                description: "To protect your IP address, private routing uses your SMP servers to deliver messages."
            ),
            Description(
                icon: "eye.slash",
                title: "Anti-peeping and local-only cards",
                description: "Screenshots and recordings are blocked, top-secret messages burn after reading, location stays encrypted in both modes, and your encrypted profile card never leaves this device."
            ),
            Description(
                icon: "cpu",
                title: "On-device",
                description: "A downloaded and verified model attaches automatically as the privacy AI engine for your chats: local voice transcription, offline message summaries and the private assistant, all computed on this device with zero upload."
            )
        ]
    )
]

private let lastVersion = versionDescriptions.last!.version

func setLastVersionDefault() {
    UserDefaults.standard.set(lastVersion, forKey: DEFAULT_WHATS_NEW_VERSION)
}

func shouldShowWhatsNew() -> Bool {
    let v = UserDefaults.standard.string(forKey: DEFAULT_WHATS_NEW_VERSION)
    setLastVersionDefault()
    // A fresh install has no stored version yet and gets no changelog sheet; only a device that
    // recorded an older version sees the notes once.
    return v != nil && v != lastVersion
}

private enum WhatsNewViewSheet: Identifiable {
    case showConditions

    var id: String {
        switch self {
        case .showConditions: return "showConditions"
        }
    }
}

struct WhatsNewView: View {
    @Environment(\.dismiss) var dismiss: DismissAction
    @EnvironmentObject var theme: AppTheme
    var viaSettings = false
    var updatedConditions: Bool
    @State private var sheetItem: WhatsNewViewSheet? = nil

    var body: some View {
        whatsNewView()
            .sheet(item: $sheetItem) { item in
                switch item {
                case .showConditions:
                    UsageConditionsView(
                        currUserServers: Binding.constant([]),
                        userServers: Binding.constant([])
                    )
                    .modifier(ThemedBackground(grouped: true))
                }
            }
    }

    private func whatsNewView() -> some View {
        let v = versionDescriptions.last!
        return ScrollView {
            VStack(alignment: .leading, spacing: 16) {
                Text("New in \(v.version)")
                    .font(.title)
                    .foregroundColor(theme.colors.secondary)
                    .frame(maxWidth: .infinity)
                    .padding(.vertical)
                ForEach(v.features) { f in
                    featureDescription(f).padding(.bottom, 8)
                }
                if updatedConditions {
                    Button("View updated conditions") {
                        sheetItem = .showConditions
                    }
                }
                if !viaSettings {
                    Spacer()

                    Button("Ok") {
                        dismiss()
                    }
                    .font(.title3)
                    .frame(maxWidth: .infinity, alignment: .center)

                    Spacer()
                }
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
        }
        .padding()
    }

    @ViewBuilder private func featureHeader(_ icon: String?, _ title: LocalizedStringKey) -> some View {
        if let icon {
            HStack(alignment: .center, spacing: 4) {
                Image(systemName: icon)
                    .symbolRenderingMode(.monochrome)
                    .foregroundColor(theme.colors.secondary)
                    .frame(minWidth: 30, alignment: .center)
                Text(title).font(.title3).bold()
            }
        } else {
            Text(title).font(.title3).bold()
        }
    }

    private func featureDescription(_ f: Description) -> some View {
        VStack(alignment: .leading, spacing: 4) {
            featureHeader(f.icon, f.title)
            if let d = f.description {
                Text(d)
                    .multilineTextAlignment(.leading)
                    .lineLimit(10)
            }
        }
    }
}

struct NewFeaturesView_Previews: PreviewProvider {
    static var previews: some View {
        WhatsNewView(updatedConditions: false)
    }
}
