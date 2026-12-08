# PopopxPECSCore — pinned Embedded identity-eligibility slice

This directory is a byte-for-byte snapshot of the Embedded C Core files needed
by the Strategy 2 identity-eligibility predicate
(`popopx_ed25519_public_key_eligible`) that iOS links through a static
XCFramework.

- Repository: `https://github.com/popopx-chat/popopx-embedded.git`
- Tag: `round-i-b1-identity-eligibility`
- Commit: `31ed6e5b4caa82ef756908c2b6186c5bba4f91bb`
- Corpus: `tests/interop/ed25519-identity-eligibility/vectors.tsv`
  (22 rows, SHA-256 `09b1ca03a04cc34fa8f71900502a31086c090c9a16aa44cc94a58aeecd4b1418`)

## Layout

```
include/popopx/*.h        public headers, copied verbatim
sources/core/*.c *.h      the six-source slice plus its four internal headers
MANIFEST.json             per-file SHA-256, pinned commit/tag, corpus digest
```

The six sources are the true transitive closure measured from the archive's
undefined symbols: `ed25519.c`, `curve25519.c`, `sha256.c`, `sha512.c`,
`hmac.c`, `pal.c`. `hmac.c` defines `popopx_ct_compare` / `popopx_ct_is_zero`
/ `popopx_wipe`, and it pulls `sha256.c`, so no other translation unit is
reachable from the predicate.

## Rules

- Do not edit these files. Any change must come from a new Embedded commit
  that updates the tag and the manifest together.
- Never build from a local dirty Embedded worktree. The snapshot must equal
  `git show <commit>:<path>` for every file.
- Generated binaries are not committed. The XCFramework is produced by
  `scripts/ios/build-pecs-identity-xcframework.sh` into
  `apps/ios/Vendor/generated/` (gitignored).

## Verification

```sh
./scripts/ios/verify-pecs-identity-sources.sh
```

Checks every manifest SHA-256, rejects missing or extra files under
`include/` and `sources/core/`, re-checks the corpus digest, and — when a
local Embedded checkout contains the pinned commit — byte-compares each file
against `git show 31ed6e5:<path>`.

## Build

```sh
./scripts/ios/build-pecs-identity-xcframework.sh
```

Compiles Debug and Release for device and simulator arm64 with
`-std=c11 -Wall -Wextra -Wpedantic -Werror -fvisibility=hidden`
(`-target arm64-apple-ios17.0[-simulator]`), archives with `libtool -static`,
assembles static framework slices and creates
`apps/ios/Vendor/generated/PopopxPECSCore.xcframework`, then links a Swift
probe against both slices and records `build-info.json`.

Determinism: the object files are byte-identical across runs; archive member
mtimes are the only nondeterminism, so `libtool` runs under
`ZERO_AR_DATE=1`. Two clean builds produce byte-identical slice binaries and
the same SHA-256 (measured). `build-info.json` itself carries `built_at_utc`
and therefore changes per run.

The framework's own header tree satisfies the `#include "popopx/…"` spelling
(both `Headers/popopx/*.h` and a `Headers/popopx/popopx -> .` self-symlink), so
a consumer that only sets `-F` also resolves it. The Xcode targets additionally
pin per-SDK `FRAMEWORK_SEARCH_PATHS` / `HEADER_SEARCH_PATHS` at the slices in
`project.pbxproj`. The framework is gitignored, so a fresh checkout must run
the build script once before Xcode can build the app.
