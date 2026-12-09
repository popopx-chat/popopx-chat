//
//  PopopxIceServerConfigTests.swift
//  POPOPX Snapshots
//
//  Pins the STUN/TURN list contract of WebRTCClient: comma-separated multi-entry values,
//  inline `user:credential@` relay credentials, the operator's `https://host` spelling for a
//  TLS front on 443, and per-pair grouping into RTCIceServer entries. Every literal here is
//  an `example.invalid` placeholder — real endpoints and credentials never enter this file.
//

import XCTest
@testable import POPOPX

final class PopopxIceServerConfigTests: XCTestCase {

    // MARK: - List splitting

    func testCommaSeparatedListSplitsAndTrims() {
        let entries = WebRTCClient.iceEndpoints("stun:a.example.invalid:443, stun:b.example.invalid:443 ,")
        XCTAssertEqual(entries, ["stun:a.example.invalid:443", "stun:b.example.invalid:443"])
    }

    // MARK: - Single endpoint parsing

    func testParsesPlainHostAndPort() {
        let endpoint = WebRTCClient.parseIceEndpoint("turn:turn1.example.invalid:443")
        XCTAssertEqual(endpoint, WebRTCClient.IceEndpoint(scheme: "turn", host: "turn1.example.invalid", port: 443))
        XCTAssertEqual(endpoint?.hasInlineCredentials, false)
    }

    func testParsesInlineCredentials() {
        let endpoint = WebRTCClient.parseIceEndpoint("turn:popopx_test:secret_test@turn1.example.invalid:443")
        XCTAssertEqual(endpoint?.username, "popopx_test")
        XCTAssertEqual(endpoint?.credential, "secret_test")
        XCTAssertEqual(endpoint?.host, "turn1.example.invalid")
        XCTAssertEqual(endpoint?.port, 443)
        XCTAssertEqual(endpoint?.urlString, "turn:turn1.example.invalid:443")
    }

    func testHTTPSShorthandPinsPort443() {
        let endpoint = WebRTCClient.parseIceEndpoint("stun:https://relay.example.invalid")
        XCTAssertEqual(endpoint?.host, "relay.example.invalid")
        XCTAssertEqual(endpoint?.port, 443)
        XCTAssertEqual(endpoint?.urlString, "stun:relay.example.invalid:443")
    }

    func testHTTPSShorthandKeepsInlineCredentials() {
        let endpoint = WebRTCClient.parseIceEndpoint("turn:popopx_test:secret_test@https://relay.example.invalid")
        XCTAssertEqual(endpoint?.host, "relay.example.invalid")
        XCTAssertEqual(endpoint?.port, 443)
        XCTAssertEqual(endpoint?.username, "popopx_test")
        XCTAssertEqual(endpoint?.credential, "secret_test")
    }

    func testExplicitPortWinsOverShorthandDefault() {
        XCTAssertEqual(WebRTCClient.parseIceEndpoint("turn:https://relay.example.invalid:8443")?.port, 8443)
    }

    func testQueryIsStripped() {
        XCTAssertEqual(WebRTCClient.parseIceEndpoint("turn:host.example.invalid:443?transport=udp")?.port, 443)
    }

    func testBareHostWithoutPortIsRejected() {
        XCTAssertNil(WebRTCClient.parseIceEndpoint("turn:turn1.example.invalid"))
    }

    func testMalformedEntriesAreRejected() {
        let malformed = [
            "",
            "turn1.example.invalid:443",
            "ws:host.example.invalid:443",
            "turn:host.example.invalid:0",
            "turn:host.example.invalid:70000",
            "turn:host.example.invalid:port",
            "turn::443",
            "turn:",
            "turn:https://",
        ]
        for raw in malformed {
            XCTAssertNil(WebRTCClient.parseIceEndpoint(raw), "must reject: \(raw)")
        }
    }

    // MARK: - STUN list normalization

    func testCanonicalSTUNListNormalizesShorthandAndDropsNonSTUN() {
        let raw = "stun:stun1.example.invalid:443, stun:https://relay.example.invalid, turn:ignored.example.invalid:443"
        let urls = WebRTCClient.iceEndpoints(raw).compactMap(WebRTCClient.parseIceEndpoint).filter { $0.isSTUN }.map { $0.urlString }
        XCTAssertEqual(urls, ["stun:stun1.example.invalid:443", "stun:relay.example.invalid:443"])
    }

    // MARK: - Credential grouping

    func testSharedCredentialsFormOneServer() {
        let endpoints = [
            WebRTCClient.IceEndpoint(scheme: "turn", host: "a.example.invalid", port: 443),
            WebRTCClient.IceEndpoint(scheme: "turn", host: "b.example.invalid", port: 443),
        ]
        let groups = WebRTCClient.iceServerGroups(endpoints, sharedUsername: "popopx_test", sharedCredential: "secret_test")
        XCTAssertEqual(groups.count, 1)
        XCTAssertEqual(groups.first?.username, "popopx_test")
        XCTAssertEqual(groups.first?.credential, "secret_test")
        XCTAssertEqual(groups.first?.endpoints.map { $0.host }, ["a.example.invalid", "b.example.invalid"])
        let urls = groups.first?.urlStrings ?? []
        XCTAssertEqual(urls.count, 4)
        XCTAssertTrue(urls.allSatisfy { $0.hasSuffix(":443?transport=tcp") })
        XCTAssertEqual(urls.filter { $0.hasPrefix("turn:") }.count, 2)
        XCTAssertEqual(urls.filter { $0.hasPrefix("turns:") }.count, 2)
    }

