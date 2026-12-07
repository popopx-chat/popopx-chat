# iOS Mobile Profile v0.3 — Final Contract Audit (A–H)

Date: 2026-12-07
Branch: `feat/ios-dev` (worktree `/Users/elliot/popopx-chat/popopx-chat-ios`)
Scope: post-round contract audit of the Mobile Profile v0.3 implementation, with
minimal remediation of confirmed defects only.
Evidence vocabulary: `NOT_RUN` / `BLOCKED` / `CODE_VERIFIED` / `HOST_SIMULATED` /
`COMPILE_VERIFIED` / `HARDWARE_VERIFIED`. Nothing in this audit is
`HARDWARE_VERIFIED`; no real MCU peripheral was attached.

This report lands in the audit/remediation commit on `feat/ios-dev`. The two
prior round commits (`6c506ac07` implementation, `b909fe37d` report pin) are
preserved unchanged; nothing was squashed, amended or force-pushed, and no push
was performed.

## A. Git status

| Item | Value |
|---|---|
| Branch | `feat/ios-dev` |
| HEAD before the audit | `b909fe37d` (round commits `6c506ac07`, `b909fe37d` intact) |
| Worktree at audit start | clean |
| Remote `feat/ios-dev` | `2dea62916` (two round commits remain unpushed) |
| Frozen refs (re-checked this round) | `master` = `stable` = `7e8ce3726`; tag `v1.2.0` = `36b3a2e` (peeled `b0f3202d`) — untouched |
| Push / release / deploy | none |
| Embedded baseline (re-checked) | `popopx-embedded` local HEAD and `git ls-remote origin refs/heads/main` both `d3d5c78362d8c6e15f3b8d80cfb8ebd0b7459e11` |

Audit-round changes (one separate commit; no production behavior changed):

- `PopopxPECSBLEFraming.swift` — corrected two stale doc comments that still
  described the provisioning characteristics as "long-write past one ATT
  payload" (contradicts the single-write refusal on `5ec50005` and the B/K/E
  protocol on `5ec50006`); `rawFragments` is now documented as the test-only
  raw-slice helper it is.
- `PopopxPECSBLECentral.swift` — comment only: documents the CoreBluetooth
  MTU reconstruction (`maximumWriteValueLength` is MTU − 3; `chunkSize`
  subtracts 3 again).
- `PopopxPECSSerialTests.swift` — new boundary test file (6 tests).
- `project.pbxproj` — wiring for the new test file (`plutil -lint` clean).
- `docs/PECS_BINARY_CONTRACT.md` — CoreBluetooth capacity derivation, serial
  semantics, rekey contract note.
- This report and the Final Audit Outcome appended to the interop report.

## B. MTU 509 / 512 conclusion

**The 509 figure was a real code artifact of the pre-round code, fixed in
`6c506ac07`; the current code is correct and was not changed for this item.**

- At `2dea62916` the window was `max(1, min(max(mtu, 20), 512) - 3)`: a
  negotiated MTU 517 was clamped to 512 *before* the 3-byte ATT overhead was
  subtracted, so the window lost 3 bytes twice → 509.
- Current code is `max(1, min(max(mtu, 20) - 3, 512))` → 512 at MTU 517,
  exactly `min(negotiated MTU − 3, 512)`, which is what the Embedded
  interop-evidence matrix requires.
- iOS cannot request an MTU. CoreBluetooth exposes only the negotiated value:
  `peripheral.maximumWriteValueLength(for: .withResponse)` is the ATT payload
  (MTU − 3). The central adds `attOverhead` (3) to reconstruct the MTU and
  `chunkSize` subtracts 3 again, so one physical write never exceeds the
  negotiated payload and never exceeds the 512-byte profile cap (which is the
  ATT attribute-value maximum, so the clamp is not "requested MTU" either).
- Unit vectors pin the value at MTU 20/23/41/247/517/1000/1 (20/20/38/244/512/512/17
  bytes). No test or table was changed to accommodate the number; the stale
  comments about "long-write" semantics were the only production-file edits and
  they are comment-only.

## C. Fixture coverage (96 C-authored artifacts)

