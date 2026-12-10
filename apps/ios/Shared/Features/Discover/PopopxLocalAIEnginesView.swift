//
//  PopopxLocalAIEnginesView.swift
//  POPOPX (iOS)
//
//  Discover → "Local AI engines": the glass surface for the inference ladder. It shows the four
//  rungs (Mac Node, Apple Native, MNN On-Device, Rules), the pinned policy, and the signed
//  model catalog with download progress, sealed-on-phone state, upgrade and remove. Everything
//  on this page is honest about the dormant bridge: the engine row says so, while downloads stay
//  live because the bridge is only needed to run a model, not to fetch and seal one.
//

import SwiftUI

// MARK: - Copy

private enum PopopxLocalAIEnginesCopy {
    static let entryTitle = NSLocalizedString("Local AI engines", comment: "Discover entry")
    static let entrySubtitle = NSLocalizedString(
        "A private inference ladder: your Mac, Apple Intelligence, then MNN on this phone. Nothing leaves the device.",
        comment: "Discover entry"
    )
    static let pageTitle = entryTitle

    static let heroTitle = NSLocalizedString("Active inference tier", comment: "engines page")
    static let heroRulesNote = NSLocalizedString(
        "No model answered, so the deterministic rules engine is composing text. That is the floor, not an error.",
        comment: "engines page"
    )
    static let macRowNote = NSLocalizedString(
        "Deep trend analysis and long weekly reports run on your paired Mac. Text polish stays on this phone.",
        comment: "engines page"
    )
    static let appleRowNote = NSLocalizedString(
        "Apple's on-device foundation model. No download when Apple Intelligence is available.",
        comment: "engines page"
    )
    static let mnnRowNote = NSLocalizedString(
        "Alibaba MNN runs open-weight Qwen3 models downloaded on demand; no weights ship inside the app.",
        comment: "engines page"
    )
    static let rulesRowNote = NSLocalizedString(
        "Deterministic templates and thresholds. No model, no download, always available.",
        comment: "engines page"
    )

    static let ready = NSLocalizedString("Ready", comment: "engine state")
    static let alwaysAvailable = NSLocalizedString("Always available", comment: "engine state")
    static let dormant = NSLocalizedString("Dormant in this build", comment: "engine state")
    static let modelReadyEngineDormant = NSLocalizedString("Model ready · engine dormant", comment: "engine state")
    static let installedNotRunnable = NSLocalizedString("Installed · Not runnable", comment: "engine state")

    static let policyTitle = NSLocalizedString("Preferred tier", comment: "engines page")
    static let policyAuto = NSLocalizedString("Automatic (recommended)", comment: "engine policy")
    static let policyAutoNote = NSLocalizedString(
        "Automatic picks the strongest available tier and degrades silently down the ladder.",
        comment: "engine policy"
    )
    static let policyMac = NSLocalizedString("Prefer Mac Node", comment: "engine policy")
    static let policyApple = NSLocalizedString("Prefer Apple Native", comment: "engine policy")
    static let policyMNN = NSLocalizedString("Prefer MNN On-Device", comment: "engine policy")
    static let policyRules = NSLocalizedString("Rules only", comment: "engine policy")

    static let modelsTitle = NSLocalizedString("On-device models", comment: "engines page")
    static let licenseTag = NSLocalizedString("Open weights under Apache-2.0", comment: "engines page")
    static let recommendedBadge = NSLocalizedString("Fastest lightweight pick", comment: "model badge")
    static let pocketBlurb = NSLocalizedString(
        "Instant replies · built for phones: auto-reply, drafts and schedule parsing answer in milliseconds, and the download finishes in seconds.",
        comment: "model blurb"
    )
    static let notDownloaded = NSLocalizedString("Not downloaded", comment: "model state")
    static let sealedTag = NSLocalizedString("Sealed on this phone", comment: "model state")
    static let installedLatest = NSLocalizedString("Installed · Latest version", comment: "model state")
    static let download = NSLocalizedString("Download", comment: "model action")
    static let upgrade = NSLocalizedString("Upgrade", comment: "model action")
    static let remove = NSLocalizedString("Remove", comment: "model action")
    static let retry = NSLocalizedString("Retry", comment: "model action")
    static let downloadingFormat = NSLocalizedString("Downloading… %d%%", comment: "model progress")
    static let downloadSizeFormat = NSLocalizedString("%@ download", comment: "model size")
    static let removeFailed = NSLocalizedString("The model could not be removed.", comment: "engines page")

    static let guideTitle = NSLocalizedString("How on-device models work", comment: "engines page")
    static let guideBody = NSLocalizedString(
        "A downloaded and verified model attaches automatically as the privacy AI engine for your chats: local voice transcription, offline message summaries and the private assistant, all computed on this device with zero upload.",
        comment: "engines page"
    )
    static let guideBridgeNote = NSLocalizedString(
        "This build already downloads and verifies models securely; local inference activates automatically once the native MNN engine is enabled.",
        comment: "engines page"
    )

    static let subscribe = NSLocalizedString("Subscribe", comment: "engines page")
    static let cancel = NSLocalizedString("Cancel", comment: "engines page")

