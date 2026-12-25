# iOS Shared-Core Identity Eligibility — Status: BLOCKED

Date: 2026-12-08. Author: Android Round I-B1 coordinator session.
Repository under review: the iOS app (`apps/ios`, lane owned by the iOS
session; this round made **zero** writes there).

## Verdict

`IOS_SHARED_CORE_INTEGRATION = BLOCKED`

The iOS production app does not link the shared PECS C core today. There is
no libpecs / pecscore / `popopx_ed25519_*` reference anywhere in the iOS
sources or build files (census: 0 matching files across `*.swift`, `*.h`,
`*.c`, `*.pbxproj`, `Package.swift`), and the PECS-facing cryptography in the
app is CryptoKit-based (29 Swift files import CryptoKit). Completing a real
shared-core integration would therefore require adding a C artifact to the
iOS build (framework/xcframework), a C-ABI bridge, and replacing or
parallel-gating the CryptoKit key-validation path — a build-system change the
iOS lane must own and validate on-device. Attempting it from this session
would violate the lane-ownership rule (no edits/commits in `apps/ios` from
this process) and could not be verified (no iOS device or simulator run was
authorized for this round).

No Swift reimplementation of point validation was written, and none is
permitted: identity eligibility is defined solely by the shared C core.

## What "would be done" must look like (plan for the iOS lane)

1. **Artifact**: build the shared core (`core/ed25519.c`, `core/*.c` used by
   the predicate) into an xcframework via CMake
   (`-DCMAKE_SYSTEM_NAME=iOS`; device arm64 + simulator arm64/x86_64), the
   same way the Android JNI bridge consumes it. One implementation only.
2. **Bridge**: a C-ABI shim exporting exactly
   `popopx_ed25519_public_key_eligible(pk, len, &reason)` semantics; a Swift
   `@_silgen_name`/module-map wrapper that maps 0 → eligible, 1..8 → reason,
   and treats a missing/failed core as **Unavailable → refusal** (fail
   closed), mirroring the Android `IDENTITY_CORE_UNAVAILABLE` path.
3. **Gates**: wire the bridge into the same identity-bearing entry points the
   Android app gates (offer decode/accept, credential issuer/subject, CRL
   anchor, pairing/owner key, session peer identity), before signature
   verification. Do not touch wire formats.
4. **Tests**: vendor the same TSV corpus
   (`tests/interop/ed25519-identity-eligibility/vectors.tsv`, sha256
   `09b1ca03…`) and assert per-row verdict/reason in XCTest; add a
   mixed-torsion row proving CryptoKit signature acceptance ≠ eligibility
   refusal; add an "artifact absent" test proving fail-closed.
5. **Acceptance**: differential C-core == iOS-bridge on all 22 rows; then and
   only then set `CROSS_PLATFORM_VECTOR_PARITY = PASS`.

## Why not done here

- Lane ownership: `apps/ios` is another process's channel; this round may not
  edit or commit there (standing constraint, restated in the brief).
- The integration is a build-system change, not a call-site addition; it
  cannot be validated without running the iOS build, which this round is not
  authorized or positioned to do.
- Marking it PASS from a desktop or document-only step would be a false
  claim; hence BLOCKED, with the plan above as the exact handoff.

## What IS verified cross-platform today

- Shared C core == Android JNI on the 22-row corpus (byte-identical file,
  same verdicts/reasons) — Round I-B1, `CROSS_PLATFORM_VECTOR_PARITY =
  PARTIAL` solely because the iOS leg is BLOCKED.
- The predicate itself is platform-neutral C with no allocation and no host
  dependencies beyond the existing core primitives, which is what makes the
  xcframework plan above a mechanical step rather than a redesign.