Provenance: `scripts/interop/fixture_gen.c` links the Embedded host archive
(`popopx-embedded/build-local/libpecs.a`, baseline `d3d5c78`) and calls the real
C APIs (`popopx_credential_issue/encode`, `popopx_crl_*`,
`popopx_ble_profile` slicing, `popopx_session_*`, `popopx_ed25519_sign`,
`popopx_identity_to_x25519`). `verify-fixtures.sh` checks existence, byte
counts and SHA-256 against `tests/interop/manifest.json`. Semantic checks
(decode, verify, reject) live in `PopopxPECSInteropTests`.

Determinism re-proven this round: regeneration (`gen-pecs-interop-fixtures.sh`,
rc=0) produced a byte-identical tree (`git status` clean over `tests/interop/`),
and `verify-fixtures.sh` reported `ok: 96 fixtures match manifest (d3d5c78)`.

| Protocol area | Fixtures | Generator | Verifier | Positive / negative | Evidence level | Gaps |
|---|---|---|---|---|---|---|
| Binary 'PC' credential | 6 (`valid`, `valid_maxlabel`, `invalid_length`, `invalid_signature`, `invalid_magic`, `invalid_label_len`) | `fixture_gen.c` → `popopx_credential_*` | manifest hash + Swift decode/verify tests | 2 / 4 | HOST_SIMULATED | no rekey-epoch variants; label/validity edges only as listed |
| Binary 'PR' CRL | 7 (`valid`, `valid_120`, `valid_760`, `invalid_signature`, `invalid_magic`, `invalid_count`, `undersize_119`) | `fixture_gen.c` → `popopx_crl_*` | manifest hash + Swift decode/verify/contains tests | 3 / 4 | HOST_SIMULATED | count boundary 16 present; epoch-value variants not enumerated |
| B/K/E fragment frames | 52 write sequences at write windows 17/20/38 bytes (MTU 20/23/41) | `fixture_gen.c` → `popopx_ble_profile` slicing | byte-equality per frame in Swift tests | 52 / 0 | HOST_SIMULATED | MTU 247/517 exist only as unit vectors (the C stack emits small windows); physical ATT segmentation is not simulated |
| Auth status | 10 (states 0–5, CJK text, invalid UTF-8, malformed short, unknown state) | `fixture_gen.c` → credential status read layout | Swift decode tests | 8 / 2 | HOST_SIMULATED | — |
| Noise XX session core | 10 (`msg1/2/3`, `handshake_hash`, `bind_i/r`, `owner/device_x25519_pub`, `owner/device_credential`) | real C session + signing APIs | Swift reproduction, byte-equal under pinned ephemerals (signatures by prefix + mutual verification) | 10 / 0 | HOST_SIMULATED | rekey not covered (see D) |
| D2D transcript | 11 (frames 01–08 request/response records, 09–11 tampered msg2 / wrong-identity bind / AAD-tampered record) | real C session (`popopx_session_init_ex/write/read/seal`) | Swift session reproduction and rejection tests | 8 / 3 | HOST_SIMULATED | — |

Fixture honesty limits (not overstated):

- These are host artifacts produced from the C Core; they prove iOS↔C-Core
  software parity at the byte level. They are **not** hardware captures and a
  green fixture run is **not** BLE hardware interoperability evidence.
- They do not cover the v1.2 rekey flow, D2D liveness (timeouts, rekey churn),
  or real ATT/MTU negotiation.
- Every artifact is an independent protocol case (field boundaries, negatives,
  frame sequences); no duplicate fixtures were manufactured to inflate counts.

## D. D2D — three independent conclusions

1. **Session layer — implemented, HOST_SIMULATED.** `PopopxPECSNoiseSession`
   runs the XX handshake with the two C dialect flags (`h = SHA-256(name)`,
   empty payload fields omitted), verifies both identity binds (Ed25519 over
   `label32("POPOPX-PECS-BIND-v1") ‖ h ‖ ed_pub`, with the birational map check
   against the Noise static key), presents/validates both credentials, seals and
   opens DATA records with the C nonce/AAD rules, and enforces the 64-frame
   replay window (bit 0 = highest sequence; replayed DATA dropped, AEAD failure
   poisons). The C transcript (frames 01–08) reproduces byte-equal under the
   pinned ephemerals; 09–11 are rejected. No suite name, cipher, or parameter
   was changed to make this pass, and no custom crypto replaces the C Core
   definition.
