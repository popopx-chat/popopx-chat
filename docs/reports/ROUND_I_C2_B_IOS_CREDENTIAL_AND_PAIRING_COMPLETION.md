# Round I-C2-B — iOS Credential URI Completion & Pairing Bindings

Date: 2026-12-08 (measurements local; host macOS 27.0.1 26A434, Xcode 27.2
27B52).
Lane: `popopx-chat-ios` worktree `/Users/elliot/popopx-chat/popopx-chat-ios`,
branch `feat/ios-dev`, base HEAD `6d97c67e27020ae051916f721d1926455eb68106`
(verified with `git rev-parse HEAD` at report time; all work below is
uncommitted — nothing staged, committed or pushed, per the round brief).
Read-only inputs: `popopx-embedded` checkout
`1ecd14e44bca445886cb927f1d76bdc41e12631e` (child of the contract baseline
`31ed6e5b4caa82ef756908c2b6186c5bba4f91bb`, tag
`round-i-b1-identity-eligibility`); frozen refs `origin/master` =
`origin/stable` = `7e8ce3726`, tag `v1.2.0` = `36b3a2e` (not touched).

Final status: **IOS_CREDENTIAL_URI_COMPLETION_PASS**
(HARDWARE_VERIFIED is not claimed — no PECS firmware peripheral exists on
this host; every device-facing byte path below is exercised against
C-authored fixtures, see §7.)

## 1. Scope

Implement the credential URI contract and the pairing-level subject bindings
of `include/popopx/pecs_pairing.h` in Swift, over the vendored shared C core:

1. `popopx_pair_cred_uri` / `popopx_pair_cred_from_uri` — the
   `popopx://cred?v=1&c=<base64url>` transport, strict in the same layer
   order the C core measures (prefix → length arithmetic → alphabet →
   structural decode).
2. `popopx_pair_respond` / `popopx_pairing_complete` bindings — a credential
   may only be emitted for, and only completes against, the offer whose peer
   key it certifies.
3. `popopx_credential_verify` — the full ladder: decode → trust anchor →
   SELF_ISSUED flag semantics → Strategy 2 eligibility on issuer *and*
   subject **before** the signature → shared-core Ed25519 → validity window.

## 2. Guardrails honored (verbatim from the brief)

| Constraint | As executed |
|---|---|
| **Cryptographic Floor** | Every signature on the credential/CRL paths is verified by `popopx_ed25519_verify` through the vendored `PopopxPECSCore` XCFramework (`popopxPECSCoreVerify` in `PopopxPECSBinary.swift`). **ZERO CryptoKit fallback**: `PopopxPECSBinaryCredential.verifyTyped` and `PopopxPECSBinaryCRL.verify` call the C core and nothing else; an unavailable core is a rejection (`coreUnavailable`), never a downgrade. CryptoKit remains only where the C core exports no primitive: Ed25519 *signing* (`PopopxPECSOwnerIdentity.sign`, `PopopxPECSWire.swift:557`), JSON envelope codecs and the Noise handshake — all issuance-side, none on a verification decision. |
| **Strategy 2 before signature** | `verifyTyped` gates `PopopxPECSIdentityGate.verdict(for:)` on the issuer and on the subject before the anchor Ed25519 call; the URI `verify` path reuses the same ladder; the CRL path gates its anchor before signing bytes are even sliced. Order pinned by corpus rows (`SIGNED_CREDENTIAL_BYTES` ineligible variants must fail with `−12`, never with a signature verdict). |
| **Preserve untracked files** | The three preserved historical reports (`IOS_OFFER_COMPATIBILITY_FIX_REPORT.md`, `ROUND_I_C1_A_IOS_XCFRAMEWORK_INTEGRATION_SCOPING.md`, `ROUND_I_C1_B_LOCAL_COMMIT_AUDIT.md`) remain untouched `??` entries in `git status`; not staged, not modified, not deleted. |
| **No commit / no push** | Working tree holds 9 modified files (+391/−89 tracked) plus this round's untracked files. Nothing was staged, committed or pushed. |

## 3. What shipped

### 3.1 Production