    static func expiryTitle(_ kind: PopopxMembershipExpiryKind) -> String {
        switch kind {
        case .trialExpired: NSLocalizedString("Trial expired", comment: "engines page")
        case .subscriptionExpired: NSLocalizedString("Subscription expired", comment: "engines page")
        }
    }

    static func expiryMessage(_ kind: PopopxMembershipExpiryKind) -> String {
        switch kind {
        case .trialExpired:
            NSLocalizedString("Trial expired — subscribe to download on-device models.", comment: "engines page")
        case .subscriptionExpired:
            NSLocalizedString("Subscription expired — renew to download on-device models.", comment: "engines page")
        }
    }
    static let removedToast = NSLocalizedString("Model removed from this phone.", comment: "engines page")
    static let catalogInvalid = NSLocalizedString(
        "The model catalog signature is invalid in this build.",
        comment: "engines page"
    )

    static let verificationNote = NSLocalizedString(
        "Weights are checked against a signed catalog, verified by SHA-256, sealed with AES-256-GCM and covered by Panic Wipe.",
        comment: "engines page"
    )
    static let noBundleNote = NSLocalizedString(
        "No model weights are bundled in this app. Downloads stream straight from Hugging Face; nothing is uploaded.",
        comment: "engines page"
    )
    static let dormantNote = NSLocalizedString(
        "This engine is dormant until the MNN bridge is activated (see Vendor/mnn/README.md).",
        comment: "engines page"
    )
}

/// One readable line per failed install; every branch names the concrete cause and the remedy
/// instead of a hardcoded "The model could not be installed." Internal so a unit test can pin
/// that each cause reads differently — the row and the failure alert both render this.
enum PopopxMNNInstallFailureCopy {
    static func message(_ failure: PopopxMNNInstallFailure) -> String {
        switch failure {
        case .network:
            NSLocalizedString(
                "Download failed: the download server is unreachable. Check your network and tap Retry.",
                comment: "engines page"
            )
        case let .http(code):
            String(
                format: NSLocalizedString(
                    "Download failed: the server answered with an error (HTTP %d). Try again later.",
                    comment: "engines page"
                ),
                code
            )
        case .notEnoughSpace:
            NSLocalizedString(
                "Download failed: not enough free space. Free up storage and tap Retry.",
                comment: "engines page"
            )
        case .integrity:
            NSLocalizedString(
                "Download failed: the downloaded file did not pass verification. Tap Retry to download it again.",
                comment: "engines page"
            )
        case .saveFailed:
            NSLocalizedString(
                "Download failed: the model could not be saved on this phone. Tap Retry.",
                comment: "engines page"
            )
        case .unexpected:
            NSLocalizedString("Download failed: an unexpected error occurred. Tap Retry.", comment: "engines page")
        }
    }
}

// MARK: - Entry

struct PopopxLocalAIEnginesEntry: View {
    var body: some View {
        NavigationLink {
            PopopxLocalAIEnginesView()
                .navigationTitle(PopopxLocalAIEnginesCopy.pageTitle)
                .modifier(ThemedBackground(grouped: true))
        } label: {
            HStack(spacing: PopopxMetrics.spaceS) {
                Image(systemName: "brain.head.profile")
                    .font(.system(size: 17, weight: .semibold))
                    .foregroundStyle(PopopxPalette.brand)
                    .frame(width: PopopxMetrics.spaceXL, height: PopopxMetrics.spaceXL)
                    .background(PopopxPalette.brand.opacity(0.10), in: .rect(cornerRadius: PopopxMetrics.radiusControl))
                    .accessibilityHidden(true)
                VStack(alignment: .leading, spacing: 2) {
                    Text(PopopxLocalAIEnginesCopy.entryTitle)
                        .font(PopopxType.emphasis)
                        .foregroundStyle(PopopxPalette.label)
                    Text(PopopxLocalAIEnginesCopy.entrySubtitle)
                        .font(PopopxType.caption)
                        .foregroundStyle(PopopxPalette.labelSecondary)
                        .lineLimit(2)
                        .fixedSize(horizontal: false, vertical: true)
                }
                Spacer(minLength: PopopxMetrics.spaceXS)
                Image(systemName: "chevron.right")
                    .font(PopopxType.microTag)
                    .foregroundStyle(PopopxPalette.labelHint)
            }
            .padding(PopopxMetrics.spaceM)
            .frame(maxWidth: .infinity, alignment: .leading)
            .popopxGlass(
                .lens,
                in: RoundedRectangle(cornerRadius: PopopxMetrics.radiusCard, style: .continuous),
                wash: PopopxPalette.brand
            )
        }
        .buttonStyle(PopopxPressButtonStyle())
        .accessibilityElement(children: .combine)
    }
}

// MARK: - Download gate