2. **UI integration — NOT wired.** The live RX/TX conversation still uses the
   legacy JSON control/telemetry path; `PopopxPECSNoiseSession`,
   `PopopxPECSD2DWire` and `PopopxPECSReplayWindow` have zero production call
   sites outside their own file. The shipped provisioning UI keeps working;
   the Noise path was deliberately not switched live (firmware that speaks D2D
   frames does not exist yet; a blind switch would break provisioning).
3. **Hardware — NOT_RUN / BLOCKED.** No MCU peripheral; all 10 rows of
   `docs/HARDWARE_INTEROP_TEST_PLAN.md` remain `NOT_RUN — BLOCKED`.

Additional session-layer findings:

- **Rekey gap (unresolved).** The C Core implements a v1.2 role-locked rekey
  (`POPOPX-PECS-REKEY-v1`): only the initiator may start it
  (`popopx_session_rekey_seal_start` rejects any other role), the responder
  replies and finishes, new TX/RX keys derive via HKDF2 over both current keys
  plus two 32-byte salts, the TX sequence resets, and the old RX key stays
  usable for a 16-frame tombstone budget before being wiped. The Swift session
  implements none of this and no fixture covers it. Per the audit rules this
  is recorded as an unresolved gap — no rekey variant was invented.
- **Timeout.** The C session offers `popopx_session_set_timeout` (progress
  refreshes the deadline; expiry poisons the session with
  `POPOPX_ERR_TIMEOUT`; 0 disables). The Swift Noise session has no deadline of
  its own; the provisioning BLE session owns connect/offer/ack timeouts and
  teardown. A future live D2D path must add a deadline at the same layer that
  pumps `receive()`.
- **Cleanup.** Swift session: malformed frame, unexpected peer, out-of-phase
  call, or AEAD failure poisons the session (`phase = .failed`); a replayed
  DATA frame is dropped without poisoning. BLE layer: session `cancel()` and
  `teardownConnection` clear transport state on disconnect; provisioning
  pushes complete exactly once under a lock.

## E. Store serial semantics

- **Wire domain (C Core truth):** serial is an opaque u64 LE. The C Core assigns
  it no range restriction and interprets only serial 0, only in CRL matching,
  as "revoke every serial of this subject" (`core/revocation.c`).
- **Store policy:** mint non-zero u63 values (`UInt64.random(in:
  1...(UInt64.max >> 1))`), assign lazily on the first binary push, persist in
  the device record, reuse for later mints and CRL entries; pre-binary records
  revoke as the serial-0 wildcard until a credential exists. The u63 ceiling is
  an Android-parity minting policy, **not** a protocol rule — the audit did not
  invent a ">u63 rejection" semantic, because the C Core defines none; a >u63
  value still round-trips through the codec.
- **Boundary tests added (`PopopxPECSSerialTests`, 6/6):** 256 draws stay in
  [1, u63]; 64 consecutive mints are distinct; codec round-trips serial
  0/1/max-u63/max-u64; device-record JSON round-trip preserves nil/0/1/max-u63
  (the restart-persistence path used by `load()`/`persist()`); legacy JSON
  without the `credentialSerial` key decodes nil; CRL wildcard (0) matches any
  serial for its subject, exact non-zero matches only itself, other subjects
  never match.
