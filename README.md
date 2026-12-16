English | [简体中文](./README.zh-Hans.md)

# POPOPX

### **Private Encrypted Messaging & Intelligent Connection**

**Connect Freely · Communicate Privately · Collaborate Intelligently**

*An on-device hub for private encrypted messaging and intelligent connection.*

> POPOPX does not merely provide connection tools — it builds an open ecosystem where people, AI, agents,
> devices and services connect securely and collaborate freely.

**POPOPX Chat** is the platform's messenger: an AGPL-3.0-only, permissionless client with **no global user
identity** — no phone number, no email address, no account to register, and nothing that binds your contacts
to a directory anybody operates. Messages travel over unidirectional queues on relays that are configured to
store no profile and see no conversation.

## Core capabilities

1. **Mac Node local compute.** Pair the phone with your own Mac through a signed QR code and run an
   encrypted, zero-cloud tunnel to it: the chat you choose is the only path commands travel, and high-risk
   actions wait for an explicit approve / snooze decision before the Mac executes them
   (`apps/ios/Shared/Features/Discover/MacNodePairingSheet.swift`,
   `apps/ios/PopopxMeshKit/Sources/PopopxMeshKit/Node/`).
2. **Cabin offline Bluetooth mesh.** Discover nearby devices and connect directly with encryption when there
   is no cellular network — airplane mode included; when the network returns, the same conversation moves
   back onto the SMP queues automatically
   (`apps/ios/Shared/Features/Cabin/PopopxCabinView.swift`,
   `apps/ios/PopopxMeshKit/Sources/PopopxMeshKit/Router/PopopxMessageRouter.swift`).
3. **Zero-exposure schedule negotiation.** Exchange redacted free/busy slots inside the encrypted
   conversation — never a calendar dump. A confirmed proposal produces a signed receipt, and the app writes
   the event into the system calendar through EventKit
   (`apps/ios/Shared/Features/ChatRoom/PopopxInputBar.swift`,
   `apps/ios/PopopxMeshKit/Sources/PopopxMeshKit/Schedule/PopopxScheduleWire.swift`).
4. **Bot Studio and Service Suite.** Connect self-hosted intelligence and services: **POPOPX Bot Studio**
   runs your own bots against a server you control, and **POPOPX Service Suite** carries service accounts
   and the channel ecosystem. Both are portals below.
5. **Zero-ID cryptography and hardware-grade privacy.** Post-quantum hybrid encryption is the default —
   every ratchet step combines `sntrup761` with X25519. Disappearing messages, a biometric lock, duress
   erasure and panic wipe are built in, and pictures, video and PDF leave the device with EXIF/GPS metadata
   stripped.

## Official ecosystem portals

| Portal | Address | What it is |
|---|---|---|
| POPOPX | `https://popopx.chat/` | flagship home: the platform, this repository, the policies |
| Mac Node | `https://node.popopx.chat/` | self-hosting the server cluster on your own Mac |
| Service Suite | `https://mp.popopx.chat/` | service accounts and the channel ecosystem |
| Bot Studio | `https://bot.popopx.chat/` | running your own bots against a server you control |
| Security | `https://popopx.chat/security` | the security and privacy evidence page |
| Status | `https://status.popopx.chat/` | live service status |

This table is a directory, not a measurement record: reachability changes, so the status page is where to
read it.

## Upstream attribution

