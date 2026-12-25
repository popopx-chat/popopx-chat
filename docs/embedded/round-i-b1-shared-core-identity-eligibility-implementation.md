# Round I-B1 — Shared C Core Ed25519 Identity Eligibility (Strategy 2)

Date: 2026-12-07 (measurements completed 2026-12-08 02:35 local)
Repos: `popopx-chat-android` (coordinator, HEAD `7287f9702`), `popopx-embedded` (shared core, HEAD `d3d5c783`), iOS lane (read-only).
Policy: `POPOPX_DEVICE_PUBLIC_KEY_POLICY = STRATEGY_2` (ratified in Round I-B0.1).

## A. Scope

Implement the Strategy 2 identity-eligibility predicate once, in the shared C
core, wire every identity-bearing C entry point to it, expose it to Android
through a thin JNI bridge, prove the Android production paths fail closed, and
attempt the iOS shared-core integration. Wire formats are untouched: the
predicate changes which keys are *accepted as identities*, not any byte on the
wire.

## B. Strategy 2 contract

For the point `P` decoded from a candidate Ed25519 public key (p = 2^255−19,
L = 2^252 + 27742317777372353535851937790883648493):

1. length is exactly 32 bytes;
2. the y-coordinate encoding is canonical (`y < p`);
3. the encoding decodes to a curve point (`x² = (y²−1)/(dy²+1)` has a root);
4. `P != identity`;
5. `[8]P != identity` (pure small-order prefilter);
6. `[L]P == identity` (strict prime-order subgroup membership).

`[8]P != identity` alone is never sufficient; signature verification success is
never treated as eligibility. The acceptance set is exactly as above; the C
implementation may fuse steps internally but does not widen it.

## C. Shared C API

`include/popopx/pecs_crypto.h` (+30 lines):

```c
typedef enum {
    POPOPX_ED25519_KEY_OK = 0,
    POPOPX_ED25519_KEY_INVALID_ARGUMENT = 1,
    POPOPX_ED25519_KEY_INVALID_LENGTH = 2,
    POPOPX_ED25519_KEY_NON_CANONICAL_ENCODING = 3,
    POPOPX_ED25519_KEY_INVALID_POINT = 4,
    POPOPX_ED25519_KEY_IDENTITY_POINT = 5,
    POPOPX_ED25519_KEY_SMALL_ORDER_POINT = 6,
    POPOPX_ED25519_KEY_NOT_IN_PRIME_ORDER_SUBGROUP = 7,
    POPOPX_ED25519_KEY_INTERNAL_CRYPTO_ERROR = 8,
} popopx_ed25519_key_reason_t;

popopx_err_t popopx_ed25519_public_key_eligible(
    const uint8_t *public_key, size_t public_key_len,
    popopx_ed25519_key_reason_t *reason);
```

Return contract: `POPOPX_OK` (eligible), `POPOPX_ERR_ARG`
(`INVALID_ARGUMENT` / `INVALID_LENGTH`), `POPOPX_ERR_AUTH` (refused, `reason`
names the failed check). A NULL `reason` is allowed (checked separately); a
NULL key is `INVALID_ARGUMENT`. Failures are never mapped to success, and no
output is left uninitialized (`reason` is set on every path that receives a
non-NULL pointer).

## D. C implementation

`core/ed25519.c` (+109 lines). The predicate reuses only primitives already in
the audited core (TweetNaCl-style): `pk_y_is_canonical`, `pk_encodes_identity`,
`px_ed_unpackneg` (validates the curve square root), `px_ed_add` (three
doublings for `[8]P`), `px_ed_scalarmult(..., px_ed_L)` for the strict
subgroup test. No second Ed25519 stack, no new curve arithmetic, no heap
allocation, no input mutation; all temporaries are stack scalars wiped by
scope exit idioms used elsewhere in the file.

Gate order (each step short-circuits to its own reason):

```
pointer → length → canonical → identity → unpackneg(INVALID_POINT)
        → [8]P (SMALL_ORDER_POINT) → [L]P (NOT_IN_PRIME_ORDER_SUBGROUP) → OK
```

