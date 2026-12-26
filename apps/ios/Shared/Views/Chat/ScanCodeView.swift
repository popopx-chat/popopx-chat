//
//  ScanCodeView.swift
//  POPOPX (iOS)
//
//  Created by Evgeny on 10/12/2022.
//  Copyright © 2022 SimpleX Chat. All rights reserved.
//  Modifications Copyright © 2026 POPOPX Chat.
//

import SwiftUI
import CodeScanner

struct ScanCodeView: View {
    @Environment(\.dismiss) var dismiss: DismissAction
    @Binding var connectionVerified: Bool
    var verify: (String?) async -> (Bool, String)?
    /// Single flight for verification: `oncePerCode` only dedupes the *same* code, so a second QR
    /// held up to the camera would otherwise start a second `verify` while the first is running.
    @State private var verifying = false
    @State private var isProcessingScan = false
    @State private var scanLatch = PopopxScanLatch()
    @State private var scanAttempt = 0
    @State private var scanGeneration: UInt = 0
    @State private var pendingPostDismissAlert: PopopxScannerErrorAlert?

    var body: some View {
        VStack(alignment: .leading) {
            ZStack {
                CodeScannerView(
                    codeTypes: [.qr],
                    scanMode: .oncePerCode,
                    isPaused: isProcessingScan,
                    completion: handleScan
                )
                .id(scanAttempt)
                .aspectRatio(1, contentMode: .fit)
                .cornerRadius(12)
                if isProcessingScan {
                    PopopxScannerProcessingOverlay()
                }
            }
            Text("Scan security code from your contact's app.")
                .padding(.top)
        }
        .padding()
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .top)
        .onAppear {
            scanGeneration &+= 1
            verifying = false
            isProcessingScan = false
            scanLatch = PopopxScanLatch()
            pendingPostDismissAlert = nil
        }
        .onDisappear {
            scanGeneration &+= 1
            isProcessingScan = false
            scanLatch = PopopxScanLatch()
            verifying = false
            if let alert = pendingPostDismissAlert {
                pendingPostDismissAlert = nil
                DispatchQueue.main.async {
                    showAlert(alert.title, message: alert.message)
                }
            }
        }
    }

    private func handleScan(_ resp: Result<ScanResult, ScanError>) {
        switch resp {
        case let .success(result):
            guard !isProcessingScan, scanLatch.take() else { return }
            scanGeneration &+= 1
            let generation = scanGeneration
            isProcessingScan = true
            verifying = true
            PopopxScannerTimeout.schedule {
                guard isProcessingScan, scanGeneration == generation else { return }
                finishWithAlert(.timeout)
            }
            let code = result.string
            Task {
                let verdict = await verify(code)
                await MainActor.run {
                    guard scanGeneration == generation else { return }
                    verifying = false
                    if let (ok, _) = verdict {
                        connectionVerified = ok
                        if ok {
                            scanGeneration &+= 1
                            isProcessingScan = false
                            pendingPostDismissAlert = nil
                            dismiss()
                        } else {
                            finishWithAlert(PopopxScannerErrorAlert(
                                title: NSLocalizedString("Incorrect security code!", comment: ""),
                                message: nil
                            ))
                        }
                    } else {
                        // No verdict was produced: re-arm so the next scan can be checked.
                        resetScannerLock()
                    }
                }
            }
        case let .failure(error):
            guard !isProcessingScan else { return }
            logger.error("ScanCodeView.processQRCode QR code error: \(error.localizedDescription)")
            scanGeneration &+= 1
            isProcessingScan = true
            finishWithAlert(.failure(error))
        }
    }

    /// Closes the scanner first; the alert is presented once the pop has finished.
    @MainActor private func finishWithAlert(_ alert: PopopxScannerErrorAlert) {
        scanGeneration &+= 1
        verifying = false
        isProcessingScan = false
        scanLatch = PopopxScanLatch()
        pendingPostDismissAlert = alert
        dismiss()
    }

    private func resetScannerLock() {
        guard isProcessingScan || verifying else { return }
        scanGeneration &+= 1
        scanLatch = PopopxScanLatch()
        scanAttempt += 1
        verifying = false
        isProcessingScan = false
    }
}

struct ScanCodeView_Previews: PreviewProvider {
    static var previews: some View {
        ScanCodeView(connectionVerified: Binding.constant(true), verify: {_ in nil})
    }
}
