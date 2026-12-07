# iOS Mobile Profile v0.3 — Interop Report (A–J)

Date: 2026-12-07
Branch: `feat/ios-dev` (worktree `/Users/elliot/popopx-chat/popopx-chat-ios`)
Embedded baseline: `popopx-embedded` @ `d3d5c78362d8c6e15f3b8d80cfb8ebd0b7459e11`
(normative sources: `docs/en/mobile-profile.md` v0.3, `examples/interop/pecs_ble_profile.h`,
`core/credential.c`, `core/revocation.c`, `core/session.c`, `core/identity.c`)

Companion documents: `docs/PECS_BINARY_CONTRACT.md` (wire bytes),
`docs/HARDWARE_INTEROP_TEST_PLAN.md` (hardware runs),
`docs/reports/IOS_MOBILE_PROFILE_V03_INCREMENTAL_RECONCILIATION.md` (pre-round classification).

Evidence vocabulary (per the incremental brief): `NOT_RUN` / `BLOCKED` /
`CODE_VERIFIED` / `HOST_SIMULATED` / `COMPILE_VERIFIED` / `HARDWARE_VERIFIED`.
Nothing in this round is `HARDWARE_VERIFIED`; no real MCU peripheral was attached.

## A. Repository

| Item | Value |
|---|---|
| Branch | `feat/ios-dev` |
| Before HEAD (round start) | `2dea629165f61516ec8a1378f0224d1bc5d2fb44` |
| After HEAD | `6c506ac07` — the round commit; this report's SHA pin lands in the follow-up docs commit |
| Frozen refs | `master` = `stable` = `7e8ce3726`; tag `v1.2.0` = `36b3a2e` — untouched (re-verified with `git ls-remote` before finalizing) |
| Push | none — no push/merge/publish performed (explicit authorization required) |

Modified (tracked) files: 11 files, +313 / −87

- `apps/ios/Shared/Features/PECSDevices/PopopxPECSBLECentral.swift` — binary grant payload, single-write refusal above the ATT window, `grant`/`crl` pushes complete without a fake receipt (no device receipt exists in the profile; status is polled on `5ec50005`), control traffic keeps its ack wait.
- `apps/ios/Shared/Features/PECSDevices/PopopxPECSBLEFraming.swift` — `chunkSize = min(mtu − 3, 512)` (MTU 517 now clamps to 512; previously 509).
- `apps/ios/Shared/Features/PECSDevices/PopopxPECSDeviceStore.swift` — binary `'PC'` credential minting with persisted non-zero u63 serial, binary `'PR'` list from revoked records (serial-0 wildcard for pre-binary records), `noRevokedDevices` / `tooManyRevocations` errors.
- `apps/ios/Shared/Features/PECSDevices/PopopxPECSViews.swift` — authorize sheet sends the minted credential; revocation push sends the minted 'PR' list.
- `apps/ios/PopopxMeshKit/Sources/PopopxMeshKit/Crypto/PopopxNoiseXX.swift` — opt-in embedded dialect (`hashProtocolName`, `omitEmptyPayloadField`) and `create(role:localIdentity:ephemeralSeed:…)`; defaults keep the mesh's standard Noise behavior (mesh suite 485/485 unchanged).
- `apps/ios/POPOPX Snapshots/PopopxPECSBLETests.swift` — MTU 23/41/247/517 capacity vectors, single-write grant enforcement.
- `apps/ios/POPOPX.xcodeproj/project.pbxproj` — wiring for the three new sources and the interop test file (`plutil -lint` clean).
- 4 × `Localizable.strings` (zh-Hans/ar/ko/pt-BR) — 2 new store errors each; zero "free trial" occurrences in all four locales.

New files this round:

| File | Lines | Purpose |
|---|---|---|
| `apps/ios/Shared/Features/PECSDevices/PopopxPECSBinary.swift` | 375 | canonical `'PC'` / `'PR'` codecs (issue/verify/sign/contains) |
| `apps/ios/Shared/Features/PECSDevices/PopopxPECSCurve25519.swift` | 274 | Field25519 arithmetic + Ed25519→X25519 birational map |
| `apps/ios/Shared/Features/PECSDevices/PopopxPECSNoiseSession.swift` | 546 | D2D wire, replay window, Noise XX session (bind, credentials, sealed records) |
| `apps/ios/POPOPX Snapshots/PopopxPECSInteropTests.swift` | 745 | 15 fixture-driven tests against C-authored bytes |
| `scripts/interop/fixture_gen.c` | 1100 | generator linked against the Embedded host archive `libpecs.a` |
| `scripts/interop/gen-pecs-interop-fixtures.sh`, `verify-fixtures.sh` | — | regeneration + SHA-256 manifest verification |
| `tests/interop/` | 96 fixtures + `manifest.json` | C-authored bytes; manifest pins commit `d3d5c78` |
| `docs/PECS_BINARY_CONTRACT.md`, `docs/HARDWARE_INTEROP_TEST_PLAN.md`, this report | — | contract, hardware plan, evidence |

