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
    @State private var showCodeError = false
    /// Single flight for verification: `oncePerCode` only dedupes the *same* code, so a second QR
    /// held up to the camera would otherwise start a second `verify` while the first is running.
    @State private var verifying = false

    var body: some View {
        VStack(alignment: .leading) {
            ZStack {
                CodeScannerView(codeTypes: [.qr], scanMode: .oncePerCode, completion: processQRCode)
                    .aspectRatio(1, contentMode: .fit)
                    .cornerRadius(12)
                if verifying {
                    HStack(spacing: 8) {
                        ProgressView()
                        Text("Verifying security code…")
                            .font(.callout)
                    }
                    .padding(.horizontal, 16)
                    .padding(.vertical, 10)
                    .background(.regularMaterial, in: .capsule)
                }
            }
            Text("Scan security code from your contact's app.")
                .padding(.top)
        }
        .padding()
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .top)
        .alert(isPresented: $showCodeError) {
            Alert(title: Text("Incorrect security code!"))
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .top)
    }

    func processQRCode(_ resp: Result<ScanResult, ScanError>) {
        switch resp {
        case let .success(r):
            guard !verifying else { return }
            verifying = true
            Task {
                if let (ok, _) = await verify(r.string) {
                    await MainActor.run {
                        verifying = false
                        connectionVerified = ok
                        if ok {
                            dismiss()
                        } else {
                            showCodeError = true
                        }
                    }
                } else {
                    // No verdict was produced: re-arm so the next scan can be checked.
                    await MainActor.run { verifying = false }
                }
            }
        case let .failure(e):
            logger.error("ScanCodeView.processQRCode QR code error: \(e.localizedDescription)")
            dismiss()
        }
    }
}

struct ScanCodeView_Previews: PreviewProvider {
    static var previews: some View {
        ScanCodeView(connectionVerified: Binding.constant(true), verify: {_ in nil})
    }
}
