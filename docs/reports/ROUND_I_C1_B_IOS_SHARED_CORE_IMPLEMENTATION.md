# Round I-C1-B — iOS Shared C Core Integration (Strategy 2)

Date: 2026-12-08 (measurements local; host macOS 27.0.1 26A434, Xcode 27.2
27B52, Apple clang 21.0.0).
Lane: `popopx-chat-ios` worktree `/Users/elliot/popopx-chat/popopx-chat-ios`,
branch `feat/ios-dev`, base HEAD `6bd192f7f1fc3127b0c7a580d71edab82359fd61`
(all work below is uncommitted; nothing was staged, committed or pushed).
Read-only inputs: `popopx-embedded` at `31ed6e5b4caa82ef756908c2b6186c5bba4f91bb`
(tag `round-i-b1-identity-eligibility`) and `popopx-chat-android` at
`abc78db31a508369c5d84dc752b8851939864379` (local, other lane owns it).

Final status: **IOS_SHARED_CORE_INTEGRATION_PASS**
(HARDWARE_VERIFIED is not claimed; hardware is `NOT_RUN`, see §28; the Offer
`pk/n` vs `d=` gap stays `BLOCKED` as a separate lane, see §24.)

## 1. Scope

Implement the Strategy 2 identity-eligibility authority once, in the pinned
Embedded C Core, and integrate it into the iOS app through:

1. a reproducible Apple-native build boundary (static XCFramework, device +
   simulator arm64, no committed binaries);
2. a narrow Swift adapter that is only a marshaling layer (no second
   implementation, no CryptoKit eligibility fallback);
3. production wiring that gates every identity-bearing PECS path in the app;
4. the canonical 22-row vector corpus executed inside the iOS test bundle.

Wire formats are untouched. The predicate changes which keys are *accepted as
identities*, never a byte on the wire.

## 2. Binding decisions and how they were executed

| Decision | As executed |
|---|---|
| D1 baseline `31ed6e5`, tag `round-i-b1-identity-eligibility`, verified | `D1_BASELINE = PASS` (verified in the scoping round: annotated tag object `b4469816…`, peeled `31ed6e5`, clean-clone reproduction, corpus sha `09b1ca03…`). This round re-ran `scripts/ios/verify-pecs-identity-sources.sh`: `ok: 27 vendored files match manifest (31ed6e5)`, `ok: provenance cross-check vs embedded 31ed6e5b4caa82ef756908c2b6186c5bba4f91bb`, `VERIFY_PECS_IDENTITY_SOURCES=PASS`. No tag was created or pushed from iOS. |
| D2 no committed binaries; reproducible isolated build; SHA-256 records; CI reproducibility; provenance; no runtime network | Generated XCFramework lives in gitignored `apps/ios/Vendor/generated/`; build script records per-slice SHA-256, source SHAs, corpus digest in `build-info.json`; build made byte-deterministic with `ZERO_AR_DATE=1` (see §10); the build performs no network access (local clang/libtool/xcodebuild only). |
| D3/D4 shape | iOS 17.0 min, device arm64 + simulator arm64, static library, six-source narrow slice, PECS first production scope. No x86_64, macOS, Catalyst, watchOS, tvOS slices exist or are claimed. |
| Strategy 2 non-negotiable | Shared C predicate is the sole identity authority (via the XCFramework); mixed-torsion rows rejected; `[8]P != identity` alone insufficient; no Swift reimplementation; no CryptoKit eligibility fallback; gate order parse → structure → key → eligibility → signature. |

## 3. Safety constraints honored

- Writes only in this worktree (`popopx-chat-ios`). Embedded and Android were
  read only (`git status`, `grep`, file reads).
- No `git reset/checkout --/restore/clean`, no destructive rebase, no
  `git add -A`; nothing staged, committed, pushed, tagged or released.
- Pre-existing untracked reports preserved:
  `docs/reports/IOS_OFFER_COMPATIBILITY_FIX_REPORT.md` (untouched) and
  `docs/reports/ROUND_I_C1_A_IOS_XCFRAMEWORK_INTEGRATION_SCOPING.md`. One
  disclosure: the latter's line 154 said `WebRTC (simplex-chat/WebRTC)`, which
  the brand gate flags; it now says `WebRTC (simplex-chat/WebRTC)` — the exact
  form the gate already whitelists as an upstream reference. Meaning
  unchanged.
