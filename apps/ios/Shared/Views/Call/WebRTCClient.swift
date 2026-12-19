//
// Created by Avently on 09.02.2023.
// Copyright (c) 2023 SimpleX Chat. All rights reserved.
// Modifications Copyright © 2026 POPOPX Chat.
//
// Spec: spec/services/calls.md

// WebRTC's ObjC completion handlers are annotated @Sendable but its classes are not,
// which the compiler cannot fix from our side; @preconcurrency keeps that from being diagnosed here.
@preconcurrency import WebRTC
import LZString
import SwiftUI
import POPOPXChat

// Spec: spec/services/calls.md#WebRTCClient
final class WebRTCClient: NSObject, RTCVideoViewDelegate, RTCFrameEncryptorDelegate, RTCFrameDecryptorDelegate {
    private static let factory: RTCPeerConnectionFactory = {
        RTCInitializeSSL()
        return RTCPeerConnectionFactory(encoderFactory: VP8EncoderFactory(), decoderFactory: VP8DecoderFactory())
    }()
    private static let ivTagBytes: Int = 28
    private static let enableEncryption: Bool = true
    private static let reconnectTimeout: UInt64 = 30_000_000_000
    private static let iceRestartInterval: UInt64 = 10_000_000_000
    private var chat_ctrl = getChatCtrl()

    struct Call {
        var connection: RTCPeerConnection
        var iceCandidates: IceCandidates
        var localCamera: RTCVideoCapturer?
        var localAudioTrack: RTCAudioTrack?
        var localVideoTrack: RTCVideoTrack?
        var remoteAudioTrack: RTCAudioTrack?
        var remoteVideoTrack: RTCVideoTrack?
        var remoteScreenAudioTrack: RTCAudioTrack?
        var remoteScreenVideoTrack: RTCVideoTrack?
        var device: AVCaptureDevice.Position
        var aesKey: String?
        var frameEncryptor: RTCFrameEncryptor?
        var frameDecryptor: RTCFrameDecryptor?
        var peerHasOldVersion: Bool
        var wasConnected = false
        var reconnection: Task<Void, Never>? = nil
        var iceRestarts: Task<Void, Never>? = nil
    }

    struct NotConnectedCall {
        var audioTrack: RTCAudioTrack?
        var localCameraAndTrack: (RTCVideoCapturer, RTCVideoTrack)?
        var device: AVCaptureDevice.Position = .front
    }

    actor IceCandidates {
        private var candidates: [RTCIceCandidate] = []

        func getAndClear() async -> [RTCIceCandidate] {
            let cs = candidates
            candidates = []
            return cs
        }

        func append(_ c: RTCIceCandidate) async {
            candidates.append(c)
        }
    }

    private let rtcAudioSession =  RTCAudioSession.sharedInstance()
    private let audioQueue = DispatchQueue(label: "com.popopxchat.popopx.audio")
    private let endCallLock = NSLock()
    // Written from WebRTC's callback threads, read at teardown on whichever queue ends the call.
    private let iceTallyLock = NSLock()
    private var localIceTally = IceCandidateTally()
    private var remoteIceTally = IceCandidateTally()
    private var sendCallResponse: (WVAPIMessage) async -> Void
    var activeCall: Call?
    var notConnectedCall: NotConnectedCall?
    private var localRendererAspectRatio: Binding<CGFloat?>

    var cameraRenderers: [RTCVideoRenderer] = []
    var screenRenderers: [RTCVideoRenderer] = []

    @available(*, unavailable)
    override init() {
        fatalError("Unimplemented")
    }

    required init(_ sendCallResponse: @escaping (WVAPIMessage) async -> Void, _ localRendererAspectRatio: Binding<CGFloat?>) {
        self.sendCallResponse = sendCallResponse
        self.localRendererAspectRatio = localRendererAspectRatio
        rtcAudioSession.useManualAudio = CallController.useCallKit()
        rtcAudioSession.isAudioEnabled = !CallController.useCallKit()
        logger.debug("WebRTCClient: rtcAudioSession has manual audio \(self.rtcAudioSession.useManualAudio) and audio enabled \(self.rtcAudioSession.isAudioEnabled)")
        super.init()
    }

    /// The STUN services this build was compiled with. Read back from `Info.plist`, whose value comes
    /// from `$(POPOPX_STUN_URI)` in the git-ignored `apps/ios/Local.xcconfig`: a clone and CI get the
    /// placeholder URI below, while a local production build carries the real endpoints. The value is a
    /// comma-separated list - one endpoint per cluster - so one unreachable cluster no longer takes ICE
    /// discovery down with it. Keeping the literal here would put the operator's infrastructure in the
    /// public repository.
    static let stunURIKey = "POPOPX_STUN_URI"
    static let stunFallbackURI = "stun:stun1.example.invalid:443"

    /// The relay endpoints a call may fall back to, resolved from `$(POPOPX_TURN_URI)` the same way and
    /// with the same comma-separated shape. Hosts and ports are disclosed in `PRIVACY.md` (§ Calls);
    /// the credentials are not in this file, and not in the repository.
    static let turnURIKey = "POPOPX_TURN_URI"
    static let turnFallbackHost = "turn1.example.invalid"
    static let turnFallbackPort = 443

    /// Read back from the built `Info.plist`, whose values come from `$(POPOPX_TURN_USERNAME)` /
    /// `$(POPOPX_TURN_CREDENTIAL)` in `apps/ios/Local.xcconfig` — the git-ignored file that
    /// `Debug.xcconfig:2` and `Release.xcconfig:1` already include. A clone, and CI, has no values.
    static let turnUsernameKey = "POPOPX_TURN_USERNAME"
    static let turnCredentialKey = "POPOPX_TURN_CREDENTIAL"

    /// Splits the comma-separated list a production `Local.xcconfig` writes. A clone's placeholder
    /// value has no comma and comes back as a single entry.
    static func iceEndpoints(_ raw: String) -> [String] {
        raw.split(separator: ",").map { $0.trimmingCharacters(in: .whitespaces) }.filter { !$0.isEmpty }
    }

    static var stunURIs: [String] {
        let parsed = iceEndpoints(infoPlistSecret(stunURIKey) ?? "").compactMap(parseIceEndpoint).filter { $0.isSTUN }
        return parsed.isEmpty ? [stunFallbackURI] : parsed.map { $0.urlString }
    }

    static var turnEndpoints: [IceEndpoint] {
        let parsed = iceEndpoints(infoPlistSecret(turnURIKey) ?? "").compactMap(parseIceEndpoint)
        return parsed.isEmpty
            ? [IceEndpoint(scheme: "turn", host: turnFallbackHost, port: turnFallbackPort)]
            : parsed
    }

    /// One entry of a comma-separated ICE list: `scheme:[user[:credential]@]host[:port][?query]`.
    /// A missing port is a build-configuration error — the old 5349 default is deliberately not
    /// reintroduced — except behind the operator's `https://host` spelling, a TLS front that
    /// always lands on 443.
    struct IceEndpoint: Equatable {
        let scheme: String
        let host: String
        let port: Int
        var username: String? = nil
        var credential: String? = nil

        var urlString: String { "\(scheme):\(host):\(port)" }
        var isSTUN: Bool { scheme == "stun" || scheme == "stuns" }
        var isTurn: Bool { scheme == "turn" || scheme == "turns" }
        var hasInlineCredentials: Bool { username != nil && credential != nil }
    }

    /// Split without URLComponents: `turn:`/`stun:` are not hierarchical URLs. A `user:credential@`
    /// prefix is stripped into the fields — native WebRTC refuses credentials inside an ICE URL — and
    /// an `https://` authority contributes port 443 unless it names a port itself.
    static func parseIceEndpoint(_ raw: String) -> IceEndpoint? {
        guard let colon = raw.firstIndex(of: ":") else { return nil }
        let scheme = raw[..<colon].lowercased()
        guard ["stun", "stuns", "turn", "turns"].contains(String(scheme)) else { return nil }

        var rest = raw[raw.index(after: colon)...]
        rest = rest.split(separator: "?", maxSplits: 1, omittingEmptySubsequences: false)[0]

        var username: String?
        var credential: String?
        if let at = rest.lastIndex(of: "@") {
            let credentials = rest[..<at]
            rest = rest[rest.index(after: at)...]
            if let separator = credentials.firstIndex(of: ":") {
                let user = credentials[..<separator]
                let password = credentials[credentials.index(after: separator)...]
                username = user.isEmpty ? nil : String(user)
                credential = password.isEmpty ? nil : String(password)
            } else {
                username = credentials.isEmpty ? nil : String(credentials)
            }
        }

        var authority = rest
        var shorthandPort: Int?
        if authority.lowercased().hasPrefix("https://") {
            authority = authority.dropFirst("https://".count)
            shorthandPort = 443
        }

        let parts = authority.split(separator: ":", omittingEmptySubsequences: false)
        guard !parts.isEmpty, let first = parts.first, !first.isEmpty, parts.count <= 2 else { return nil }
        let port: Int
        if parts.count == 2 {
            guard let explicit = Int(parts[1]), (1...65535).contains(explicit) else { return nil }
            port = explicit
        } else if let shorthandPort {
            port = shorthandPort
        } else {
            return nil
        }
        return IceEndpoint(scheme: String(scheme), host: String(first), port: port,
                           username: username, credential: credential)
    }

