# ROUND_I_C2_B — iOS Offer Compatibility Implementation

```text
ROUND:      ROUND_I_C2_IOS_OFFER_COMPATIBILITY
PHASE_A:    IOS_I_C2_AUDIT_PASS
            (docs/reports/ROUND_I_C2_A_IOS_OFFER_COMPATIBILITY_AUDIT.md)
PHASE_B:    IOS_I_C2_IMPLEMENTATION_PASS
HARDWARE_INTEROP: NOT_RUN
```

## 1. Git baseline

| item | value |
| --- | --- |
| branch | `feat/ios-dev` |
| HEAD | `f4cc670c7605933c6e6295ecd8ccde343ba1a8eb` (expected `f4cc670c7`) |
| origin/feat/ios-dev | same commit (measured before this round's edits) |
| origin/master / origin/stable | `7e8ce37260b4f0ff00da8708846fdb76dee58a17` — untouched (re-verified by `git ls-remote` at delivery) |
| tag `v1.2.0` | `36b3a2e` — untouched |
| working branch commits made this round | none |

All work happened in the worktree `/Users/elliot/popopx-chat/popopx-chat-ios`
(the same checkout the previous rounds used). No `reset/clean/stash/checkout --`
was run; nothing was staged, committed, tagged, pushed or released.

## 2. Embedded Contract tag / commit

| item | value |
| --- | --- |
| tag | `round-i-b1-identity-eligibility` (tag object `b44698167f07bf5eae9b274146147b3c93beccdc`) |
| commit (EMBEDDED_BASELINE) | `31ed6e5b4caa82ef756908c2b6186c5bba4f91bb` |
| contract files | `docs/en/pairing.md`, `core/pairing.c`, `core/pecs.h` at that commit |
| URI form | `popopx://pair?v=1&d=<162-char unpadded base64url>`, max 288 bytes |
| record | 121 bytes: magic `0xB8` @0, peer_pub 32B @1, nonce 16B @33, `not_after` i64 LE @49, Ed25519 sig 64B @57 |
| signed preimage | `label32("POPOPX-PECS-PAIR-v1") ‖ record[0..<57]` (89 bytes) |
| decode order | prefix → mod4 → need≤121 → alphabet → length/magic → **eligibility (:345) before verify (:349)** → expiry (:353) |
| corpus manifest `embedded_commit` | `d3d5c78362d8c6e15f3b8d80cfb8ebd0b7459e11` — authoring commit of the offer corpus; the bytes are identical at both commits (drift documented in `tests/interop/offer/PROVENANCE.md`) |

## 3. Android comparison baseline

From Phase A §3 (compatibility matrix), the Android reference pipeline is
`apps/multiplatform/.../PopopxPecsOfferContract.kt`:

| stage | Android site |
| --- | --- |
| strict validate pipeline | `popopxPecsOfferValidate` :187–300 |
| need arithmetic | :83 |
| URI split | `parseUri` :306 |
| eligibility | :251 (before verify) |
| verify | :268 |
| expiry | :278 |
| pin | :286 |

Same need-before-alphabet order, same alphabet, same eligibility-before-verify
sequence. iOS now matches stage-for-stage (Phase A §4 matrix, no remaining gap).

## 4. iOS source files modified

Tracked modifications (8 files):

| file | change |
| --- | --- |
| `apps/ios/Shared/Features/PECSDevices/PopopxPECSWire.swift` | `notAfter` threaded through `PopopxPECSPairRequest`; production factory `init(offer:)`; legacy path renamed `init?(legacyText:)` and isolated |
| `apps/ios/Shared/Features/PECSDevices/PopopxPECSBLECentral.swift` | `handleOffer` can no longer trim or UTF-8-repair; strict `PopopxPECSOffer.parse(transportBytes:)`; factory + derived-ID pin |
| `apps/ios/Shared/Features/PECSDevices/PopopxPECSViews.swift` | pairing funnel routes strict-first (`strictRequest`), legacy parser only as fallback |
| `apps/ios/Shared/Features/PECSDevices/PopopxPECSBLEFraming.swift` | comment accuracy: 5ec50004 carries the raw pair URI, ≤288 bytes, no terminator |
| `apps/ios/POPOPX Snapshots/PopopxPECSTests.swift` | constructor-label rename only (`text:` → `legacyText:`), 7 sites |
| `apps/ios/POPOPX Snapshots/PopopxPECSIdentityTests.swift` | constructor-label rename only, 1 site |
| `apps/ios/POPOPX.xcodeproj/project.pbxproj` | four-insertion wiring for the two new Swift files (fresh UUIDs, `plutil -lint` OK) |
| `docs/reports/ROUND_I_C1_B_IOS_SHARED_CORE_IMPLEMENTATION.md` | 2-line brand-gate wording alignment (see §23) |

New files:

| file | purpose |
| --- | --- |
| `apps/ios/Shared/Features/PECSDevices/PopopxPECSOffer.swift` | the strict offer pipeline + `PopopxPECSOfferError` taxonomy (284 lines) |
| `apps/ios/POPOPX Snapshots/PopopxPECSOfferTests.swift` | 14 regression tests, §5.1–§5.6 (491 lines) |
| `tests/interop/offer/offer-vectors.json` | vendored corpus, byte-identical, sha256 `278e014ae24984a6322a86106679cc135759a555258fb8b2911fece1e761f6c1` |
| `tests/interop/offer/manifest.json` | vendored manifest, byte-identical, sha256 `cd6787d7a8082cb05565c74f9e685ddc876b7af6249fc0d5bd45118f876eb914` |
| `tests/interop/offer/README.md` | byte-identical upstream readme |
| `tests/interop/offer/PROVENANCE.md` | source path/repo, checkout HEAD, digests, counts, drift note |
| `docs/reports/ROUND_I_C2_B_IOS_OFFER_COMPATIBILITY_IMPLEMENTATION.md` | this report |

Diff stat for the tracked files (excluding the two new Swift files, which are
untracked until an authorized commit):

```text
 7 files changed, 72 insertions(+), 20 deletions(-)   (round files)
 1 file  changed,  2 insertions(+),  2 deletions(-)   (I-C1-B wording, §23)
```

## 5. Parser architecture

`PopopxPECSOffer` is a layered pipeline, each layer strict and non-repairing:

```text
transport bytes (GATT 5ec50004)
  → framing: ≤288 bytes, no embedded NUL        (URI_BYTES form identical)
  → exact 20-byte prefix "popopx://pair?v=1&d="
  → strict unpadded base64url:
        n % 4 == 1            → ARG      (−1)
        need = f(n) > 121     → BUFFER   (−5)   [before the alphabet]
        byte outside A–Z a–z 0–9 - _ → ARG (−1)
        2/3-char tail: alphabet checked, pad bits discarded (RFC 4648 §3.5)
  → decoded length ≠ 121       → CREDENTIAL (−12)
  → magic ≠ 0xB8               → CREDENTIAL (−12)
  → Strategy 2 eligibility (shared C core)     — BEFORE verify, as in C
  → Ed25519 verify over 89-byte preimage (shared C core)
  → expiry: now != 0 && not_after != 0 && now > not_after → TIME (−7)
  → PopopxPECSOffer (record, peerPublicKey, nonce, notAfter, rawURI)
```

Entry points: `parse(transportBytes:nowSeconds:)` (GATT), `parse(uri:nowSeconds:)`
/ `parse(uriBytes:nowSeconds:)` (QR/deep link), `parse(recordBytes:nowSeconds:)`
(signed-offer layer). Nothing percent-decodes, trims, pads, or substitutes `+`
for space; UTF-8 is never “repaired” on the BLE path.

Error taxonomy (`PopopxPECSOfferError`, 12 cases) preserves the C rc
vocabulary via `coreRc`: ARG −1 / BUFFER −5 / CREDENTIAL −12 / TIME −7;
framing-only failures (embedded NUL, core unavailable) carry `nil`, matching
the corpus's null `expected_core_rc`.

## 6. Binary decoder

- Fixed layout, single magic byte asserted first after the length check.
- `not_after` decoded little-endian into `Int64(bitPattern:)` — full 64-bit
  range preserved, no saturation or clamp.
- The 89-byte preimage is built as the exact bytes the device signs:
  `label32("POPOPX-PECS-PAIR-v1") ‖ record[0..<57]`; the label constant is
  shared with the challenge binding (`PopopxPECSChallengeBinding.pairLabel`),
  so offer verification and grant binding cannot drift apart.
- Base64url decoder mirrors the C control flow statement by statement,
  including the two orderings the corpus pins: mod-4 before alphabet, and the
  121-byte output bound before the alphabet scan.

## 7. Signature verification

Only the shared C core verifies: `popopx_ed25519_verify(key, msg, len, sig)`
via the `PopopxPECSCore` static XCFramework; success requires
`Int(rc) == POPOPX_OK`. There is no CryptoKit fallback and no alternate
verifier on any path — if the core is unreachable the gate reports
`.coreUnavailable`, which is a rejection.

## 8. Shared identity eligibility integration

`PopopxPECSIdentityGate.verdict(for:)` wraps
`popopx_ed25519_public_key_eligible` (Strategy 2: canonical, on-curve,
`[8]P ≠ identity` pre-screen, `[L]P == identity`, non-identity). It runs
**before** signature verification, mirroring `core/pairing.c:345` before
`:349`, so an ineligible key is reported as ineligible even when its signature
would also fail. Reason mapping:

| reason | offer error | rc |
| --- | --- | --- |
| `.identity`, `.smallOrder`, `.notPrimeOrder` | `.identityNotEligible(reason:)` | −12 |
| any structural reason (length/encoding/non-canonical/off-curve) | `.publicKeyInvalid(reason:)` | −12 |
| `.unavailable` | `.coreUnavailable` | nil (fail-closed) |

## 9. Expiration validation

`now_s != 0 && not_after != 0 && now_s > not_after` → `.expired` (TIME −7).
Boundary is strictly `>`: with `not_after = 2000000000`, `now` 1999999999 and
2000000000 pass, 2000000001 fails. `not_after == 0` never expires; `now == 0`
disables the clock (the C core's convention). Covered by
`testExpirationBoundary`, `testOfferWithoutNotAfterNeverExpires`, and the
corpus's expiry pair.

## 10. Production call chain

BLE (real production path):

```text
CBPeripheral didUpdateValueFor 5ec50004 (complete Read Blob value)
  → PopopxPECSBLECentral.handleOffer(Data)            no trim, no repair
  → PopopxPECSOffer.parse(transportBytes:nowSeconds: real clock)
      catch → fail(.offerInvalid)
  → PopopxPECSPairRequest(offer:)                     deviceID derived POPX-…
  → if expectedDeviceID set and != request.deviceID → fail(.offerMismatch)
  → sheet / pairing continues with the validated offer
```

QR / deep link:

```text
PopopxPECSPairInbox.handleScanned(text:) / handleURLOpen(url)
  → strictRequest(from:)  (PopopxPECSOffer.parse(uri:nowSeconds: real clock))
  → fallback PopopxPECSPairRequest(legacyText:)       legacy pk/n only
```

`PopopxPECSPairRequest.challengeBinding` now feeds `notAfter` into
`PopopxPECSChallengeBinding(publicKey:nonce:notAfter:)`, so the signed grant
carries the same `pairing_id` / `offer_nonce_hash` the device derives from its
live offer (previously `notAfter` was omitted for any offer with a non-zero
expiry — fixed this round and pinned by `testFactoryCarriesSignedNotAfterIntoTheRequest`).

## 11. Legacy `pk/n` disposition

- The legacy constructor is `init?(legacyText:)` — an explicit, isolated
  entry with its own `allowedKeys` whitelist (`v id pk x n caps name chip lan
  port`). It cannot parse a `d=` payload.
- The strict parser cannot parse a `pk/n` code: its literal prefix is
  `popopx://pair?v=1&d=`.
- No path converts one format to the other automatically; the funnel tries
  strict first, legacy second, and a failure of one never degrades into the
  other. Covered by `testLegacyParserNeverAcceptsABinaryOffer` and
  `testFunnelRoutesStrictBeforeLegacy`.

## 12. Offer golden vectors

| item | value |
| --- | --- |
| source | `popopx-embedded` checkout at `31ed6e5`, `tests/interop/offer/` (untracked WIP in that repo, never committed there) |
| vendored copy | `tests/interop/offer/` — byte-identical (`offer-vectors.json` sha256 `278e014a…f6c1`, `manifest.json` sha256 `cd6787d7…b914`) |
| inventory | 47 vectors = 8 positive + 39 negative; 44 executable in-core + 3 transport declarations |
| executable | 44 — every one executed from the corpus by `testCorpusExecutesEveryCoreVector`, each asserting raw_input len + sha256, expected class, expected core rc |
| passed / failed | 44 / 0 |
| transport declarations | 3 — `negative_trailing_nul` (VALUE_INVALID, exercised at the framing seam, no C rc), `negative_gatt_read_failed`, `negative_gatt_disconnected` (declared-only; no C-executable form, counted as declared, never as passes) |
| iOS-generated expected values | none — expected payloads, signatures and identity digests all come from the vendored corpus |
| Embedded vectors modified | none |

Layer breakdown of the 44 executable vectors: `URI_BYTES` 31,
`SIGNED_OFFER_BYTES` 7, `GATT_CHARACTERISTIC_BYTES` 6.
Class breakdown: OK 8, URI_INVALID 15, INPUT_TOO_LONG 7, PAYLOAD_INVALID 7,
SIGNATURE_INVALID 4, EXPIRED 2, IDENTITY_MISMATCH 1.
rc distribution: 0 ×9 (8 OK + the pin-stage mismatch), −1 ×15, −12 ×11, −5 ×7, −7 ×2.

## 13. URI positive/negative results

Positive URI vectors (6 canonical/future/alias-of-form cases + 2 signed-offer)
parse to the expected identity digests, verified against the corpus
`expected_identity` (`pairing_id`, `offer_nonce_hash`) in
`testCorpusExecutesEveryCoreVector` and re-derived in
`testFactoryCarriesSignedNotAfterIntoTheRequest`.

Negative coverage matching brief §5.2 is provided by the corpus classes and
the dedicated tests:

| case family | corpus/test | verdict |
| --- | --- | --- |
| wrong scheme / host / case / missing v / missing d / empty / duplicate / unknown params / encoding / percent / `+` / padding / mod4==1 / trailing chars | URI_INVALID vectors (11 of 31 URI-layer) | ARG −1 |
| trailing newline / over-bound payload | INPUT_TOO_LONG vectors (`=`/`&x=1` tails decoded over 121 before alphabet) | BUFFER −5 |
| v2 | `testUnsupportedVersionIsDistinctButRejected` (`unsupportedVersion`, rc −1) | rejected |
| NUL-terminated | `testTransportFramingRules` (`valueInvalid`, nil rc) | rejected |
| no trimming / no percent decode | `testNoNormalizationNoTrimming` | rejected |

## 14. Binary positive/negative results

`SIGNED_OFFER_BYTES` (7): 2 positive records parse (121-byte, magic, signed
preimage, signature, identity all per corpus), 4 tamper vectors
(signature / peer key / nonce / not_after) reject with CREDENTIAL −12, 1
expired record rejects with TIME −7. Structural negatives (length ≠ 121,
wrong magic) are the `PAYLOAD_INVALID` class (URI-layer 3 + record-layer 4).
`testCorpusExecutesEveryCoreVector` asserts class + rc per vector.

## 15. Signature / identity separation

- D1/G1/G3 (mixed-torsion, ground signatures in the identity corpus):
  `testIdentityGatePrecedesSignatureForTorsionKeys` builds an offer record
  with each key and an arbitrary signature — the pipeline rejects with
  `.identityNotEligible(.notPrimeOrder)`, never `.signatureInvalid`, proving
  eligibility runs first and adoption never rests on signature failure.
- B1 (identity point): `.identityNotEligible(.identity)`.
- A1 (eligible key, dummy signature): `.signatureInvalid` — an eligible key
  is not rescued by the gate and an invalid signature is still fatal.
- Identity corpus rows assert the same separation through the shared API
  (signature verifies / `eligible == false`) in `PopopxPECSIdentityTests`.
- Corpus note: `negative_tampered_pubkey`'s client class in the corpus
  vocabulary is `OFFER_SIGNATURE_INVALID` (the corpus has no parse-time
  identity class; `IDENTITY_MISMATCH` is the pin stage after a successful
  parse). The parser keeps the finer `.identityNotEligible` distinction, and
  the test harness maps post-decode crypto rejects onto the corpus umbrella
  class while asserting the exact rc (−12) and the separation tests above.

## 16. BLE transport tests

- Framing seam (`testTransportFramingRules`): empty characteristic value →
  `.uriInvalid` (ARG −1); embedded NUL → `.valueInvalid` (no C rc);
  300-byte value → `.inputTooLong` (BUFFER −5).
- No-repair seam (`testNoNormalizationNoTrimming`): leading space, trailing
  newline, and percent-injected bytes are all rejected — the transport bytes
  are forwarded exactly.
- Read Blob assembly: CoreBluetooth delivers the complete characteristic
  value in `CBCharacteristic.value` after a long read; the app never sees
  partial chunks for 5ec50004. Multi-read low-MTU assembly therefore cannot
  be exercised off-device — it is listed under hardware NOT_RUN.
- Fragmented-transfer mechanics that do exist in-app (length-prefixed
  characteristics, raw writes) remain covered by the existing
  `PopopxPECSBLETests` suite in the full bundle (see §17).
- Transport tests and URI parser tests are separate test methods on purpose.

## 17. PECS integration tests

The full "POPOPX Snapshots" bundle run includes, besides the new offer tests:
`PopopxPECSWireTests`, `PopopxPECSBLETests`, `PopopxPECSInteropTests`,
`PopopxPECSSerialTests`, `PopopxPECSIdentityTests` (per-suite tallies in the
bundle log `/tmp/ic2_bundle2.log`; totals in §20). Prior PECS totals baseline:
directed 53/0/0 (audit round `6bd192f7f`).

## 18. Existing identity regression

- `tests/interop/ed25519-identity-eligibility/vectors.tsv` stays
  byte-identical: sha256 `09b1ca03a04cc34fa8f71900502a31086c090c9a16aa44cc94a58aeecd4b1418`
  (re-measured this round, matches the pin in `PopopxPECSIdentityTests`).
- `PopopxPECSIdentityTests`: 14/14 green (22/22 corpus rows asserted inside).
- D1/G1/G3 remain rejected through both the identity API and the offer
  pipeline (§15).

## 19. Build results

| build | command | verdict |
| --- | --- | --- |
| simulator build-for-testing | `xcodebuild build-for-testing -project apps/ios/POPOPX.xcodeproj -scheme "POPOPX (iOS)" -destination 'platform=iOS Simulator,id=B5F027C7-BC00-4220-BE7D-3CCA5E67337B' ARCHS=arm64 ONLY_ACTIVE_ARCH=YES CODE_SIGNING_ALLOWED=YES CODE_SIGN_IDENTITY=- CODE_SIGNING_REQUIRED=NO` | `** TEST BUILD SUCCEEDED **` (rc 0, attempt #5; attempts #1–#3 each surfaced one compile error, all fixed; #4 and #5 green — logs `/tmp/ic2_bft4.log`, `/tmp/ic2_bft5.log`) |
| unsigned device build | `xcodebuild build -project apps/ios/POPOPX.xcodeproj -scheme "POPOPX (iOS)" -destination 'generic/platform=iOS' ARCHS=arm64 CODE_SIGNING_ALLOWED=NO` | `** BUILD SUCCEEDED **` (rc 0, `/tmp/ic2_device_build.log`) |
| MeshKit | `swift test --package-path apps/ios/PopopxMeshKit` | rc 0 — `Test run with 124 tests in 15 suites passed`, `Test run with 361 tests in 19 suites passed` (485 total) |

Dedicated simulator: `B5F027C7-BC00-4220-BE7D-3CCA5E67337B` ("Round I-C2 QA",
iPhone-17, iOS 27.2), created for this round because three other simulators
were booted by other processes sharing the machine.

## 20. Test results

| suite | tally |
| --- | --- |
| `PopopxPECSOfferTests` (new) | **14 executed, 0 failures** (`/tmp/ic2_offer_tests2.log`, rc 0) |
| `PopopxPECSIdentityTests` | **14 executed, 0 failures** (`/tmp/ic2_identity_pecs.log`, rc 0) |
| full "POPOPX Snapshots" bundle | **374 executed, 0 failures** (`-only-testing:"POPOPX Snapshots"`, `/tmp/ic2_bundle2.log`, rc 0; = 346 baseline + 14 identity + 14 offer) |
| MeshKit | 485 tests passed, 0 failures |
| gates | smp-links rc 0; brand-clean rc 0 (1243 total whitelisted references); i18n rc 0; no-prod-servers rc 0; preset-domain rc 0; SKU mapping rc 0 (13 entries, storekit 7/7); previews rc 0 (127 rendered, 63 excluded) |

First offer-suite run was 14 executed / 2 failures — both were test-harness
defects, not parser defects: (a) the harness mapped the finer
`.identityNotEligible` taxonomy onto a corpus class that does not exist
(corpus umbrella is `OFFER_SIGNATURE_INVALID`, rc −12); (b) the funnel test
fed the corpus's synthetic-clock expired vector through the funnel's real
clock (not_after 2000000000 = year 2033, not expired today). Fixed the
harness, not the parser; expiry stays asserted at the parser seam.

## 21. Remaining limitations

- No PECS hardware peripheral: real BLE end-to-end pairing is NOT_RUN (§22).
- The pairing funnel takes no injectable clock; expiry through the funnel is
  exercised only against the real clock. Parser-level expiry is fully tested.
- CoreBluetooth Read Blob assembly is framework-internal and untestable
  off-device; framing rules are tested on the assembled value.
- The vendored corpus's manifest pins `d3d5c78` while the contract tag is
  `31ed6e5`; the corpus files are byte-identical at both commits (documented,
  and both digests pinned in the test).
- Three transport declarations are not C-executable by design; they are
  asserted as declarations and never counted as executed passes.
- The finer parser taxonomy (`identityNotEligible` / `publicKeyInvalid`)
  deliberately exceeds the corpus's client class vocabulary; the mapping is
  documented in the test harness.

## 22. Hardware status

```text
HARDWARE_INTEROP = NOT_RUN
```

No PECS peripheral was available. The BLE path is therefore verified to the
state-machine level only (strict parser behind the real `handleOffer`
transport seam), consistent with the standing limitation of Rounds
I-A/I-B/`510d18a6e`/`f14c57043`/`6bd192f7f`.

## 23. Worktree ownership and preservation

- Pre-existing untracked reports preserved: `docs/reports/IOS_OFFER_COMPATIBILITY_FIX_REPORT.md`,
  `docs/reports/ROUND_I_C1_A_IOS_XCFRAMEWORK_INTEGRATION_SCOPING.md`,
  `docs/reports/ROUND_I_C1_B_LOCAL_COMMIT_AUDIT.md`,
  `docs/reports/ROUND_I_C2_A_IOS_OFFER_COMPATIBILITY_AUDIT.md` (this round's
  sealed Phase A — untouched since sealing).
- One disclosed edit outside this round's feature scope: to make the brand
  gate green, three prose spans that quoted the upstream brand token were
  reworded — 2 lines in the tracked
  `docs/reports/ROUND_I_C1_B_IOS_SHARED_CORE_IMPLEMENTATION.md` and 1 line in
  the untracked `docs/reports/ROUND_I_C1_B_LOCAL_COMMIT_AUDIT.md`. The
  committed HEAD text itself was failing `check-brand-clean.sh` on those
  literals (pre-existing red, proven by `git show HEAD:…`), and the rewording
  uses the gate's already-whitelisted upstream-reference form, exactly the
  mechanism the I-C1-B round used for the I-C1-A report. Numbers, verdicts and
  claims are unchanged. Nothing is committed, so the diff stays reviewable
  and reversible.
- No files from the other lane (`popopxmq`, other worktree/branch work) were
  touched; simulators booted by other processes were not used (dedicated sim
  created).
- Temp logs live in `/tmp` (`ic2_*.log`); build outputs stay under the
  gitignored generated paths.

## 24. Commit/push status

```text
COMMIT: NOT_CREATED
PUSH:   NOT_PERFORMED
```

The tree holds the round's changes (7 round-modified tracked files + 1
wording-only report edit + the new source/test/corpus/provenance files) and is
ready for an authorized commit; nothing was staged. `master`, `stable` and
tag `v1.2.0` are untouched, verified by `git ls-remote` at delivery.