/// The Download button's decision, one pure function so the entitlement rule is unit-tested
/// instead of inferred from how a button looks. Entitlement-First, the same union the membership
/// gate already applies everywhere: an active subscription, any remaining bought days, or the
/// running trial allows the download. Only the all-zero state is expired, split the app-wide way
/// (ever bought → subscription expired, else trial expired) so the alert can name the remedy.
///
/// The MNN bridge is deliberately not part of this decision: the bridge is only needed to RUN a
/// model, while downloading and sealing work without it — gating the download on the bridge left
/// every button gray in builds where the engine is dormant.
enum PopopxLocalAIModelGate {
    struct Entitlement: Equatable, Sendable {
        let hasActiveSubscription: Bool
        let remainingDays: Int
        let isTrialActive: Bool
        let hasEverBeenEntitled: Bool
    }

    enum Decision: Equatable, Sendable {
        case allowed
        case expired(PopopxMembershipExpiryKind)
    }

    static func decision(for entitlement: Entitlement) -> Decision {
        if entitlement.hasActiveSubscription || entitlement.remainingDays > 0 || entitlement.isTrialActive {
            return .allowed
        }
        return .expired(entitlement.hasEverBeenEntitled ? .subscriptionExpired : .trialExpired)
    }

    static func canDownload(for entitlement: Entitlement) -> Bool {
        decision(for: entitlement) == .allowed
    }

    /// Whole days left, rounded up. 0 means "no bought time left" — the same reading the Device
    /// Sync entitlement envelope ships, so the Mac and this page never disagree about the number.
    static func remainingDays(untilMs: Int64?, nowMs: Int64) -> Int {
        guard let untilMs, untilMs > nowMs else { return 0 }
        return Int((untilMs - nowMs + 86_399_999) / 86_400_000)
    }
}

// MARK: - Status badge

/// The tier row's status chip, decided by one pure function so a sealed model can never be
/// labelled "Not downloaded": that word is licensed only when no model is on disk. An installed
/// model with a dormant bridge reads "Model ready · engine dormant"; one whose load the memory
/// gate refuses reads "Installed · Not runnable" — the concrete reason renders under the row.
enum PopopxLocalAIEngineBadge: Equatable {
    case ready
    case modelReadyEngineDormant
    case dormant
    case installedNotRunnable
    case notDownloaded
    case alwaysAvailable

    static func badge(
        for tier: PopopxLocalAITier,
        state: PopopxLocalAIEngineState,
        bridgeCompiledIn: Bool,
        anyModelInstalled: Bool
    ) -> PopopxLocalAIEngineBadge {
        if tier == .rulesFallback { return .alwaysAvailable }
        if state.isReady { return .ready }
        guard tier == .mnnOnDevice else { return .notDownloaded }
        if !bridgeCompiledIn {
            return anyModelInstalled ? .modelReadyEngineDormant : .dormant
        }
        return anyModelInstalled ? .installedNotRunnable : .notDownloaded
    }
}

// MARK: - Model

@MainActor
@Observable
final class PopopxLocalAIEnginesModel {
    var policy: PopopxLocalAIPolicy {
        didSet { PopopxLocalAISettings.setPolicy(policy) }
    }
    private(set) var reports: [PopopxLocalAIEngineReport] = []
    private(set) var catalog: [PopopxMNNModelEntry] = []
    private(set) var catalogError: String?
    private(set) var installed: [String: PopopxMNNInstalledModel] = [:]
    private(set) var installs: [String: Double] = [:]
    private(set) var busy: Set<String> = []
    /// The last failed install per model, kept until the next attempt starts. This is the state
    /// the row renders as reason + Retry — an install must never end silently back at "Download".
    private(set) var failures: [String: PopopxMNNInstallFailure] = [:]
    var lastError: String?

    private let router: PopopxLocalAIRouter
    private let manager: PopopxMNNModelManager

    init(router: PopopxLocalAIRouter = .shared, manager: PopopxMNNModelManager = .shared) {
        self.router = router
        self.manager = manager
        self.policy = PopopxLocalAISettings.policy()
    }

    var bridgeCompiledIn: Bool { PopopxMNNEngine.bridgeCompiledIn }

    /// The live entitlement the Download buttons read, mirrored from `PopopxMembershipGate`'s
    /// cached fields. Bought time is converted to whole days so the rule matches the Device Sync
    /// envelope and the unit tests can pin the boundary without a clock.
    var entitlement: PopopxLocalAIModelGate.Entitlement {
        let gate = PopopxMembershipGate.shared
        let now = Date()
        return PopopxLocalAIModelGate.Entitlement(
            hasActiveSubscription: gate.hasActiveSubscription,
            remainingDays: PopopxLocalAIModelGate.remainingDays(
                untilMs: gate.badgeEntitlementExpiresAtMs,
                nowMs: Int64(now.timeIntervalSince1970 * 1_000)
            ),
            isTrialActive: gate.isTrialActive(now: now),
            hasEverBeenEntitled: gate.hasEverBeenEntitled
        )
    }

    var canDownload: Bool { PopopxLocalAIModelGate.canDownload(for: entitlement) }

    /// True when the sealed record on disk is exactly what the signed catalog now lists. The row
    /// renders "Installed · Latest version" from this instead of an unconditional Upgrade
    /// button; Upgrade stays reachable only when the catalog really ships different bytes.
    func isCurrent(_ entry: PopopxMNNModelEntry) -> Bool {
        installed[entry.id]?.matches(entry) == true
    }