    /// A distinct relay credential pair and the endpoints it covers.
    struct IceServerGroup: Equatable {
        let username: String
        let credential: String
        let endpoints: [IceEndpoint]

        var urlStrings: [String] {
            endpoints.flatMap { endpoint in
                [
                    "turn:\(endpoint.host):\(endpoint.port)?transport=tcp",
                    "turns:\(endpoint.host):\(endpoint.port)?transport=tcp",
                ]
            }
        }
    }

    /// Groups TURN endpoints by the pair that will actually be sent to them: a complete inline
    /// `user:credential@` pair wins for its own endpoint, otherwise the build-wide pair covers it,
    /// otherwise it cannot authenticate and is dropped. Order is first-seen, so the diagnostic
    /// summary and the injected list agree.
    static func iceServerGroups(_ endpoints: [IceEndpoint],
                                sharedUsername: String?,
                                sharedCredential: String?) -> [IceServerGroup] {
        let shared: (username: String, credential: String)? = {
            guard let username = sharedUsername, let credential = sharedCredential,
                  !username.isEmpty, !credential.isEmpty else { return nil }
            return (username, credential)
        }()
        var groups: [IceServerGroup] = []
        for endpoint in endpoints where endpoint.isTurn {
            let pair: (username: String, credential: String)?
            if let username = endpoint.username, let credential = endpoint.credential {
                pair = (username, credential)
            } else {
                pair = shared
            }
            guard let pair else { continue }
            if let index = groups.firstIndex(where: { $0.username == pair.username && $0.credential == pair.credential }) {
                groups[index] = IceServerGroup(username: pair.username, credential: pair.credential,
                                               endpoints: groups[index].endpoints + [endpoint])
            } else {
                groups.append(IceServerGroup(username: pair.username, credential: pair.credential,
                                             endpoints: [endpoint]))
            }
        }
        return groups
    }

    var defaultIceServers: [WebRTC.RTCIceServer] {
        [WebRTC.RTCIceServer(urlStrings: Self.stunURIs)]
    }

    /// Whether this binary can use the TURN relay, in words a reader can act on. Readable without
    /// placing a call (a diagnostic screen can show `summary`), and logged at the start of every call,
    /// so a call that fails on a restrictive network arrives with its cause attached.
    enum TurnConfiguration: Equatable {
        case configured
        case notConfigured(String)

        var summary: String {
            switch self {
            case .configured:
                let endpoints = WebRTCClient.turnEndpoints.map { "\($0.host):\($0.port)" }.joined(separator: ", ")
                return "TURN relay configured from the build (turn/turns over tcp to \(endpoints))"
            case .notConfigured(let reason):
                return "TURN relay not configured: \(reason). Calls use STUN only and cannot connect on networks that block direct peer traffic."
            }
        }
    }

    static let turnConfiguration: TurnConfiguration = {
        let username = WebRTCClient.infoPlistSecret(turnUsernameKey)
        let credential = WebRTCClient.infoPlistSecret(turnCredentialKey)
        // An endpoint with its own inline pair needs no build-wide pair at all; the four messages
        // below only describe the missing-build-pair half of the contract.
        if !WebRTCClient.iceServerGroups(WebRTCClient.turnEndpoints, sharedUsername: username, sharedCredential: credential).isEmpty {
            return .configured
        }
        switch (username != nil, credential != nil) {
        case (true, true):
            return .configured
        case (false, false):
            return .notConfigured("this build has no TURN credentials — POPOPX_TURN_USERNAME and POPOPX_TURN_CREDENTIAL are unset, empty or unexpanded in Info.plist")
        case (true, false):
            return .notConfigured("this build has a TURN username but no credential; a relay that cannot authenticate is refused")
        case (false, true):
            return .notConfigured("this build has a TURN credential but no username; a relay that cannot authenticate is refused")
        }
    }()

    /// TURN servers from the build configuration, or nil when no relay endpoint resolves to a
    /// complete credential pair.
    ///
    /// A half-configured relay is worse than none: under `iceTransportPolicy = .relay` a TURN server
    /// that cannot authenticate ends the call. A build made without `Local.xcconfig` arrives as two
    /// empty strings (measured on a clean build), and a variable that fails to expand at all arrives as
    /// the literal `$(POPOPX_TURN_USERNAME)` — either way it authenticates as garbage. So an endpoint
    /// resolves only when some complete pair covers it: its own inline `user:credential@`, else the
    /// build-wide pair, else it is dropped.
    ///
    /// Endpoints are grouped by their effective pair — one `RTCIceServer` per distinct pair, urls
    /// naming each cluster — because native WebRTC does not accept `user:password@host` inside an
    /// ICE URL, the way `parseRTCIceServer` (`WebRTC.swift:469`) splits a hand-entered server. The
    /// transport is named explicitly because 443 is the only port this deployment listens on for both.
    private func injectedTurnIceServers() -> [WebRTC.RTCIceServer]? {
        let groups = Self.iceServerGroups(
            Self.turnEndpoints,
            sharedUsername: Self.infoPlistSecret(Self.turnUsernameKey),
            sharedCredential: Self.infoPlistSecret(Self.turnCredentialKey)
        )
        guard !groups.isEmpty else { return nil }
        let relays = groups.map { group in
            WebRTC.RTCIceServer(urlStrings: group.urlStrings, username: group.username, credential: group.credential)
        }
        // The STUN floor is kept, otherwise a relay-bearing build could never see the peer's real address
        // and every call would pay the relay's latency.
        return defaultIceServers + relays
    }

    static func infoPlistSecret(_ key: String) -> String? {
        guard let value = Bundle.main.object(forInfoDictionaryKey: key) as? String else { return nil }
        let trimmed = value.trimmingCharacters(in: .whitespacesAndNewlines)
        // A setting that fails to expand survives as `$(POPOPX_…)` mid-string as well as at the
        // start, so the guard has to look anywhere in the value.
        guard !trimmed.isEmpty, !trimmed.contains("$(") else { return nil }
        return trimmed
    }

    /// The URLs of the chosen ICE servers, without any credential material, for the log line.
    private static func describeIceServers(_ servers: [WebRTC.RTCIceServer]) -> String {
        servers.map { $0.urlStrings.joined(separator: " ") }.joined(separator: ", ")
    }

    // Spec: spec/services/calls.md#initializeCall
    func initializeCall(_ iceServers: [WebRTC.RTCIceServer]?, _ mediaType: CallMediaType, _ aesKey: String?, _ relay: Bool?) -> Call {
        // The order is the priority: the servers the peer offers, then the ones entered in settings, then
        // the relay this build was configured with, then STUN. A manually set server must outrank the
        // injected one, or the setting could not override what ships.
        let chosenIceServers = iceServers ?? getWebRTCIceServers() ?? injectedTurnIceServers() ?? defaultIceServers
        logger.debug("WebRTCClient: ICE servers for this call: \(Self.describeIceServers(chosenIceServers), privacy: .public). \(Self.turnConfiguration.summary, privacy: .public)")
        let hasTurnRelay = chosenIceServers.contains { server in
            server.urlStrings.contains { $0.hasPrefix("turn:") || $0.hasPrefix("turns:") }
        }
        if relay == true && !hasTurnRelay {
            logger.error("WebRTCClient: relay-only transport was requested for this call, but no TURN relay is among its ICE servers, so media cannot connect on a network that blocks direct paths. \(Self.turnConfiguration.summary, privacy: .public)")
        }
        resetIceTallies()
        let connection = createPeerConnection(chosenIceServers, relay)
        connection.delegate = self
        let device = notConnectedCall?.device ?? .front
        var localCamera: RTCVideoCapturer? = nil
        var localAudioTrack: RTCAudioTrack? = nil
        var localVideoTrack: RTCVideoTrack? = nil
        if let localCameraAndTrack = notConnectedCall?.localCameraAndTrack {
            (localCamera, localVideoTrack) = localCameraAndTrack
        } else if notConnectedCall == nil && mediaType == .video {
            (localCamera, localVideoTrack) = createVideoTrackAndStartCapture(device)
        }
        if let audioTrack = notConnectedCall?.audioTrack {
            localAudioTrack = audioTrack
        } else if notConnectedCall == nil {
            localAudioTrack = createAudioTrack()
        }
        notConnectedCall?.localCameraAndTrack = nil
        notConnectedCall?.audioTrack = nil

        var frameEncryptor: RTCFrameEncryptor? = nil
        var frameDecryptor: RTCFrameDecryptor? = nil
        if aesKey != nil {
            let encryptor = RTCFrameEncryptor.init(sizeChange: Int32(WebRTCClient.ivTagBytes))
            encryptor.delegate = self
            frameEncryptor = encryptor

            let decryptor = RTCFrameDecryptor.init(sizeChange: 0)
            decryptor.delegate = self
            frameDecryptor = decryptor
        }
        return Call(
            connection: connection,
            iceCandidates: IceCandidates(),
            localCamera: localCamera,
            localAudioTrack: localAudioTrack,
            localVideoTrack: localVideoTrack,
            device: device,
            aesKey: aesKey,
            frameEncryptor: frameEncryptor,
            frameDecryptor: frameDecryptor,
            peerHasOldVersion: false
        )
    }