- Temp build work stays under the gitignored `apps/ios/Vendor/generated/build`
  and `/tmp` logs; no build outputs in the source tree.
- The other process's lanes (`popopxmq`, Android, Embedded) were not touched.

## 4. Measured baselines at report time

- Local HEAD: `6bd192f7f1fc3127b0c7a580d71edab82359fd61` (`feat/ios-dev`,
  worktree dirty with this round only).
- Frozen refs re-measured with `git ls-remote origin`:
  `refs/heads/master` = `refs/heads/stable` =
  `7e8ce37260b4f0ff00da8708846fdb76dee58a17`;
  `refs/tags/v1.2.0` = `36b3a2ee7cfe92b3ca80b51f312d87d2642b7956`
  (peeled `b0f3202dfc3afa2d52a4c3390803f4a2b16bafc0`). Untouched by this round.

## 5. Vendored source closure and provenance

`apps/ios/Vendor/PopopxPECSCore/` is a byte-for-byte snapshot of the pinned
Embedded commit:

- `include/popopx/*.h` — 17 public headers, copied verbatim;
- `sources/core/{ed25519,curve25519,sha256,sha512,hmac,pal}.c` + the four
  internal headers they pull — the true transitive closure measured from the
  archive's undefined symbols;
- `MANIFEST.json` — per-file SHA-256, pinned tag/commit, corpus digest;
- `README.md` — provenance, rules, build, determinism.

`verify-pecs-identity-sources.sh` checks every manifest SHA-256, rejects
missing/extra files, re-checks the corpus digest, and byte-compares each file
against `git show 31ed6e5:<path>` when a local Embedded checkout has the
commit. Latest run: PASS (see §2).

## 6. Corpus

`tests/interop/ed25519-identity-eligibility/vectors.tsv` — header + 22 rows,
11 columns (case_id, category, pk_len, pk_hex, pk_sha256, expected_eligibility,
expected_reason, sig_hex, msg_hex, signature_verification_result,
evidence_origin). Three copies are byte-identical right now:

| Copy | SHA-256 |
|---|---|
| iOS vendored `tests/interop/ed25519-identity-eligibility/vectors.tsv` | `09b1ca03a04cc34fa8f71900502a31086c090c9a16aa44cc94a58aeecd4b1418` |
| Embedded worktree at `31ed6e5` (tag `round-i-b1-identity-eligibility`) | same |
| Android `apps/multiplatform/common/src/desktopTest/resources/pecs-identity-eligibility-vectors.tsv` | same |

The iOS test bundle pins the digest twice (`corpusSHA256` constant and
`MANIFEST.json` `corpus.sha256`) and asserts row count 22.

## 7. Shared C predicate (the sole authority)

`popopx_ed25519_public_key_eligible(pk, len, reason*)` — `int` return,
anonymous-enum statuses, typed reason enum:

- `POPOPX_OK`(0) eligible; `POPOPX_ERR_ARG`(-1) argument/length;
  `POPOPX_ERR_AUTH`(-3) refused with a reason;
- reasons 0–8: OK, INVALID_ARGUMENT, INVALID_LENGTH, NON_CANONICAL,
  INVALID_POINT, IDENTITY, SMALL_ORDER, NOT_PRIME_ORDER, INTERNAL.

Check order (Embedded implementation): pointer → length → canonical →
identity → on-curve → `[8]P != identity` → `[L]P == identity`. Signature
verification success is never consulted. The iOS side maps every code through
this table and maps anything unknown to `unavailable` (fail closed).

## 8. XCFramework build boundary

`scripts/ios/build-pecs-identity-xcframework.sh`:

1. runs the snapshot verifier first (build cannot start from a drifted tree);
2. compiles Debug+Release × device+simulator with
   `-std=c11 -Wall -Wextra -Wpedantic -Werror -fvisibility=hidden`,
   `-target arm64-apple-ios17.0[-simulator]`, both SDKs from `xcrun`;
