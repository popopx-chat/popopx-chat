# Round I-C3 — iOS BLE Binary Provisioning Parity (PC / PR / 512B Clamp)

Date: 2026-12-08 (measurements local; host macOS 27.0.1 26A434, Xcode 27.2
27B52).
Lane: `popopx-chat-ios` worktree `/Users/elliot/popopx-chat/popopx-chat-ios`,
branch `feat/ios-dev`, base HEAD `6d97c67e27020ae051916f721d1926455eb68106`
(verified with `git rev-parse HEAD` at report time; all work below is
uncommitted — nothing staged, committed or pushed, per the round brief).
Frozen refs `origin/master` = `origin/stable` = `7e8ce3726`, tag `v1.2.0` =
`36b3a2e` (not touched).

Final status: **IOS_BLE_PROVISIONING_PARITY_PASS**
(HARDWARE_VERIFIED is not claimed — no PECS firmware peripheral exists on
this host; see §6.1.)

## 1. Scope

Remove the last legacy JSON provisioning envelopes from the BLE
characteristics and make the two provisioning paths speak only the Mobile
Profile v0.3 binary artifacts:

1. **Auth (5ec50005)** carries one complete 'PC' credential (161..193 B) in a
   single write, no length prefix, no fragmentation; the legacy JSON grant
   is refused before any slicing.
2. **CRL (5ec50006)** carries one 'PR' revocation list (120..760 B): whole
   when it fits the ATT write window (legacy single-write 'P' form),
   otherwise the B/K/E BEGIN/CHUNK/COMPLETE sequence, and never with an
   epoch below the last one already delivered to that radio.
3. **MTU clamp** — the wire window is `max(1, min(max(mtu, 20) − 3, 512))`:
   MTU 23 → 20-byte window, 247 → 244, 517 → 512.

The device's own verdict remains the binary `state | reason | UTF-8` status
read on 5ec50005 (`PopopxPECSAuthStatus`, state byte 4 = APPLIED, 5 = FAILED,
signed int8 reason) established in the prior round; provisioning writes
themselves have no device receipt in the profile — the write callback is the
delivery contract, and success is never equated with APPLIED.

## 2. Guardrails honored

Same floor as the I-C2-B report: the 'PC'/'PR' verification paths route
through `popopxPECSCoreVerify` → `popopx_ed25519_verify` (shared C core,
zero CryptoKit fallback), Strategy 2 eligibility gates run before any
signature check, the three preserved untracked reports remain untouched, and
nothing was staged, committed or pushed.

## 3. What shipped

| File | Change |
|---|---|
| `apps/ios/Shared/Features/PECSDevices/PopopxPECSBLECentral.swift` (modified) | `PopopxPECSBLESession.chunks` gates by expectation: `.grant` requires a structurally decodable 'PC' (`PopopxPECSBinaryCredential(decoding:)`) **else `.credentialPayloadInvalid(count)`** before the capacity check, then refuses anything larger than the write window with `.payloadTooLarge(count)` — a real credential (≥161 B) can never travel a 20-byte window, which is what "reject MTU 23" means on this characteristic. `PopopxPECSProvisioningEpochLedger` (new, `PopopxPECSBLECentral.swift:87`): per-peripheral `UserDefaults` key `PopopxPECS.crlEpoch.<uuid>`; `guardMonotonic` throws `.crlEpochRegression(last:attempted:)` before a single write, equal epochs pass (verbatim retry of the same list); `record` never moves backwards; nil device = no tracking, no refusal. `sendCRL` runs guard → send → record, so a failed transfer leaves the ledger untouched and is retryable. `sendGrant(_ credential: Data)` writes the binary payload directly. |
| `apps/ios/Shared/Features/PECSDevices/PopopxPECSBLECentral.swift` (continued) — CRL path | `.crl` expectation delegates to `PopopxPECSBLECentral.swift`'s sibling file `PopopxPECSBLEFraming.swift`'s `crlFragments` (`PopopxPECSBLEFraming.swift:202`): guards ordered **bounds before decode** — empty → `.invalidUnitLength(0)`; outside 120..760 → `.crlLengthOutOfRange(count)`; not a decodable 'PR' → `.crlPayloadInvalid(count)`; fits one window → `[payload]` (legacy 'P' form, epoch not required); fragmented → epoch required (`0…UInt32.max`, else `.crlEpochRequired`) and must equal the record's epoch (`.crlEpochMismatch(record:header:)`), then B/K/E slicing with the BEGIN header carrying total/epoch/SHA-256. |
| `apps/ios/Shared/Features/PECSDevices/PopopxPECSBLEFraming.swift` (modified) — `FramingError` (`:94`), `chunkSize` (`:138`) | Four new localized cases: `credentialPayloadInvalid(Int)`, `crlPayloadInvalid(Int)`, `crlEpochMismatch(record:header:)`, `crlEpochRegression(last:attempted:)`; all four keys backfilled in ar/ko/pt-BR/zh-Hans alongside the existing PECS block. |
| `apps/ios/POPOPX Snapshots/PopopxPECSBLETests.swift` (modified) | Rewritten to the binary gates and the real C-authored corpus: grant tests use `credential/valid.bin` (167 B) — single raw write at MTU 247/517, `.payloadTooLarge(167)` at MTU 23, `.credentialPayloadInvalid` for 20×0x50 and the legacy JSON blob; CRL tests use `crl/valid.bin` (200 B, epoch 7), `valid_760.bin` (epoch 9), `valid_120.bin` (epoch 8), `invalid_magic.bin`; epoch equality pinned per record; session test epoch 7. |
| `apps/ios/POPOPX Snapshots/PopopxPECSProvisioningParityTests.swift` (new, 202 lines) | 7 tests: binary type gates through the real `chunks` seam (incl. a 96-byte signed-prefix-only fragment refusal); MTU 23/247/517 matrix against the corpus artifacts; 517 clamps the window to 512 (max frame 512, one exactly 512, CHUNK reassembly reproduces the 760-byte list); epoch ledger monotonicity (equal retry allowed, regression refused, max-only recording) and per-device isolation (`UserDefaults(suiteName:)` scratch + teardown; nil device is a no-op). |

