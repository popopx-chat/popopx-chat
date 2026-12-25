# Android preset nodes: isomorphic contract intake (NDK/JNI round)

Date: 2026-12-09 (builds and scans ran 12-08 late into 12-09 local). Branch:
`feat/android-parity`. Status: implemented and verified on this machine; awaiting release.

## What this round is

The iOS lane established `scripts/preset-nodes/generate.py` as the canonical
cross-platform obfuscation contract for the preset SMP / XFTP node lists
(`ROUND_PRESET_NODES_OBFUSCATION_IOS.md`, `origin/feat/ios-dev`). Its report §5
names the sibling lanes as required implementers of the *byte format*. This round
brings Android to that contract: same env file, same key derivation, same
segmented-XOR / shuffled-order layout, same C decoder semantics, same
committed fallback table.

It is deliberately separate from the Round-2 operator table
(`popopx-presets-gen.py`, label `popopx-presets-v1`, three entry URIs): that table
carries dialable URIs for channel/bot/team, this one carries bare hostnames from
`NODE_SMP_SERVERS` / `NODE_XFTP_SERVERS`. See the deviation note about the shared
env file.

## What changed

- **Canonical tooling, byte-identical** (`scripts/preset-nodes/`): `generate.py`
  (sha256 `40afa16d…`) and `test_generate.py` (`187a290e…`) copied verbatim from
  `origin/feat/ios-dev` — zero-diff against the sibling lane, so "the generator is
  the contract" stays true. The 15-test suite runs here unchanged, including the
  `Presets.hs` mirror (this worktree's `src/Popopx/Chat/Operators/Presets.hs`
  parses to exactly the 13 SMP + 5 XFTP fallback hosts).
- **Committed fallback table** (`cpp/presets/PopopxPresetNodesData.generated.c`):
  generated with the canonical tool from the fallback payloads; byte-identical to
  the iOS lane's committed table (sha256 `ecfed69c…`, 5327 bytes, zero plaintext
  hostnames).
- **Decoder + JNI** (`cpp/presets/`): `PopopxPresetNodes.{c,h}` implement
  `popopx_preset_nodes_copy(kind, buf, cap)` with the iOS return-code contract
  (0 / -1 unknown kind / -2 buffer<NUL or NULL / -3 malformed / -4 allocation);
  scratch plaintext is wiped with a volatile-store loop before `free` — no
  `explicit_bzero`/`memset_s`, per the portability red line.
  `popopx_preset_nodes_jni.c` bridges `kind + capacity` to a `jstring`: payload on
  success, `NULL` for the -2 "grow" probe, `""` for failures, wiping its
  intermediate buffer. Both are compiled into `libapp-lib.so`
  (android + desktop CMake targets).
- **Kotlin accessor** (`chat.popopx.common.cfgsec.PopopxPresetNodes`):
  `hosts(Kind.SMP / Kind.XFTP)` mirrors the iOS Swift grow loop (8192 ×8 up to
  1 MiB, `null` → grow, `""`/throw → `[]`). The loop is exposed through an
  internal decode seam so desktop JVM tests can drive every branch without the
  native library.
