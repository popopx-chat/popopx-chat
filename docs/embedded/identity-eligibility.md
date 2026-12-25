# Identity Eligibility (Strategy 2) — Android bridge and gates

The shared PECS C core is the **sole authority** for whether an Ed25519 key
may be used as a POPOPX device identity. This page documents how Android
calls it, where the gates sit, and how the build produces the native bridge.

Rule (Strategy 2): the key must be 32 bytes, canonically encoded, a valid
curve point, not the identity point, pass the `[8]P != identity` small-order
prefilter, and satisfy `[L]P == identity` (strict prime-order subgroup). A
signature that verifies does **not** imply eligibility; ineligible keys are
refused before signature verification.

## The bridge (marshaling only)

- Kotlin expect/actual facade: `chat.popopx.app.embedded.PopopxPecsIdentityCore`
  (`commonMain` expect; `androidMain` JNI actual; `desktopMain` host-dylib
  actual).
- JNI declaration: `chat.popopx.common.embedded.PopopxPecsIdentityJni.nativeEligible(ByteArray): Int`
  in `commonMain` so one C symbol name serves both lanes:
  `Java_chat_popopx_common_embedded_PopopxPecsIdentityJni_nativeEligible`.
- Return contract: `0` eligible; `1..8` the core's reason enum
  (INVALID_ARGUMENT, INVALID_LENGTH, NON_CANONICAL_ENCODING, INVALID_POINT,
  IDENTITY_POINT, SMALL_ORDER_POINT, NOT_IN_PRIME_ORDER_SUBGROUP,
  INTERNAL_CRYPTO_ERROR); `−1` marshaling failure/unknown reason. Anything
  other than `0` is a refusal.
- The Kotlin side has **no** point validation of its own — it only marshals
  bytes and maps the verdict.

## Gate order in the production paths

Each gate evaluates eligibility first, then verifies signatures:

| Path | Refusal surface |
| --- | --- |
| Offer validate (`PopopxPecsOfferContract.kt`) | `OFFER_IDENTITY_INELIGIBLE` / stage `IDENTITY` / detail `IDENTITY_INELIGIBLE` |
| Credential verify (`PecsCredential.kt`) | identity stage before signature stage |
| CRL verify (`PopopxPecs.kt`) | anchor gated before signature |
| Owner/pairing key (`PopopxPecsOwnerKey.kt`, `PecsBleSession.kt`) | ineligible key refuses session/grants |

Fail-closed: when the shared core is unavailable (native lib missing, JNI
failure, no Embedded checkout at build time), the bridge returns
`Unavailable` and the gates surface `*_IDENTITY_CORE_UNAVAILABLE` — the key
is refused, never admitted by fallback. A TEST-ONLY override seam
(`popopxPecsIdentityBridgeOverride`) exists to force this state in tests; it
is restored in `finally` and followed by a restored-bridge assertion.

## Build

- Android: `cpp/android/pecs-identity/CMakeLists.txt` compiles
  `pecs_identity_jni.c` + the shared core sources from
  `$HOME/popopx-chat/popopx-embedded/core` into `libpecs-identity.so`
  (arm64-v8a; included from `cpp/android/CMakeLists.txt`). If the Embedded
  checkout is absent the subdirectory is skipped (dormant seam, like the
  existing libpopopx integration) — the app then fails closed at runtime.
- Desktop/tests: `tools/pecs-identity/build-host.sh` compiles the **same** C
  file and core sources into a host dylib; a Gradle `Exec` task
  (`buildPecsIdentityHost`) runs it before Test tasks.
- ABI coverage is arm64-v8a only. armeabi-v7a is not genuinely supported
  (pre-existing missing prebuilt `libpopopx.so`); builds pass
  `-Pandroid.injected.build.abi=arm64-v8a`.

## Verification

- Corpus: `src/desktopTest/resources/pecs-identity-eligibility-vectors.tsv`
  (22 rows; byte-identical to the Embedded generator output, sha256
  `09b1ca03…`), asserted row-by-row in
  `PopopxPecsIdentityEligibilityTest`.
- Separation test: mixed-torsion rows carry **valid** ground signatures
  (BouncyCastle verifies them) and still map to `NOT_IN_PRIME_ORDER_SUBGROUP`.
- Full evidence: `round-i-b1-shared-core-identity-eligibility-implementation.md`.
