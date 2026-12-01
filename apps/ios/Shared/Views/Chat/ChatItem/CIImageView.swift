//
//  CIImageView.swift
//  POPOPX
//
//  Created by JRoberts on 12/04/2022.
//  Copyright © 2022 SimpleX Chat. All rights reserved.
//  Modifications Copyright © 2026 POPOPX Chat.
//
// Spec: spec/client/chat-view.md

import SwiftUI
import POPOPXChat

// Spec: spec/client/chat-view.md#CIImageView
struct CIImageView: View {
    @EnvironmentObject var m: ChatModel
    let chatItem: ChatItem
    var scrollToItem: ((ChatItem.ID) -> Void)? = nil
    var preview: UIImage?
    let maxWidth: CGFloat
    var imgWidth: CGFloat?
    var smallView: Bool = false
    @Binding var showFullScreenImage: Bool
    @State private var blurred: Bool = UserDefaults.standard.integer(forKey: DEFAULT_PRIVACY_MEDIA_BLUR_RADIUS) > 0

    var body: some View {
        let file = chatItem.file
        VStack(alignment: .center, spacing: 6) {
            if let uiImage = getLoadedImage(file) {
                Group { if smallView { smallViewImageView(uiImage) } else { imageView(uiImage) } }
                .fullScreenCover(isPresented: $showFullScreenImage) {
                    FullScreenMediaView(chatItem: chatItem, scrollToItem: scrollToItem, image: uiImage, showView: $showFullScreenImage)
                }
                .if(!smallView) { view in
                    view.modifier(PrivacyBlur(blurred: $blurred))
                }
                .if(!blurred) { v in
                    v.simultaneousGesture(TapGesture().onEnded { showFullScreenImage = true })
                }
                .onChange(of: m.activeCallViewIsCollapsed) { _, _ in
                    showFullScreenImage = false
                }
            } else if let preview {
                Group {
                    if smallView {
                        smallViewImageView(preview)
                    } else {
                        imageView(preview).modifier(PrivacyBlur(blurred: $blurred))
                    }
                }
                    .simultaneousGesture(TapGesture().onEnded {
                        if let file = file {
                            switch file.fileStatus {
                            case .rcvInvitation, .rcvAborted:
                                if let prohibited = file.fileProhibited {
                                    showProhibitedFileAlert(file, prohibited)
                                } else {
                                    m.openWhenReceived(file) { _ in showFullScreenImage = true }
                                    Task {
                                        if let user = m.currentUser {
                                            await receiveFile(user: user, fileId: file.fileId)
                                        }
                                    }
                                }
                            case .rcvAccepted:
                                switch file.fileProtocol {
                                case .xftp:
                                    AlertManager.shared.showAlertMsg(
                                        title: "Waiting for image",
                                        message: "Image will be received when your contact completes uploading it."
                                    )
                                case .smp:
                                    AlertManager.shared.showAlertMsg(
                                        title: "Waiting for image",
                                        message: "Image will be received when your contact is online, please wait or check later!"
                                    )
                                case .local: ()
                                }
                            case .rcvTransfer: () // ?
                            case .rcvComplete: () // ?
                            case .rcvCancelled: () // TODO
                            case let .rcvError(rcvFileError):
                                showFileErrorAlert(rcvFileError, file)
                            case let .rcvWarning(rcvFileError):
                                showFileErrorAlert(rcvFileError, temporary: true)
                            case let .sndError(sndFileError):
                                showFileErrorAlert(sndFileError)
                            case let .sndWarning(sndFileError):
                                showFileErrorAlert(sndFileError, temporary: true)
                            default: ()
                            }
                        }
                    })
            }
        }
        .onDisappear {
            showFullScreenImage = false
        }
    }

    private func imageView(_ img: UIImage) -> some View {
        let w = img.size.width <= img.size.height ? maxWidth * 0.75 : maxWidth
        return ZStack(alignment: .topTrailing) {
            if img.imageData == nil {
                Image(uiImage: img)
                        .resizable()
                        .scaledToFill()
                        .frame(width: w, height: w * heightRatio(img.size))
                        .clipped()
            } else {
                SwiftyGif(image: img, contentMode: .scaleAspectFill)
                        .frame(width: w, height: w * heightRatio(img.size))
                        .clipped()
            }
            if !blurred || !showDownloadButton(chatItem.file?.fileStatus) {
                loadingIndicator()
            }
        }
    }