- **Build-time generation + hash rollback**
  (`scripts/android/with-prod-overrides.sh`): with `POPOPX_PRESET_NODES_ENV` or
  the git-ignored `local/private-servers/preset-nodes.env`, it backs the committed
  table up, regenerates in place with `--require-env`, runs the wrapped command
  (caller's cwd preserved), and on *any* exit — success, failure, interrupt —
  restores the backup and verifies byte identity by SHA-256. Without an env file
  it is a pure passthrough. `build-local-prod-apks.sh` now routes its gradle step
  through this wrapper (passthrough in a plain checkout, so CI/clone/F-Droid
  behavior is unchanged).

## Verification ledger

- **Python oracle**: `python3 -m unittest scripts/preset-nodes/test_generate.py`
  → `Ran 15 tests … OK` (byte-identical suite to the iOS lane).
- **C decoder (host ctest)**: presets test project builds both executables;
  `preset_nodes_roundtrip` + `presets_roundtrip` → `100% tests passed, 0 tests
  failed out of 2`. The new test pins: exact 13-host SMP and 5-host XFTP
  fallback payloads (262 B / 103 B, bare `*.example.invalid`, no scheme), the
  -2 probe (cap=length → -2 with buffer untouched, cap=length+1 → 0), NULL and
  zero-cap → -2, unknown kinds (2, -1, 99) → -1 without touching the buffer,
  and decode determinism. This mirrors all 9 iOS XCTest assertions.
- **Kotlin surface (desktopTest)**: full `:common:desktopTest` → 155 suites,
  **1469 tests, 0 failed, 5 skipped** (baseline 1466 + 3 new:
  `PopopxPresetNodesTest` = fallback decode, capacity growth
  [8192 → 65536 → 524288], failure/unknown-kind tolerance).
- **Fixture E2E through the real production chain**
  (`POPOPX_PRESET_NODES_ENV=/tmp/nodes-fixture.env build-local-prod-apks.sh`,
  tokens `zx9q-fixture-*`):
  - wrapper log inside the build: `generated preset-node obfuscation tables from
    /tmp/nodes-fixture.env (values withheld)`, `smp=73B, xftp=75B`;
  - both flavors assembled; own probes `56 literal(s) checked, 1 exempted,
    0 leaked` ×2; APKs `55a03384…` (foss) / `ddabe9b5…` (google);
  - **negative control**: `grep -r -a "zx9q-fixture"` over the fully unpacked
    directory (all nested binaries incl. `lib/arm64-v8a/libapp-lib.so`) → **0
    hits**; instrument control: the same grep sees 2 line hits in the fixture env;
  - **positive control**: `grep -a -c "popopx_preset_nodes_copy"` in
    `libapp-lib.so` → **1**; `llvm-readelf --dyn-syms` lists
    `popopx_preset_nodes_copy` (FUNC, 188 B) and the JNI export
    `Java_chat_popopx_common_cfgsec_PopopxPresetNodesKt_popopxGluePresetNodes`
    (FUNC, 276 B);
  - **size-vector A/B** (same instrument, only the table input differs): fixture
    build `smp_data=80 smp_order=5 smp_stream=80` (73 B payload geometry) vs
    clean rebuild `smp_data=272 smp_order=17 smp_stream=272`, `xftp_data 80 vs
    112`, `xftp_order 5 vs 7` — the generation really feeds the compile;
  - **rollback**: `restored 1 file to its placeholder state (… sha ecfed69c…)`
    after the successful build, and again after a deliberate failing wrapped
    command (`exit 7`, wrapper rc preserved); the committed table hash at rest
    is `ecfed69c…` every time.
- **Clean deliverable rebuild** (no fixture): `4cfd8729…` (foss, 337,807,178 B) /
  `c8e94f99…` (google, 338,530,664 B), probes 56/1/0 ×2, table restored.
- **Compliance gates**: smp-links 0 · brand-clean 0 (1311, unchanged) ·
  i18n-complete 0 · no-prod-servers 0 (57 literals, 0 leaked) ·
  preset-domain-invariant 0 (13 hosts, all `example.invalid`) → **5/5 rc=0**.

## Deviations / not verified

- **ABI coverage is arm64-v8a only.** `x86_64` is not in this app's configured
  ABI matrix at all; `armeabi-v7a` is configured but this checkout has no core
  library for it (`cpp/android/libs/` contains only `arm64-v8a/libpopopx.so`;
  the libs tree is untracked core output). Building `:android:buildCMakeDebug`
  for both ABIs fails at the pre-existing missing
  `libs/armeabi-v7a/libpopopx.so` link input — unrelated to this round, but it
  means there is no second-ABI `.so` to scan. All `.so` evidence is arm64-v8a
  (packaged APK + build-tree object).
- **No real `preset-nodes.env` exists yet** — the production path is proven with
  a fixture env, not the operator's real cluster.
- **Same env keys, two generators.** `popopx-presets-gen.py` (Round 2) still
  reads `NODE_SMP_SERVERS`/`NODE_XFTP_SERVERS` expecting URI-shaped values,
  while the canonical contract defines them as bare hostnames (schemes are
  rejected). Today no env file exists, so nothing conflicts. When an operator
  env appears, the Round-2 blob would carry bare hosts in its smp/xftp segments;
  its consumer path (`ensureBootstrapDial` → server placement) would reject them
  and skip with a log line — fail-safe, but noisy. Recommendation for the next
  round: retire the two list kinds from the Round-2 generator (the canonical
  accessor is `PopopxPresetNodes.hosts`) or make it delegate; not changed here
  to keep this round's blast radius at the contract.
- **No runtime consumer wired.** As on iOS (report §5), these lists are bare
  hostnames with no dialable key; the app layer has none today. The accessor is
  compiled into `libapp-lib.so` and tested; the consumption seam is named here,
  not hidden.
- **Desktop JVM tests exercise the Kotlin seam, not the JNI.** The real decoder
  is pinned by the host ctest against the committed table; the JNI bridge itself
  is proven in the fixture build (symbol present, sizes match the fixture
  geometry, plaintext absent). Device-level JNI invocation was not exercised
  this round (no behavioral consumer; packaging proof only).
- **Debug-build scans.** Fixture scans ran on the Debug flavors this project
  ships locally; the Release artifact was not exercised (the tables are the same
  `.c`; Debug additionally keeps dynsym names, which is what the symbol control
  relies on).

## Files

- new: `scripts/preset-nodes/generate.py`, `scripts/preset-nodes/test_generate.py`,
  `scripts/android/with-prod-overrides.sh`,
  `apps/multiplatform/common/src/commonMain/cpp/presets/PopopxPresetNodes.c`,
  `PopopxPresetNodes.h`, `PopopxPresetNodesData.generated.c`,
  `popopx_preset_nodes_jni.c`, `test/popopx_preset_nodes_test.c`,
  `apps/multiplatform/common/src/commonMain/kotlin/chat/popopx/common/cfgsec/PopopxPresetNodes.kt`,
  `apps/multiplatform/common/src/desktopTest/kotlin/chat/popopx/app/cfgsec/PopopxPresetNodesTest.kt`
- modified: `cpp/android/CMakeLists.txt`, `cpp/desktop/CMakeLists.txt`,
  `cpp/presets/test/CMakeLists.txt`, `scripts/android/build-local-prod-apks.sh`