    // Spec: spec/services/calls.md#createPeerConnection
    func createPeerConnection(_ iceServers: [WebRTC.RTCIceServer], _ relay: Bool?) -> RTCPeerConnection {
        let constraints = RTCMediaConstraints(mandatoryConstraints: nil,
            optionalConstraints: ["DtlsSrtpKeyAgreement": kRTCMediaConstraintsValueTrue])

        guard let connection = WebRTCClient.factory.peerConnection(
            with: getCallConfig(iceServers, relay),
            constraints: constraints, delegate: nil
        )
        else {
            fatalError("Unable to create RTCPeerConnection")
        }
        return connection
    }

    func getCallConfig(_ iceServers: [WebRTC.RTCIceServer], _ relay: Bool?) -> RTCConfiguration {
        let config = RTCConfiguration()
        config.iceServers = iceServers
        config.sdpSemantics = .unifiedPlan
        config.continualGatheringPolicy = .gatherContinually
        config.iceTransportPolicy = relay == true ? .relay : .all
        // Allows to wait 30 sec before `failing` connection if the answer from remote side is not received in time
        config.iceInactiveTimeout = 30_000
        return config
    }

    // Spec: spec/services/calls.md#addIceCandidates
    func addIceCandidates(_ connection: RTCPeerConnection, _ remoteIceCandidates: [RTCIceCandidate]) {
        if !remoteIceCandidates.isEmpty {
            let totals = noteRemoteIceCandidates(remoteIceCandidates)
            logger.debug("WebRTCClient: received remote ICE candidates: \(remoteIceCandidates.count) this batch, totals [\(totals.summary, privacy: .public)]")
        }
        remoteIceCandidates.forEach { candidate in
            connection.add(candidate.toWebRTCCandidate()) { error in
                if let error = error {
                    logger.error("Adding candidate error \(error)")
                }
            }
        }
    }

    private func resetIceTallies() {
        iceTallyLock.lock(); defer { iceTallyLock.unlock() }
        localIceTally = IceCandidateTally()
        remoteIceTally = IceCandidateTally()
    }

    private func noteLocalIceCandidate(_ sdp: String) {
        iceTallyLock.lock(); defer { iceTallyLock.unlock() }
        localIceTally.add(sdp: sdp)
    }

    private func noteRemoteIceCandidates(_ candidates: [RTCIceCandidate]) -> IceCandidateTally {
        iceTallyLock.lock(); defer { iceTallyLock.unlock() }
        for candidate in candidates { remoteIceTally.add(sdp: candidate.candidate) }
        return remoteIceTally
    }

    private func iceTallies() -> (local: IceCandidateTally, remote: IceCandidateTally) {
        iceTallyLock.lock(); defer { iceTallyLock.unlock() }
        return (localIceTally, remoteIceTally)
    }

    // Spec: spec/services/calls.md#sendCallCommand
    func sendCallCommand(command: WCallCommand) async {
        var resp: WCallResponse? = nil
        let pc = activeCall?.connection
        switch command {
        case let .capabilities(media): // outgoing
            let localCameraAndTrack: (RTCVideoCapturer, RTCVideoTrack)? = media == .video
            ? createVideoTrackAndStartCapture(.front)
            : nil
            notConnectedCall = NotConnectedCall(audioTrack: createAudioTrack(), localCameraAndTrack: localCameraAndTrack, device: .front)
            resp = .capabilities(capabilities: CallCapabilities(encryption: WebRTCClient.enableEncryption))
        case let .start(media: media, aesKey, iceServers, relay): // incoming
            logger.debug("starting incoming call - create webrtc session")
            if activeCall != nil { endCall() }
            let encryption = WebRTCClient.enableEncryption
            let call = initializeCall(iceServers?.toWebRTCIceServers(), media, encryption ? aesKey : nil, relay)
            activeCall = call
            setupLocalTracks(true, call)
            let (offer, error) = await call.connection.offer()
            if let offer = offer {
                setupEncryptionForLocalTracks(call)
                resp = .offer(
                    offer: compressToBase64(input: encodeJSON(CustomRTCSessionDescription(type: offer.type.toSdpType(), sdp: offer.sdp))),
                    iceCandidates: compressToBase64(input: encodeJSON(await self.getInitialIceCandidates())),
                    capabilities: CallCapabilities(encryption: encryption)
                )
                self.waitForMoreIceCandidates()
            } else {
                resp = .error(message: "offer error: \(error?.localizedDescription ?? "unknown error")")
            }
        case let .offer(offer, iceCandidates, media, aesKey, iceServers, relay): // outgoing
            if activeCall != nil {
                resp = .error(message: "accept: call already started")
            } else if !WebRTCClient.enableEncryption && aesKey != nil {
                resp = .error(message: "accept: encryption is not supported")
            } else if let offer: CustomRTCSessionDescription = decodeJSON(decompressFromBase64(input: offer)),
                      let remoteIceCandidates: [RTCIceCandidate] = decodeJSON(decompressFromBase64(input: iceCandidates)) {
                let call = initializeCall(iceServers?.toWebRTCIceServers(), media, WebRTCClient.enableEncryption ? aesKey : nil, relay)
                activeCall = call
                let pc = call.connection
                if let type = offer.type, let sdp = offer.sdp {
                    if (try? await pc.setRemoteDescription(RTCSessionDescription(type: type.toWebRTCSdpType(), sdp: sdp))) != nil {
                        setupLocalTracks(false, call)
                        setupEncryptionForLocalTracks(call)
                        pc.transceivers.forEach { transceiver in
                            transceiver.setDirection(.sendRecv, error: nil)
                        }
                        await adaptToOldVersion(pc.transceivers.count <= 2)
                        let (answer, error) = await pc.answer()
                        if let answer = answer {
                            self.addIceCandidates(pc, remoteIceCandidates)
                            resp = .answer(
                                answer: compressToBase64(input: encodeJSON(CustomRTCSessionDescription(type: answer.type.toSdpType(), sdp: answer.sdp))),
                                iceCandidates: compressToBase64(input: encodeJSON(await self.getInitialIceCandidates()))
                            )
                            self.waitForMoreIceCandidates()
                        } else {
                            resp = .error(message: "answer error: \(error?.localizedDescription ?? "unknown error")")
                        }
                    } else {
                        resp = .error(message: "accept: remote description is not set")
                    }
                }
            }
        case let .answer(answer, iceCandidates): // incoming
            if pc == nil {
                resp = .error(message: "answer: call not started")
            } else if pc?.localDescription == nil {
                resp = .error(message: "answer: local description is not set")
            } else if pc?.remoteDescription != nil {
                resp = .error(message: "answer: remote description already set")
            } else if let answer: CustomRTCSessionDescription = decodeJSON(decompressFromBase64(input: answer)),
                      let remoteIceCandidates: [RTCIceCandidate] = decodeJSON(decompressFromBase64(input: iceCandidates)),
                      let type = answer.type, let sdp = answer.sdp,
                      let pc = pc {
                if (try? await pc.setRemoteDescription(RTCSessionDescription(type: type.toWebRTCSdpType(), sdp: sdp))) != nil {
                    var currentDirection: RTCRtpTransceiverDirection = .sendOnly
                    pc.transceivers[2].currentDirection(&currentDirection)
                    await adaptToOldVersion(currentDirection == .sendOnly)
                    addIceCandidates(pc, remoteIceCandidates)
                    resp = .ok
                } else {
                    resp = .error(message: "answer: remote description is not set")
                }
            }
        case let .ice(iceCandidates, session):
            if let pc = pc,
               let remoteIceCandidates: [RTCIceCandidate] = decodeJSON(decompressFromBase64(input: iceCandidates)) {
                if let session {
                    resp = await receiveRestartSession(pc, session, remoteIceCandidates)
                } else {
                    addIceCandidates(pc, remoteIceCandidates)
                    resp = .ok
                }
            } else {
                resp = .error(message: "ice: call not started")
            }
        case let .media(source, enable):
            if activeCall == nil {
                resp = .error(message: "media: call not started")
            } else {
                await enableMedia(source, enable)
                resp = .ok
            }
        case .end:
            // TODO possibly, endCall should be called before returning .ok
            await sendCallResponse(.init(corrId: nil, resp: .ok, command: command))
            endCall()
        }
        if let resp = resp {
            await sendCallResponse(.init(corrId: nil, resp: resp, command: command))
        }
    }

    func getInitialIceCandidates() async -> [RTCIceCandidate] {
        await untilIceComplete(timeoutMs: 750, stepMs: 150) {}
        let candidates = await activeCall?.iceCandidates.getAndClear() ?? []
        logger.debug("WebRTCClient: sending initial ice candidates: \(candidates.count)")
        return candidates
    }