Working tree after commit: clean.

## B. PECS Binary Contract

Full layouts live in `docs/PECS_BINARY_CONTRACT.md`; this table is the index.

| Artifact | Wire form | Swift | C source |
|---|---|---|---|
| Credential `'PC'` | 97-byte header + label + 64-byte Ed25519 sig, 161..193 B, no length prefix on `5ec50005` | `PopopxPECSBinaryCredential` (PopopxPECSBinary.swift) | `core/credential.c` (`popopx_credential_issue/encode/decode/verify`) |
| Revocation `'PR'` | 56-byte header + 40n entries + 64-byte sig, 120..760 B | `PopopxPECSBinaryCRL` | `core/revocation.c` |
| CRL transport | whole `'P'` write when it fits; else BEGIN/CHUNK/COMPLETE (`'B'`/`'K'`/`'E'`) on `5ec50006` | `PopopxPECSBLEFraming.crlFragments`, `PopopxPECSBLECRLFragment` | `pecs_ble_profile.h` / `core/ble_profile.c` |
| Auth status | `state (1) | reason (signed int8) | UTF-8 text`; states 0 IDLE, 1 RECEIVED, 2 VERIFYING, 3 STORED, 4 APPLIED, 5 FAILED | `PopopxPECSAuthStatus` | `core/credential.c` status read |
| D2D frame | 34-byte header (`PX`, type DATA/CONTROL), ChaChaPoly seal, seq nonce, TTL-zeroed AAD | `PopopxPECSD2DWire` | `core/session.c` |
| Noise XX | `Noise_XX_25519_ChaChaPoly_SHA256` rev 34, C dialect (`h = SHA-256(name)`, empty payload fields omitted) | `PopopxPECSNoiseSession` over MeshKit `PopopxNoiseXXHandshake` (dialect flags) | `core/session.c` |

Naming deviation (as instructed, reported not silently renamed): the task brief's six-state
table names states 1/3 RECEIVING/COMMITTING; the C Core wire values are RECEIVED/STORED.
This build implements the C Core values.

## C. JSON Migration

Formal MCU authorization path — before → after:

| Entry | Before this round | After |
|---|---|---|
| Authorization push | `sendGrant(compactToken)` wrote `PopopxPECSGrant.compactToken` UTF-8 (a JSON object starting `{`), sliced by `rawFragments` | `sendGrant(Data)` writes **one complete binary `'PC'` credential**, `.withResponse`, offset 0; refused above `min(MTU−3, 512)` — the profile defines no fragmentation on `5ec50005` |
| Revocation push | `sendCRL(token, epoch:)` wrote `record.crlCompact` JSON through the B/K/E fragmenter | `sendCRL(Data)` writes the binary `'PR'` list: verbatim when it fits one write (legacy `'P'` form), B/K/E fragments otherwise; epoch comes from the signed list, matching the BEGIN payload |
| Delivery verdict | fake in-app receipt assumed | no receipt for provisioning pushes (the profile has none); the device's verdict is read from `5ec50005` and only APPLIED/STORED/FAILED are surfaced — write acceptance is never equated with APPLIED |

JSON retained (all internal, never the formal MCU payload): LAN/debug delivery, QR/share
tokens, local persistence/display fields (`grantCompact`, `crlCompact`), StoreKit records,
and the legacy JSON control/telemetry conversation on RX/TX (see I.2).

Anti-regression: `testFormalProvisioningPayloadsAreBinaryNotJSON` asserts the minted bytes
start with `'P'` (`PC`/`PR` magic), never `{`, and the BLE session tests pin the exact
write sequences.

## D. Cross-Platform Compatibility

C Core column = bytes produced by `scripts/interop/fixture_gen.c` linked against
`libpecs.a` @ `d3d5c78`; iOS column = Swift code under test; Android = committed
`feat/android-parity` code used as reference only (not modified, not re-audited this round).