This project is **derived from [SimpleX Chat](https://github.com/simplex-chat/simplex-chat)** and is
**independently operated by POPOPX** — a different distributor, its own infrastructure, its own release and
support channel. The protocol, the cryptography and the core implementation are upstream's work;
[NOTICE](./NOTICE) lists the attribution that must stay in any build, and [FORK.md](./FORK.md) records every
change this fork made on top of it.

The app presets **only POPOPX's own `example.invalid` cluster**. Upstream and third-party relay addresses were
removed from the preset lists, and the operator entry the app shows you is POPOPX's own:

```haskell
tradeName = "POPOPX Chat", legalName = Just "POPOPX",
serverDomains = ["example.invalid"], conditionsAcceptance = CARequired Nothing
```

That is a deliberate trade-off, stated plainly: **short links created against the removed relays no longer
resolve** on this build. What you gain is that a fresh install talks to exactly one operator — the one named
on the consent screen — and nothing else.

Versions shipped from this repository: the iOS client is **1.2.0 (build 100)**
(`MARKETING_VERSION` / `CURRENT_PROJECT_VERSION` in `apps/ios/POPOPX.xcodeproj/project.pbxproj`), the
Haskell core is **7.1.2.0** (`popopx-chat.cabal:8`).

## How connection works

### Identity model

- **No global ID.** Your POPOPX address is a link to a queue on a relay, not a row in a table. There is no
  registration request anywhere in the codebase — no `createAccount`, no SMS or email verification.
- **No phone or email binding.** Nothing in the app collects either; on iOS the address book is never read
  (`CNContactStore` and `NSContactsUsageDescription` do not appear in the target).
- **A new address per conversation** is the design, not an option: the same profile can hold many addresses,
  and the peer only ever sees the one a conversation was started from.
- **No contact graph on a server.** The relay holding queue A does not learn that queue A belongs to the
  same user as queue B.

### Transport: unidirectional queues, post-quantum by default

The transport is SMP: a queue you create is written to by the sender and read only by you, so establishing a
connection requires no address discovery and no synchronous handshake. Everything the relays hold is
ciphertext, and the ratchet that protects it is yours: a double ratchet whose DH step is **post-quantum
hybrid by default** — `sntrup761` is combined with X25519 in every ratchet advancement (`PQSupportOn` is the
default in `src/Popopx/Chat/Library/Internal.hs` and `src/Popopx/Chat/Library/Commands.hs`). The primitive
is compiled unconditionally from the pinned `popopxmq` dependency, so it does not depend on a build flag.
This kind of PQ encryption is upstream's protocol design and this fork inherits it; the evidence cited here
is ours.

### Offline delivery without a push dependency

A message is stored on the relay queue until the app fetches it, so delivery does not require a push service
to succeed. Apple's and Google's notification channels are used only to *wake* the app, and the wake-up
carries encrypted metadata — see [Privacy](./PRIVACY.md).

### Two channels for one contact, Bluetooth included

`PopopxMessageRouter` publishes a `.dualChannel` status when a peer is reachable over more than one path
(`apps/ios/PopopxMeshKit/Sources/PopopxMeshKit/Router/PopopxMessageRouter.swift`), and
`PopopxBLETransport.swift` implements the central and peripheral GATT roles behind it, with
`bluetooth-central` / `bluetooth-peripheral` background modes declared in `apps/ios/POPOPX--iOS--Info.plist`.
When SMP is online and the contact already has an active direct BLE Noise session, the router races a
bridge-less near-field BLE companion with the same `itemSharedMsgId`; the receiver's shared message
deduplicator (`PopopxSharedMessageDeduplicator`) records one delivery per id. This lets a conversation
continue between two iPhones with no network at all, and it is symmetric with Android: `popopx-chat-android`
ships the same dual-path companion race (`PopopxDirectMeshChat.sendDualPath`) and shared cross-channel
deduplication ledger (`PopopxCrossChannelDedup`).

What this section does and does not claim:

- Both **iOS and Android** implement the symmetric two-channel companion race and shared-ledger dedup;
  neither side is the sole owner of dual-channel mesh delivery.
- It is **opt-in and fused off by default**: the kill-switch persists `false` when nobody has decided yet
  (`PopopxMeshKit/Sources/PopopxMeshUI/PopopxMeshKillSwitch.swift`), so a build does not start broadcasting
  until you enable it.
- The mesh's own handshake is `Noise_XX_25519`
  (`PopopxMeshKit/Sources/PopopxMeshKit/Crypto/PopopxNoiseXX.swift`). That is the *mesh* transport; SMP
  connections use the protocol's own handshake, not Noise.

### Media leaves with its metadata stripped

On iOS, images, video and PDF are re-encoded locally before they are attached, and the metadata dictionaries
are dropped (`apps/ios/Shared/Features/MediaCompression/PopopxMediaEngine.swift` for the image destination,
`:440` sets `writer.metadata = []` for video; PDF pages are redrawn without page info). Documents are
wrapped in an LZFSE container instead, which shrinks the file and changes nothing inside it — so the preview
calls that case "Compressed" and never "Metadata removed".

Voice messages still bypass the pipeline, animated GIFs are excluded by the classifier, and a file picked in
the Files app is copied as it arrived — all three read "Sent unchanged". Android and desktop have no
equivalent.

### Calls

Voice and video calls run over WebRTC with the local rendering and signaling in this repository. The ICE
configuration that ships is STUN-only; TURN credentials are not in this repository at all: iOS reads
`POPOPX_TURN_USERNAME` / `POPOPX_TURN_CREDENTIAL` from its `Info.plist`, whose values come from the
git-ignored `apps/ios/Local.xcconfig`, and the app deliberately falls back to STUN-only rather than offering
a relay it cannot authenticate (`apps/ios/Shared/Views/Call/WebRTCClient.swift`). The parser has always
accepted `turn:` / `turns:` entries, so a server you add in settings — or a self-hosted TURN — is used the
same way (`Shared/Views/Call/WebRTC.swift`).

### Tor and proxies

No Tor is bundled with any client. The `.onion` half of every preset endpoint means the app *can* be pointed
at a hidden-service address instead of the public host, and on iOS
`Shared/Views/UserSettings/NetworkAndServers/AdvancedNetworkSettings.swift` exposes a SOCKS5 switch plus an
`.onion`-preference toggle, plumbed through as `socksProxy` (`apps/ios/POPOPXChat/AppGroup.swift`). **That
toggle requires a proxy you supply** and is off by default — on mobile, IP protection against a compromised
relay is something you configure, not something the build does for you. The CLI has the corresponding
options (`src/Popopx/Chat/Options.hs`).

### Duress erasure

Two distinct features, because they destroy different things:

- **Duress passphrase** (`Shared/Features/AntiTheftDuress/PopopxDuressAuthManager.swift`) closes the chat,
  wipes the mesh identity, deletes the databases, backups, exports, wallpapers and the stored database
  password (`apps/ios/POPOPXChat/FileUtils.swift`), removes the app/duress/mnemonic keychain items, and then
  rebuilds a fresh profile.
- **Panic wipe** (red row in `PopopxMeView.swift`, or a triple-tap of the brand mark) is the mesh's two-pass
  overwrite. In the iOS app it is constructed with `applicationDatabaseURL: nil`
  (`Shared/Model/POPOPXAPI.swift`), so it clears mesh keys, radio state and mesh records — plus the two
  plaintext media caches — then ends the process. It does **not** delete the chat database. Enable whichever
  one matches what you actually need gone.

## Self-hosting

Every server the app presets is replaceable in Settings without a rebuild, and the binaries you would run are
the same ones this project operates: `node.popopx.chat/` documents doing it on your own Mac. Relay keys are
part of the address, so switching relays means new addresses for existing contacts — read the app's
server-switch flow before migrating a live contact.

## Building from source

### iOS: the native Haskell core

The static libraries the Xcode project links are cross-compiled with Nix. The flake attributes are branded,
so the target is `…:lib:popopx-chat`, never the upstream attribute name. Both forms instantiate:

```bash
nix build '.#hydraJobs.aarch64-darwin."aarch64-darwin-ios:lib:popopx-chat"' \
  --extra-experimental-features "nix-command flakes" -o ./ios-core
# equivalent short form:
nix build '.#"aarch64-darwin-ios:lib:popopx-chat"' \
  --extra-experimental-features "nix-command flakes" -o ./ios-core
```

`flake.nix` builds from a `cleanGit` tree, so **uncommitted Haskell changes are not in the output** — commit
before rebuilding. The result is `pkg-ios-aarch64-swift-json.zip`; unpack the five `.a` files into
`apps/ios/Libraries/ios/`.

Then align the archives' minimum OS to the app's floor. `scripts/ios/set-minos.py` takes a positional
version, not a flag, and patches every `LC_BUILD_VERSION` in place:

```bash
python3 scripts/ios/set-minos.py 17.0 apps/ios/Libraries/ios/*.a
```

Running it a second time reports `written=0`, which is the proof the field already holds 17.0. Skipping this
step leaves the RTS-built members stamped with the SDK version and the linker emits thousands of "built for
newer iOS" warnings.

Gate the result with a build that needs no signing:

```bash
xcodebuild build -project apps/ios/POPOPX.xcodeproj -scheme "POPOPX (iOS)" \
  -destination 'generic/platform=iOS' ARCHS=arm64 CODE_SIGNING_ALLOWED=NO
```

For a simulator build (the form CI uses):

```bash
xcodebuild build -project apps/ios/POPOPX.xcodeproj -scheme "POPOPX (iOS)" \
  -configuration Debug -destination 'generic/platform=iOS Simulator' \
  -onlyUsePackageVersionsFromResolvedFile -skipPackagePluginValidation -skipMacroValidation \
  ARCHS=arm64 CODE_SIGNING_ALLOWED=NO
```

The libraries directory is gitignored: what makes a build reproducible is the flake plus this command, not
the artifacts on a disk.

### Other platforms

Android, desktop and the CLI are built from this repository by the workflows in `.github/workflows/`;
`docs/CLI.md` covers the command-line client, and the desktop DMG recipe is in
`apps/multiplatform/README.md`.

## Privacy

**[PRIVACY.md](./PRIVACY.md)** is POPOPX's policy for this application and the default relay cluster: what
the app does not collect, what the relays hold, what iOS protects on disk, and where the boundaries are that
this fork cannot promise more than Apple or a self-hosting user already implies.
**[PRIVACY-POPOPX.md](./PRIVACY-POPOPX.md)** is the companion record — who operates what, which text is
upstream's, and the measurement or file each claim rests on.

## Security contact

Report a vulnerability in a POPOPX Chat build to **chat@popopx.chat**. Delivery to that address is **not
verified**: `popopx.chat` publishes no MX record, and POPOPX publishes no OpenPGP key for it, so a report
travels unencrypted unless you supply a key from elsewhere. Closing that gap — a working mail route and a
published key — is open work, not a documented capability. Please do **not** report vulnerabilities as
GitHub issues.

## License

**The code, the artwork, the names.** The source code of this software is licensed under the GNU Affero
General Public License version 3 (AGPLv3) — see the [LICENSE](./LICENSE) file. The artwork this fork created
carries the same grant, or CC0-1.0 at the recipient's option, since 2026-11-16. The names follow from nothing
here: a trade mark sits outside a copyright licence. Upstream's side of both is separate again:

- **Upstream (SimpleX Chat Ltd).** The SimpleX and SimpleX Chat name, logo, associated branding materials,
  and application and website graphic assets (illustrations, images, visual designs, etc.) are not covered by
  this license and are subject to the terms outlined in the
  [TRADEMARK](https://github.com/simplex-chat/simplex-chat/blob/stable/docs/TRADEMARK.md) and
  [ASSETS_LICENSE](./assets/ASSETS_LICENSE.md) files respectively.
- **POPOPX (this fork).** The POPOPX and POPOPX Chat name, the wordmark, the logo and the icons derived from
  it, and the `popopx.chat` domain are not licensed to anyone by this document and are subject to
  [TRADEMARK-POPOPX](./TRADEMARK-POPOPX.md). The artwork this fork created is licensed, not reserved:
  [ASSETS_LICENSE](./ASSETS_LICENSE.md). It licenses only what this fork drew — it cannot and does not
  release the upstream-identical files listed there.

**If you fork this repository and distribute it, rebrand.** You keep every right AGPLv3 gives you over the
code, and since 2026-11-16 the same rights over this fork's own artwork; what you may not carry away is
either project's name, or upstream's artwork. So your build must ship a different name and its own wordmark,
icons and marks — our other drawings you may keep, but never as the identity of your product.
[NOTICE](./NOTICE) lists the upstream attribution that has to stay.