    private func smallViewImageView(_ img: UIImage) -> some View {
        ZStack(alignment: .topTrailing) {
            if img.imageData == nil {
                Image(uiImage: img)
                    .resizable()
                    .aspectRatio(contentMode: .fill)
                    .frame(width: maxWidth, height: maxWidth)
            } else {
                SwiftyGif(image: img, contentMode: .scaleAspectFill)
                    .frame(width: maxWidth, height: maxWidth)
            }
            if chatItem.file?.showStatusIconInSmallView == true {
                loadingIndicator()
            }
        }
    }

    @ViewBuilder private func loadingIndicator() -> some View {
        if let file = chatItem.file {
            Group {
                switch file.fileStatus {
                case .sndStored:
                    switch file.fileProtocol {
                    case .xftp: progressView()
                    case .smp: EmptyView()
                    case .local: EmptyView()
                    }
                case let .sndTransfer(sndProgress, sndTotal):
                    switch file.fileProtocol {
                    case .xftp: transferProgress(sndProgress, sndTotal)
                    case .smp: progressView()
                    case .local: EmptyView()
                    }
                case .sndComplete: fileIcon("checkmark", 10, 13)
                case .sndCancelled: fileIcon("xmark", 10, 13)
                case .sndError: fileIcon("xmark", 10, 13)
                case .sndWarning: fileIcon("exclamationmark.triangle.fill", 10, 13)
                case .rcvInvitation: fileIcon(file.expired && fileSizeValid(file) ? "xmark" : "arrow.down", 10, 13)
                case .rcvAccepted: fileIcon("ellipsis", 14, 11)
                case .rcvTransfer: progressView()
                case .rcvAborted: fileIcon("exclamationmark.arrow.circlepath", 14, 11)
                case .rcvComplete: EmptyView()
                case .rcvCancelled: fileIcon("xmark", 10, 13)
                case .rcvError: fileIcon("xmark", 10, 13)
                case .rcvWarning: fileIcon("exclamationmark.triangle.fill", 10, 13)
                case .invalid: fileIcon("questionmark", 10, 13)
                }
            }
            // Percent ticks and the final swap to the sent checkmark are both model-driven; this makes
            // the swap a crossfade instead of a cut (the container keys on the status enum, which is
            // Equatable, and the ring/percent carry their own finer-grained animation).
            .transition(.opacity)
            .animation(.easeInOut(duration: 0.25), value: file.fileStatus)
        }
    }

    /// The upload stage of a sending photo: a filling ring with the percentage in the middle, drawn over
    /// the local preview. The core reports transferred/total bytes on the item itself (`sndFileProgressXFTP`
    /// keeps `fileStatus` at `.sndTransfer` and only moves the counters), so this is the determinate form of
    /// the old spinner - no extra progress store. A zero total (an older server, no counters yet) falls back
    /// to the same spinner.
    private func transferProgress(_ sndProgress: Int64, _ sndTotal: Int64) -> some View {
        let side: CGFloat = smallView ? 26 : 34
        let fraction = sndTotal > 0
            ? min(max(Double(sndProgress) / Double(sndTotal), 0), 1)
            : nil
        return ZStack {
            Circle().fill(.black.opacity(0.35))
            if let fraction {
                Circle()
                    .trim(from: 0, to: fraction)
                    .stroke(.white, style: StrokeStyle(lineWidth: 2.5, lineCap: .round))
                    .rotationEffect(.degrees(-90))
                    .animation(.easeOut(duration: 0.3), value: fraction)
                Text(verbatim: "\(Int((fraction * 100).rounded()))%")
                    .font(.system(size: smallView ? 9 : 10, weight: .semibold))
                    .monospacedDigit()
                    .foregroundStyle(.white)
                    .contentTransition(.numericText())
                    .animation(.easeOut(duration: 0.3), value: fraction)
            } else {
                ProgressView()
                    .progressViewStyle(.circular)
                    .tint(.white)
            }
        }
        .frame(width: side, height: side)
        .padding(smallView ? 0 : 4)
    }

    private func fileIcon(_ icon: String, _ size: CGFloat, _ padding: CGFloat) -> some View {
        Image(systemName: icon)
            .resizable()
            .invertedForegroundStyle()
            .aspectRatio(contentMode: .fit)
            .frame(width: size, height: size)
            .padding(padding)
    }

    private func progressView() -> some View {
        ProgressView()
            .progressViewStyle(.circular)
            .frame(width: 20, height: 20)
            .tint(.white)
            .padding(8)
    }

    private func showDownloadButton(_ fileStatus: CIFileStatus?) -> Bool {
        switch fileStatus {
        case .rcvInvitation: true
        case .rcvAborted: true
        default: false
        }
    }
}