    /// The Download/Upgrade tap. Entitled → the real install; expired → the expiry kind, which
    /// the page turns into "why" plus the one-tap jump to the membership paywall.
    /// The preferred-tier policy is deliberately not consulted here: pinning MNN or rules
    /// reroutes chat answers only, and must never gate fetching the weights that make those
    /// rungs real (regression: `testPinnedLocalTiersNeverBlockTheFourBDownload`).
    func requestDownload(_ entry: PopopxMNNModelEntry) async -> PopopxMembershipExpiryKind? {
        switch PopopxLocalAIModelGate.decision(for: entitlement) {
        case .allowed:
            await install(entry)
            return nil
        case let .expired(kind):
            return kind
        }
    }

    func refresh() async {
        switch manager.catalog() {
        case let .success(models):
            catalog = models
            catalogError = nil
        case .failure:
            catalog = []
            catalogError = PopopxLocalAIEnginesCopy.catalogInvalid
        }
        installed = manager.installed()
        reports = await router.reports()
    }

    /// The rung that would answer text under the current policy — same ordering the router
    /// walks, so the hero never disagrees with the actual answer path.
    var activeTextReport: PopopxLocalAIEngineReport? {
        let start = policy.startRank
        for tier in [PopopxLocalAITier.appleNative, .mnnOnDevice] where tier.rank >= start {
            if let report = reports.first(where: { $0.tier == tier }), report.state.isReady {
                return report
            }
        }
        return reports.first { $0.tier == .rulesFallback }
    }

    func install(_ entry: PopopxMNNModelEntry) async {
        guard !busy.contains(entry.id) else { return }
        busy.insert(entry.id)
        failures[entry.id] = nil
        installs[entry.id] = 0
        defer {
            busy.remove(entry.id)
            installs[entry.id] = nil
        }
        do {
            _ = try await manager.install(entry) { [weak self] fraction in
                Task { @MainActor in self?.installs[entry.id] = fraction }
            }
            lastError = nil
        } catch {
            // A user cancellation clears the state; every real failure keeps a named reason
            // under the row so the remedy is visible without guessing.
            failures[entry.id] = PopopxMNNInstallFailure.classify(error)
        }
        installed = manager.installed()
        reports = await router.reports()
    }

    func remove(_ entry: PopopxMNNModelEntry) async {
        guard !busy.contains(entry.id) else { return }
        busy.insert(entry.id)
        defer { busy.remove(entry.id) }
        do {
            try manager.remove(entry.id)
            lastError = nil
        } catch {
            lastError = PopopxLocalAIEnginesCopy.removeFailed
        }
        installed = manager.installed()
        reports = await router.reports()
    }
}

// MARK: - Page

/// The alert payload for a failed download: which model, and the concrete cause. Lives at view
/// level so every entry point (Download, Retry, Upgrade) surfaces the same specific reason.
struct PopopxMNNInstallFailureAlert: Identifiable {
    let entry: PopopxMNNModelEntry
    let failure: PopopxMNNInstallFailure
    var id: String { entry.id }
}