3. `libtool -static` under `ZERO_AR_DATE=1` (see §10);
4. packages two static `.framework` slices (umbrella header over the 17
   public headers, `module.modulemap`, minimal Info.plist) and creates
   `apps/ios/Vendor/generated/PopopxPECSCore.xcframework`;
5. asserts the slice set is exactly `ios-arm64 ios-arm64-simulator`, each
   binary is arm64 and exports `_popopx_ed25519_public_key_eligible`;
6. links a Swift smoke against each slice twice — once with
   `-F`+`-Xcc -I …/Headers`, once with `-F` only (the shape Xcode's explicit
   module scanner uses) — and records `build-info.json`.

Latest run: all `COMPILE_*_PASS`, `SLICE_OK=ios-arm64`,
`SLICE_OK=ios-arm64-simulator`, `SWIFT_LINK_SMOKE=… PASS`,
`SWIFT_FRAMEWORK_ONLY_SMOKE=… PASS`, `XCFRAMEWORK_BUILD=PASS`.

## 9. Header/module resolution under Xcode 26+ explicit modules

First device build failed with 56 `fatal error: 'popopx/pecs.h' file not
found` errors coming from `DerivedData/.../PopopxPECSCore.framework/Headers/
popopx/pecs_credential.h:37` during Clang dependency scanning. Root cause:
the scanner builds the module from the *product copy* of the headers; quoted
includes resolve relative to the including file first, so
`"popopx/pecs.h"` from `Headers/popopx/x.h` resolves to
`Headers/popopx/popopx/pecs.h`, and the consumer target's
`HEADER_SEARCH_PATHS` are not guaranteed to apply to the scanner.

Fix (in the artifact, not in consumers): `package_slice` adds a self-symlink
`Headers/popopx/popopx -> .`; it survives `xcodebuild -create-xcframework`.
The build script now also proves the plain-`-F` consumer shape
(`SWIFT_FRAMEWORK_ONLY_SMOKE`) on both slices. `project.pbxproj` additionally
pins per-SDK `FRAMEWORK_SEARCH_PATHS`/`HEADER_SEARCH_PATHS` at the slices.

## 10. Reproducibility (measured, and fixed at the mechanism)

Before the fix, three consecutive clean builds produced three different
device-slice SHA-256s (`e7276c0b…`, `3b57207d…`, `57de6836…`) while all six
`.o` files were **byte-identical** across builds. Instrumented comparison
located the nondeterminism in the archive: `ar tv` showed member mtimes of
the build moment. `ZERO_AR_DATE=1 libtool -static` pins them to the epoch;
two clean rebuilds then produced identical slices:

- `ios-arm64` `PopopxPECSCore`: `21f4e49b35bd85713652cedea5f14865d2b343993ce2861f5f5fcaecbc5dffeb`
  (37240 bytes; identical in 4 clean builds);
- `ios-arm64-simulator` `PopopxPECSCore`: `4b50eaee8f1c6b0244188da6ee9cb8297784fd894e037945650d56ebb4ab75dc`
  (37304 bytes; identical in 2 clean builds);
- `build-info.json` still carries `built_at_utc` and therefore changes SHA per
  run by design; its `slices[*].binary_sha256` fields agree with the digests
  above.

`built_at_utc` of the final build: `2026-12-08T00:40:56Z`.

## 11. Artifact evidence

| Property | Value |
|---|---|
| Slices | `ios-arm64`, `ios-arm64-simulator` (PlistBuddy-asserted) |
| Arch | `lipo -info` → `architecture: arm64` both slices |
| Predicate export | `nm -g`: `T _popopx_ed25519_public_key_eligible` in both slices |
| Global text symbols | 28 per slice (six-source slice, visibility hidden) |
| Umbrella | `PopopxPECSCore.h` includes all 17 public headers as `"popopx/<name>.h"` |
| Module map | `framework module PopopxPECSCore { umbrella header …; export *; module * { export *; } }` |
| MinimumOSVersion | 17.0 |
| Binary size | 37240 B device / 37304 B simulator |

## 12. Xcode project wiring

