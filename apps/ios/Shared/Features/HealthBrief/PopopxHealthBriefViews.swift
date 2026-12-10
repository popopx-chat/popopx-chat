//
//  PopopxHealthBriefViews.swift
//  POPOPX (iOS)
//
//  The Discover tier surface: a glass quick entry plus the detail page that shows the latest
//  sealed brief, the setup guide for the Shortcuts automation, and the "erase all health
//  records" switch. Copy is written so a reader can verify the privacy claim themselves:
//  nothing runs in the background, the single read happens only when the user's Shortcut fires,
//  the brief is sealed on this phone, and nothing is uploaded.
//

import SwiftUI

// MARK: - Copy

private enum PopopxHealthBriefCopy {
    static let entryTitle = NSLocalizedString("Apple Watch morning brief", comment: "health brief discover entry")
    static let entrySubtitle = NSLocalizedString(
        "Nothing is collected in the background — your Shortcut triggers one local read; everything stays on this phone.",
        comment: "health brief discover entry"
    )

    static let privacyTitle = NSLocalizedString("No background health reads, ever", comment: "health brief")
    static let privacyBody = NSLocalizedString(
        "POPOPX never reads health data in the background. Only when your Shortcut runs does the app read once, seal the brief on this phone, and upload nothing.",
        comment: "health brief"
    )

    static let latestTitle = NSLocalizedString("Latest brief", comment: "health brief")
    static let sealedTag = NSLocalizedString("Sealed on this phone", comment: "health brief")
    static let emptyTitle = NSLocalizedString("No brief yet", comment: "health brief")
    static let emptyBody = NSLocalizedString(
        "Run your 08:00 automation once, or import the template below to try it now.",
        comment: "health brief"
    )

    static let stepsLabel = NSLocalizedString("Steps", comment: "health brief metric")
    static let heartRateLabel = NSLocalizedString("Resting heart rate", comment: "health brief metric")
    static let sleepLabel = NSLocalizedString("Sleep", comment: "health brief metric")
    static let adviceLabel = NSLocalizedString("On-device advice", comment: "health brief")

    static let guideTitle = NSLocalizedString("Set it up once", comment: "health brief guide")
    static let guideStep1 = NSLocalizedString(
        "Create a Personal Automation in Shortcuts that runs every day at 08:00.",
        comment: "health brief guide"
    )
    static let guideStep2 = NSLocalizedString(
        "Add Health actions that read yesterday's steps, resting heart rate and sleep time in minutes.",
        comment: "health brief guide"
    )
    static let guideStep3 = NSLocalizedString(
        "Add the “Log Local Health Briefing” action from POPOPX, map the three values, and turn off Ask Before Running.",
        comment: "health brief guide"
    )
    static let guideStep4 = NSLocalizedString(
        "Or add the “Sync Health Data to POPOPX” action — it reads once when the automation runs.",
        comment: "health brief guide"
    )

    static let openShortcuts = NSLocalizedString("Open Shortcuts", comment: "health brief action")
    static let shortcutsMissing = NSLocalizedString("The Shortcuts app could not be opened.", comment: "health brief action")
    static let copyTemplate = NSLocalizedString("Copy parameter link", comment: "health brief action")
    static let templateCopied = NSLocalizedString("Link template copied", comment: "health brief action")
    static let testImport = NSLocalizedString("Import the template once", comment: "health brief action")
    static let testImported = NSLocalizedString("Template briefing sealed on this phone", comment: "health brief action")
    static let importFailed = NSLocalizedString(
        "The template briefing could not be sealed. Unlock the phone once and try again.",
        comment: "health brief action"
    )

    static let eraseButton = NSLocalizedString("Erase all health records", comment: "health brief erase")
    static let eraseTitle = NSLocalizedString("Erase all health records?", comment: "health brief erase")
    static let eraseMessage = NSLocalizedString(
        "Removes every sealed health brief on this phone. This cannot be undone.",
        comment: "health brief erase"
    )
    static let eraseConfirm = NSLocalizedString("Erase", comment: "health brief erase")
    static let erasedToast = NSLocalizedString("Health records erased", comment: "health brief erase")
    static let eraseFailed = NSLocalizedString("Health records could not be erased.", comment: "health brief erase")
    static let cancel = NSLocalizedString("Cancel", comment: "health brief erase")