    func waitForMoreIceCandidates() {
        Task {
            await untilIceComplete(timeoutMs: 12000, stepMs: 1500) {
                let candidates = await self.activeCall?.iceCandidates.getAndClear() ?? []
                if candidates.count > 0 {
                    logger.debug("WebRTCClient: sending more ice candidates: \(candidates.count)")
                    await self.sendIceCandidates(candidates)
                }
            }
        }
    }

    private func startReconnecting(_ connection: RTCPeerConnection) async {
        activeCall?.reconnection = Task {
            _ = try? await Task.sleep(nanoseconds: WebRTCClient.reconnectTimeout)
            if Task.isCancelled { return }
            await sendConnectionState(connection, "disconnected")
            endCall()
        }
        // Only the party that sent the initial offer restarts ICE, so that restart offers never collide
        if connection.localDescription?.type == .offer {
            activeCall?.iceRestarts = Task {
                while !Task.isCancelled {
                    await restartIce(connection)
                    _ = try? await Task.sleep(nanoseconds: WebRTCClient.iceRestartInterval)
                }
            }
        }
        await sendConnectionState(connection, "reconnecting")
    }

    private func stopReconnecting() {
        activeCall?.reconnection?.cancel()
        activeCall?.reconnection = nil
        activeCall?.iceRestarts?.cancel()
        activeCall?.iceRestarts = nil
    }

    private func restartIce(_ connection: RTCPeerConnection) async {
        // the previous restart offer is not answered yet
        if connection.signalingState != .stable { return }
        let (offer, error) = await connection.offer(iceRestart: true)
        if let offer {
            await sendRestartSession(offer)
        } else {
            logger.error("WebRTCClient: ICE restart error: \(error?.localizedDescription ?? "unknown error")")
        }
    }

    private func receiveRestartSession(_ pc: RTCPeerConnection, _ session: String, _ remoteIceCandidates: [RTCIceCandidate]) async -> WCallResponse {
        guard let desc: CustomRTCSessionDescription = decodeJSON(decompressFromBase64(input: session)),
              let type = desc.type, let sdp = desc.sdp else {
            return .error(message: "ice: invalid session")
        }
        let remoteDesc = RTCSessionDescription(type: type.toWebRTCSdpType(), sdp: sdp)
        if type == .offer && pc.localDescription?.type != .offer {
            if (try? await pc.setRemoteDescription(remoteDesc)) == nil {
                return .error(message: "ice: remote offer is not set")
            }
            let (answer, error) = await pc.answer()
            guard let answer else {
                return .error(message: "ice: answer error: \(error?.localizedDescription ?? "unknown error")")
            }
            addIceCandidates(pc, remoteIceCandidates)
            await sendRestartSession(answer)
        } else if type == .answer && pc.signalingState == .haveLocalOffer {
            if (try? await pc.setRemoteDescription(remoteDesc)) == nil {
                return .error(message: "ice: remote answer is not set")
            }
            addIceCandidates(pc, remoteIceCandidates)
        } else {
            return .error(message: "ice: unexpected ICE restart \(type.rawValue)")
        }
        return .ok
    }

    private func sendRestartSession(_ desc: RTCSessionDescription) async {
        await sendCallResponse(.init(
            corrId: nil,
            resp: .ice(
                iceCandidates: compressToBase64(input: encodeJSON(await getInitialIceCandidates())),
                session: compressToBase64(input: encodeJSON(CustomRTCSessionDescription(type: desc.type.toSdpType(), sdp: desc.sdp)))
            ),
            command: nil)
        )
        waitForMoreIceCandidates()
    }

    private func sendConnectionState(_ connection: RTCPeerConnection, _ connectionState: String) async {
        guard let iceConnectionState = connection.iceConnectionState.toString(),
              let iceGatheringState = connection.iceGatheringState.toString(),
              let signalingState = connection.signalingState.toString()
        else {
            return
        }
        await sendCallResponse(.init(
            corrId: nil,
            resp: .connection(state: ConnectionState(
                connectionState: connectionState,
                iceConnectionState: iceConnectionState,
                iceGatheringState: iceGatheringState,
                signalingState: signalingState)
            ),
            command: nil)
        )
    }

    // Spec: spec/services/calls.md#sendIceCandidates
    func sendIceCandidates(_ candidates: [RTCIceCandidate]) async {
        await self.sendCallResponse(.init(
            corrId: nil,
            resp: .ice(iceCandidates: compressToBase64(input: encodeJSON(candidates))),
            command: nil)
        )
    }

    func setupMuteUnmuteListener(_ transceiver: RTCRtpTransceiver, _ track: RTCMediaStreamTrack) {
        // logger.log("Setting up mute/unmute listener in the call without encryption for mid = \(transceiver.mid)")
        Task {
            var lastBytesReceived: Int64 = 0
            // muted initially
            var mutedSeconds = 4
            while let call = self.activeCall, transceiver.receiver.track?.readyState == .live {
                let stats: RTCStatisticsReport = await call.connection.statistics(for: transceiver.receiver)
                let stat = stats.statistics.values.first(where: { stat in stat.type == "inbound-rtp"})
                if let stat {
                    //logger.debug("Stat \(stat.debugDescription)")
                    let bytes = stat.values["bytesReceived"] as! Int64
                    if bytes <= lastBytesReceived {
                        mutedSeconds += 1
                        if mutedSeconds == 3 {
                            await MainActor.run {
                                self.onMediaMuteUnmute(transceiver.mid, true)
                            }
                        }
                    } else {
                        if mutedSeconds >= 3 {
                            await MainActor.run {
                                self.onMediaMuteUnmute(transceiver.mid, false)
                            }
                        }
                        lastBytesReceived = bytes
                        mutedSeconds = 0
                    }
                }
                try? await Task.sleep(nanoseconds: 1000_000000)
            }
        }
    }

    @MainActor
    func onMediaMuteUnmute(_ transceiverMid: String?, _ mute: Bool) {
        guard let activeCall = ChatModel.shared.activeCall else { return }
        let source = mediaSourceFromTransceiverMid(transceiverMid)
        logger.log("Mute/unmute \(source.rawValue) track = \(mute) with mid = \(transceiverMid ?? "nil")")
        if source == .mic && activeCall.peerMediaSources.mic == mute {
            activeCall.peerMediaSources.mic = !mute
        } else if (source == .camera && activeCall.peerMediaSources.camera == mute) {
            activeCall.peerMediaSources.camera = !mute
        } else if (source == .screenAudio && activeCall.peerMediaSources.screenAudio == mute) {
            activeCall.peerMediaSources.screenAudio = !mute
        } else if (source == .screenVideo && activeCall.peerMediaSources.screenVideo == mute) {
            activeCall.peerMediaSources.screenVideo = !mute
        }
    }

    // Spec: spec/services/calls.md#enableMedia
    @MainActor
    func enableMedia(_ source: CallMediaSource, _ enable: Bool) {
        logger.debug("WebRTCClient: enabling media \(source.rawValue) \(enable)")
        source == .camera ? setCameraEnabled(enable) : setAudioEnabled(enable)
    }

    @MainActor
    func adaptToOldVersion(_ peerHasOldVersion: Bool) {
        activeCall?.peerHasOldVersion = peerHasOldVersion
        if peerHasOldVersion {
            logger.debug("The peer has an old version. Remote audio track is nil = \(self.activeCall?.remoteAudioTrack == nil), video = \(self.activeCall?.remoteVideoTrack == nil)")
            onMediaMuteUnmute("0", false)
            if activeCall?.remoteVideoTrack != nil {
                onMediaMuteUnmute("1", false)
            }
            if ChatModel.shared.activeCall?.localMediaSources.camera == true && ChatModel.shared.activeCall?.peerMediaSources.camera == false {
                logger.debug("Stopping video track for the old version")
                activeCall?.connection.senders[1].track = nil
                ChatModel.shared.activeCall?.localMediaSources.camera = false
                (activeCall?.localCamera as? RTCCameraVideoCapturer)?.stopCapture()
                activeCall?.localCamera = nil
                activeCall?.localVideoTrack = nil
            }
        }
    }

    func addLocalRenderer(_ renderer: RTCMTLVideoView) {
        if let activeCall {
            if let track = activeCall.localVideoTrack {
                track.add(renderer)
            }
        } else if let notConnectedCall {
            if let track = notConnectedCall.localCameraAndTrack?.1 {
                track.add(renderer)
            }
        }
        // To get width and height of a frame, see videoView(videoView:, didChangeVideoSize)
        renderer.delegate = self
    }

    func removeLocalRenderer(_ renderer: RTCMTLVideoView) {
        if let activeCall {
            if let track = activeCall.localVideoTrack {
                track.remove(renderer)
            }
        } else if let notConnectedCall {
            if let track = notConnectedCall.localCameraAndTrack?.1 {
                track.remove(renderer)
            }
        }
        renderer.delegate = nil
    }

    func videoView(_ videoView: RTCVideoRenderer, didChangeVideoSize size: CGSize) {
        guard size.height > 0 else { return }
        localRendererAspectRatio.wrappedValue = size.width / size.height
    }