`apps/ios/POPOPX.xcodeproj/project.pbxproj` (+46 lines, `plutil -lint` OK):

- new PBXFileReference for the adapter, the test file, and the xcframework
  (`wrapper.xcframework`, path `generated/PopopxPECSCore.xcframework`);
- `Embedded` group under `Features/` (adapter), `Vendor` group at the main
  group (xcframework);
- app target (`5CA059C9…`) Sources += adapter, Frameworks += xcframework;
- Snapshots target (`E5AEC0C8…`) Sources += test file, Frameworks +=
  xcframework;
- in all four target configurations (app Debug/Release, Snapshots
  Debug/Release): per-SDK `FRAMEWORK_SEARCH_PATHS` and `HEADER_SEARCH_PATHS`
  pointing at the two slices.

Insertion was block-scoped with uniqueness asserts (a first attempt was
rejected by the assert and wrote nothing; the rerun is the diff above). No
tool rewrote unrelated pbxproj sections.

## 13. Swift adapter (marshaling only)

`apps/ios/Shared/Features/Embedded/PopopxPECSIdentityCore.swift`:

- `PopopxPECSIdentityVerdict` — `.eligible` / `.ineligible(reason)` /
  `.unavailable`; the last one is a rejection for every caller;
- `PopopxPECSCoreIdentityProvider.verdict(for:)` — the only place the C
  function is called. Status codes are an anonymous C enum imported as `Int`
  while the function returns `Int32`; the switch normalizes with `Int(rc)`
  (a same-type `==` would compile but pattern matching would not);
- empty input is passed through a stable non-nil byte so the C core
  classifies a zero-length key as INVALID_LENGTH, not INVALID_ARGUMENT;
- `reason` is pre-seeded and `OK` requires reason 0, otherwise `unavailable`;
- `PopopxPECSIdentityGate` — `NSLock`-guarded DI seam (`withProvider`, test
  only, restored in `defer`); production always gets the shared core.

No Swift re-implementation of point validation exists, and there is no
CryptoKit fallback on this path. CryptoKit is used elsewhere in the app for
signing; it is not consulted for eligibility.

## 14. Fail-closed behavior

- C returns an unmapped status or a contradictory reason → `.unavailable` →
  every gate refuses.
- The Noise bind test proves the seam: with an injected `.unavailable`
  provider, a transcript that succeeds untouched fails with `.bindInvalid`
  (throwing path), and a fresh control session replays the same frames
  successfully once the shared core is back.

## 15. Production wiring — pairing intake

`PopopxPECSPairRequest.init?` (`PopopxPECSWire.swift`, gate inserted after
structure checks): `guard PopopxPECSIdentityGate.isEligible(publicKey) else {
return nil }`. Every intake (QR scan, deep link, BLE GATT offer read, LAN
payload) flows through this parser, so an ineligible device key never becomes
a pairing request. Test: eligible control (A1) parses; B1/D1/K2/G1 and the
identity-point key return nil.

## 16. Production wiring — owner key and store boundary

- `PopopxPECSOwnerIdentity.loadOrMake()` now returns optional and gates both
  the restored Keychain seed and any freshly generated key; an ineligible
  fresh key is never written to the Keychain.
- Store persistence boundary refuses ineligible identities directly with
  `PopopxPECSIneligibleIdentityError` (`authorize`, before any record write),
  and propagates `StoreError.ownerKeyUnavailable` from all four remaining
  `loadOrMake` call sites (grant signing, credential issuance, revocation,
  export).
- `PopopxPECSViews` owner guard makes the UI surface the failure instead of
  signing with a refused identity.

Localization note: `ownerKeyUnavailable` carries
`"Secure storage is unavailable, so the grant cannot be signed."` in the four
gate-scope locales (ar, ko, pt-BR, zh-Hans) — the same convention as every
sibling `StoreError` string and the prior round's `authStatusInvalid`
follow-up; English falls back to the key text.

## 17. Production wiring — credential and CRL

- `PopopxPECSBinaryCredential.verify` — issuer eligibility before signature.
- `PopopxPECSBinaryCRL.verify` — anchor eligibility before signature.
- Both run after structural decode and before any signature verification, so
  a mathematically verifying signature over an ineligible identity is
  refused for the identity, not for the signature (separation proven in
  §22).