    static let trendTitle = NSLocalizedString("Weekly trend", comment: "health brief trend")
    static let trendAnalyzing = NSLocalizedString("Analyzing the last days on this phone…", comment: "health brief trend")
    static let trendNeedsTwo = NSLocalizedString(
        "Two briefs from different days unlock the weekly trend.",
        comment: "health brief trend"
    )
    static let trendRulesTag = NSLocalizedString("Rules engine", comment: "health brief trend")
    static let trendTierFormat = NSLocalizedString("Generated on device — %@", comment: "health brief trend")
    static let macAnalyze = NSLocalizedString("Analyze this week on my Mac node", comment: "health brief trend")
    static let macPairFirst = NSLocalizedString("Pair a Mac node in Discover first.", comment: "health brief trend")
    static let macDelivered = NSLocalizedString(
        "The deep weekly report is on its way from your Mac node.",
        comment: "health brief trend"
    )
    static let macQueued = NSLocalizedString(
        "Your Mac node is offline — the request is queued.",
        comment: "health brief trend"
    )
    static let macRefused = NSLocalizedString(
        "The Mac node did not accept the report request.",
        comment: "health brief trend"
    )

    static let footerNote = NSLocalizedString(
        "Briefs are AES-256-GCM sealed with a device-only key, covered by Panic Wipe, and never uploaded.",
        comment: "health brief"
    )
}

// MARK: - Discover entry