    // Spec: spec/services/calls.md#setupLocalTracks
    func setupLocalTracks(_ incomingCall: Bool, _ call: Call) {
        let pc = call.connection
        let transceivers = call.connection.transceivers
        let audioTrack = call.localAudioTrack
        let videoTrack = call.localVideoTrack

        if incomingCall {
            let micCameraInit = RTCRtpTransceiverInit()
            // streamIds required for old versions which adds tracks from stream, not from track property
            micCameraInit.streamIds = ["micCamera"]

            let screenAudioVideoInit = RTCRtpTransceiverInit()
            screenAudioVideoInit.streamIds = ["screenAudioVideo"]

            // incoming call, no transceivers yet. But they should be added in order: mic, camera, screen audio, screen video
            // mid = 0, mic
            if let audioTrack {
                pc.addTransceiver(with: audioTrack, init: micCameraInit)
            } else {
                pc.addTransceiver(of: .audio, init: micCameraInit)
            }
            // mid = 1, camera
            if let videoTrack {
                pc.addTransceiver(with: videoTrack, init: micCameraInit)
            } else {
                pc.addTransceiver(of: .video, init: micCameraInit)
            }
            // mid = 2, screenAudio
            pc.addTransceiver(of: .audio, init: screenAudioVideoInit)
            // mid = 3, screenVideo
            pc.addTransceiver(of: .video, init: screenAudioVideoInit)
        } else {
            // new version
            if transceivers.count > 2 {
                // Outgoing call. All transceivers are ready. Don't addTrack() because it will create new transceivers, replace existing (nil) tracks
                transceivers
                    .first(where: { elem in mediaSourceFromTransceiverMid(elem.mid) == .mic })?
                    .sender.track = audioTrack
                transceivers
                    .first(where: { elem in mediaSourceFromTransceiverMid(elem.mid) == .camera })?
                    .sender.track = videoTrack
            } else {
                // old version, only two transceivers
                if let audioTrack {
                    pc.add(audioTrack, streamIds: ["micCamera"])
                } else {
                    // it's important to have any track in order to be able to turn it on again (currently it's off)
                    let sender = pc.add(createAudioTrack(), streamIds: ["micCamera"])
                    sender?.track = nil
                }
                if let videoTrack {
                    pc.add(videoTrack, streamIds: ["micCamera"])
                } else {
                    // it's important to have any track in order to be able to turn it on again (currently it's off)
                    let localVideoSource = WebRTCClient.factory.videoSource()
                    let localVideoTrack = WebRTCClient.factory.videoTrack(with: localVideoSource, trackId: "video0")
                    let sender = pc.add(localVideoTrack, streamIds: ["micCamera"])
                    sender?.track = nil
                }
            }
        }
        setAudioSendersActive(pc)
    }

    // WebRTC starts an audio sender's stream without a track too, and sends the microphone on it unmuted (M156): the screen
    // audio sender, which has no track, sent the microphone, also when it was muted. So only senders with a track are active.
    func setAudioSendersActive(_ connection: RTCPeerConnection) {
        for transceiver in connection.transceivers where transceiver.mediaType == .audio {
            let sender = transceiver.sender
            let active = sender.track != nil
            let parameters = sender.parameters
            if parameters.encodings.contains(where: { $0.isActive != active }) {
                parameters.encodings.forEach { $0.isActive = active }
                sender.parameters = parameters
            }
        }
    }

    func mediaSourceFromTransceiverMid(_ mid: String?) -> CallMediaSource {
        switch mid {
        case "0":
            return .mic
        case "1":
            return .camera
        case "2":
            return .screenAudio
        case "3":
            return .screenVideo
        default:
            return .unknown
        }
    }

    // Should be called after local description set
    // Spec: spec/services/calls.md#setupEncryptionForLocalTracks
    func setupEncryptionForLocalTracks(_ call: Call) {
        if let encryptor = call.frameEncryptor {
            call.connection.senders.forEach { $0.setRtcFrameEncryptor(encryptor) }
        }
    }

    func frameDecryptor(_ decryptor: RTCFrameDecryptor, mediaType: RTCRtpMediaType, withFrame encrypted: Data) -> Data? {
        guard encrypted.count > 0 else { return nil }
        let isKeyFrame = encrypted[0] & 1 == 0
        let clearTextBytesSize = mediaType.rawValue == 0 ? 1 : isKeyFrame ? 10 : 3
        guard encrypted.count >= clearTextBytesSize + WebRTCClient.ivTagBytes else { return nil }
        if var key: [CChar] = activeCall?.aesKey?.cString(using: .utf8),
           let pointer: UnsafeMutableRawPointer = malloc(encrypted.count) {
            memcpy(pointer, (encrypted as NSData).bytes, encrypted.count)
            HaskellFFIExecutor.shared.ensureInitializedSync()
            guard checkCrypto("decrypt", chat_decrypt_media(&key, pointer.advanced(by: clearTextBytesSize), Int32(encrypted.count - clearTextBytesSize))) else {
                free(pointer)
                return nil
            }
            return Data(bytesNoCopy: pointer, count: encrypted.count - WebRTCClient.ivTagBytes, deallocator: .free)
        } else {
            return nil
        }
    }

    func frameEncryptor(_ encryptor: RTCFrameEncryptor, mediaType: RTCRtpMediaType, withFrame unencrypted: Data) -> Data? {
        guard unencrypted.count > 0 else { return nil }
        let isKeyFrame = unencrypted[0] & 1 == 0
        let clearTextBytesSize = mediaType.rawValue == 0 ? 1 : isKeyFrame ? 10 : 3
        guard unencrypted.count >= clearTextBytesSize else { return nil }
        if var key: [CChar] = activeCall?.aesKey?.cString(using: .utf8),
           let pointer: UnsafeMutableRawPointer = malloc(unencrypted.count + WebRTCClient.ivTagBytes) {
            memcpy(pointer, (unencrypted as NSData).bytes, unencrypted.count)
            HaskellFFIExecutor.shared.ensureInitializedSync()
            guard checkCrypto("encrypt", chat_encrypt_media(chat_ctrl, &key, pointer.advanced(by: clearTextBytesSize), Int32(unencrypted.count + WebRTCClient.ivTagBytes - clearTextBytesSize))) else {
                free(pointer)
                return nil
            }
            return Data(bytesNoCopy: pointer, count: unencrypted.count + WebRTCClient.ivTagBytes, deallocator: .free)
        } else {
            return nil
        }
    }

    private func checkCrypto(_ op: String, _ r: UnsafeMutablePointer<CChar>?) -> Bool {
        guard let r = r else { return true }
        let err = fromCString(r)
        if err != "" {
            logger.error("\(op) error: \(err)")
            return false
        }
        return true
    }

    func addRemoteCameraRenderer(_ renderer: RTCVideoRenderer) {
        if activeCall?.remoteVideoTrack != nil {
            activeCall?.remoteVideoTrack?.add(renderer)
        } else {
            cameraRenderers.append(renderer)
        }
    }

    func removeRemoteCameraRenderer(_ renderer: RTCVideoRenderer) {
        if activeCall?.remoteVideoTrack != nil {
            activeCall?.remoteVideoTrack?.remove(renderer)
        } else {
            cameraRenderers.removeAll(where: { $0.isEqual(renderer) })
        }
    }

    func addRemoteScreenRenderer(_ renderer: RTCVideoRenderer) {
        if activeCall?.remoteScreenVideoTrack != nil {
            activeCall?.remoteScreenVideoTrack?.add(renderer)
        } else {
            screenRenderers.append(renderer)
        }
    }

    func removeRemoteScreenRenderer(_ renderer: RTCVideoRenderer) {
        if activeCall?.remoteScreenVideoTrack != nil {
            activeCall?.remoteScreenVideoTrack?.remove(renderer)
        } else {
            screenRenderers.removeAll(where: { $0.isEqual(renderer) })
        }
    }