## 18. Production wiring — Noise session

- `verifyBind` — `peerED` eligibility before the bind signature is checked
  (the key must still equal the offered device key, already enforced).
- `onCredentialBody` — credential subject eligibility before verification.
- Errors stay diagnostic (`PopopxPECSNoiseError` is not `LocalizedError`;
  detail strings never reach localized UI copy).

## 19. Not wired in this round (by decision)

- The Offer decoder slice (`pairing.c`) is deliberately not included — the
  `pk/n`-vs-`d=` compatibility gap is a separate lane (§24).
- Mesh/adjacent roster keys were not routed through the predicate (D4:
  PECS first, staged second wave).

## 20. iOS identity test suite

`apps/ios/POPOPX Snapshots/PopopxPECSIdentityTests.swift` — 14 tests:

1. corpus file sha256 == constant == manifest, 22 rows;
2. corpus internal consistency (lengths, digests, sig sizes, enum domains);
3. all 22 rows through the shared core (6 eligible, 16 rejected);
4. mixed/small-order separation: CryptoKit verifies the ground signature and
   the gate still rejects; controlled set is exactly {B1,C1,C2,C3,D1,G1,G3};
5. eligibility ≠ authentication (I1/J1/K1 eligible but signature rejects;
   L3 63-byte signature);
6. ABI pins (OK=0, ERR_ARG=-1, ERR_AUTH=-3; reason raws 0…8; NULL → 
   INVALID_ARGUMENT);
7. reason mapping 1–8, unknown passthrough fail-closed;
8. empty key → INVALID_LENGTH (not argument);
9. `unavailable` fails closed and the seam restores;
10. PairRequest refuses ineligible identities (A1 control parses);
11. credential verifier gates issuer before signature (forged
    identity-point signature verifies in CryptoKit, gate refuses; positive
    owner-issued credential verifies);
12. CRL verifier gates anchor before signature (same construction; positive
    signed CRL verifies);
13. Noise bind consults the shared core (interop frames 02→05 fail with
    `.bindInvalid` under `.unavailable`; fresh control passes);
14. owner seeds 0x00/0x01/0x21/0x41/0xFF derive eligible keys.

## 21. Vector execution result (this run)

`xcodebuild test-without-building … -only-testing:"POPOPX Snapshots/PopopxPECSWireTests"`-style selection of the new suite on simulator
`Round I-C1-B QA` (`F78DB0FC-9DCD-4E53-A1A7-D7DCF3677527`, iPhone 17 Pro,
iOS 26.4): `Executed 14 tests, with 0 failures (0 unexpected)` —
`** TEST EXECUTE SUCCEEDED **`.

Corpus verdicts (same rows the Embedded C core and Android JNI execute):
eligible 6 (A0, A1, I1, J1, K1, L3); rejected 16 across reasons
IDENTITY 2, SMALL_ORDER 3, NOT_PRIME_ORDER 5, NON_CANONICAL 2,
INVALID_POINT 1, INVALID_LENGTH 3.

## 22. Separation proofs (verifying signature ≠ eligible identity)

- Rows D1/G1/G3 (mixed torsion) carry ground signatures that CryptoKit
  accepts; the shared core returns `POPOPX_ERR_AUTH` /
  NOT_PRIME_ORDER_SUBGROUP. The test asserts both halves, so the refusal is
  an eligibility decision, not a covert signature failure.
- Forged credential/CRL: signature `R = identity encoding, S = 0` over the
  issuer's own bytes verifies mathematically (CryptoKit control asserts
  TRUE); the app verifier refuses because the *issuer* fails eligibility.
- Gate order is observable in the app: identity refusal happens before the
  signature check at every wired site.

## 23. Owner-key eligibility

The owner identity (Keychain seed) is gated at load/make time and before
signing; seeds 0x00, 0x01, 0x21, 0x41, 0xFF all derive eligible public keys,
and the iOS fixture migration (below) moved the wire tests onto an eligible
key precisely because the raw `0x00…0x1f` byte string is **not** an eligible
identity (rc = `POPOPX_ERR_AUTH`, reason 7 — confirmed by the C core).

