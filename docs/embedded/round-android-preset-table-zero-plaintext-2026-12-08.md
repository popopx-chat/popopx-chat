# Android preset table: zero plaintext (A + B + C round)

Date: 2026-12-08. Branch: `feat/android-parity`. Status: implemented and verified on this
machine; the A-layer core rebuild is pending an x86_64-linux host.

## What changed

- **Native preset table** (`cpp/presets/`): `popopx-presets-gen.py` reads the git-ignored
  operator config (private Swift handler copy, `Local.xcconfig` for the team URI, optional
  `preset-nodes.env` for SMP/XFTP lists) and emits a C table: deterministic seed
  (SHA-256 over label `popopx-presets-v1` and the length-prefixed plaintext bundle) →
  per-kind keystream XOR (SHA-256 blocks) → seed-sorted segment permutation. The decoder
  never leaves plaintext behind: `popopx_preset_free` wipes with a volatile loop before
  `free`. JNI entry: `popopxGluePresetUri`. The tracked default table answers exactly the
  `example.invalid` placeholders and empty lists, so clones, CI and F-Droid compile and
  behave identically.
- **APK build** (`build-local-prod-apks.sh`): no address is passed on the Gradle command
  line any more. The script generates the table into the untracked build directory,
  forces a cold CMake configure, assembles both flavors, and probes each APK: placeholder
  positive control, preset-table presence in `libapp-lib.so`, and a forbidden-literal
  scan across `classes*.dex` + the glue library (the one manifest entry carried by the
  deliberately injected hostname suffixes is exempted by containment, computed at build
  time). Only counts are printed. The generated table and the CMake cache are removed on
  exit — including failure paths — so a later plain build cannot link a stale operator
  table.
- **A layer** (`build-local-prod-libs.sh`): the Nix derivations no longer run under
  `with-prod-overrides.sh`; the Haskell core stays sanitized unconditionally. The real
  roster reaches devices through the generated blob (offline bootstrap) and the signed
  configuration channel. After `--install` the script proves the installed libraries with
  a placeholder positive control and a zero-hit forbidden-literal scan.
- **Kotlin**: `PopopxPresetUris` decodes each entry on demand (falling back to the shipped
  placeholders when the native library is absent). `PopopxOfficialConfigLinks`
  CHANNEL_URI/BOT_URI and the Settings team address route through it; `BuildConfigCommon`
  loses the three address fields (the hostname suffixes stay). `ensureBootstrapDial` takes
  the SMP bootstrap list and inserts missing rows through the same `replaceTable` path a
  signed roster takes, idempotently by address.

## Threat model

Defeats plain `strings` / `grep -a` extraction of the addresses from shipped artifacts.
It is obfuscation, not encryption: the keystream ships beside the ciphertext.

## Verification (measured 2026-12-08)

- Generator selftest: deterministic (re-generation byte-identical), one-character negative
  control differs, generated source carries no plaintext, ctest roundtrip green in both
  default and generated-table modes → `PRESETS_SELFTEST_OK`.
- `desktopTest`: 1466 tests / 0 failures / 0 errors / 5 skipped across 154 suites
  (baseline 1459 + 7 new: bootstrap 3, accessor 4).
- Five compliance gates 5/5 rc=0 (brand 1311; private manifest 57 literals 0 leaked;
  13 offered hosts all `example.invalid`; i18n OK).
- APKs: foss `e77176afd0a3…` (337,807,178 B), google `56ad5c406cd2…` (338,530,664 B);
  embedded probe on both flavors: 56 literals checked, 1 exempted by the injected
  suffixes, 0 leaked.
- Independent byte scan of the new dex + glue library: `POPOPX_TEAM_URI`,
  `POPOPX_CONFIG_CHANNEL_URI`, `POPOPX_CONFIG_BOT_URI` = 0 (previous package: 1 each);
  new symbols present (`popopxGluePresetUri`, `popopx_presets_cipher`,
  `popopx_preset_decode`, `popopx_presets_seg_len`); fixture TLD `example.test` = 0.

## Disclosed deviations

1. The A-layer script cannot run on this machine (Nix builds for x86_64-linux). The
   installed `libpopopx.so` is still the previous override build and 9 manifest literals
   remain inside it; the new APK packages that same core. The dex + glue guarantees are
   independent of it and hold. Fix lands when the Linux host reruns the script.
2. One manifest literal is carried by the deliberately injected
   `POPOPX_ADMITTED_HOSTNAME_SUFFIXES`; the artifact gate exempts it by containment.
3. The glue library's real name is `libapp-lib.so` (`System.loadLibrary("app-lib")`).
4. `preset-nodes.env` is absent in both checkouts, so the generated blob carries the three
   URIs only; `xftpServers` is carried by the accessor but has no consumer yet.
5. The first APK build failed on the generated table's `#include "popopx_presets.h"`
   (the tracked default sits next to the header and never exposed the gap); fixed with
   `target_include_directories` in both CMake projects and rebuilt.
6. The Huawei device was absent; on-device checks are deferred.
7. The foss package's byte size coincides with the previous package; sha and the dex
   field-name probes (0 vs 1) prove the content is freshly built.