| File | Change |
|---|---|
| `apps/ios/Shared/Features/PECSDevices/PopopxPECSCredentialURI.swift` (new, 212 lines) | `PopopxPECSCredentialURI`: `uriPrefix`, `make(uriFor:)` (≤193 B else `.credentialTooLong`), `respond(credential:to:)` (subject must equal the offer's `peerPublicKey`, else `.subjectMismatch`), `parse(transportBytes:/uri:/uriBytes:)` and `verify(anchor:expectedSubject:nowSeconds:)`. Parsing mirrors `popopx_pair_cred_from_uri` step for step: prefix exactness (version/case/absence), `len % 4 == 1` → `.valueInvalid` (C ARG), decoded `need > 193` → `.credentialTooLong` **before** the alphabet scan (C BUFFER), strict unpadded base64url alphabet (permissive tail pad bits per RFC 4648 §3.5, as the C core), NUL-bearing transport input `.valueInvalid` before any parser call, then structural decode. |
| `apps/ios/Shared/Features/PECSDevices/PopopxPECSBinary.swift` (modified) | Added `popopxPECSCoreVerify(publicKey:message:signature:)` — the single file-scope shared-core Ed25519 gate (no CryptoKit). `PopopxPECSBinaryCredential.verifyTyped` implements the full `popopx_credential_verify` ladder with typed failures (`malformed`, `anchorMismatch`, `flagMismatch`, `issuerNotEligible`, `subjectNotEligible`, `signatureInvalid`, `notYetValid`, `expired`, `subjectMismatch`, `coreUnavailable`) and exact protocol rcs (`−7` TIME, `−12` otherwise, nil for a pre-C framing rejection). `PopopxPECSBinaryCRL.verify` gates Strategy 2 on the anchor, then the C-core Ed25519, then the optional freshness window. `Equatable` conformance added on the credential for the URI value type. |
| `apps/ios/Shared/Features/PECSDevices/PopopxPECSBLECentral.swift` | (Part B, see the I-C3 report) epoch ledger and binary grant/CRL send paths consume the new types. |
| 4 `.lproj` files (ar, ko, pt-BR, zh-Hans) | 4 new framing-error keys from Part B, backfilled by hand in the same four locales as the existing PECS block. |

### 3.2 Corpus (C-authored, regenerable)

| Artifact | Value |
|---|---|
| Generator | `scripts/interop/cred_uri_gen.c` (953 lines) + `scripts/interop/gen-cred-uri-fixtures.sh` (42 lines) |
| Corpus | `tests/interop/credential-uri/{credential-uri-vectors.json, manifest.json, PROVENANCE.md}` |
| Vectors | 37 = 10 positive + 27 negative = 36 core-executable + 1 transport-declared (`negative_trailing_nul`; a C string truncates at NUL, so the Swift transport frames `valueInvalid` before the parser) |
| Vectors SHA-256 | `dddb45ebfaec2b1fa85efaaf5b874694baf07ba422029996cd1e3f10a3e2773a` |
| Manifest SHA-256 | `d66bb053eab25c7e88d6cf5dc8e59339739063d596a977a7d7ef285ba4e82ab3` |
| Oracle archive | out-of-tree `libpecs.a`, `ZERO_AR_DATE=1`, SHA-256 `479ba9855e41f36c1c02e7ea8b933e2cbf3a0b666032b5440c34d6b9fe0862ad` — byte-identical across two regeneration runs and across embedded commits `31ed6e5` and `1ecd14e` (`git diff 31ed6e5 1ecd14e -- core include` is empty) |
| Embedded checkout at generation | `1ecd14e44bca445886cb927f1d76bdc41e12631e` |

Every verdict in the corpus was measured by calling the C core
(`popopx_pair_cred_uri`, `popopx_pair_cred_from_uri`,
`popopx_credential_verify`) — never hand-computed. Coverage: generation
bounds (193 B ceiling), canonical + maximum-label URI text, prefix
exactness, strict base64url (mod-4, need-vs-alphabet ordering, `+`/`=`
rejection, permissive tail bits), structural decode failures, anchor,
SELF_ISSUED flag semantics, Strategy 2 on issuer and subject, Ed25519,
validity window (`now == not_after` valid; zero `not_after` = never
expires). The canonical 167-byte record is byte-identical to
`tests/interop/credential/valid.bin` and the suite pins that equality.

### 3.3 Tests

| Suite | Tests | Notes |
|---|---|---|
| `PopopxPECSCredentialURITests` (new, 265 lines) | 5 | Manifest pins (commit, oracle sha, digest == SHA-256 of the vectors file, counts); all 37 rows executed with exact `coreRc` comparison; cross-corpus canonical-record equality + URI round-trip; `respond` subject binding (matching offer passes, foreign key → `.subjectMismatch`); `verify(expectedSubject:)` binding after signature. |
| Existing suites re-audited for drift | — | `PopopxPECSInteropTests` (15), `PopopxPECSIdentityTests` (14), `PopopxPECSSerialTests` expectations checked against the strict `now > not_after` rule and eligible seeds; no changes needed beyond Part B's BLE rewrites. |

## 4. Verification evidence

| Gate | Result |
|---|---|
| `xcodebuild build-for-testing` (sim `34D6F23E…`) | `** TEST BUILD SUCCEEDED **`, 0 `error:` lines |
| Scoped simulator bundle `-only-testing:"POPOPX Snapshots"` | `Executed 389 tests, with 0 failures` (baseline 374 → +15; run-tally 389 `Test Case … passed` lines) — covers I-C2-B and I-C3 |
| Per-suite in that run | CredentialURI 5/0/0, ProvisioningParity 7/0/0, BLETests 35/0/0, Interop 15/0/0, Identity 14/0/0 |
| MeshKit `swift test` | 485 tests in two `Test run with` lines (124 + 361), 0 failures |
| Unsigned device build (`generic/platform=iOS`, `ARCHS=arm64`, `CODE_SIGNING_ALLOWED=NO`) | `** BUILD SUCCEEDED **`, 0 `error:` lines |
| Seven gates (final tree) | smp-links rc 0, brand-clean rc 0 (1243 references), i18n-complete rc 0, no-prod-servers rc 0, preset-domain-invariant rc 0, previews rc 0, SKU mapping rc 0 (13 entries) |

## 5. Deviations and disclosures

1. **Eligibility symbol name.** The brief names
   `popopx_ed25519_identity_eligible`; the vendored core exports
   `popopx_ed25519_public_key_eligible` (`pecs_crypto.h:87`, wrapped by
   `PopopxPECSIdentityCore.swift:60` and surfaced as
   `PopopxPECSIdentityGate`). Same predicate, different spelling — no code
   change was needed, the gate already was this function.
2. **Corpus pinned at `1ecd14e`, not `31ed6e5`.** The Embedded lane moved
   HEAD mid-round (publishing the golden-vector corpus). The oracle archive
   is byte-identical at both commits (`479ba985…` measured twice; empty
   `core include` diff), the manifest records the actual build checkout and
   the parent relationship, and the test pins both. This is recorded here
   because the brief's baseline named `31ed6e5`.
3. **Generator manifest bug fixed during the round.** `cred_uri_gen.c`
   emitted a doubly-quoted `vectors_sha256` value and a stray closing quote
   after the digest object, producing invalid JSON. Both `fprintf`s fixed;
   the manifest now parses and its digest equals the vectors file SHA-256.
4. **CryptoKit still signs.** The shared core publishes verification and
   eligibility, not signing; `PopopxPECSOwnerIdentity.sign` therefore uses
   CryptoKit `Curve25519.Signing` for *issuance*. No verification decision
   anywhere consults CryptoKit.
5. **Hardware NOT_RUN.** No PECS firmware peripheral exists on this host;
   BLE end-to-end and on-device status semantics remain unverified against
   real hardware. All wire bytes are pinned against C-authored fixtures.
6. **QR/LAN JSON grant preserved by design.** The JSON grant and JSON CRL
   remain the QR/credential-URI and LAN delivery artifacts; only the BLE
   characteristic payloads are binary (round I-C3).