Fixture migration (part of this round, `PopopxPECSTests.swift`): device key =
Ed25519 public key of seed `0x21…0x40` (interop `deviceA`), device ID via the
Node crockford reference (`POPX-S52W-QWN5-C0G0-450Y`), owner unchanged. All
pins re-derived with independent references: canonical JSON via Python
`json.dumps`; challenge-binding `pairing_id` re-pinned to
`8c5e909d…` by the Python recipe over the shipped key — the recipe first
reproduced the legacy pin `50d16b30…` for the raw key as a control, then
produced the new value, which the implementation matched exactly.

## 24. Offer `pk/n` vs `d=` gap — recorded separately

Unchanged from `IOS_OFFER_COMPATIBILITY_FIX_REPORT.md` and the I-C1-A
scoping report: the Offer compatibility fix remains **BLOCKED** on the
contract package / D1–I-C2 lane (D6: legacy `pk/n` QR coexistence stays
open). The identity gate alone does not fix pairing offers whose firmware
payload uses the `d=` shape. This round does not include `pairing.c` and does
not change any offer bytes.

## 25. Three-platform parity

| Pair | Result | Evidence |
|---|---|---|
| C Core == Android JNI | PASS (recorded by the Android I-B1 round, 22/22 rows, JNI) | Android report `docs/embedded/round-i-b1-shared-core-identity-eligibility-implementation.md` §M; corpus mirror byte-identical (re-hashed now). Not re-run this session (Android tree owned by another lane, read-only). |
| C Core == iOS XCFramework | PASS (22/22 rows, this run) | §21, simulator slice of the built XCFramework. |
| C Core == Embedded C unit tests | PASS (recorded by Android I-B1 round: 263 checks × 3 builds) | cited, not re-run (Embedded read-only). |
| MCU compile/hardware | NOT_RUN | No cross toolchains in either round; never claimed. |

## 26. Regression

- iOS unit bundle (`-only-testing:"POPOPX Snapshots"`, simulator
  `F78DB0FC-…`): `Executed 360 tests, with 0 failures (0 unexpected)`,
  `** TEST EXECUTE SUCCEEDED **`, wrapper `RC=0` — fresh run of this round
  after the final artifact relink (= 346 prior baseline + 14 identity tests);
  log `/tmp/test-full-ic1b.log`.
- PECS suites: BLE 32 / Interop 15 / Serial 6 / Wire 18 = **71 tests, 0
  failures** (after the pin fix; first run had 3 failures in Wire from the
  stale `pairing_id` pin described in §23 — fixed at the pin with an
  independent Python derivation, never by relaxing the test).
- Unsigned device build (compile gate): `** BUILD SUCCEEDED **` against the
  final deterministic artifact (`/tmp/build-device-ic1b-4.log`); earlier
  green run against the pre-ZERO_AR_DATE artifact in
  `/tmp/build-device-ic1b-3.log`.
- Simulator `build-for-testing`: `** TEST BUILD SUCCEEDED **`
  (`/tmp/build-sim-ic1b-3.log`), products consumed by the full-bundle run
  above.