| Feature | C Core | iOS | Status |
|---|---|---|---|
| Credential encode | `valid.bin` (167 B), `valid_maxlabel.bin` (193 B) | decode byte-equal + re-encode prefix byte-equal; signature compared by prefix + verification (CryptoKit nonces are randomized) | HOST_SIMULATED |
| Credential decode | fixture bytes + expected fields | structural decode rejects bad magic/version/label/length | HOST_SIMULATED |
| CRL encode | `valid.bin`, `valid_120.bin`, `valid_760.bin` | same prefix parity policy as credential | HOST_SIMULATED |
| CRL decode | fixture bytes + expected fields | rejects `invalid_count`, `undersize_119`, bad magic/version/length | HOST_SIMULATED |
| Fragment BEGIN | `cap17_mtu20` / `cap20_mtu23` / `cap38_mtu41` frame sequences (52 fixtures) | `crlFragments()` byte-equal for every frame at cap 17/20/38 | HOST_SIMULATED |
| Fragment CHUNK | seq + absolute offsets | byte-equal | HOST_SIMULATED |
| Fragment COMPLETE | 2-byte frame | byte-equal | HOST_SIMULATED |
| Auth Status | 0..5 statuses, signed reason (incl. negative), CJK text, invalid UTF-8, unknown state | decode per C semantics; unknown state → failure for UI, raw byte readable; signed int8 reason preserved | HOST_SIMULATED |
| Signature validation | C-signed artifacts verify in Swift; Swift-signed artifacts pass C prefix semantics | tampered signature/prefix fixtures rejected | HOST_SIMULATED |
| Invalid input | `invalid_magic`, `invalid_signature`, `invalid_length`, `invalid_label_len`, `invalid_count`, `undersize_119`, tampered session frames, wrong-identity bind, AAD-tampered record | all rejected | HOST_SIMULATED |
| D2D handshake (initiator) | transcript `frames/01..03` + `handshake_hash` | Swift reproduces msg1/msg2/msg3 byte-equal under the same pinned ephemeral seed | HOST_SIMULATED |
| D2D bind + credentials | `frames/04..06`, `bind_*`, `owner/device_credential` | verify both binds; owner self-credential (caps MESSAGE, serial 0, label "owner") and device credential verified under the owner anchor | HOST_SIMULATED |
| Sealed records | `frames/07..08` (both directions) | open/seal byte-equal under the same transcript | HOST_SIMULATED |
| D2D negatives | `frames/09..11` (tampered msg2, wrong-identity bind, AAD-tampered record) | rejected; AEAD failure poisons the session | HOST_SIMULATED |
| Ed25519→X25519 map | `owner/device_x25519_pub` + 64-round CryptoKit oracle | map + clamp byte-equal | HOST_SIMULATED |
| Android parity | committed Android PC/PR codecs (reference) | — | NOT_RUN (independent task; out of scope per brief) |

## E. BLE

Write capacity = `min(negotiated MTU − 3, 512)`, floor 1 at MTU 20:

| MTU | Capacity | Evidence |
|---|---|---|
| 23 | 20 | unit vectors; C-authored B/K/E at cap 20 |
| 41 | 38 | C-authored B/K/E at cap 38 |
| 247 | 244 | unit vector (formula; no C fixture — C fixtures run at the stack's small MTUs) |
| 517 | 512 | unit vector; clamp fix this round (previously 509) |
| 20 | 17 | C-authored B/K/E at cap 17 |

- Legacy/binary `'P'` whole write: pinned at the 120-byte minimum and 760-byte maximum CRL (single write at any MTU whose window fits; refused and fragmented otherwise).
- BEGIN/CHUNK/COMPLETE: Swift frames byte-equal to C slices at all three fixture MTUs; `tx_id` is chosen per push and non-zero; offsets are absolute; COMPLETE is 2 bytes.
- Single-write enforcement: a `'PC'` credential larger than the write window is refused client-side (`payloadTooLarge`) — never sliced; the profile defines no `5ec50005` fragmentation. Minted credentials are 167 B (label "device"), so any negotiated window ≥ 167 (MTU ≥ 170; iOS typically negotiates 185 → 182) suffices.
- ATT segmentation vs CRL fragmentation: `.grant`/`.crl` writes never carry the RX `u16LE len` unit prefix; only RX/TX units are framed. Distinction pinned by tests.
- Disconnect/reconnect: fake-transport tests from the previous round still pass (session teardown, reconnect by `blePeripheralID`, exactly-once completion under lock).
- Status polling: `readAuthStatus` continuation + timeout, exactly-once, unknown byte → failure (previous round; regression-tested here).

## F. Security

- Signatures: Ed25519 only (CryptoKit); SHA-256 is integrity (B/K/E BEGIN digest, fixture manifest), never an authenticator.
- Keys: only the owner **public** key and signed artifacts leave the phone; the owner seed stays in the Keychain; no private keys, full credentials or replayable secrets are logged (new code logs no key material; the fixture generator writes deterministic test keys only).
- Epoch: signed inside `'PR'` and repeated in the BEGIN payload for the device's reassembly check; the app's push epoch is the signed list's epoch (no mismatch possible).
- Replay: 64-frame window (bit 0 = highest sequence); replayed DATA dropped; bind requires signature over `label32("POPOPX-PECS-BIND-v1") ‖ h ‖ ed_pub` and the birational map check of the Ed25519 key against the Noise static key.
- Boundaries: label ≤ 32, CRL count ≤ 16, credential 161..193 B, CRL 120..760 B, fragment offsets absolute u16, non-canonical y and y == 1 rejected in the map, validity-window checks in credential verify.
- Residual risks: CryptoKit ECDSA-style randomized Ed25519 nonces make signatures non-deterministic (parity is prefix + mutual verification — documented, both verifiers accept either); the live control/telemetry channel still speaks JSON until firmware D2D support exists (I.2); no hardware run means no stack-level MTU/timing evidence.

## G. CI

| Gate | Result |
|---|---|
| `check-smp-links.sh` | PASS (rc=0) |
| `check-brand-clean.sh` | PASS — 1240 references, all covered (unchanged) |
| `check-i18n-complete.py` | PASS (rc=0) |
| `check-no-prod-servers.sh` | PASS (rc=0) |
| `preset-domain-invariant.py HEAD` | PASS (rc=0) |
| `check-sku-mapping.py` | PASS — 13 entries, storekit 7/7 |
| `localizations.py check` | rc=1 baseline only: 1133 warnings / 14 link problems — proven pre-existing on clean HEAD (same numbers) |
| Mesh package (`swift test --package-path apps/ios/PopopxMeshKit`) | PASS — 124 + 361 = 485 tests, 0 failures (dialect flags are opt-in) |
| Targeted PECS suites | PASS — PopopxPECSBLETests 32/32, PopopxPECSInteropTests 15/15 (`** TEST EXECUTE SUCCEEDED **`) |
| Full unit bundle (`-only-testing:"POPOPX Snapshots"`) | PASS — **340/0/0** (`** TEST EXECUTE SUCCEEDED **`; default 324 + 15 interop + 1 net BLE test) |
| Unsigned device build (`generic/platform=iOS`, arm64) | PASS — `** BUILD SUCCEEDED **` (CODE_SIGNING_ALLOWED=NO) |

## H. Hardware

| Area | Status |
|---|---|
| Binary codecs, framing, B/K/E, auth status | CODE_VERIFIED + HOST_SIMULATED (C-authored fixtures `d3d5c78`) |
| Noise XX session, bind, credentials, replay, D2D records | HOST_SIMULATED (C-authored transcript, both roles; negatives rejected) |
| BLE transport over CoreBluetooth | CODE_VERIFIED (fake transport; no real stack in tests) |
| App/device build (arm64) | COMPILE_VERIFIED |
| Real MCU peripheral (ESP32-S3 / nRF52840) | BLOCKED — no hardware on this host |
| `docs/HARDWARE_INTEROP_TEST_PLAN.md` rows 1–10 | NOT_RUN (all blocked on hardware) |

No claim of `HARDWARE_VERIFIED` is made anywhere; CI compile proofs and the fake BLE
transport are not treated as hardware evidence.

## I. Remaining Issues

1. **Real hardware absent** (blocking HARDWARE_VERIFIED): no PECS peripheral on this host; the 10-step hardware plan (pairing → APPLIED status → legacy `'P'` → B/K/E → revoke → reconnect → D2D handshake/data → negatives) is NOT_RUN — BLOCKED.
2. **Live D2D wiring**: the Noise session is implemented and C-transcript-verified, but the app's live RX/TX conversation still uses the legacy JSON control/telemetry path. Wiring it to the session requires firmware that already speaks D2D frames; doing it blind would break the working provisioning UI (and cannot be verified without hardware). Tracked for the firmware bring-up round.
3. **Firmware version dependency**: B/K/E and the six-state status read need v0.3 firmware (`d3d5c78` or compatible). Older single-write firmware accepts `'P'` only when the payload fits one window; the sender already prefers the whole-write form when it fits, and the UI surfaces the device's status instead of claiming success.
4. **Credential window**: because `5ec50005` defines no fragmentation, pushes require a negotiated window ≥ credential size (167 B minted; stack typically negotiates 182). A firmware stack that only ever negotiates MTU 23 would refuse provisioning with an explicit error — expected per profile, listed here for bring-up.
5. **Android parity not re-audited**: Android has an independent in-flight task; committed Android PC/PR code was reference only. Cross-platform claims are iOS↔C Core; the Android column stays NOT_RUN until that team's round lands.
6. **localizations.py link checker** has a pre-existing 14-problem baseline on clean HEAD (A/B-verified); unchanged by this round.
7. **Ed25519 nonce determinism**: byte-identical signatures between Swift and C are impossible by design; parity uses prefix equality + cross-verification.

## J. Release Recommendation

| Question | Answer | Basis |
|---|---|---|
| iOS Code Ready | YES | builds green, 485 mesh + 340 unit tests, six gates green |
| iOS Binary PECS Ready | YES (software) | `'PC'`/`'PR'`/B/K/E/auth-status byte-parity with C fixtures; negatives rejected; JSON off the formal path |
| iOS Mobile Profile v0.3 Ready | YES for provisioning, NO for end-to-end D2D | provisioning surface complete; D2D session layer complete but not yet live-wired (I.2); no hardware run |
| Cross-Platform Parity Ready | PARTIAL | iOS↔C Core HOST_SIMULATED parity proven; hardware NOT_RUN; Android NOT_RUN |
| Hardware Verified | NO | BLOCKED — no MCU peripheral |

Release recommendation: the provisioning wire (binary credential, CRL incl. v0.3 fragments,
status semantics) is ready to accompany the next `feat/ios-dev` round and to enter hardware
bring-up. Do not advertise D2D data-plane readiness until a real peripheral passes
`docs/HARDWARE_INTEROP_TEST_PLAN.md`. No push to `stable`/`master` or tag movement is part
of this round.

## Final Audit Outcome (2026-12-07)

Post-round contract audit; the round data above is unchanged. Full A–H record:
`docs/reports/IOS_MOBILE_PROFILE_V03_FINAL_AUDIT.md`. Summary:

- **MTU 509/512**: 509 was the pre-round clamp artifact
  (`min(max(mtu,20),512) − 3` at MTU 517); current `min(mtu − 3, 512)` (= 512)
  is correct and was not changed — comment-only fixes in this audit. iOS reads
  the negotiated value only (`maximumWriteValueLength` = MTU − 3, overhead
  added back and subtracted again); no physical write exceeds the negotiated
  payload or the 512-byte cap.
- **96 fixtures**: C-authored and regenerated byte-identically this round;
  `verify-fixtures.sh` → `ok: 96 fixtures match manifest (d3d5c78)`. Coverage
  matrix and honest limits (no rekey coverage, no MTU 247/517 B/K/E fixtures,
  host artifacts ≠ hardware captures) in the audit report §C.
- **D2D, two independent states**: session layer implemented and
  HOST_SIMULATED against the C transcript; shipped UI path NOT wired (live
  control/telemetry still JSON, zero production call sites). C v1.2 rekey is
  role-locked (initiator starts) and is **not implemented** in the Swift
  session — tracked unresolved, no invented variant. Session timeout lives in
  the C API (`popopx_session_set_timeout`, expiry poisons); the Swift session
  has none yet; BLE connect/offer/ack timeouts and teardown cover the
  provisioning push.
- **Store serial**: wire = opaque u64 (C); store mints non-zero u63
  (Android parity), persists lazily, CRL serial 0 = wildcard. Six boundary
  tests added (`PopopxPECSSerialTests` 6/6); ">u63 rejection" is not a C rule
  and was not invented.
- **Signature boundary**: C signs RFC 8032 deterministically, CryptoKit
  randomizes; parity = prefix byte equality + mutual verification + tamper
  rejection, pinned both directions.
- **Embedded baseline**: `d3d5c78…` re-checked (local and remote `main`).
- **This round's runs**: targeted PECS 53/0/0; full bundle 346/0/0; mesh 485;
  six gates green (brand 1240, SKU 13); `localizations.py` rc=1 pre-existing
  baseline (1133/14); unsigned device build green.
- **Hardware**: all 10 plan rows remain `NOT_RUN — BLOCKED`; nothing here is
  HARDWARE_VERIFIED.