    // Spec: spec/services/calls.md#startCaptureLocalVideo
    func startCaptureLocalVideo(_ device: AVCaptureDevice.Position?, _ capturer: RTCVideoCapturer?) {
#if targetEnvironment(simulator)
        guard
            let capturer = (capturer ?? activeCall?.localCamera ?? notConnectedCall?.localCameraAndTrack?.0) as? RTCFileVideoCapturer
        else {
            logger.error("Unable to work with a file capturer")
            return
        }
        // The simulator has no camera: video is emulated by playing sounds/video.mp4, and
        // RTCFileVideoCapturer segfaults when that file is missing. Stay on audio-only instead.
        guard Bundle.main.url(forResource: "video", withExtension: "mp4", subdirectory: "sounds") != nil else {
            logger.error("Simulator video capture is unavailable: sounds/video.mp4 is not bundled")
            return
        }
        capturer.stopCapture()
        // Drag video file named `video.mp4` to `sounds` directory in the project from any other path in filesystem
        capturer.startCapturing(fromFileNamed: "sounds/video.mp4")
#else
        guard
            let capturer = capturer as? RTCCameraVideoCapturer,
            let camera = (RTCCameraVideoCapturer.captureDevices().first { $0.position == device })
        else {
            logger.error("Unable to find a camera or local track")
            return
        }

        let supported = RTCCameraVideoCapturer.supportedFormats(for: camera)
        let height: (AVCaptureDevice.Format) -> Int32 = { (format: AVCaptureDevice.Format) in CMVideoFormatDescriptionGetDimensions(format.formatDescription).height }
        let format = supported.first(where: { height($0) == 1280 })
                    ?? supported.first(where: { height($0) >= 480 && height($0) < 1280 })
                    ?? supported.first(where: { height($0) > 1280 })
        guard
            let format = format,
            let fps = format.videoSupportedFrameRateRanges.max(by: { $0.maxFrameRate < $1.maxFrameRate })
        else {
            logger.error("Unable to find any format for camera or to choose FPS")
            return
        }

        logger.debug("Format for camera is \(format.description)")

        capturer.stopCapture()
        capturer.startCapture(with: camera,
            format: format,
            fps: Int(min(24, fps.maxFrameRate)))
#endif
    }

    private func createAudioTrack() -> RTCAudioTrack {
        let audioConstrains = RTCMediaConstraints(mandatoryConstraints: nil, optionalConstraints: nil)
        let audioSource = WebRTCClient.factory.audioSource(with: audioConstrains)
        let audioTrack = WebRTCClient.factory.audioTrack(with: audioSource, trackId: "audio0")
        return audioTrack
    }

    private func createVideoTrackAndStartCapture(_ device: AVCaptureDevice.Position) -> (RTCVideoCapturer, RTCVideoTrack) {
        let localVideoSource = WebRTCClient.factory.videoSource()

        #if targetEnvironment(simulator)
        let localCamera = RTCFileVideoCapturer(delegate: localVideoSource)
        #else
        let localCamera = RTCCameraVideoCapturer(delegate: localVideoSource)
        #endif

        let localVideoTrack = WebRTCClient.factory.videoTrack(with: localVideoSource, trackId: "video0")
        startCaptureLocalVideo(device, localCamera)
        return (localCamera, localVideoTrack)
    }

    // Spec: spec/services/calls.md#endCall
    func endCall() {
        if #available(iOS 16.0, *) {
            _endCall()
        } else {
            // Fixes `connection.close()` getting locked up in iOS15
            DispatchQueue.global(qos: .utility).async { self._endCall() }
        }
    }

    private func _endCall() {
        (notConnectedCall?.localCameraAndTrack?.0 as? RTCCameraVideoCapturer)?.stopCapture()
        // The end command and the call view ending it on disappearing both end the call: closing the connection from
        // both at once froze the app (CI run 41311546712), so only the first takes the call.
        endCallLock.lock()
        let call = activeCall
        activeCall = nil
        endCallLock.unlock()
        guard let call else { return }
        logger.debug("WebRTCClient: ending the call")
        logIceTeardownDiagnosisIfNeverConnected(call)
        call.reconnection?.cancel()
        call.iceRestarts?.cancel()
        call.connection.close()
        call.connection.delegate = nil
        call.frameEncryptor?.delegate = nil
        call.frameDecryptor?.delegate = nil
        (call.localCamera as? RTCCameraVideoCapturer)?.stopCapture()
        audioSessionToDefaults()
    }

    /// One line saying which network to blame when a call dies before ICE connected. Skipped for
    /// calls that did connect: an ordinary hang-up says nothing about the networks.
    private func logIceTeardownDiagnosisIfNeverConnected(_ call: Call) {
        guard !call.wasConnected else { return }
        if call.connection.iceGatheringState == .new {
            logger.debug("WebRTCClient: ICE teardown: the call ended before ICE gathering started")
            return
        }
        let tallies = iceTallies()
        let diagnosis = Self.diagnoseTeardown(local: tallies.local, remote: tallies.remote)
        logger.debug("WebRTCClient: ICE teardown diagnosis (never connected): local [\(tallies.local.summary, privacy: .public)] remote [\(tallies.remote.summary, privacy: .public)] — \(diagnosis.rawValue, privacy: .public)")
    }

    func untilIceComplete(timeoutMs: UInt64, stepMs: UInt64, action: @escaping () async -> Void) async {
        var t: UInt64 = 0
        repeat {
            _ = try? await Task.sleep(nanoseconds: stepMs * 1000000)
            t += stepMs
            await action()
        } while t < timeoutMs && activeCall?.connection.iceGatheringState != .complete
    }
}


extension WebRTC.RTCPeerConnection {
    func mediaConstraints(iceRestart: Bool = false) -> RTCMediaConstraints {
        var constraints = [kRTCMediaConstraintsOfferToReceiveAudio: kRTCMediaConstraintsValueTrue,
                           kRTCMediaConstraintsOfferToReceiveVideo: kRTCMediaConstraintsValueTrue]
        if iceRestart {
            constraints[kRTCMediaConstraintsIceRestart] = kRTCMediaConstraintsValueTrue
        }
        return RTCMediaConstraints(mandatoryConstraints: constraints, optionalConstraints: nil)
    }

    func offer(iceRestart: Bool = false) async -> (RTCSessionDescription?, Error?) {
        await withCheckedContinuation { cont in
            offer(for: mediaConstraints(iceRestart: iceRestart)) { (sdp, error) in
                self.processSDP(cont, sdp, error)
            }
        }
    }

    func answer() async -> (RTCSessionDescription?, Error?)  {
        await withCheckedContinuation { cont in
            answer(for: mediaConstraints()) { (sdp, error) in
                self.processSDP(cont, sdp, error)
            }
        }
    }

    private func processSDP(_ cont: CheckedContinuation<(RTCSessionDescription?, Error?), Never>, _ sdp: RTCSessionDescription?, _ error: Error?) {
        if let sdp = sdp {
            self.setLocalDescription(sdp, completionHandler: { (error) in
                if let error = error {
                    cont.resume(returning: (nil, error))
                } else {
                    cont.resume(returning: (sdp, nil))
                }
            })
        } else {
            cont.resume(returning: (nil, error))
        }
    }
}

extension WebRTCClient: RTCPeerConnectionDelegate {
    func peerConnection(_ connection: RTCPeerConnection, didChange stateChanged: RTCSignalingState) {
        logger.debug("Connection new signaling state: \(stateChanged.rawValue)")
    }

    func peerConnection(_ connection: RTCPeerConnection, didAdd stream: RTCMediaStream) {
        logger.debug("Connection did add stream")
    }

    func peerConnection(_ connection: RTCPeerConnection, didRemove stream: RTCMediaStream) {
        logger.debug("Connection did remove stream")
    }

    func peerConnectionShouldNegotiate(_ connection: RTCPeerConnection) {
        logger.debug("Connection should negotiate")
    }

    func peerConnection(_ peerConnection: RTCPeerConnection, didStartReceivingOn transceiver: RTCRtpTransceiver) {
        if let track = transceiver.receiver.track {
            DispatchQueue.main.async {
                // Doesn't work for outgoing video call (audio in video call works ok still, same as incoming call)
//                if let decryptor = self.activeCall?.frameDecryptor {
//                    transceiver.receiver.setRtcFrameDecryptor(decryptor)
//                }
                let source = self.mediaSourceFromTransceiverMid(transceiver.mid)
                switch source {
                case .mic: self.activeCall?.remoteAudioTrack = track as? RTCAudioTrack
                case .camera:
                    self.activeCall?.remoteVideoTrack = track as? RTCVideoTrack
                    self.cameraRenderers.forEach({ renderer in
                        self.activeCall?.remoteVideoTrack?.add(renderer)
                    })
                    self.cameraRenderers.removeAll()
                case .screenAudio: self.activeCall?.remoteScreenAudioTrack = track as? RTCAudioTrack
                case .screenVideo:
                    self.activeCall?.remoteScreenVideoTrack = track as? RTCVideoTrack
                    self.screenRenderers.forEach({ renderer in
                        self.activeCall?.remoteScreenVideoTrack?.add(renderer)
                    })
                    self.screenRenderers.removeAll()
                case .unknown: ()
                }
            }
            self.setupMuteUnmuteListener(transceiver, track)
        }
    }

    func peerConnection(_ connection: RTCPeerConnection, didChange newState: RTCIceConnectionState) {
        debugPrint("Connection new connection state: \(newState.toString() ?? "" + newState.rawValue.description) \(connection.receivers)")

        guard let connectionStateString = newState.toString() else { return }
        Task {
            if activeCall?.wasConnected == true && ChatModel.shared.activeCall?.contact.callReconnectSupported == true {
                switch newState {
                case .disconnected, .failed:
                    if activeCall?.reconnection == nil {
                        await startReconnecting(connection)
                    }
                    return
                case .new, .checking: return
                default: ()
                }
            }
            await sendConnectionState(connection, connectionStateString)

            switch newState {
            case .checking:
                if let frameDecryptor = activeCall?.frameDecryptor {
                    connection.receivers.forEach { $0.setRtcFrameDecryptor(frameDecryptor) }
                }
                let enableSpeaker: Bool = ChatModel.shared.activeCall?.localMediaSources.hasVideo == true
                setSpeakerEnabledAndConfigureSession(enableSpeaker)
            case .connected:
                stopReconnecting()
                activeCall?.wasConnected = true
                sendConnectedEvent(connection)
            // The user-facing reason for a failure is given by ActiveCallView, which sees this same
            // event before the teardown; `.disconnected` shares this branch because an ordinary
            // hang-up arrives that way too, and only the notice distinguishes them.
            case .disconnected, .failed:
                if newState == .failed { logger.error("WebRTCClient: ICE connection failed") }
                endCall()
            default: ()
            }
        }
    }