- Not exercised: the lazy-assign-under-a-live-store path (the store has a
  private singleton initializer; the test pins the record/Codable layer that
  the store's persistence uses).

## F. CryptoKit ↔ C Core signature boundary

- Both sides verify with plain Ed25519 (`popopx_credential_verify` /
  `POPOPX_CRL` verify ↔ CryptoKit `isValidSignature`); SHA-256 is integrity
  only (B/K/E BEGIN digest, manifest), never an authenticator.
- The C Core signs RFC 8032 deterministically (`popopx_ed25519_sign` derives
  `r` from the seed hash and message); CryptoKit randomizes the Ed25519 nonce.
  Signature bytes are therefore **not** reproducible across implementations.
- Parity is defined as: identical signed prefix (every field the C decoder
  reads) plus mutual verification — C-signed fixtures verify in Swift,
  Swift-signed artifacts pass the C prefix/verification semantics, and
  tampered signatures/prefixes are rejected on both sides. This was not
  "explained away": it is pinned by tests in both directions
  (`testCredentialSignedPrefixMatchesCCoreBytes`, CRL equivalent, and the
  session bind records).
- No C Core crypto parameters (suite, nonce construction, AAD, key schedule)
  were changed anywhere in the round or the audit; the two Noise dialect
  flags mirror observable C behavior and are opt-in, with the mesh path
  unchanged (485/485).

## G. Tests and gates (all executed this round)

| Check | Command (as run) | Result |
|---|---|---|
| Fixture regeneration | `./scripts/interop/gen-pecs-interop-fixtures.sh` | rc=0, 96 artifacts, byte-identical (`git status` clean over `tests/interop/`) |
| Fixture verification | `./scripts/interop/verify-fixtures.sh` | rc=0, `ok: 96 fixtures match manifest (d3d5c78)` |
| Targeted PECS suites | `xcodebuild test-without-building … -only-testing:"POPOPX Snapshots/PopopxPECSSerialTests" -only-testing:"POPOPX Snapshots/PopopxPECSInteropTests" -only-testing:"POPOPX Snapshots/PopopxPECSBLETests"` | `Executed 53 tests, with 0 failures` — 6 serial + 15 interop + 32 BLE; `** TEST EXECUTE SUCCEEDED **` |
| Full unit bundle | `xcodebuild test-without-building … -only-testing:"POPOPX Snapshots"` | `Executed 346 tests, with 0 failures` (340 prior baseline + 6 serial); `** TEST EXECUTE SUCCEEDED **` |
| Mesh package | `swift test --package-path apps/ios/PopopxMeshKit` | 124 + 361 = 485 tests, 0 failures |
| Compliance gates | `check-smp-links.sh`; `check-brand-clean.sh`; `check-i18n-complete.py`; `check-no-prod-servers.sh`; `preset-domain-invariant.py HEAD`; `check-sku-mapping.py` | all rc=0; brand 1240 references; SKU 13 entries, storekit 7/7 |
| Localization checker | `python3 scripts/ios/localizations.py check` | rc=1 — pre-existing baseline only: 1133 warnings / 14 link problems (same counts as the previous round; not caused by this round) |
| Unsigned device build | `xcodebuild build … -destination 'generic/platform=iOS' ARCHS=arm64 CODE_SIGNING_ALLOWED=NO` | `** BUILD SUCCEEDED **` |

Test-bundle build judge this round: `** TEST BUILD SUCCEEDED **`.

## H. Final status

| Area | Status | Basis |
|---|---|---|
| Binary 'PC'/'PR' codecs, B/K/E, auth status | CODE_VERIFIED + HOST_SIMULATED | C-authored fixtures `d3d5c78`, regenerated byte-identically this round |
| Noise XX session (handshake, bind, credentials, records, replay) | HOST_SIMULATED | C transcript reproduced; negatives rejected; **no rekey** |
| D2D shipped UI path | NOT WIRED | live control/telemetry still JSON; zero production call sites |
| Store serial semantics | CODE_VERIFIED + unit boundaries | 6/6 boundary tests; C wildcard semantics confirmed in source |
| Provisioning BLE transport (CoreBluetooth) | CODE_VERIFIED | fake-transport tests; no real stack in tests |
| App/device build | COMPILE_VERIFIED | unsigned arm64 device build |
| Real MCU peripheral / hardware plan | BLOCKED / NOT_RUN | no hardware on this host; all 10 plan rows remain `NOT_RUN — BLOCKED` |
| Android parity | NOT_RUN | independent in-flight lane; reference only |

**iOS session-layer completion is not equivalent to shipped UI D2D integration.**

**Host/C-Core interoperability evidence is not hardware interoperability evidence.**

**本轮完成的是 iOS software-level contract audit，不代表真实 MCU BLE E2E 完成。**

Open items: rekey in the Swift session (unresolved, above); live D2D wiring (waits
on firmware); hardware bring-up (blocked); Android parity (separate lane);
`localizations.py` 14-link baseline (pre-existing).
