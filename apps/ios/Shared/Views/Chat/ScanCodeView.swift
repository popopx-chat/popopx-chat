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

private enum ScanCodeAlert: Identifiable {
    case scanner(PopopxScannerErrorAlert)
    case incorrectCode

    var id: String {
        switch self {
        case let .scanner(alert): return alert.id.uuidString
        case .incorrectCode: return "incorrectCode"
        }
    }
}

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
    @State private var alert: ScanCodeAlert?

    var body: some View {
        VStack(alignment: .leading) {
            ZStack {
                CodeScannerView(
                    codeTypes: [.qr],
                    scanMode: .oncePerCode,
                    isPaused: isProcessingScan || alert != nil,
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
        .alert(item: $alert) { alert in
            switch alert {
            case let .scanner(scannerAlert):
                return Alert(
                    title: Text(verbatim: scannerAlert.title),
                    message: scannerAlert.message.map { Text(verbatim: $0) },
                    dismissButton: .default(Text(NSLocalizedString("Ok", comment: "alert button"))) {
                        resetScannerLock()
                    }
                )
            case .incorrectCode:
                return Alert(
                    title: Text("Incorrect security code!"),
                    dismissButton: .default(Text(NSLocalizedString("Ok", comment: "alert button"))) {
                        resetScannerLock()
                    }
                )
            }
        }
        .onChange(of: alert?.id) { _, newId in
            if newId == nil {
                resetScannerLock()
            }
        }
        .onDisappear {
            scanGeneration &+= 1
            alert = nil
            scanLatch = PopopxScanLatch()
            if isProcessingScan {
                isProcessingScan = false
            }
        }
    }

    private func handleScan(_ resp: Result<ScanResult, ScanError>) {
        switch resp {
        case let .success(result):
            guard !isProcessingScan, alert == nil, scanLatch.take() else { return }
            scanGeneration &+= 1
            let generation = scanGeneration
            isProcessingScan = true
            verifying = true
            PopopxScannerTimeout.schedule {
                guard isProcessingScan, scanGeneration == generation, alert == nil else { return }
                scanGeneration &+= 1
                alert = .scanner(.timeout)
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
                            resetScannerLock()
                            dismiss()
                        } else {
                            alert = .incorrectCode
                        }
                    } else {
                        // No verdict was produced: re-arm so the next scan can be checked.
                        resetScannerLock()
                    }
                }
            }
        case let .failure(error):
            guard !isProcessingScan, alert == nil else { return }
            scanGeneration &+= 1
            isProcessingScan = true
            logger.error("ScanCodeView.processQRCode QR code error: \(error.localizedDescription)")
            alert = .scanner(.failure(error))
        }
    }

    private func resetScannerLock() {
        guard isProcessingScan || alert != nil || verifying else { return }
        scanGeneration &+= 1
        alert = nil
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
