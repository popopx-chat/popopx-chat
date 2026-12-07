# iOS Mobile Profile v0.3 — Incremental Reconciliation

Date: 2026-12-07
Scope: `feat/ios-dev` worktree `/Users/elliot/popopx-chat/popopx-chat-ios`
Baseline reconciliation against `popopx-embedded` @ `d3d5c78362d8c6e15f3b8d80cfb8ebd0b7459e11`
(remote `refs/heads/main` re-checked at execution time: unchanged; CI run 47814835219, 6/6 jobs).

This page records the state of the currently executing iOS Mobile Profile v0.3 task
before any change of this incremental round, then classifies every delta against the
Embedded normative sources:

- `docs/en/mobile-profile.md` (v0.3)
- `docs/en/interop-evidence.md`
- `docs/en/hardware-bringup.md`
- `examples/interop/pecs_ble_profile.h`
- `tests/test_ble_profile.c`, `tests/test_interop.c`
- `core/credential.c`, `core/revocation.c`, `core/session.c`, `core/popopx.c`

## 1. Repository state at inspection

| Item | Value |
|------|-------|
| Branch | `feat/ios-dev` |
| HEAD | `2dea629165f61516ec8a1378f0224d1bc5d2fb44` |
| Worktree | clean except untracked `scripts/interop/` (fixture generator being written this round) |
| Previous-task commits | `510d18a6e` (CoreBluetooth pairing), `023c081a5` (unit alignment), `270cafc84` (raw provisioning writes), `f14c57043` (CRL v0.3 fragmentation + auth status), `2dea62916` (status-read localization) |
| Frozen refs | `master` = `stable` = `7e8ce3726`; tag `v1.2.0` = `36b3a2e` (peeled `b0f3202d`) — untouched |
| Last verified test baseline | targeted PECS 31/31; full `POPOPX Snapshots` 324/0/0; mesh 485; seven gates green |

## 2. Classification

### Already implemented and verified

| Area | Evidence |
|------|----------|
| GATT layout: service `5ec50001`, RX `5ec50002`, TX `5ec50003` (CCCD), Offer `5ec50004`, Auth `5ec50005`, CRL `5ec50006` | `PopopxPECSBLEFraming.swift` constants match the profile table; discovery code in `PopopxPECSBLECentral.swift`; CODE_VERIFIED via fake-transport tests |
| RX/TX framing `u16 LE length | one D2D payload`, 34..1024 bound, reassembler | `unit`/`fragments`/`Reassembler`; negative paths unit-tested (previous round) |
| CRL v0.3 B/K/E sender algorithm (BEGIN 38-byte logical payload `total u16 LE | epoch u32 LE | SHA-256`, part slices `capacity-3`, CHUNK `seq u16 LE | absolute offset u16 LE`, COMPLETE 2 bytes, whole-write fast path for payloads that fit) | `crlFragments()` mirrors `PECS_BLE_CRL_*` in `pecs_ble_profile.h`; 10 dedicated tests (MTU 20/23/247/512 vectors) |
| Auth status read: `state | reason (signed int8) | UTF-8 text`, six states IDLE 0 … FAILED 5, exactly-once continuation with timeout, unknown state shown as failure, invalid UTF-8 degraded to empty | `PopopxPECSAuthStatus`; 6 decoding tests |
| Provisioning characteristics written raw (no length prefix), `withResponse` chunking only for CRL frames | previous round `270cafc84`; tests pin the exact write sequence |

### Implemented but insufficiently verified

| Area | Gap |
|------|-----|
| ATT write capacity | `chunkSize` computes `clamp(mtu, 23, 512) - 3`, giving 509 at MTU 517. Embedded interop-evidence matrix requires `min(MTU - 3, 512)` = **512** at MTU 517. Must fix and pin 23/247/517 in tests. |
| Auth status semantics at the UI level | write-accepted vs STORED vs APPLIED are already distinguished (device status overrides app ack), but the six wire states were only exercised through unit tests, not against C-Core bytes. |
| CRL fragment acceptance semantics | sender side is correct; no fixture proves the emitted byte sequence equals the profile's canonical frames (only Swift self-consistency). |

### In progress

| Area | State |
|------|-------|
| Shared interop fixtures (`tests/interop/`) | `scripts/interop/fixture_gen.c` written this round (generates PC/PR/auth-status/B-K-E bytes from `build-local/libpecs.a`); not yet compiled or run. |

### Conflicting with Embedded

| Area | Conflict |
|------|----------|
| Credential BLE payload | `PopopxPECSBLECentral.sendGrant` writes `Data(PopopxPECSGrant.compactToken.utf8)` — a JSON envelope whose first byte is `{` — sliced by `rawFragments` across multiple writes. The profile requires **one complete binary `'PC'` credential** (97-byte header + 64-byte signature, ≤193 B) in a single offset-0 write. The Embedded interop-evidence page records this exact dialect as a known gap (“iOS writes its canonical 14-key JSON grant … chunked … the firmware accepts only the binary form”). |
| CRL BLE payload | `sendCRL` writes `Data(PopopxPECSCRL.compactToken.utf8)` (JSON, first byte `{`). The v0.3 fragmenter is fed JSON, not the canonical `'PR'` list. Firmware classifies by first byte (`'P'` legacy / `'B'` fragments); a JSON envelope is neither. |
| Control/telemetry channel | RX/TX units currently carry JSON control commands and telemetry with no Noise session. The profile states every RX/TX unit is exactly one D2D frame, handshake messages travel as unencrypted CONTROL frames (kind 1), and application traffic is sealed DATA frames. |