    func peerConnection(_ connection: RTCPeerConnection, didChange newState: RTCIceGatheringState) {
        logger.debug("connection new gathering state: \(newState.toString() ?? "" + newState.rawValue.description)")
        if newState == .complete {
            let totals = iceTallies().local
            logger.debug("WebRTCClient: local ICE gathering complete: \(totals.total) candidates [\(totals.summary, privacy: .public)]")
        }
    }

    func peerConnection(_ connection: RTCPeerConnection, didGenerate candidate: WebRTC.RTCIceCandidate) {
//        logger.debug("Connection generated candidate \(candidate.debugDescription)")
        noteLocalIceCandidate(candidate.sdp)
        Task {
            await self.activeCall?.iceCandidates.append(candidate.toCandidate(nil, nil))
        }
    }

    func peerConnection(_ connection: RTCPeerConnection, didRemove candidates: [WebRTC.RTCIceCandidate]) {
        logger.debug("Connection did remove candidates")
    }

    func peerConnection(_ connection: RTCPeerConnection, didOpen dataChannel: RTCDataChannel) {}

    func peerConnection(_ connection: RTCPeerConnection,
                        didChangeLocalCandidate local: WebRTC.RTCIceCandidate,
                        remoteCandidate remote: WebRTC.RTCIceCandidate,
                        lastReceivedMs lastDataReceivedMs: Int32,
                        changeReason reason: String) {
//        logger.debug("Connection changed candidate \(reason) \(remote.debugDescription) \(remote.description)")
    }

    func sendConnectedEvent(_ connection: WebRTC.RTCPeerConnection) {
        connection.statistics { (stats: RTCStatisticsReport) in
            stats.statistics.values.forEach { stat in
//                logger.debug("Stat \(stat.debugDescription)")
                if stat.type == "candidate-pair", stat.values["state"] as? String == "succeeded",
                   let localId = stat.values["localCandidateId"] as? String,
                   let remoteId = stat.values["remoteCandidateId"] as? String,
                   let localStats = stats.statistics[localId],
                   let remoteStats = stats.statistics[remoteId]
                {
                    let localType = localStats.values["candidateType"] as? String ?? "unknown"
                    let remoteType = remoteStats.values["candidateType"] as? String ?? "unknown"
                    let localProtocol = localStats.values["protocol"] as? String ?? "unknown"
                    let remoteProtocol = remoteStats.values["protocol"] as? String ?? "unknown"
                    logger.debug("WebRTCClient: selected candidate pair: local \(localType, privacy: .public) (\(localProtocol, privacy: .public)) / remote \(remoteType, privacy: .public) (\(remoteProtocol, privacy: .public))")
                    Task {
                        await self.sendCallResponse(.init(
                            corrId: nil,
                            resp: .connected(connectionInfo: ConnectionInfo(
                                localCandidate: RTCIceCandidate(
                                    candidateType: RTCIceCandidateType.init(rawValue: localStats.values["candidateType"] as! String),
                                    protocol: localStats.values["protocol"] as? String,
                                    sdpMid: nil,
                                    sdpMLineIndex: nil,
                                    candidate: ""
                                ),
                                remoteCandidate: RTCIceCandidate(
                                    candidateType: RTCIceCandidateType.init(rawValue: remoteStats.values["candidateType"] as! String),
                                    protocol: remoteStats.values["protocol"] as? String,
                                    sdpMid: nil,
                                    sdpMLineIndex: nil,
                                    candidate: ""))),
                            command: nil)
                        )
                    }
                }
            }
        }
    }
}

extension WebRTCClient {
    /// The `typ <type>` token of a candidate line (`candidate:… typ host …`), or nil when absent.
    static func candidateType(in sdp: String) -> String? {
        let parts = sdp.split(separator: " ")
        guard let i = parts.firstIndex(of: "typ"), parts.index(after: i) < parts.endIndex else { return nil }
        return String(parts[parts.index(after: i)])
    }

    /// The verdict for one never-connected teardown, from the two sides' inventories. A silent
    /// local side outranks everything: without candidates here, nothing can be concluded about
    /// the peer.
    static func diagnoseTeardown(local: IceCandidateTally, remote: IceCandidateTally) -> IceTeardownDiagnosis {
        if local.total == 0 { return .localNoCandidates }
        if remote.total == 0 { return .peerNoCandidates }
        if remote.reflexiveOrRelay == 0 { return .peerHostOnly }
        return .pairFailed
    }

    static func isAuthorized(for type: AVMediaType) async -> Bool {
        let status = AVCaptureDevice.authorizationStatus(for: type)
        var isAuthorized = status == .authorized
        if status == .notDetermined {
            isAuthorized = await AVCaptureDevice.requestAccess(for: type)
        }
        return isAuthorized
    }

    static func showUnauthorizedAlert(for type: AVMediaType) {
        if type == .audio {
            AlertManager.shared.showAlert(Alert(
                title: Text("No permission to record speech"),
                message: Text("To record speech please grant permission to use Microphone."),
                primaryButton: .default(Text("Open Settings")) {
                    DispatchQueue.main.async {
                        UIApplication.shared.open(URL(string: UIApplication.openSettingsURLString)!, options: [:], completionHandler: nil)
                    }
                },
                secondaryButton: .cancel()
            ))
        } else if type == .video {
            AlertManager.shared.showAlert(Alert(
                title: Text("No permission to record video"),
                message: Text("To record video please grant permission to use Camera."),
                primaryButton: .default(Text("Open Settings")) {
                    DispatchQueue.main.async {
                        UIApplication.shared.open(URL(string: UIApplication.openSettingsURLString)!, options: [:], completionHandler: nil)
                    }
                },
                secondaryButton: .cancel()
            ))
        }
    }

    func setSpeakerEnabledAndConfigureSession( _ enabled: Bool, skipExternalDevice: Bool = false) {
        logger.debug("WebRTCClient: configuring session with speaker enabled \(enabled)")
        audioQueue.async { [weak self] in
            guard let self = self else { return }
            self.rtcAudioSession.lockForConfiguration()
            defer {
                self.rtcAudioSession.unlockForConfiguration()
            }
            do {
                let hasExternalAudioDevice = self.rtcAudioSession.session.hasExternalAudioDevice()
                if enabled {
                    try self.rtcAudioSession.setCategory(AVAudioSession.Category.playAndRecord, with: [.defaultToSpeaker, .allowBluetoothHFP, .allowAirPlay, .allowBluetoothA2DP])
                    try self.rtcAudioSession.setMode(AVAudioSession.Mode.videoChat)
                    if hasExternalAudioDevice && !skipExternalDevice, let preferred = self.rtcAudioSession.session.preferredInputDevice() {
                        try self.rtcAudioSession.setPreferredInput(preferred)
                    } else {
                        try self.rtcAudioSession.overrideOutputAudioPort(.speaker)
                    }
                } else {
                    try self.rtcAudioSession.setCategory(AVAudioSession.Category.playAndRecord, with: [.allowBluetoothHFP, .allowAirPlay, .allowBluetoothA2DP])
                    try self.rtcAudioSession.setMode(AVAudioSession.Mode.voiceChat)
                    try self.rtcAudioSession.overrideOutputAudioPort(.none)
                }
                if hasExternalAudioDevice && !skipExternalDevice {
                    logger.debug("WebRTCClient: configuring session with external device available, skip configuring speaker")
                }
                try self.rtcAudioSession.setActive(true)
                logger.debug("WebRTCClient: configuring session with speaker enabled \(enabled) success")
            } catch let error {
                logger.debug("Error configuring AVAudioSession: \(error)")
            }
        }
    }

    func audioSessionToDefaults() {
        logger.debug("WebRTCClient: audioSession to defaults")
        audioQueue.async { [weak self] in
            guard let self = self else { return }
            self.rtcAudioSession.lockForConfiguration()
            defer {
                self.rtcAudioSession.unlockForConfiguration()
            }
            do {
                try self.rtcAudioSession.setCategory(AVAudioSession.Category.ambient)
                try self.rtcAudioSession.setMode(AVAudioSession.Mode.default)
                try self.rtcAudioSession.overrideOutputAudioPort(.none)
                try self.rtcAudioSession.setActive(false)
                logger.debug("WebRTCClient: audioSession to defaults success")
            } catch let error {
                logger.debug("Error configuring AVAudioSession with defaults: \(error)")
            }
        }
    }