`INTERNAL_CRYPTO_ERROR` is reserved for primitive-level failures (it is not
reachable on curated inputs; the Android mapping still covers it).

Constant-time note: the input is a public key, not a secret scalar. `[L]P`
uses the same fixed-pattern ladder as the core's scalar multiplication; there
is no data-dependent early exit in the scalar ladder, and the three `[8]P`
additions are unconditional. Timing was not micro-measured on MCU (see L).

## E. Entry-point coverage (C core)

Census (`grep -n popopx_ed25519_public_key_eligible core/*.c`): **12 call
sites in 8 files**, covering every identity-bearing category:

| Entry point | File:line | Class |
|---|---|---|
| Credential issuer + subject | `core/credential.c:200,203` | IDENTITY_BEARING |
| D2D origin advert (v2 signed) | `core/d2d.c:343` | IDENTITY_BEARING |
| OTA publisher key | `core/ota.c:195` | IDENTITY_BEARING |
| Pairing offer decode | `core/pairing.c:345` | IDENTITY_BEARING |
| Pairing accept (peer) | `core/pairing.c:519` | IDENTITY_BEARING |
| `popopx_init()` local identity | `core/popopx.c:514` | IDENTITY_BEARING |
| `popopx_connect()` peer | `core/popopx.c:621` | IDENTITY_BEARING |
| CRL trust anchor | `core/revocation.c:146` | IDENTITY_BEARING |
| Secure-storage signer | `core/secure_storage.c:86` | IDENTITY_BEARING |
| Session bind — peer proof | `core/session.c:169` | IDENTITY_BEARING |
| Session bind — local self-check | `core/session.c:197` | IDENTITY_BEARING |
| Signature utilities itself | `core/ed25519.c` | SIGNATURE_ONLY (unchanged semantics) |

No entry point that accepts an external Ed25519 key as identity is left
ungated. Signature-verification semantics are unchanged; the gate runs
*before* verification at each site.

Artifact-level limitation (documented, not hidden): the C public APIs
collapse identity refusal and signature refusal into the same status
(`POPOPX_ERR_CREDENTIAL` for credentials/offers), by wire design. The
*gate-order* distinction (identity before signature) is observable only where
a client maps the shared core's reason — i.e. on the Android production path
and in the C unit tests that call the predicate directly. The C-level tests
(263 checks) pin the predicate semantics; the ordering itself is pinned at the
Android layer (see I/N).

## F. Vector corpus

`tests/interop/ed25519-identity-eligibility/` (new, Embedded):

- `gen_vectors.py` (105 lines) — deterministic generator: RFC 8032 keys,
  crafted canonical/non-canonical encodings, identity point, pure small-order
  points (order 1/2/4/8), mixed-torsion points with *valid* ground signatures
  (D1/G1/G3 family), wrong-length/argument cases.
- `vectors.tsv` (23 lines = header + 22 rows): 6 eligible, 16 rejected across
  6 distinct reasons (INVALID_LENGTH, NON_CANONICAL_ENCODING, INVALID_POINT,
  IDENTITY_POINT, SMALL_ORDER_POINT, NOT_IN_PRIME_ORDER_SUBGROUP).
- Byte-identical mirror shipped to Android:
  `common/src/desktopTest/resources/pecs-identity-eligibility-vectors.tsv`.
  sha256 `09b1ca03a04cc34fa8f71900502a31086c090c9a16aa44cc94a58aeecd4b1418`
  in **both** repos (verified with `shasum -a 256` on 2026-12-08).

Each row carries separate `sig_result` (may verify) and `eligible` columns —
eligibility is never derived from the signature outcome.

## G. Separation proof — signature success ≠ identity eligibility

Mixed-torsion rows D1/G1/G3 carry ground signatures that verify
*mathematically*:

- C: `popopx_ed25519_verify` returns success on the same bytes, while
  `popopx_ed25519_public_key_eligible` returns `POPOPX_ERR_AUTH` /
  `NOT_IN_PRIME_ORDER_SUBGROUP`.
- BouncyCastle oracle (desktop test): `ed25519Verify(pk, msg, sig)` is true
  for D1/G1/G3 — proving the signatures are genuinely valid, so the identity
  refusal is an eligibility decision, not a covert signature failure.
