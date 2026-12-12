//
//  PopopxScanRouterTests.swift
//  POPOPX Snapshots
//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//

import XCTest
import PopopxMeshKit
import POPOPXChat
@testable import POPOPX

/// Pins the shared scan classifier that both scanners use: the desktop pairing page and the
/// generic Scan page must dispatch the same code to the same flow. Fixtures use loopback and
/// `example.invalid` hosts only — no real server addresses.
final class PopopxScanRouterTests: XCTestCase {

    // MARK: - Fixtures

    /// A desktop invitation in the core's wire form (`RCSignedInvitation.strEncode`:
    /// `xrcp:/<ca>@<host>:<port>#/?v=…&app=…&ts=…&skey=…&idkey=…&dh=…(&ssig=…&idsig=…)`).
    /// Every key is filler: classification only reads the coarse shape, the core verifies later.
    private func desktopInvitation(signed: Bool = true) -> String {
        let base = "xrcp:/AbCdEf0123456789@127.0.0.1:5223#/?v=1-1"
            + "&app=%7B%22name%22%3A%22Desktop%22%7D&ts=1700000000"
            + "&skey=AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8"
            + "&idkey=ICEiIyQlJicoKSorLC0uLzAxMjM0NTY3ODk6Ozw9Pj8"
            + "&dh=QEFCQ0RFRkdISUpLTE1OT1BRUlNUVVZXWFlaW1xdXl8"
        return signed ? base + "&ssig=YGFiY2RlZmdoaWprbG1ub3BxcnN0dXY&idsig=eXp7fH1-f4CBig" : base
    }

    /// Published invite-suite vector plaintext ("https-short"): a plain contact link shape.
    private let contactLink = "https://smp8.example.invalid/a#lrdvu2d8A1GumSmoKb2krQmtKhWXq-tyGpHuM7aMwsw"

    /// Published invite-suite vector ("contact"): a sealed `/i/v1/` code.
    private let sealedLink = "https://popopx.chat/i/v1/AAECAwQFBgcICQoLexDnGT5IpFl-wACcrQObHudAO7gZv7imU15HQHe_3sd3iPBOa0ZFc2TNsR_n5sLQxtA2xaQgUMfTnKfCaarbnpB9Wg"

    /// Same shape as `PopopxDeviceSyncWireTests.offerURI` — the Mac's link-device offer.
    private var deviceLinkOffer: String {
        "popopx://link-device?v=1&device=x&did=DID-1&token=ppx-test-token-0123456789abcdef"
            + "&name=Office%20Mac&lan=192.168.1.20&port=57231&iat=1&exp=4102444800000&sig=x&sync=57232"
    }

    /// The legacy PECS pairing code shape pinned by `PopopxPECSOfferTests`.
    private func pecsLegacyCode() throws -> String {
        let key = try XCTUnwrap(Data(popopxPECSHex: "ed54a59fb1ac3a51239351362941b868e85a60e3d7b2485d828821dc7a69c279")).popopxBase64URL
        return "popopx://pair?v=1&pk=ed25519:\(key)&n=0011223344556677"
    }

    // MARK: - Desktop pairing

    func testSignedDesktopInvitationRoutesToDesktopPairing() {
        let invitation = desktopInvitation()
        XCTAssertEqual(PopopxScanRouter.classify(invitation), .desktopPairing(invitation))
    }

    func testUnsignedDesktopInvitationRoutesToDesktopPairing() {
        // The core accepts the unsigned invitation too; the classifier must not require the signatures.
        let invitation = desktopInvitation(signed: false)
        XCTAssertEqual(PopopxScanRouter.classify(invitation), .desktopPairing(invitation))
    }

    func testDesktopShapeNegativeControls() {
        let controls = [
            "xrcp:/only-a-prefix",                                    // no query marker
            "xrcp:/AbCdEf0123456789@127.0.0.1:5223",                  // no #/? marker
            "xrcp:/AbCdEf0123456789@127.0.0.1:5223#/?app=%7B%7D",     // no v= field
            "xrcp:/NoAuthority@Port#/?v=1-1",                         // no ':' in the authority
            "xrcp:/AbCdEf0123456789:5223#/?v=1-1",                    // no '@' in the authority
            "https://127.0.0.1:5223#/?v=1-1",                         // wrong scheme
        ]
        for control in controls {
            XCTAssertEqual(PopopxScanRouter.classify(control), .unknown, "unexpected route for \(control)")
        }
    }

    // MARK: - Chat and device payloads

    func testContactLinkRoutesToChat() {
        // Control first: the fixture really is a plain POPOPX link (core markdown classifier),
        // otherwise the assertion below would pass through the wrong branch.
        XCTAssertTrue(strIsPopopxLink(contactLink), "fixture is not a plain POPOPX link")
        XCTAssertEqual(PopopxScanRouter.classify(contactLink), .chatLink(contactLink))
    }

    func testSealedLinkRoutesToOpaqueChat() {
        XCTAssertTrue(PopopxOpaqueInviteCodec.looksLikeOpaqueLink(sealedLink), "fixture is not a sealed link")
        XCTAssertEqual(PopopxScanRouter.classify(sealedLink), .opaqueChatLink(sealedLink))
    }

    func testDeviceLinkOfferRoutesToDeviceSync() {
        XCTAssertNotNil(PopopxLinkOffer.parse(from: deviceLinkOffer), "fixture is not a link-device offer")
        XCTAssertEqual(PopopxScanRouter.classify(deviceLinkOffer), .deviceLinkOffer(deviceLinkOffer))
    }