Byte layouts are unchanged from the I-C2 fixes and the profile: 'PC' per
`popopx_credential_encode`, 'PR' per `popopx_crl_encode`, BEGIN header 38 B
(`total u16LE | epoch u32LE | SHA-256`), CHUNK `seq u16LE | absolute offset
u16LE` over a 20-byte payload at MTU 23.

## 4. Verification evidence

| Gate | Result |
|---|---|
| `xcodebuild build-for-testing` (sim `34D6F23E…`) | `** TEST BUILD SUCCEEDED **`, 0 `error:` lines |
| Scoped simulator bundle `-only-testing:"POPOPX Snapshots"` | `Executed 389 tests, with 0 failures` (baseline 374 → +15 = 5 URI + 7 parity + 3 net BLE rewrites; run-tally 389 `Test Case … passed` lines) |
| Per-suite in that run | BLETests 35/0/0, ProvisioningParity 7/0/0, CredentialURI 5/0/0, Interop 15/0/0, Identity 14/0/0 |
| MeshKit `swift test` | 485 tests (124 + 361), 0 failures |
| Unsigned device build (`generic/platform=iOS`, `ARCHS=arm64`, `CODE_SIGNING_ALLOWED=NO`) | `** BUILD SUCCEEDED **`, 0 `error:` lines |
| Seven gates (final tree) | smp-links rc 0, brand-clean rc 0 (1243 references), i18n-complete rc 0, no-prod-servers rc 0, preset-domain-invariant rc 0, previews rc 0, SKU mapping rc 0 (13 entries) |

## 5. MTU semantics — measured, not assumed

- `chunkSize(mtu:) = max(1, min(max(mtu, 20) − 3, 512))`: 23 → 20, 247 →
  244, 517 → 512. The 512 cap is the ATT value ceiling; the profile floats
  MTU 517 but a 760-byte list fragments into frames of at most 512, exactly
  one of which is 512 (pinned by test).
- "Reject MTU 23" is implemented at the credential write, not as a
  connection-level MTU floor: 5ec50005 has no fragmentation in the profile,
  so a ≥161-byte 'PC' exceeds the 20-byte window and is refused with
  `.payloadTooLarge` — never sliced. CRL fragmentation at MTU 23 remains
  profile-legal (BEGIN payload sliced 17/17/4 at 20-byte frames).

## 6. Deviations and disclosures

1. **Hardware NOT_RUN.** No PECS firmware peripheral on this host. The BLE
   state machine is exercised through the transport seam with the real
   C-authored artifacts; on-air behavior (MTU negotiation, write timing,
   status polling after reboot) remains unverified against real hardware.
2. **Legacy JSON kept off-BLE only.** The JSON grant and JSON CRL remain the
   QR/LAN delivery artifacts by design; both BLE provisioning characteristics
   now refuse them before any slicing (pinned by tests with `.credentialPayloadInvalid`
   / `.crlPayloadInvalid`).
3. **Epoch equality allowed on retry.** The ledger refuses only a strict
   regression; an equal epoch may be re-sent so a failed transfer of the
   same list is retryable verbatim. The device-side monotonicity is the
   authority; the ledger is a sender-side guard, persisted per radio.
4. **Status stays text-tailed binary.** `PopopxPECSAuthStatus` decodes
   `state byte | reason byte | UTF-8 text`; APPLIED/FAILED are bytes 4/5
   with a signed int8 reason. The firmware owns the text; unknown states
   degrade visibly (`state == nil` reads as failure, never as success).
5. **Cross-platform clamp parity.** The 512 cap and `MTU − 3` window match
   the Android client's Round G remediation (`min(MTU − 3, 512)`), so both
   phones fragment identically at every negotiated MTU.
