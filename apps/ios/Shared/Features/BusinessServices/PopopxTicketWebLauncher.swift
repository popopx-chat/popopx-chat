//
//  PopopxTicketWebLauncher.swift
//  POPOPX (iOS)
//
//  Presents the service suite's signed `/h5/video/<video_id>?ticket=…` player page in an
//  out-of-process `SFSafariViewController`. The ticket is minted by the gateway on `watch_video`;
//  this file never invents one and only accepts a URL on the session gateway's own origin whose
//  path stays under `/h5/`. A card that ships an off-origin URL, a custom scheme or a traversal is
//  refused before the browser sees it.
//

import Foundation
import Observation
import SafariServices
import SwiftUI

// MARK: - URL resolver

enum PopopxTicketURLResolver {
    static let maximumURLCharacters = 2_048
    static let h5Prefix = "/h5/"

    /// Resolves a gateway-relative or absolute player URL against the session gateway. Returns nil
    /// unless the final URL is on the same scheme/host/port, carries no userinfo or fragment, stays
    /// inside `/h5/`, names the expected video when one is supplied, and carries a ticket parameter.
    static func resolve(playerURL: String, gateway: String, videoId: String? = nil) -> URL? {
        let trimmed = playerURL.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, trimmed.count <= maximumURLCharacters,
              !trimmed.contains("\\"),
              !trimmed.unicodeScalars.contains(where: { $0.value < 0x21 || $0.value == 0x7F })
        else { return nil }
        guard let base = PopopxBusinessGateway.normalizedBaseURL(gateway),
              let baseComponents = URLComponents(string: base),
              let baseScheme = baseComponents.scheme?.lowercased(),
              let baseHost = baseComponents.host?.lowercased(),
              !baseHost.isEmpty
        else { return nil }

        let candidate: URL
        if trimmed.hasPrefix("/") {
            guard !trimmed.hasPrefix("//") else { return nil }
            let hostPart = baseHost.contains(":") ? "[\(baseHost)]" : baseHost
            var origin = "\(baseScheme)://\(hostPart)"
            if let port = baseComponents.port { origin += ":\(port)" }
            guard let built = URL(string: origin + trimmed) else { return nil }
            candidate = built
        } else {
            guard let built = URL(string: trimmed) else { return nil }
            candidate = built
        }

        guard let components = URLComponents(url: candidate, resolvingAgainstBaseURL: false),
              let scheme = components.scheme?.lowercased(),
              let host = components.host?.lowercased(),
              !host.isEmpty,
              components.user == nil, components.password == nil, components.fragment == nil
        else { return nil }
        guard scheme == baseScheme, host == baseHost else { return nil }
        let basePort = baseComponents.port ?? (baseScheme == "https" ? 443 : 80)
        let port = components.port ?? (scheme == "https" ? 443 : 80)
        guard port == basePort else { return nil }
        guard components.path.hasPrefix(h5Prefix),
              !components.path.contains(".."),
              components.path.split(separator: "/").allSatisfy({ $0 != ".." })
        else { return nil }
        if let videoId, !videoId.isEmpty {
            let encoded = videoId.addingPercentEncoding(withAllowedCharacters: .urlPathAllowed) ?? videoId
            guard components.path == "/h5/video/\(encoded)" || components.path == "/h5/video/\(videoId)" else {
                return nil
            }
        }
        guard let ticket = components.queryItems?.first(where: { $0.name == "ticket" })?.value,
              !ticket.isEmpty, ticket.count <= maximumURLCharacters
        else { return nil }
        return candidate
    }
}

// MARK: - Launcher

@MainActor
@Observable
final class PopopxTicketWebLauncher {
    static let shared = PopopxTicketWebLauncher()

    struct Request: Identifiable, Equatable {
        let id: UUID
        let url: URL
        let title: String
    }

    private(set) var request: Request?

    private init() {}

    /// Installs an already-resolved player URL. Returns false when another sheet is still up.
    @discardableResult
    func present(resolvedURL: URL, title: String) -> Bool {
        guard request == nil else { return false }
        request = Request(id: UUID(), url: resolvedURL, title: title)
        return true
    }

    func close() {
        request = nil
    }
}

// MARK: - Sheet

private struct PopopxTicketSafariView: UIViewControllerRepresentable {
    let url: URL

    func makeUIViewController(context: Context) -> SFSafariViewController {
        let configuration = SFSafariViewController.Configuration()
        configuration.entersReaderIfAvailable = false
        configuration.barCollapsingEnabled = true
        let controller = SFSafariViewController(url: url, configuration: configuration)
        controller.dismissButtonStyle = .close
        controller.view.accessibilityIdentifier = "popopx.ticket.web"
        return controller
    }

    func updateUIViewController(_ controller: SFSafariViewController, context: Context) {}
}

private struct PopopxTicketSheet: View {
    let request: PopopxTicketWebLauncher.Request
    @State private var url: URL

    init(request: PopopxTicketWebLauncher.Request) {
        self.request = request
        _url = State(initialValue: request.url)
    }

    var body: some View {
        PopopxTicketSafariView(url: url)
            .ignoresSafeArea()
            .accessibilityLabel(Text(verbatim: request.title))
            .presentationDetents([.large])
            .presentationDragIndicator(.visible)
    }
}

private struct PopopxTicketLauncherMount: ViewModifier {
    @State private var presented: PopopxTicketWebLauncher.Request?
    @State private var launcher = PopopxTicketWebLauncher.shared

    func body(content: Content) -> some View {
        content
            .onChange(of: launcher.request, initial: true) { _, next in
                presented = next
            }
            .sheet(item: $presented, onDismiss: { launcher.close() }) { request in
                PopopxTicketSheet(request: request)
            }
    }
}

extension View {
    /// Attach once to a main navigation container; presents the video player ticket page.
    func popopxTicketWebLauncher() -> some View {
        modifier(PopopxTicketLauncherMount())
    }
}