struct PopopxLocalAIEnginesView: View {
    @State private var model = PopopxLocalAIEnginesModel()
    @State private var toast = PopopxToastModel()
    @State private var expiryKind: PopopxMembershipExpiryKind?
    @State private var failureAlert: PopopxMNNInstallFailureAlert?
    @State private var calendarAssistEnabled = PopopxCalendarAssistantSettings.isEnabled()
    @State private var showCalendarBrief = false

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: PopopxMetrics.spaceM) {
                usageGuideCard
                heroCard
                tiersCard
                policyCard
                autoReplyCard
                replyPersonaCard
                calendarAssistCard
                modelsCard
                Text(PopopxLocalAIEnginesCopy.verificationNote)
                    .font(PopopxType.caption)
                    .foregroundStyle(PopopxPalette.labelSecondary)
                    .fixedSize(horizontal: false, vertical: true)
                    .padding(.horizontal, PopopxMetrics.space2XS)
                Text(PopopxLocalAIEnginesCopy.noBundleNote)
                    .font(PopopxType.caption)
                    .foregroundStyle(PopopxPalette.labelSecondary)
                    .fixedSize(horizontal: false, vertical: true)
                    .padding(.horizontal, PopopxMetrics.space2XS)
            }
            .padding(.horizontal, PopopxMetrics.gutter)
            .padding(.vertical, PopopxMetrics.spaceM)
        }
        .popopxToast(toast)
        .sheet(isPresented: $showCalendarBrief) {
            PopopxCalendarBriefSheet()
        }
        .alert(
            expiryKind.map(PopopxLocalAIEnginesCopy.expiryTitle) ?? "",
            isPresented: Binding(
                get: { expiryKind != nil },
                set: { if !$0 { expiryKind = nil } }
            ),
            presenting: expiryKind
        ) { _ in
            Button(PopopxLocalAIEnginesCopy.subscribe) {
                // Present the paywall only after the alert's dismissal finishes; a sheet raised
                // from inside an alert action can otherwise be dropped by the dismissal.
                Task { @MainActor in
                    try? await Task.sleep(for: .milliseconds(250))
                    PopopxMembershipGate.shared.paywallPresented = true
                }
            }
            Button(PopopxLocalAIEnginesCopy.cancel, role: .cancel) {}
        } message: { kind in
            Text(PopopxLocalAIEnginesCopy.expiryMessage(kind))
        }
        .alert(
            failureAlert?.entry.displayName ?? "",
            isPresented: Binding(
                get: { failureAlert != nil },
                set: { if !$0 { failureAlert = nil } }
            ),
            presenting: failureAlert
        ) { alert in
            Button(PopopxLocalAIEnginesCopy.retry) {
                let entry = alert.entry
                Task { @MainActor in
                    // Let the alert's dismissal finish before the row flips back to progress.
                    try? await Task.sleep(for: .milliseconds(250))
                    await attemptDownload(entry)
                }
            }
            Button(PopopxLocalAIEnginesCopy.cancel, role: .cancel) {}
        } message: { alert in
            Text(PopopxMNNInstallFailureCopy.message(alert.failure))
        }
        .task { await model.refresh() }
        .onChange(of: model.lastError) { _, message in
            if let message {
                toast.show(message, kind: .danger)
                model.lastError = nil
            }
        }
    }

    // MARK: Actions

    /// The single entry point behind Download, Retry and Upgrade. A blocked download keeps the
    /// existing entitlement alert; a real failure raises the specific reason — both in the row
    /// (persistent) and in this alert (immediate) — so nothing ever ends in a generic message.
    @MainActor
    private func attemptDownload(_ entry: PopopxMNNModelEntry) async {
        if let kind = await model.requestDownload(entry) {
            expiryKind = kind
            return
        }
        if let failure = model.failures[entry.id] {
            failureAlert = PopopxMNNInstallFailureAlert(entry: entry, failure: failure)
        }
    }

    // MARK: Usage guide

    private var usageGuideCard: some View {
        PopopxSectionCard(PopopxLocalAIEnginesCopy.guideTitle) {
            VStack(alignment: .leading, spacing: PopopxMetrics.spaceXS) {
                Text(PopopxLocalAIEnginesCopy.guideBody)
                    .font(PopopxType.caption)
                    .foregroundStyle(PopopxPalette.labelSecondary)
                    .fixedSize(horizontal: false, vertical: true)
                if !model.bridgeCompiledIn {
                    Text(PopopxLocalAIEnginesCopy.guideBridgeNote)
                        .font(PopopxType.caption)
                        .foregroundStyle(PopopxPalette.labelSecondary)
                        .fixedSize(horizontal: false, vertical: true)
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
        }
    }

    // MARK: Hero

    private var heroCard: some View {
        VStack(alignment: .leading, spacing: PopopxMetrics.spaceS) {
            Text(PopopxLocalAIEnginesCopy.heroTitle)
                .font(PopopxType.caption)
                .foregroundStyle(PopopxPalette.labelSecondary)
            HStack(spacing: PopopxMetrics.spaceXS) {
                Image(systemName: activeTier.symbol)
                    .font(.system(size: 18, weight: .semibold))
                    .foregroundStyle(PopopxPalette.brand)
                    .accessibilityHidden(true)
                Text(activeTier.title)
                    .font(PopopxType.title)
                    .foregroundStyle(PopopxPalette.label)
            }
            if activeTier == .rulesFallback {
                Text(PopopxLocalAIEnginesCopy.heroRulesNote)
                    .font(PopopxType.secondary)
                    .foregroundStyle(PopopxPalette.labelSecondary)
                    .fixedSize(horizontal: false, vertical: true)
            } else if let note = activeReport?.state.note {
                Text(note)
                    .font(PopopxType.secondary)
                    .foregroundStyle(PopopxPalette.labelSecondary)
                    .fixedSize(horizontal: false, vertical: true)
            }
        }
        .padding(PopopxMetrics.spaceL)
        .frame(maxWidth: .infinity, alignment: .leading)
        .popopxGlass(
            .dome,
            in: RoundedRectangle(cornerRadius: PopopxMetrics.radiusCard, style: .continuous),
            wash: PopopxPalette.brand
        )
    }

    private var activeReport: PopopxLocalAIEngineReport? {
        model.reports.first { $0.tier == activeTier }
    }

    private var activeTier: PopopxLocalAITier {
        model.activeTextReport?.tier ?? .rulesFallback
    }

    // MARK: Tiers

    private var tiersCard: some View {
        PopopxSectionCard(PopopxLocalAIEnginesCopy.entryTitle) {
            VStack(alignment: .leading, spacing: PopopxMetrics.spaceS) {
                ForEach(model.reports, id: \.tier) { report in
                    tierRow(report)
                    if report.tier != model.reports.last?.tier {
                        Divider().overlay(PopopxPalette.separator)
                    }
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
        }
    }

    private func tierRow(_ report: PopopxLocalAIEngineReport) -> some View {
        HStack(alignment: .top, spacing: PopopxMetrics.spaceS) {
            Image(systemName: report.tier.symbol)
                .font(.system(size: 15, weight: .semibold))
                .foregroundStyle(report.state.isReady ? PopopxPalette.brand : PopopxPalette.labelHint)
                .frame(width: 24)
                .accessibilityHidden(true)
            VStack(alignment: .leading, spacing: 2) {
                HStack(spacing: PopopxMetrics.spaceXS) {
                    Text(report.tier.title)
                        .font(PopopxType.emphasis)
                        .foregroundStyle(PopopxPalette.label)
                    statusChip(report)
                }
                Text(tierNote(report.tier))
                    .font(PopopxType.caption)
                    .foregroundStyle(PopopxPalette.labelSecondary)
                    .fixedSize(horizontal: false, vertical: true)
                if let reason = report.state.reason {
                    Text(reason)
                        .font(PopopxType.microTag)
                        .foregroundStyle(PopopxPalette.labelHint)
                        .fixedSize(horizontal: false, vertical: true)
                }
            }
            Spacer(minLength: 0)
        }
        .accessibilityElement(children: .combine)
    }

    private func statusChip(_ report: PopopxLocalAIEngineReport) -> some View {
        Text(statusText(report))
            .font(PopopxType.microTag)
            .foregroundStyle(report.state.isReady ? PopopxPalette.brand : PopopxPalette.labelSecondary)
            .padding(.horizontal, PopopxMetrics.spaceXS)
            .padding(.vertical, 2)
            .background(
                (report.state.isReady ? PopopxPalette.brand : PopopxPalette.labelHint).opacity(0.10),
                in: .capsule
            )
    }

    private func statusText(_ report: PopopxLocalAIEngineReport) -> String {
        switch PopopxLocalAIEngineBadge.badge(
            for: report.tier,
            state: report.state,
            bridgeCompiledIn: model.bridgeCompiledIn,
            anyModelInstalled: !model.installed.isEmpty
        ) {
        case .alwaysAvailable: PopopxLocalAIEnginesCopy.alwaysAvailable
        case .ready: PopopxLocalAIEnginesCopy.ready
        case .modelReadyEngineDormant: PopopxLocalAIEnginesCopy.modelReadyEngineDormant
        case .dormant: PopopxLocalAIEnginesCopy.dormant
        case .installedNotRunnable: PopopxLocalAIEnginesCopy.installedNotRunnable
        case .notDownloaded: PopopxLocalAIEnginesCopy.notDownloaded
        }
    }

    private func tierNote(_ tier: PopopxLocalAITier) -> String {
        switch tier {
        case .macNode: PopopxLocalAIEnginesCopy.macRowNote
        case .appleNative: PopopxLocalAIEnginesCopy.appleRowNote
        case .mnnOnDevice: PopopxLocalAIEnginesCopy.mnnRowNote
        case .rulesFallback: PopopxLocalAIEnginesCopy.rulesRowNote
        }
    }

    // MARK: Policy

    private var policyCard: some View {
        PopopxSectionCard(PopopxLocalAIEnginesCopy.policyTitle) {
            VStack(alignment: .leading, spacing: PopopxMetrics.spaceXS) {
                policyRow(.auto, title: PopopxLocalAIEnginesCopy.policyAuto)
                Text(PopopxLocalAIEnginesCopy.policyAutoNote)
                    .font(PopopxType.caption)
                    .foregroundStyle(PopopxPalette.labelSecondary)
                    .fixedSize(horizontal: false, vertical: true)
                    .padding(.bottom, PopopxMetrics.space2XS)
                policyRow(.preferred(.macNode), title: PopopxLocalAIEnginesCopy.policyMac)
                policyRow(.preferred(.appleNative), title: PopopxLocalAIEnginesCopy.policyApple)
                policyRow(.preferred(.mnnOnDevice), title: PopopxLocalAIEnginesCopy.policyMNN)
                policyRow(.preferred(.rulesFallback), title: PopopxLocalAIEnginesCopy.policyRules)
            }
            .frame(maxWidth: .infinity, alignment: .leading)
        }
    }

    private func policyRow(_ policy: PopopxLocalAIPolicy, title: String) -> some View {
        Button {
            PopopxHaptics.selection()
            model.policy = policy
            Task { await model.refresh() }
        } label: {
            HStack(spacing: PopopxMetrics.spaceS) {
                Image(systemName: model.policy == policy ? "checkmark.circle.fill" : "circle")
                    .font(.system(size: 16, weight: .semibold))
                    .foregroundStyle(model.policy == policy ? PopopxPalette.brand : PopopxPalette.labelHint)
                Text(title)
                    .font(PopopxType.secondary)
                    .foregroundStyle(PopopxPalette.label)
                Spacer(minLength: 0)
            }
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityAddTraits(model.policy == policy ? .isSelected : [])
    }

    // MARK: Auto-Reply

    /// The page's other client of the same ladder: replies the assistant drafts (or sends, when
    /// whitelisted) to incoming chat messages. One NavigationLink row, full settings behind it.
    private var autoReplyCard: some View {
        PopopxSectionCard(PopopxAutoReplyCopy.title) {
            NavigationLink {
                PopopxAutoReplySettingsView()
            } label: {
                HStack(spacing: PopopxMetrics.spaceS) {
                    VStack(alignment: .leading, spacing: 2) {
                        Text(PopopxAutoReplyCopy.title)
                            .font(PopopxType.emphasis)
                            .foregroundStyle(PopopxPalette.label)
                        Text(PopopxAutoReplyCopy.subtitle)
                            .font(PopopxType.caption)
                            .foregroundStyle(PopopxPalette.labelSecondary)
                            .fixedSize(horizontal: false, vertical: true)
                    }
                    Spacer(minLength: 0)
                    Image(systemName: "chevron.right")
                        .font(PopopxType.caption)
                        .foregroundStyle(PopopxPalette.labelHint)
                }
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
        }
    }

    // MARK: Reply persona

    /// Manager entry for conversation-tier reply personas: built-in presets, custom templates
    /// and per-chat bindings. Every row and the editor live behind this link.
    private var replyPersonaCard: some View {
        PopopxSectionCard(PopopxReplyPersonaCopy.managerTitle) {
            NavigationLink {
                PopopxReplyPersonaManagerView()
            } label: {
                HStack(spacing: PopopxMetrics.spaceS) {
                    VStack(alignment: .leading, spacing: 2) {
                        Text(PopopxReplyPersonaCopy.managerTitle)
                            .font(PopopxType.emphasis)
                            .foregroundStyle(PopopxPalette.label)
                        Text(PopopxReplyPersonaCopy.subtitle)
                            .font(PopopxType.caption)
                            .foregroundStyle(PopopxPalette.labelSecondary)
                            .fixedSize(horizontal: false, vertical: true)
                    }
                    Spacer(minLength: 0)
                    Image(systemName: "chevron.right")
                        .font(PopopxType.caption)
                        .foregroundStyle(PopopxPalette.labelHint)
                }
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
        }
    }

    // MARK: Calendar assistant

    /// The explicit, default-off switch behind every calendar read. Turning it on asks the OS for
    /// the grant right away — a granted helper then feeds busy hours (never titles) into drafts,
    /// and the brief row shows today's windows without leaving the phone.
    private var calendarAssistCard: some View {
        PopopxSectionCard(footnote: PopopxCalendarAssistantCopy.sectionFooter) {
            VStack(alignment: .leading, spacing: PopopxMetrics.spaceXS) {
                HStack(spacing: PopopxMetrics.spaceS) {
                    VStack(alignment: .leading, spacing: 2) {
                        Text(PopopxCalendarAssistantCopy.sectionTitle)
                            .font(PopopxType.emphasis)
                            .foregroundStyle(PopopxPalette.label)
                            .fixedSize(horizontal: false, vertical: true)
                        if calendarAssistEnabled, !PopopxLocalCalendarBridge.shared.permissionsGranted {
                            Text(PopopxCalendarAssistantCopy.noAccess)
                                .font(PopopxType.caption)
                                .foregroundStyle(PopopxPalette.warningInk)
                        }
                    }
                    Spacer(minLength: 0)
                    Toggle("", isOn: Binding(
                        get: { calendarAssistEnabled },
                        set: { enabled in
                            PopopxHaptics.selection()
                            calendarAssistEnabled = enabled
                            PopopxLocalCalendarBridge.shared.setEnabled(enabled)
                            if enabled {
                                Task { _ = await PopopxLocalCalendarBridge.shared.requestPermissions() }
                            }
                        }
                    ))
                    .labelsHidden()
                }
                if calendarAssistEnabled {
                    Button {
                        showCalendarBrief = true
                    } label: {
                        HStack(spacing: PopopxMetrics.space2XS) {
                            Text(PopopxCalendarAssistantCopy.briefTitle)
                                .font(PopopxType.secondary)
                                .foregroundStyle(PopopxPalette.brand)
                            Spacer(minLength: 0)
                            Image(systemName: "chevron.right")
                                .font(PopopxType.caption)
                                .foregroundStyle(PopopxPalette.labelHint)
                        }
                        .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
        }
    }

    // MARK: Models

    private var modelsCard: some View {
        PopopxSectionCard(PopopxLocalAIEnginesCopy.modelsTitle) {
            VStack(alignment: .leading, spacing: PopopxMetrics.spaceM) {
                Text(PopopxLocalAIEnginesCopy.licenseTag)
                    .font(PopopxType.caption)
                    .foregroundStyle(PopopxPalette.labelSecondary)
                if let error = model.catalogError {
                    Text(error)
                        .font(PopopxType.secondary)
                        .foregroundStyle(PopopxPalette.danger)
                }
                ForEach(model.catalog) { entry in
                    modelRow(entry)
                    if entry.id != model.catalog.last?.id {
                        Divider().overlay(PopopxPalette.separator)
                    }
                }
                if !model.bridgeCompiledIn {
                    Text(PopopxLocalAIEnginesCopy.dormantNote)
                        .font(PopopxType.caption)
                        .foregroundStyle(PopopxPalette.labelSecondary)
                        .fixedSize(horizontal: false, vertical: true)
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
        }
    }

    private func modelRow(_ entry: PopopxMNNModelEntry) -> some View {
        VStack(alignment: .leading, spacing: PopopxMetrics.spaceXS) {
            HStack(alignment: .firstTextBaseline, spacing: PopopxMetrics.spaceXS) {
                Text(entry.displayName)
                    .font(PopopxType.emphasis)
                    .foregroundStyle(PopopxPalette.label)
                if entry.id == PopopxMNNEngine.pocketModelId {
                    Text(PopopxLocalAIEnginesCopy.recommendedBadge)
                        .font(PopopxType.microTag)
                        .foregroundStyle(PopopxPalette.brand)
                        .padding(.horizontal, PopopxMetrics.space2XS)
                        .padding(.vertical, 1)
                        .background(PopopxPalette.brand.opacity(0.12), in: .capsule)
                }
                Text(entry.license)
                    .font(PopopxType.microTag)
                    .foregroundStyle(PopopxPalette.labelSecondary)
                    .padding(.horizontal, PopopxMetrics.space2XS)
                    .padding(.vertical, 1)
                    .background(PopopxPalette.labelHint.opacity(0.10), in: .capsule)
                Spacer(minLength: 0)
            }
            Text("\(entry.quantization) · \(sizeLabel(entry.totalBytes))")
                .font(PopopxType.caption)
                .foregroundStyle(PopopxPalette.labelSecondary)
            if entry.id == PopopxMNNEngine.pocketModelId {
                Text(PopopxLocalAIEnginesCopy.pocketBlurb)
                    .font(PopopxType.caption)
                    .foregroundStyle(PopopxPalette.labelSecondary)
                    .fixedSize(horizontal: false, vertical: true)
            }

            if let fraction = model.installs[entry.id] {
                ProgressView(value: fraction)
                    .tint(PopopxPalette.brand)
                Text(String(format: PopopxLocalAIEnginesCopy.downloadingFormat, Int(fraction * 100)))
                    .font(PopopxType.microTag)
                    .foregroundStyle(PopopxPalette.labelSecondary)
            } else if model.installed[entry.id] != nil {
                HStack(spacing: PopopxMetrics.spaceXS) {
                    Label(PopopxLocalAIEnginesCopy.sealedTag, systemImage: "lock.fill")
                        .font(PopopxType.microTag)
                        .foregroundStyle(PopopxPalette.brand)
                    Spacer(minLength: 0)
                    if model.isCurrent(entry) {
                        Label(PopopxLocalAIEnginesCopy.installedLatest, systemImage: "checkmark.seal.fill")
                            .font(PopopxType.microTag)
                            .foregroundStyle(PopopxPalette.labelSecondary)
                    } else {
                        smallButton(PopopxLocalAIEnginesCopy.upgrade, role: .secondary) {
                            if let kind = await model.requestDownload(entry) {
                                expiryKind = kind
                            } else if let failure = model.failures[entry.id] {
                                failureAlert = PopopxMNNInstallFailureAlert(entry: entry, failure: failure)
                            } else {
                                toast.show(PopopxLocalAIEnginesCopy.sealedTag)
                            }
                        }
                    }
                    smallButton(PopopxLocalAIEnginesCopy.remove, role: .destructive) {
                        await model.remove(entry)
                        if model.lastError == nil { toast.show(PopopxLocalAIEnginesCopy.removedToast) }
                    }
                }
            } else {
                HStack(spacing: PopopxMetrics.spaceXS) {
                    Label(String(format: PopopxLocalAIEnginesCopy.downloadSizeFormat, sizeLabel(entry.totalBytes)), systemImage: "arrow.down.circle")
                        .font(PopopxType.microTag)
                        .foregroundStyle(PopopxPalette.labelSecondary)
                    Spacer(minLength: 0)
                    smallButton(
                        model.failures[entry.id] == nil
                            ? PopopxLocalAIEnginesCopy.download
                            : PopopxLocalAIEnginesCopy.retry,
                        role: .primary
                    ) {
                        await attemptDownload(entry)
                    }
                }
            }
            if let failure = model.failures[entry.id] {
                Label(PopopxMNNInstallFailureCopy.message(failure), systemImage: "exclamationmark.triangle.fill")
                    .font(PopopxType.microTag)
                    .foregroundStyle(PopopxPalette.danger)
                    .fixedSize(horizontal: false, vertical: true)
            }
        }
        .padding(.vertical, PopopxMetrics.space2XS)
        .accessibilityElement(children: .combine)
    }

    private func smallButton(
        _ title: String,
        role: PopopxButtonRole,
        action: @escaping () async -> Void
    ) -> some View {
        PopopxButton(title, role: role, fullWidth: false) {
            await action()
        }
        .font(PopopxType.microTag)
    }

    private func sizeLabel(_ bytes: Int64) -> String {
        PopopxMNNModelSize.label(bytes)
    }
}