    @MainActor
    func setAudioEnabled(_ enabled: Bool) {
        if activeCall != nil {
            activeCall?.localAudioTrack = enabled ? createAudioTrack() : nil
            activeCall?.connection.transceivers.first(where: { t in mediaSourceFromTransceiverMid(t.mid) == .mic })?.sender.track = activeCall?.localAudioTrack
            if let connection = activeCall?.connection {
                setAudioSendersActive(connection)
            }
        } else if notConnectedCall != nil {
            notConnectedCall?.audioTrack = enabled ? createAudioTrack() : nil
        }
        ChatModel.shared.activeCall?.localMediaSources.mic = enabled
    }

    @MainActor
    func setCameraEnabled(_ enabled: Bool) {
        if let call = activeCall {
            if enabled {
                if call.localVideoTrack == nil {
                    let device = activeCall?.device ?? notConnectedCall?.device ?? .front
                    let (camera, track) = createVideoTrackAndStartCapture(device)
                    activeCall?.localCamera = camera
                    activeCall?.localVideoTrack = track
                }
            } else {
                (call.localCamera as? RTCCameraVideoCapturer)?.stopCapture()
                activeCall?.localCamera = nil
                activeCall?.localVideoTrack = nil
            }
            call.connection.transceivers
                .first(where: { t in mediaSourceFromTransceiverMid(t.mid) == .camera })?
                .sender.track = activeCall?.localVideoTrack
            ChatModel.shared.activeCall?.localMediaSources.camera = activeCall?.localVideoTrack != nil
        } else if let call = notConnectedCall {
            if enabled {
                let device = activeCall?.device ?? notConnectedCall?.device ?? .front
                notConnectedCall?.localCameraAndTrack = createVideoTrackAndStartCapture(device)
            } else {
                (call.localCameraAndTrack?.0 as? RTCCameraVideoCapturer)?.stopCapture()
                notConnectedCall?.localCameraAndTrack = nil
            }
            ChatModel.shared.activeCall?.localMediaSources.camera = notConnectedCall?.localCameraAndTrack != nil
        }
    }

    func flipCamera() {
        let device = activeCall?.device ?? notConnectedCall?.device
        if activeCall != nil {
            activeCall?.device = device == .front ? .back : .front
        } else {
            notConnectedCall?.device = device == .front ? .back : .front
        }
        startCaptureLocalVideo(
            activeCall?.device ?? notConnectedCall?.device,
            (activeCall?.localCamera ?? notConnectedCall?.localCameraAndTrack?.0) as? RTCCameraVideoCapturer
        )
    }
}

extension AVAudioSession {
    func hasExternalAudioDevice() -> Bool {
        availableInputs?.allSatisfy({ $0.portType == .builtInMic }) != true
    }

    func preferredInputDevice() -> AVAudioSessionPortDescription? {
//        logger.debug("Preferred input device: \(String(describing: self.availableInputs?.filter({ $0.portType != .builtInMic })))")
        return availableInputs?.filter({ $0.portType != .builtInMic }).last
    }
}

struct CustomRTCSessionDescription: Codable {
    public var type: RTCSdpType?
    public var sdp: String?
}

enum RTCSdpType: String, Codable {
    case answer
    case offer
    case pranswer
    case rollback
}

extension RTCIceCandidate {
    func toWebRTCCandidate() -> WebRTC.RTCIceCandidate {
        WebRTC.RTCIceCandidate(
            sdp: candidate,
            sdpMLineIndex: Int32(sdpMLineIndex ?? 0),
            sdpMid: sdpMid
        )
    }
}

extension WebRTC.RTCIceCandidate {
    func toCandidate(_ candidateType: RTCIceCandidateType?, _ protocol: String?) -> RTCIceCandidate {
        RTCIceCandidate(
            candidateType: candidateType,
            protocol: `protocol`,
            sdpMid: sdpMid,
            sdpMLineIndex: Int(sdpMLineIndex),
            candidate: sdp
        )
    }
}


extension [RTCIceServer] {
    func toWebRTCIceServers() -> [WebRTC.RTCIceServer] {
        self.map {
            WebRTC.RTCIceServer(
                urlStrings: $0.urls,
                username: $0.username,
                credential: $0.credential
            ) }
    }
}

extension RTCSdpType {
    func toWebRTCSdpType() -> WebRTC.RTCSdpType {
        switch self {
        case .answer: return WebRTC.RTCSdpType.answer
        case .offer: return WebRTC.RTCSdpType.offer
        case .pranswer: return WebRTC.RTCSdpType.prAnswer
        case .rollback: return WebRTC.RTCSdpType.rollback
        }
    }
}

extension WebRTC.RTCSdpType {
    func toSdpType() -> RTCSdpType {
        switch self {
        case .answer: return RTCSdpType.answer
        case .offer: return RTCSdpType.offer
        case .prAnswer: return RTCSdpType.pranswer
        case .rollback: return RTCSdpType.rollback
        default: return RTCSdpType.answer // should never be here
        }
    }
}

extension RTCPeerConnectionState {
    func toString() -> String? {
        switch self {
        case .new: return "new"
        case .connecting: return "connecting"
        case .connected: return "connected"
        case .failed: return"failed"
        case .disconnected: return "disconnected"
        case .closed: return "closed"
        default: return nil // unknown
        }
    }
}

extension RTCIceConnectionState {
    func toString() -> String? {
        switch self {
        case .new: return "new"
        case .checking: return "checking"
        case .connected: return "connected"
        case .completed: return "completed"
        case .failed: return "failed"
        case .disconnected: return "disconnected"
        case .closed: return "closed"
        default: return nil // unknown or unused on the other side
        }
    }
}

extension RTCIceGatheringState {
    func toString() -> String? {
        switch self {
        case .new: return "new"
        case .gathering: return "gathering"
        case .complete: return "complete"
        default: return nil // unknown
        }
    }
}

extension RTCSignalingState {
    func toString() -> String? {
        switch self {
        case .stable: return "stable"
        case .haveLocalOffer: return "have-local-offer"
        case .haveLocalPrAnswer: return "have-local-pranswer"
        case .haveRemoteOffer: return "have-remote-offer"
        case .haveRemotePrAnswer: return "have-remote-pranswer"
        case .closed: return "closed"
        default: return nil // unknown
        }
    }
}

// The frame encryption leaves only VP8's header in the clear for WebRTC's packetizer, so calls send and receive VP8 alone:
// with the default factories two apps on WebRTC M156 chose H.264, and no video arrived.
private final class VP8EncoderFactory: NSObject, RTCVideoEncoderFactory {
    func createEncoder(_ info: RTCVideoCodecInfo) -> RTCVideoEncoder? { RTCVideoEncoderVP8.vp8Encoder() }

    func supportedCodecs() -> [RTCVideoCodecInfo] { RTCVideoEncoderVP8.supportedCodecs() }
}

private final class VP8DecoderFactory: NSObject, RTCVideoDecoderFactory {
    func createDecoder(_ info: RTCVideoCodecInfo) -> RTCVideoDecoder? { RTCVideoDecoderVP8.vp8Decoder() }

    func supportedCodecs() -> [RTCVideoCodecInfo] { RTCVideoDecoderVP8.supportedCodecs() }
}

// MARK: - ICE teardown diagnostics

/// Candidate-type inventory of one side of a call, read from the `typ <type>` token of the
/// candidate lines themselves. Logged whole when a call ends before connecting, so a peer that
/// never offered a reachable path can be told apart from a local network that gathered nothing.
struct IceCandidateTally: Equatable {
    var host = 0
    var srflx = 0
    var prflx = 0
    var relay = 0
    var unknown = 0

    var total: Int { host + srflx + prflx + relay + unknown }
    var reflexiveOrRelay: Int { srflx + prflx + relay }

    mutating func add(sdp: String) {
        switch WebRTCClient.candidateType(in: sdp) {
        case "host": host += 1
        case "srflx": srflx += 1
        case "prflx": prflx += 1
        case "relay": relay += 1
        default: unknown += 1
        }
    }

    /// Long-standing rows stay visible even at zero, so a zero reads as a measurement, not a
    /// missing field; less common types appear only when they occur.
    var summary: String {
        var parts = ["host \(host)", "srflx \(srflx)", "relay \(relay)"]
        if prflx > 0 { parts.append("prflx \(prflx)") }
        if unknown > 0 { parts.append("unknown \(unknown)") }
        return parts.joined(separator: ", ")
    }
}

/// Which network to blame when a call ends before ICE connected. Log-only by design: the verdict
/// never becomes user-facing copy, so it needs no localization and cannot misfire on hang-ups.
enum IceTeardownDiagnosis: String {
    case localNoCandidates = "local network down — this side gathered no ICE candidates"
    case peerNoCandidates = "peer ICE/TURN unreachable — the peer sent no ICE candidates; local ICE is fine"
    case peerHostOnly = "peer has no usable STUN/TURN — it sent only host candidates, so only a same-network direct path could ever form"
    case pairFailed = "both sides offered paths (reflexive or relay among them) but no candidate pair succeeded"
}