/// The glass quick entry. Styled as the devices tier's tile with a Liquid Glass lens so the
/// card itself makes the "this is local hardware territory" promise.
struct PopopxHealthBriefDiscoverEntry: View {
    var body: some View {
        NavigationLink {
            PopopxHealthBriefView()
                .navigationTitle(PopopxHealthBriefCopy.entryTitle)
                .modifier(ThemedBackground(grouped: true))
        } label: {
            HStack(spacing: PopopxMetrics.spaceS) {
                Image(systemName: "heart.text.square.fill")
                    .font(.system(size: 17, weight: .semibold))
                    .foregroundStyle(PopopxPalette.brand)
                    .frame(width: PopopxMetrics.spaceXL, height: PopopxMetrics.spaceXL)
                    .background(PopopxPalette.brand.opacity(0.10), in: .rect(cornerRadius: PopopxMetrics.radiusControl))
                    .accessibilityHidden(true)
                VStack(alignment: .leading, spacing: 2) {
                    Text(PopopxHealthBriefCopy.entryTitle)
                        .font(PopopxType.emphasis)
                        .foregroundStyle(PopopxPalette.label)
                    Text(PopopxHealthBriefCopy.entrySubtitle)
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

// MARK: - Detail page

struct PopopxHealthBriefView: View {
    @State private var briefs: [PopopxHealthBrief] = []
    @State private var trend: PopopxHealthTrend?
    @State private var trendBusy = false
    @State private var sendingToMac = false
    @State private var toast = PopopxToastModel()
    @State private var confirmingErase = false
    @State private var importing = false

    private let center = PopopxHealthBriefCenter.shared
    private let analyzer = PopopxHealthTrendAnalyzer()

    private var latest: PopopxHealthBrief? { briefs.first }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: PopopxMetrics.spaceM) {
                privacyHero
                latestCard
                trendCard
                guideCard
                actionsCard
                eraseCard
                Text(PopopxHealthBriefCopy.footerNote)
                    .font(PopopxType.caption)
                    .foregroundStyle(PopopxPalette.labelSecondary)
                    .fixedSize(horizontal: false, vertical: true)
                    .padding(.horizontal, PopopxMetrics.space2XS)
            }
            .padding(.horizontal, PopopxMetrics.gutter)
            .padding(.vertical, PopopxMetrics.spaceM)
        }
        .popopxToast(toast)
        .confirmationDialog(
            PopopxHealthBriefCopy.eraseTitle,
            isPresented: $confirmingErase,
            titleVisibility: .visible
        ) {
            Button(PopopxHealthBriefCopy.eraseConfirm, role: .destructive) {
                eraseAll()
            }
            Button(PopopxHealthBriefCopy.cancel, role: .cancel) {}
        } message: {
            Text(PopopxHealthBriefCopy.eraseMessage)
        }
        .onAppear(perform: reload)
        .task { await loadTrend() }
    }

    // MARK: Sections

    /// The privacy promise, on glass: it is the feature's whole thesis, so it gets the dome.
    private var privacyHero: some View {
        VStack(alignment: .leading, spacing: PopopxMetrics.spaceS) {
            HStack(spacing: PopopxMetrics.spaceXS) {
                Image(systemName: "lock.shield.fill")
                    .font(.system(size: 16, weight: .semibold))
                    .foregroundStyle(PopopxPalette.brand)
                    .accessibilityHidden(true)
                Text(PopopxHealthBriefCopy.privacyTitle)
                    .font(PopopxType.emphasis)
                    .foregroundStyle(PopopxPalette.label)
            }
            Text(PopopxHealthBriefCopy.privacyBody)
                .font(PopopxType.secondary)
                .foregroundStyle(PopopxPalette.labelSecondary)
                .fixedSize(horizontal: false, vertical: true)
        }
        .padding(PopopxMetrics.spaceL)
        .frame(maxWidth: .infinity, alignment: .leading)
        .popopxGlass(
            .dome,
            in: RoundedRectangle(cornerRadius: PopopxMetrics.radiusCard, style: .continuous),
            wash: PopopxPalette.brand
        )
    }

    private var latestCard: some View {
        PopopxSectionCard(PopopxHealthBriefCopy.latestTitle) {
            if let latest {
                latestContent(latest)
            } else {
                VStack(alignment: .leading, spacing: PopopxMetrics.spaceXS) {
                    Text(PopopxHealthBriefCopy.emptyTitle)
                        .font(PopopxType.emphasis)
                        .foregroundStyle(PopopxPalette.label)
                    Text(PopopxHealthBriefCopy.emptyBody)
                        .font(PopopxType.secondary)
                        .foregroundStyle(PopopxPalette.labelSecondary)
                        .fixedSize(horizontal: false, vertical: true)
                }
                .frame(maxWidth: .infinity, alignment: .leading)
            }
        }
    }

    private func latestContent(_ brief: PopopxHealthBrief) -> some View {
        VStack(alignment: .leading, spacing: PopopxMetrics.spaceS) {
            HStack(spacing: PopopxMetrics.spaceXS) {
                Text(brief.createdAt.formatted(date: .abbreviated, time: .shortened))
                    .font(PopopxType.caption)
                    .foregroundStyle(PopopxPalette.labelSecondary)
                Spacer(minLength: PopopxMetrics.spaceXS)
                HStack(spacing: 4) {
                    Image(systemName: "lock.fill")
                        .font(.system(size: 9, weight: .semibold))
                    Text(PopopxHealthBriefCopy.sealedTag)
                        .font(PopopxType.microTag)
                }
                .foregroundStyle(PopopxPalette.brand)
                .padding(.horizontal, PopopxMetrics.spaceXS)
                .padding(.vertical, PopopxMetrics.space2XS)
                .background(PopopxPalette.brand.opacity(0.10), in: .capsule)
                .accessibilityElement(children: .combine)
            }

            HStack(alignment: .top, spacing: PopopxMetrics.spaceS) {
                metricTile(
                    value: brief.steps.map { $0.formatted() } ?? "—",
                    label: PopopxHealthBriefCopy.stepsLabel
                )
                metricTile(
                    value: brief.restingHeartRate.map { "\($0) bpm" } ?? "—",
                    label: PopopxHealthBriefCopy.heartRateLabel
                )
                metricTile(
                    value: brief.sleepMinutes.map {
                        PopopxHealthBriefComposer.sleepText(minutes: $0)
                    } ?? "—",
                    label: PopopxHealthBriefCopy.sleepLabel
                )
            }

            Divider()
                .overlay(PopopxPalette.separator)

            Text(PopopxHealthBriefCopy.adviceLabel)
                .font(PopopxType.caption)
                .foregroundStyle(PopopxPalette.labelSecondary)
            Text(brief.text)
                .font(PopopxType.secondary)
                .foregroundStyle(PopopxPalette.label)
                .fixedSize(horizontal: false, vertical: true)
        }
    }

    private func metricTile(value: String, label: String) -> some View {
        VStack(alignment: .leading, spacing: 2) {
            Text(value)
                .font(PopopxType.metric)
                .foregroundStyle(PopopxPalette.label)
                .lineLimit(1)
                .minimumScaleFactor(0.55)
            Text(label)
                .font(PopopxType.microTag)
                .foregroundStyle(PopopxPalette.labelSecondary)
                .lineLimit(1)
                .minimumScaleFactor(0.7)
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .padding(PopopxMetrics.spaceS)
        .background(PopopxPalette.card, in: .rect(cornerRadius: PopopxMetrics.radiusControl))
        .overlay(
            RoundedRectangle(cornerRadius: PopopxMetrics.radiusControl, style: .continuous)
                .strokeBorder(PopopxPalette.hairlineInner, lineWidth: PopopxMetrics.hairline)
        )
        .accessibilityElement(children: .combine)
    }

    private var trendCard: some View {
        PopopxSectionCard(PopopxHealthBriefCopy.trendTitle) {
            VStack(alignment: .leading, spacing: PopopxMetrics.spaceS) {
                if briefs.count < 2 {
                    Text(PopopxHealthBriefCopy.trendNeedsTwo)
                        .font(PopopxType.secondary)
                        .foregroundStyle(PopopxPalette.labelSecondary)
                        .fixedSize(horizontal: false, vertical: true)
                } else if let trend {
                    Text(trend.text)
                        .font(PopopxType.secondary)
                        .foregroundStyle(PopopxPalette.label)
                        .fixedSize(horizontal: false, vertical: true)
                    Text(trendTag(trend))
                        .font(PopopxType.microTag)
                        .foregroundStyle(PopopxPalette.labelSecondary)
                } else if trendBusy {
                    HStack(spacing: PopopxMetrics.spaceXS) {
                        ProgressView()
                        Text(PopopxHealthBriefCopy.trendAnalyzing)
                            .font(PopopxType.caption)
                            .foregroundStyle(PopopxPalette.labelSecondary)
                    }
                } else {
                    Text(PopopxHealthBriefCopy.trendNeedsTwo)
                        .font(PopopxType.secondary)
                        .foregroundStyle(PopopxPalette.labelSecondary)
                        .fixedSize(horizontal: false, vertical: true)
                }

                if PopopxHealthTrendAnalyzer.macReportAvailable {
                    PopopxButton(
                        PopopxHealthBriefCopy.macAnalyze,
                        systemImage: "desktopcomputer",
                        role: .secondary,
                        fullWidth: true,
                        isLoading: sendingToMac
                    ) {
                        await sendTrendToMac()
                    }
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
        }
    }

    private func trendTag(_ trend: PopopxHealthTrend) -> String {
        guard let tier = trend.tier else { return PopopxHealthBriefCopy.trendRulesTag }
        return String(format: PopopxHealthBriefCopy.trendTierFormat, tier.title)
    }

    private var guideCard: some View {
        PopopxSectionCard(PopopxHealthBriefCopy.guideTitle) {
            VStack(alignment: .leading, spacing: PopopxMetrics.spaceS) {
                guideStep(index: 1, text: PopopxHealthBriefCopy.guideStep1)
                guideStep(index: 2, text: PopopxHealthBriefCopy.guideStep2)
                guideStep(index: 3, text: PopopxHealthBriefCopy.guideStep3)
                guideStep(index: 4, text: PopopxHealthBriefCopy.guideStep4)
            }
            .frame(maxWidth: .infinity, alignment: .leading)
        }
    }

    private func guideStep(index: Int, text: String) -> some View {
        HStack(alignment: .top, spacing: PopopxMetrics.spaceS) {
            Text("\(index)")
                .font(PopopxType.microTag)
                .foregroundStyle(PopopxPalette.brand)
                .frame(width: 20, height: 20)
                .background(PopopxPalette.brand.opacity(0.10), in: .circle)
            Text(text)
                .font(PopopxType.secondary)
                .foregroundStyle(PopopxPalette.labelSecondary)
                .fixedSize(horizontal: false, vertical: true)
                .frame(maxWidth: .infinity, alignment: .leading)
        }
        .accessibilityElement(children: .combine)
    }

    private var actionsCard: some View {
        VStack(spacing: PopopxMetrics.spaceXS) {
            PopopxButton(
                PopopxHealthBriefCopy.openShortcuts,
                systemImage: "arrow.up.forward.app",
                role: .primary,
                fullWidth: true
            ) {
                await openShortcuts()
            }
            PopopxButton(
                PopopxHealthBriefCopy.copyTemplate,
                systemImage: "doc.on.doc",
                role: .secondary,
                fullWidth: true
            ) {
                copyTemplate()
            }
            PopopxButton(
                PopopxHealthBriefCopy.testImport,
                systemImage: "tray.and.arrow.down",
                role: .ghost,
                fullWidth: true,
                isLoading: importing
            ) {
                await importTemplate()
            }
        }
    }

    private var eraseCard: some View {
        PopopxButton(
            PopopxHealthBriefCopy.eraseButton,
            systemImage: "trash",
            role: .destructive,
            fullWidth: true
        ) {
            PopopxHaptics.notice(.warning)
            confirmingErase = true
        }
    }

    // MARK: Actions

    @MainActor
    private func reload() {
        briefs = (try? center.history()) ?? []
    }

    @MainActor
    private func openShortcuts() async {
        guard let url = URL(string: "shortcuts://") else { return }
        let opened = await UIApplication.shared.open(url)
        if !opened {
            toast.show(PopopxHealthBriefCopy.shortcutsMissing, kind: .danger)
        }
    }

    @MainActor
    private func copyTemplate() {
        UIPasteboard.general.string = PopopxHealthBriefTemplate.link
        PopopxHaptics.notice(.success)
        toast.show(PopopxHealthBriefCopy.templateCopied)
    }

    /// Exercises the exact production path an automation takes (validation → compose → seal),
    /// just triggered by hand.
    @MainActor
    private func importTemplate() async {
        guard !importing else { return }
        importing = true
        defer { importing = false }
        do {
            _ = try await center.generate(PopopxHealthBriefTemplate.input)
            PopopxHaptics.notice(.success)
            reload()
            trend = await analyzer.analyze()
            toast.show(PopopxHealthBriefCopy.testImported)
        } catch {
            toast.show(PopopxHealthBriefCopy.importFailed, kind: .danger)
        }
    }

    @MainActor
    private func loadTrend() async {
        guard !trendBusy else { return }
        trendBusy = true
        defer { trendBusy = false }
        trend = await analyzer.analyze()
    }

    @MainActor
    private func sendTrendToMac() async {
        guard !sendingToMac else { return }
        sendingToMac = true
        defer { sendingToMac = false }
        guard let result = await analyzer.macDispatch() else {
            toast.show(PopopxHealthBriefCopy.macPairFirst, kind: .danger)
            return
        }
        switch result.status {
        case .delivered:
            PopopxHaptics.notice(.success)
            toast.show(PopopxHealthBriefCopy.macDelivered)
        case .queued:
            toast.show(PopopxHealthBriefCopy.macQueued)
        default:
            toast.show(PopopxHealthBriefCopy.macRefused, kind: .danger)
        }
    }

    @MainActor
    private func eraseAll() {
        do {
            _ = try center.purge()
            reload()
            trend = nil
            toast.show(PopopxHealthBriefCopy.erasedToast)
        } catch {
            toast.show(PopopxHealthBriefCopy.eraseFailed, kind: .danger)
        }
    }
}
