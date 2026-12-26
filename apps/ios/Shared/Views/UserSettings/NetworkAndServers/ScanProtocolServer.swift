//
//  ScanProtocolServer.swift
//  POPOPX (iOS)
//
//  Created by Evgeny on 19/11/2022.
//  Copyright © 2022 SimpleX Chat. All rights reserved.
//  Modifications Copyright © 2026 POPOPX Chat.
//
// Spec: spec/architecture.md

import SwiftUI
import POPOPXChat
import CodeScanner

struct ScanProtocolServer: View {
    @Environment(\.dismiss) var dismiss: DismissAction
    @Binding var userServers: [UserOperatorServers]
    @Binding var serverErrors: [UserServersError]
    @Binding var serverWarnings: [UserServersWarning]
    @State private var isProcessingScan = false
    @State private var scanLatch = PopopxScanLatch()
    @State private var scanAttempt = 0
    @State private var scanGeneration: UInt = 0
    @State private var alert: PopopxScannerErrorAlert?

    var body: some View {
        VStack(alignment: .leading) {
            Text("Scan server QR code")
                .font(.largeTitle)
                .bold()
                .padding(.vertical)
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
            .padding(.top)
        }
        .padding()
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .top)
        .alert(item: $alert) { scannerAlert in
            Alert(
                title: Text(verbatim: scannerAlert.title),
                message: scannerAlert.message.map { Text(verbatim: $0) },
                dismissButton: .default(Text(NSLocalizedString("Ok", comment: "alert button"))) {
                    resetScannerLock()
                }
            )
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
            PopopxScannerTimeout.schedule {
                guard isProcessingScan, scanGeneration == generation, alert == nil else { return }
                scanGeneration &+= 1
                alert = .timeout
            }
            var server: UserServer = .empty
            server.server = result.string
            addServer(server, $userServers, $serverErrors, $serverWarnings, dismiss)
        case let .failure(error):
            guard !isProcessingScan, alert == nil else { return }
            scanGeneration &+= 1
            isProcessingScan = true
            logger.error("ScanProtocolServer.processQRCode QR code error: \(error.localizedDescription)")
            alert = .failure(error)
        }
    }

    private func resetScannerLock() {
        guard isProcessingScan || alert != nil else { return }
        scanGeneration &+= 1
        alert = nil
        scanLatch = PopopxScanLatch()
        scanAttempt += 1
        isProcessingScan = false
    }
}

struct ScanProtocolServer_Previews: PreviewProvider {
    static var previews: some View {
        ScanProtocolServer(
            userServers: Binding.constant([UserOperatorServers.sampleDataNilOperator]),
            serverErrors: Binding.constant([]),
            serverWarnings: Binding.constant([])
        )
    }
}