    func testInlinePairWinsOverSharedPair() {
        let inline = WebRTCClient.parseIceEndpoint("turn:inline_user:inline_secret@a.example.invalid:443")!
        let plain = WebRTCClient.IceEndpoint(scheme: "turn", host: "b.example.invalid", port: 443)
        let groups = WebRTCClient.iceServerGroups([inline, plain],
                                                  sharedUsername: "popopx_test", sharedCredential: "secret_test")
        XCTAssertEqual(groups.count, 2)
        XCTAssertEqual(groups[0].username, "inline_user")
        XCTAssertEqual(groups[0].credential, "inline_secret")
        XCTAssertEqual(groups[0].endpoints.map { $0.host }, ["a.example.invalid"])
        XCTAssertEqual(groups[1].username, "popopx_test")
        XCTAssertEqual(groups[1].endpoints.map { $0.host }, ["b.example.invalid"])
    }

    func testUsernameOnlyInlineFallsBackToSharedPair() {
        let partial = WebRTCClient.parseIceEndpoint("turn:inline_user@a.example.invalid:443")!
        XCTAssertEqual(partial.hasInlineCredentials, false)
        let groups = WebRTCClient.iceServerGroups([partial],
                                                  sharedUsername: "popopx_test", sharedCredential: "secret_test")
        XCTAssertEqual(groups.count, 1)
        XCTAssertEqual(groups.first?.username, "popopx_test")
    }

    func testInlineCredentialsWorkWithoutSharedPair() {
        let inline = WebRTCClient.parseIceEndpoint("turn:inline_user:inline_secret@a.example.invalid:443")!
        let groups = WebRTCClient.iceServerGroups([inline], sharedUsername: nil, sharedCredential: nil)
        XCTAssertEqual(groups.count, 1)
        XCTAssertEqual(groups.first?.username, "inline_user")
    }

    func testEndpointsWithoutCompletePairAreDropped() {
        let plain = WebRTCClient.IceEndpoint(scheme: "turn", host: "a.example.invalid", port: 443)
        XCTAssertTrue(WebRTCClient.iceServerGroups([plain], sharedUsername: nil, sharedCredential: nil).isEmpty)
        XCTAssertTrue(WebRTCClient.iceServerGroups([plain], sharedUsername: "popopx_test", sharedCredential: nil).isEmpty)
        XCTAssertTrue(WebRTCClient.iceServerGroups([plain], sharedUsername: nil, sharedCredential: "secret_test").isEmpty)
    }

    func testSTUNEntriesNeverBecomeRelayServers() {
        let stun = WebRTCClient.IceEndpoint(scheme: "stun", host: "a.example.invalid", port: 443)
        XCTAssertTrue(WebRTCClient.iceServerGroups([stun],
                                                   sharedUsername: "popopx_test", sharedCredential: "secret_test").isEmpty)
    }

    // MARK: - Build-configuration invariants (hold with placeholders and with a real env)

    func testEveryAdvertisedRelayPortIs443() {
        // The production relays all listen on 443; a 5349 regression silently breaks calls on
        // restrictive networks. The placeholder fallback is 443 as well, so this holds in CI.
        XCTAssertFalse(WebRTCClient.turnEndpoints.isEmpty)
        XCTAssertTrue(WebRTCClient.turnEndpoints.allSatisfy { $0.port == 443 })
    }

    func testConfiguredBuildResolvesEveryRelayEndpoint() {
        let sharedUsername = WebRTCClient.infoPlistSecret(WebRTCClient.turnUsernameKey)
        let sharedCredential = WebRTCClient.infoPlistSecret(WebRTCClient.turnCredentialKey)
        let endpoints = WebRTCClient.turnEndpoints
        let groups = WebRTCClient.iceServerGroups(endpoints, sharedUsername: sharedUsername, sharedCredential: sharedCredential)
        // Counts only — never print endpoint values into a log.
        print("ice-probe relay-endpoints: \(endpoints.count) stun-uris: \(WebRTCClient.stunURIs.count) groups: \(groups.count) urls: \(groups.map { $0.urlStrings.count })")
        let buildCarriesCredentials = sharedUsername != nil || sharedCredential != nil
            || endpoints.contains { $0.hasInlineCredentials }
        if !buildCarriesCredentials {
            XCTAssertTrue(groups.isEmpty, "a credential-less build must not fabricate a relay")
            return
        }
        XCTAssertEqual(groups.reduce(0) { $0 + $1.endpoints.count }, endpoints.count,
                       "every relay endpoint must resolve into a credentialed group")
    }
}