- MeshKit package (regression only; untouched by this round):
  `swift test` full suite **361 tests / 19 suites, 2 consecutive runs green
  (361/361)**. One earlier full run, started while a full Xcode build was
  compiling concurrently, recorded 2 failed expectations in
  `PopopxMeshPendingForwardTests` / "a radio that dies mid-wait drops what it
  was holding"; the test passes in isolation (1/1) and in both subsequent
  full runs. That class is skipped by CI by name (`PopopxMeshPendingForwardTests`
  is in the workflow's `--skip` list for the macOS file-protection class);
  the CI-equivalent invocation (`--skip` list quoted from
  `.github/workflows/build.yml`) is green with **338 tests**. Classification:
  pre-existing timing sensitivity under load, in a CI-excluded class; no
  MeshKit code was modified.
- Host sanitizers (`run-pecs-identity-host-sanitizers.sh`, address+undefined,
  `halt_on_error=1`): `SANITIZER_ROWS=22`, `SANITIZER_RESULT=PASS`.
- Snapshot preview checker: `127 previews are rendered, 63 are excluded`,
  rc 0.

## 27. Compliance gates (fresh runs)

| Gate | Result |
|---|---|
| `check-smp-links.sh` | rc 0 |
| `check-brand-clean.sh` | rc 0 (1241 total upstream-brand references, all covered by exclusion patterns; the +1 relative to the 1240 baseline is the I-C1-A scoping report's upstream-reference line) |
| `check-i18n-complete.py` | rc 0 (`iOS ar/ko/pt-BR and Android ar/ko/pt-rBR`) |
| `check-no-prod-servers.sh` | rc 0 (public clone, domain check only) |
| `preset-domain-invariant.py HEAD` | rc 0 (13 offered hosts, `example.invalid` only) |
| `check-sku-mapping.py` | rc 0 (13 entries; storekit 7/7) |
| `scripts/ios/localizations.py check` | rc 1 — same 14 `link` findings as the established baseline (zero string changes this round; see memory-documented A/B from the prior round) |

## 28. Deviations, limitations, warnings

1. **HARDWARE NOT_RUN** — no PECS peripheral and no physical-device UI run
   this round; everything is simulator/compile-verified. `HARDWARE_VERIFIED`
   is not claimed anywhere.
2. **Apple-silicon-only simulator lane** — the repo ships arm64-only
   simulator libs; no Intel worker was exercised.
3. **Fresh-checkout prerequisite (D2 consequence)** — the XCFramework is
   gitignored; a fresh checkout must run
   `scripts/ios/build-pecs-identity-xcframework.sh` once before Xcode can
   build the app. Documented in the vendor README and reprised on its Build
   section.
4. **`build-info.json` is per-run** — it contains `built_at_utc`; slice
   binaries (the artifact) are byte-reproducible (§10).
5. **MeshKit flake** — see §26; pre-existing, CI-excluded class, unchanged
   code.
6. **`localizations.py check` rc 1** — 14 pre-existing link findings, same
   set as the clean-HEAD baseline measured in the prior round.
7. **Offer lane BLOCKED** — §24, external dependency.
8. **Android/Embedded legs are cited, not re-run** — both trees are owned by
   other processes; read-only by instruction.
9. **No commit/push** — all changes remain uncommitted for review.

## 29. Files (inventory of this round)

Modified (tracked):

- `.gitignore` (+5) — `apps/ios/Vendor/generated/`;
- `apps/ios/POPOPX.xcodeproj/project.pbxproj` (+46);
- `apps/ios/Shared/Features/PECSDevices/PopopxPECSWire.swift` (+13/−1) —
  intake gate, optional owner load;
- `…/PopopxPECSDeviceStore.swift` (+18/−4) — authorize gate + four
  `loadOrMake` sites + `ownerKeyUnavailable`;
- `…/PopopxPECSBinary.swift` (+5) — credential/CRL issuer gates;
- `…/PopopxPECSNoiseSession.swift` (+8) — bind/subject gates;
- `…/PopopxPECSViews.swift` (+5/−1) — owner guard;
- `apps/ios/POPOPX Snapshots/PopopxPECSTests.swift` (+28/−18) — eligible-key
  fixture migration + re-derived pins;
- `docs/reports/ROUND_I_C1_A_IOS_XCFRAMEWORK_INTEGRATION_SCOPING.md` — the
  one-token brand-gate fix disclosed in §3.

New (untracked):

- `apps/ios/Shared/Features/Embedded/PopopxPECSIdentityCore.swift`;
- `apps/ios/POPOPX Snapshots/PopopxPECSIdentityTests.swift`;
- `apps/ios/Vendor/PopopxPECSCore/` (27 files + MANIFEST + README);
- `tests/interop/ed25519-identity-eligibility/` (corpus + provenance);
- `scripts/ios/verify-pecs-identity-sources.sh`;
- `scripts/ios/build-pecs-identity-xcframework.sh`;
- `scripts/ios/run-pecs-identity-host-sanitizers.sh`;
- this report.

Generated (gitignored, not committed): `apps/ios/Vendor/generated/`
(XCFramework + `build-info.json`).

Pre-existing untracked reports preserved: `IOS_OFFER_COMPATIBILITY_FIX_REPORT.md`
(untouched); I-C1-A scoping report (one-token brand fix, §3).

## 30. Reproduced commands

```sh
# snapshot + provenance
./scripts/ios/verify-pecs-identity-sources.sh

# artifact (deterministic; run twice → identical slice SHA-256)
./scripts/ios/build-pecs-identity-xcframework.sh

# host sanitizers (22 corpus rows)
./scripts/ios/run-pecs-identity-host-sanitizers.sh

# compile gate (device)
xcodebuild build -project apps/ios/POPOPX.xcodeproj -scheme "POPOPX (iOS)" \
  -destination 'generic/platform=iOS' ARCHS=arm64 CODE_SIGNING_ALLOWED=NO

# test bundle + suites (dedicated simulator)
xcodebuild build-for-testing -project apps/ios/POPOPX.xcodeproj -scheme "POPOPX (iOS)" \
  -destination 'platform=iOS Simulator,id=F78DB0FC-9DCD-4E53-A1A7-D7DCF3677527' \
  ARCHS=arm64 ONLY_ACTIVE_ARCH=YES CODE_SIGNING_ALLOWED=YES CODE_SIGN_IDENTITY=- \
  CODE_SIGNING_REQUIRED=NO -skipPackagePluginValidation -skipMacroValidation
xcodebuild test-without-building -project apps/ios/POPOPX.xcodeproj -scheme "POPOPX (iOS)" \
  -destination 'platform=iOS Simulator,id=F78DB0FC-9DCD-4E53-A1A7-D7DCF3677527' \
  -only-testing:"POPOPX Snapshots/PopopxPECSIdentityTests"
```

## Machine table

| Area | Status | Evidence | Blocker |
|---|---|---|---|
| D1 embedded baseline | PASS | tag peeled `31ed6e5`, manifest 27 files, verify PASS | — |
| Source closure / provenance | PASS | 6 sources, 17 headers, MANIFEST, byte-compare vs `git show 31ed6e5:…` | — |
| Corpus | PASS | 22 rows, sha `09b1ca03…` in three repos | — |
| Device arm64 build | PASS | `** BUILD SUCCEEDED **` (final artifact) | — |
| Simulator arm64 build | PASS | `** TEST BUILD SUCCEEDED **`, arm64-only | — |
| XCFramework | PASS | 2 static slices, arm64, deterministic (`ZERO_AR_DATE`) | — |
| Symbol export | PASS | `T _popopx_ed25519_public_key_eligible`, 28 T symbols/slice | — |
| Swift adapter | PASS | tri-state, no reimplementation, `Int(rc)` normalization | — |
| Fail-closed | PASS | `.unavailable` → refusal; Noise seam test | — |
| Owner-key wiring | PASS | `loadOrMake` optional, store/signing gates | — |
| Offer | BLOCKED | separate lane (`pk/n` vs `d=`), unchanged | contract package / I-C2 |
| Credential path | PASS | issuer gate before signature; forged-sig separation | — |
| CRL path | PASS | anchor gate before signature | — |
| Noise binding | PASS | peerED/subject gates; frames 02/05 fail-closed test | — |
| Vector execution (iOS) | PASS | 14/14 tests; 22/22 rows; 6 eligible / 16 rejected | — |
| Three-platform parity | PASS (iOS leg) / PARTIAL (MCU) | C==JNI 22/22 (recorded), C==XCFramework 22/22 (this run) | MCU NOT_RUN |
| Regression | PASS | full bundle 360/0 (`TEST EXECUTE SUCCEEDED`, RC=0); PECS 71; MeshKit 361×2 / CI-skip 338 | — |
| Hardware validation | NOT_RUN | no peripheral/device this round | hardware absent |
| Wire compatibility | UNCHANGED | no wire bytes edited this round | — |

Stamp: `IOS_SHARED_CORE_INTEGRATION_PASS` — with `HARDWARE_INTEROP = NOT_RUN`
and `OFFER_COMPATIBILITY = BLOCKED` (separate lane) recorded above.