    /// Phase 3 splits pairing into step one (`popopx://link-device`, device binding only) and
    /// step three (`xrcp:` account invitation, session + data sync). The two codes must never
    /// borrow each other's flow, in either direction or after scanner whitespace.
    func testStepOneAndStepThreeCodesRouteApart() {
        let stepOne = deviceLinkOffer
        let stepThree = desktopInvitation()
        XCTAssertEqual(PopopxScanRouter.classify(stepOne), .deviceLinkOffer(stepOne))
        XCTAssertEqual(PopopxScanRouter.classify(stepThree), .desktopPairing(stepThree))
        if case .desktopPairing = PopopxScanRouter.classify(stepOne) {
            XCTFail("the step-one device offer must never open the desktop session flow")
        }
        if case .deviceLinkOffer = PopopxScanRouter.classify(stepThree) {
            XCTFail("the step-three account invitation must never open the device authorize card")
        }
        XCTAssertEqual(PopopxScanRouter.classify("  \(stepOne)\n"), .deviceLinkOffer(stepOne))
        XCTAssertEqual(PopopxScanRouter.classify("\t\(stepThree)  \n"), .desktopPairing(stepThree))
    }

    func testPECSLegacyCodeRoutesToPECS() throws {
        let code = try pecsLegacyCode()
        XCTAssertEqual(PopopxScanRouter.classify(code), .pecsPairing(code))
    }

    // MARK: - LAN pairing failure copy

    /// The gate prints 「局域网地址 192.168.x.x:<port>」 beside its code, and the failure alert must
    /// name the same destination: the invitation's authority carries it.
    func testLanInvitationYieldsItsEndpointForFailureCopy() {
        let invitation = "xrcp:/AbCdEf0123456789@192.168.3.161:54938#/?v=1-1&app=%7B%7D&ts=1700000000"
        XCTAssertEqual(PopopxScanRouter.classify(invitation), .desktopPairing(invitation))
        XCTAssertEqual(PopopxScanRouter.desktopPairingEndpoint(invitation), "192.168.3.161:54938")
        XCTAssertEqual(
            PopopxScanRouter.desktopPairingEndpoint("xrcp:/Ab@Cd@192.168.3.161:54938#/?v=1-1"),
            "192.168.3.161:54938",
            "the last @ splits authority from destination, exactly as the core's parser does"
        )
    }

    func testDesktopEndpointNegativeControls() {
        XCTAssertEqual(PopopxScanRouter.desktopPairingEndpoint(desktopInvitation()), "127.0.0.1:5223")
        XCTAssertNil(PopopxScanRouter.desktopPairingEndpoint(deviceLinkOffer), "the step-one form is not xrcp")
        XCTAssertNil(PopopxScanRouter.desktopPairingEndpoint("xrcp:/AbCd@192.168.3.161#/?v=1-1"), "missing port")
        XCTAssertNil(PopopxScanRouter.desktopPairingEndpoint("xrcp:/AbCd@:54938#/?v=1-1"), "missing host")
        XCTAssertNil(PopopxScanRouter.desktopPairingEndpoint("xrcp:/AbCd@192.168.3.161:0#/?v=1-1"), "port out of range")
        XCTAssertNil(PopopxScanRouter.desktopPairingEndpoint("xrcp:/AbCd@192.168.3.161:54938"), "no query marker")
        XCTAssertNil(PopopxScanRouter.desktopPairingEndpoint("https://192.168.3.161:54938#/?v=1-1"), "wrong scheme")
    }

    /// The step-one offer carries the very LAN endpoint the Mac prints (`lan:port`), so the
    /// authorize card and its failure notes can name it.
    func testStepOneOfferCarriesTheLanEndpoint() {
        XCTAssertEqual(PopopxLinkOffer.parse(from: deviceLinkOffer)?.endpoint, "192.168.1.20:57231")
    }

    /// Timeouts and dead sockets must reach the actionable "same Wi-Fi / Local Network" alert;
    /// protocol verdicts keep their specific alerts.
    func testConnectivityFailuresGetTheActionableAlert() {
        XCTAssertTrue(PopopxDesktopConnectFailure.isConnectivityFailure(
            ChatError.errorRemoteCtrl(remoteCtrlError: .timeout)
        ))
        XCTAssertTrue(PopopxDesktopConnectFailure.isConnectivityFailure(
            ChatError.errorAgent(agentError: .RCP(rcpErr: .exception(exception: "Network.Socket.Connect: Connection refused")))
        ))
        XCTAssertTrue(PopopxDesktopConnectFailure.isConnectivityFailure(
            ChatError.errorAgent(agentError: .RCP(rcpErr: .noLocalAddress))
        ))
        XCTAssertFalse(PopopxDesktopConnectFailure.isConnectivityFailure(
            ChatError.errorRemoteCtrl(remoteCtrlError: .badInvitation)
        ))
        XCTAssertFalse(PopopxDesktopConnectFailure.isConnectivityFailure(
            ChatError.errorRemoteCtrl(remoteCtrlError: .busy)
        ))
        XCTAssertFalse(PopopxDesktopConnectFailure.isConnectivityFailure(
            ChatError.errorAgent(agentError: .RCP(rcpErr: .version))
        ))
        XCTAssertFalse(PopopxDesktopConnectFailure.isConnectivityFailure(URLError(.timedOut)), "not a ChatError")
    }

    // MARK: - Fallthrough

    func testNoiseIsUnknown() {
        XCTAssertEqual(PopopxScanRouter.classify("hello world"), .unknown)
        XCTAssertEqual(PopopxScanRouter.classify(""), .unknown)
        XCTAssertEqual(PopopxScanRouter.classify("https://example.test/link-device?v=1"), .unknown)
    }

    func testClassificationTrimsSurroundingWhitespace() {
        let invitation = desktopInvitation()
        XCTAssertEqual(PopopxScanRouter.classify("  \(invitation)\n"), .desktopPairing(invitation))
    }
}