### Missing

| Area | Missing piece |
|------|---------------|
| Binary `'PC'` / `'PR'` Swift codecs | No encoder/decoder/mint/verify for the canonical forms; the store persists JSON tokens only (`grantCompact`, `crlCompact`) and no credential serial / binary artifacts. |
| C-Core byte parity evidence | No `tests/interop/` fixtures, no manifest, no verifier script. |
| Noise XX phone session over BLE | No D2D session on the iOS side: no handshake over RX/TX, no identity bind (`0xB7 | ed_pub | sig`), no credential presentation over CONTROL kind 2, no sealed DATA frames, no replay window. Embedded interop-evidence: “the shipped iOS client has no D2D session implementation yet”. |
| Ed25519 → X25519 public-key map (birational) | Needed to check the bind packet's Ed25519 key against the Noise static key; absent in Swift. C Core `popopx_ed25519_to_x25519_pub` is the oracle. |
| Noise C dialect in the existing Swift handshake | `PopopxMeshKit` ships `Noise_XX_25519_ChaChaPoly_SHA256` with the standard bootstrap (`h` = protocol name padded). The C SDK uses `h = SHA-256(protocol_name)` unconditionally (`session_bootstrap`) and omits empty handshake payload fields (`payload_len == 0` → no field). Both are observable in `core/session.c`. The Swift handshake needs opt-in dialect flags; the mesh path keeps its current behaviour. |
| Documentation set | No `docs/PECS_BINARY_CONTRACT.md`, no `docs/HARDWARE_INTEROP_TEST_PLAN.md`, no interop report (this file is the first). |

### Blocked by missing hardware or dependencies

| Area | Status |
|------|--------|
| Any HARDWARE_VERIFIED claim | BLOCKED: no MCU peripheral (ESP32-S3 / nRF52840) on this host. All BLE results are limited to CODE_VERIFIED and HOST_SIMULATED (fake transport). |
| Real device dial level checks | NOT_RUN: MTU 517/247 are simulated via `FakeTransport(mtu:)`, not negotiated with a stack. |

## 3. Corrections this round will implement

1. `chunkSize = min(mtu - 3, 512)` (floor 20) with tests at MTU 23/247/517.
2. Binary `'PC'`/`'PR'` minting in the store and binary-only BLE payloads; single-write Auth
   with an explicit refusal above the write window; no receipts for provisioning pushes
   (the profile defines none — status is polled on `5ec50005`).
3. Fixture-driven byte-parity tests (C Core canonical bytes; negative fixtures).
4. Noise XX session port using the existing mesh handshake plus the two C dialect flags,
   Ed25519→X25519 seed/public mapping with C-generated vectors, D2D framing, identity bind,
   credential presentation, replay window, and C-transcript handshake fixtures.
5. Docs, localization, full gates, commits on `feat/ios-dev` only.

No push is performed in this round (incremental update §7).

## 4. Evidence categories used in the final report

`NOT_RUN` / `BLOCKED` / `CODE_VERIFIED` / `HOST_SIMULATED` / `COMPILE_VERIFIED` /
`HARDWARE_VERIFIED` only. Nothing in this repository claims HARDWARE_VERIFIED.

## 5. Outcome (round completed 2026-12-07)

Every item classified in §2 is closed as follows:

| Item | Outcome | Evidence |
|------|---------|----------|
| `chunkSize` at MTU 517 | FIXED — `min(MTU − 3, 512)` = 512 | unit vectors at MTU 20/23/41/247/517 |
| JSON credential on `5ec50005` | REMOVED — binary `'PC'`, single write, refused above the window | `testFormalProvisioningPayloadsAreBinaryNotJSON`; BLE write-sequence tests |
| JSON CRL on `5ec50006` | REMOVED — binary `'PR'`, whole `'P'` write or B/K/E | 52 C-authored fragments at cap 17/20/38, byte-equal |
| Binary codecs | ADDED — `PopopxPECSBinary.swift` | C fixtures both directions; negatives rejected |
| C-Core byte-parity fixtures | ADDED — `tests/interop/` (96 artifacts, manifest @ `d3d5c78`) + generator/verifier scripts | `verify-fixtures.sh` green; 15 interop tests |
| Noise XX D2D session | ADDED — `PopopxPECSNoiseSession.swift`, MeshKit dialect flags opt-in | C transcript frames 01–08 reproduced; 09–11 rejected; mesh 485 unchanged |
| Ed25519→X25519 map | ADDED — `PopopxPECSCurve25519.swift` | C map vectors + 64-round CryptoKit oracle |
| Auth status vs C bytes | CLOSED — statuses 0..5, signed reason, CJK/invalid-UTF-8/unknown fixtures | `testAuthStatusFixturesDecodeAsPinned` |
| Documentation set | ADDED — contract, hardware plan, interop report (A–J) | this directory |
| Hardware / HARDWARE_VERIFIED | STILL BLOCKED / NOT_RUN | no MCU peripheral; hardware plan rows 1–10 NOT_RUN |

Residual gaps (unchanged from §2/§I of the interop report): live D2D wiring waits for
firmware; Android parity is a separate in-flight task; CryptoKit randomized Ed25519 nonces
make byte-identical signatures impossible (parity = prefix + mutual verification).