- BC cannot serve as the oracle for identity/small-order/non-canonical rows:
  it rejects those keys at intake, unlike a lenient verifier. The test scopes
  the BC separation claim to the mixed-torsion rows and asserts that scoping
  explicitly.
- Credential path: a credential signed by a well-formed issuer over a
  mixed-torsion *subject* passes `ed25519Verify`, yet the shared core refuses
  it `IDENTITY_INELIGIBLE` (desktop test
  `credentialWithValidSignatureOverMixedSubjectIsRejectedByIdentity`).

## H. Android JNI bridge

- `common/src/commonMain/cpp/android/pecs-identity/pecs_identity_jni.c`
  (49 lines): marshaling only — null/oversize → −1; calls the shared C core;
  returns 0 for eligible, 1..8 for the reason enum, −1 for a marshaling
  failure or an out-of-range reason. No point validation in Kotlin, no second
  implementation.
- Kotlin declaration `chat.popopx.common.embedded.PopopxPecsIdentityJni`
  (`nativeEligible(ByteArray): Int`) lives in `commonMain` so androidMain and
  desktopMain share one symbol name; the desktop lane loads the same C file
  compiled to a host dylib by `tools/pecs-identity/build-host.sh` (53 lines),
  invoked by a Gradle `Exec` task (`buildPecsIdentityHost`) before Test tasks.
- Gradle wiring: `apps/multiplatform/common/build.gradle.kts` (+20 lines)
  registers the host build; `cpp/android/CMakeLists.txt` (+5) and
  `cpp/android/pecs-identity/CMakeLists.txt` (47 lines) add the subdirectory
  when `$HOME/popopx-chat/popopx-embedded/core/ed25519.c` exists (dormant
  otherwise, mirroring the existing libpopopx seam).
- Fail-closed: when the shared core is unavailable, the Kotlin bridge returns
  `Unavailable`, and the gates surface `OFFER_IDENTITY_CORE_UNAVAILABLE` /
  `IDENTITY_CORE_UNAVAILABLE` instead of admitting the key. A `TEST-ONLY`
  override seam (`popopxPecsIdentityBridgeOverride`) exists solely to force
  this state in tests; it is restored in `finally` and a restored-bridge
  assertion follows (test `productionGatesFailClosedWhenSharedCoreUnavailable`).

Verified symbol: `Java_chat_popopx_common_embedded_PopopxPecsIdentityJni_nativeEligible`
exported from the built `libpecs-identity.so` (24 336 bytes, sha256
`463c3a4414f64e6f7a97e2ca06213261539443e581e19dba1c66ebd58f623823`),
extracted from the packaged APK intermediates.

## I. Android production-path integration

| Gate | File | Behavior on ineligible identity |
|---|---|---|
| Offer validate | `PopopxPecsOfferContract.kt` | `OFFER_IDENTITY_INELIGIBLE`, stage `IDENTITY`, detail `IDENTITY_INELIGIBLE` — decided **before** signature check |
| Credential verify | `PecsCredential.kt` (+17) | `IDENTITY_INELIGIBLE` / `IDENTITY_CORE_UNAVAILABLE` |
| CRL verify | `PopopxPecs.kt` | anchor refused at identity stage before signature |
| Session/owner key | `PopopxPecsOwnerKey.kt` (+5/−1), `PecsBleSession.kt` (+9) | ineligible owner key refuses pairing/session material |
| `PopopxPecs.kt` | pairing entry | propagates the identity refusal, never falls back to signature-only |

New core Kotlin files: `PopopxPecsIdentityCore.kt` (expect, 66 lines),
`PopopxPecsIdentityCore.desktop.kt` (72), `PopopxPecsIdentityCore.android.kt`
(39) — a marshaling facade only; every verdict originates from the C core.

Ordering is user-visible on Android: tampering one byte of the offer's public
key that keeps it decodable-but-ineligible now produces
`OFFER_IDENTITY_INELIGIBLE` (identity stage) while an eligible key with a bad
signature still produces `OFFER_SIGNATURE_INVALID` (signature stage). This
delta is pinned by the updated contract tests and the enumerated
`negative_tampered_pubkey` vector delta (see O).

## J. Native build & packaging

- `:android:externalNativeBuildDebug` builds `libpecs-identity.so` for
  arm64-v8a from the shared core; `compileDebugKotlinAndroid` rc=0
  (`build succeeded` in log; no warnings introduced by this round's files).
- APK flavors (`-Pandroid.injected.build.abi=arm64-v8a`):
  foss sha256 `412cac0d60c05c594388654ac0d87dd119e87bf0b3057f14978741077dc027fb`,
  google sha256 `9c289861e339b6ce7059a8684fc8f013342b5d701e1cb9811960c68d6953fd28`.
- DEX probes (must-be-0 control): new literals present ≥1 in both flavors
  (foss 2/1/2/1/1, google 1/1), absent in the pre-round control 0.
- ABI coverage: **arm64-v8a only**. armeabi-v7a is not genuinely supported:
  only arm64 prebuilts (`libpopopx.so`, `libsupport.so`) exist in the tree;
  v7a CMake fails on missing prebuilts (pre-existing, unchanged by this
  round). No empty-shell .so was invented for v7a.

## K. iOS — BLOCKED

See `docs/reports/IOS_SHARED_CORE_IDENTITY_ELIGIBILITY.md`. Summary: the iOS
app has no libpecs/shared-core linkage today (CryptoKit only), so production
integration cannot be completed inside this round without redesigning the iOS
build; lane ownership also forbids this session from committing into that
checkout. Marked **BLOCKED** with a concrete plan (xcframework + C shim + same
TSV vectors in XCTest). No Swift reimplementation was attempted or permitted.

## L. MCU — NOT_RUN

Toolchain census on the host: `idf.py`, `arm-none-eabi-gcc`, `west` — all
absent; only host `cmake` is installed. No cross-compilation of the shared
core for ESP32-S3 / nRF52840 / STM32F407 / STM32H563 was possible, so
`MCU_COMPILE_PROOF = NOT_RUN` and `MCU_HARDWARE_RESOURCE_MEASUREMENT =
NOT_RUN`. Host timing is not quoted as MCU timing. The implementation adds no
heap use and only stack scalars, so it is portable in principle — but
"portable in principle" is not a compile proof.

## M. Cross-platform differential

| Pair | Result |
|---|---|
| C core vs Android JNI | **PASS** — 22/22 rows, byte-identical corpus (same sha256), same verdict and reason via JNI; eligible RFC 8032 control key maps to 0 |
| C core vs iOS shared core | **BLOCKED** (no iOS integration) |
| Overall `CROSS_PLATFORM_VECTOR_PARITY` | **PARTIAL** |

## N. Production-path end-to-end (desktop lane)

Exercised through the real Kotlin production entry points, with the shared C
core behind JNI (no mock of the predicate):

| Scenario | Expected | Observed |
|---|---|---|
| Offer, eligible key + valid sig | accepted | accepted |
| Offer, eligible key + flipped sig byte | `OFFER_SIGNATURE_INVALID` / SIGNATURE | same |
| Offer, small-order key | `OFFER_IDENTITY_INELIGIBLE` / IDENTITY | same |
| Offer, non-canonical key | IDENTITY refusal | same |
| Offer, mixed-torsion key with valid ground sig | IDENTITY refusal | same |
| Offer, identity-point key | IDENTITY refusal | same |
| Credential over mixed-torsion subject, valid sig | `IDENTITY_INELIGIBLE` | same |
| CRL ineligible anchor | refused before signature | same |
| Shared core unavailable | `*_IDENTITY_CORE_UNAVAILABLE` (fail-closed) | same |

D2D/Noise identity path: wired at the C bind sites (both directions,
`session.c:169,197`) and covered by the C predicate suite; a full
Android->peer Noise bind with an ineligible key is **NOT_RUN** at the app
level (no PECS peer on a device in this round). `ANDROID_OFFER_HARDWARE_STATUS
= NOT_RUN` (no BLE peripheral; all offer-path evidence above is the desktop
production lane).

## O. Regressions

All commands from the Android worktree; results read from fresh artifacts
(`--rerun --no-build-cache` where applicable).

- `:common:desktopTest` full suite: **1334 tests, 0 failures, 0 errors,
  5 skipped** (XML tally, newest 02:28:46; `BUILD SUCCESSFUL`, GRADLE_RC=0).
  New class `PopopxPecsIdentityEligibilityTest`: 7/7 green.
- Three offer tests initially failed because the identity gate now precedes
  the signature check; fixed **without touching** the SHA-pinned corpus:
  - `PopopxPecsOfferContractTest.everySignedFieldIsLoadBearing` — computes the
    gate class dynamically per tampered byte (byte 1 = pubkey may stay
    eligible or not; both branches asserted).
  - `PopopxPecsOfferProductionPathTest.aTamperedCharacteristicValue…` —
    accepts either refusal class but asserts `coreRc == -12` and sheet null.
  - `PopopxPecsOfferVectorTest` — enumerated single-row delta
    `{negative_tampered_pubkey}` with exactly-once accounting; corpus files
    and pins unchanged.
- `:android:compileDebugKotlinAndroid`: rc=0.
- `:android:assembleFossDebug` / `assembleGoogleDebug` (arm64-v8a): success;
  sha256 above.
- Five gates: all rc=0 (brand census **1311** findings baseline).
- Embedded: CTest **21/21** in Release (2.03 s), Debug (14.12 s) and
  ASan+UBSan (71.98 s); `test_identity_eligibility` **263 checks, 0
  failures** in all three builds; sanitizer runs produced **0** runtime-error
  / ASan / LSan lines.

## P. Performance & security analysis

- Cost per eligibility check: one canonical compare, one identity compare, one
  point decompression, three point additions (`[8]P`), one full-width scalar
  multiplication (`[L]P`). `[L]P` dominates; no caching is attempted because
  caching a verdict keyed on attacker-supplied keys is itself an attack
  surface (memory growth) and there is no measurement proving it necessary.
- Gate runs before signature verification, so an ineligible key costs the
  subgroup check but never a signature verify — strictly cheaper on the
  reject path or equal on the accept path (one extra `[L]P`).
- Public-input caveat documented: constant-time hardening is about not leaking
  *key* material; eligibility inputs are public, so the same code path is
  usable without side-channel special-casing. The scalar ladder does not
  branch on bits.
- Fail-closed everywhere: missing core → `Unavailable` → refusal; C errors are
  never mapped to success; the JNI maps unknown reasons to `INTERNAL_CRYPTO_ERROR`
  (value 8), i.e. still a refusal.

## Q. Documentation & deviations

Docs updated this round:

- Embedded: `docs/{en,zh-Hans}/identity.md` (Strategy 2 section),
  `changelog.md` (1.2.1 subsection), `security.md` (authenticity bullet).
- Android: `docs/embedded/identity-eligibility.md` (bridge/build/gate-order
  page) + README documents table row; this report.
- iOS: `docs/reports/IOS_SHARED_CORE_IDENTITY_ELIGIBILITY.md` (BLOCKED + plan).

Deviations / limitations, all measured:

1. `ANDROID_ROUND_I_B1 = PARTIAL` per the round's own PASS rule: iOS
   production integration is incomplete (BLOCKED).
2. MCU compile/hardware proofs NOT_RUN (toolchains absent).
3. armeabi-v7a ABI not supported (pre-existing missing prebuilts; not masked).
4. C-API ordering limitation (identity vs signature collapse into one rc) —
   documented in E; ordering pinned at predicate/Android layers instead.
5. Real BLE peripheral / real device E2E NOT_RUN this round.

## Stamps

```
POPOPX_STRATEGY_2_CONTRACT          = ENFORCED (shared C core, sole authority)
SHARED_C_CORE_IDENTITY_API          = IMPLEMENTED (popopx_ed25519_public_key_eligible)
CANONICAL_ENCODING_VALIDATION       = PASS
PURE_SMALL_ORDER_REJECTION          = PASS
MIXED_TORSION_REJECTION             = PASS
PRIME_ORDER_SUBGROUP_VALIDATION     = PASS
IDENTITY_POINT_REJECTION            = PASS
C_CORE_IDENTITY_ENTRYPOINT_COVERAGE = PASS (12 sites / 8 files, all identity-bearing)
ANDROID_JNI_BUILD                   = PASS (arm64-v8a .so, symbol exported, packed)
ANDROID_JNI_PRODUCTION_PATH         = PASS (desktop production lane; fail-closed proven)
ANDROID_NATIVE_ABI_COVERAGE         = arm64-v8a only (armeabi-v7a pre-existing absent)
IOS_SHARED_CORE_INTEGRATION         = BLOCKED (no shared-core linkage in iOS app)
MCU_COMPILE_PROOF                   = NOT_RUN (idf.py/arm-none-eabi-gcc/west absent)
MCU_HARDWARE_RESOURCE_MEASUREMENT   = NOT_RUN
CROSS_PLATFORM_VECTOR_PARITY        = PARTIAL (C_CORE == ANDROID_JNI 22/22; iOS blocked)
OFFER_PRODUCTION_PATH               = PASS (desktop; real BLE NOT_RUN)
CREDENTIAL_PRODUCTION_PATH          = PASS (desktop)
CRL_PRODUCTION_PATH                 = PASS (desktop)
D2D_IDENTITY_PATH                   = WIRED (C bind gates; app-level E2E NOT_RUN)
WIRE_COMPATIBILITY                  = UNCHANGED (no wire-format edits this round)
REGRESSION_TESTS                    = PASS (1334/0/0/5; CTest 21/21 x3; 263 checks x3; 0 sanitizer findings)
ANDROID_ROUND_I_B1                  = PARTIAL
ANDROID_OFFER_HARDWARE_STATUS       = NOT_RUN
```

## Attribution (§16 evidence)

Android worktree at round start: 72 dirty entries (Round H / I-A / I-B0.x
leftovers + this round). Per-file split by phase-0 hash join + mtime:

- **This round, wholly** (commit-eligible): 13 files — `build.gradle.kts`,
  `common/build.gradle.kts` (+20), `PopopxPecsIdentityCore.kt` (66),
  `PopopxPecsIdentityCore.desktop.kt` (72), `PopopxPecsIdentityCore.android.kt`
  (39), `PopopxPecsOwnerKey.kt` (+5/−1), `PecsCredential.kt` (+17),
  `PecsBleSession.kt` (+9), `cpp/android/CMakeLists.txt` (+5),
  `cpp/android/pecs-identity/CMakeLists.txt` (47),
  `pecs_identity_jni.c` (49), `tools/pecs-identity/build-host.sh` (53),
  `PopopxPecsIdentityEligibilityTest.kt` (287) + vectors TSV (23) + this
  report + `identity-eligibility.md` + README row.
- **Mixed, WITHHELD per §16** (historical uncommitted base + this round's
  hunks): `PecsPairing.kt`, `PopopxPecs.kt`, `PopopxPecsOfferContract.kt`,
  `PopopxPecsOfferContractTest.kt`, `PopopxPecsOfferProductionPathTest.kt`,
  `PopopxPecsOfferVectorTest.kt`.
- **Historical, untouched** (53 entries): everything else that was dirty at
  02:08 and hashes/mtimes confirm no write this round.

Embedded worktree join: 29 files this round, 0 mixed; prior-dirty entries
(`docs/en|zh offer-contract-v0.3.md`, `tests/interop/offer/**`,
`docs/reports/EMBEDDED_OFFER_CONTRACT_AUDIT.md`,
`MOBILE_PROFILE_V03_CROSS_PLATFORM_RECONCILIATION.md`,
DOCS-MAP/hardware-bringup/interop-evidence/mobile-profile) hash-identical to
phase 0 → excluded from the commit.

iOS checkout: no writes, no staging, no commits from this session.

Worktree protection: no `reset --hard`, no `clean -fd`, no `checkout -- .`,
no `restore .` was executed at any point; the 53 historical Android files and
all prior-dirty Embedded files remain present and hash-unchanged.
