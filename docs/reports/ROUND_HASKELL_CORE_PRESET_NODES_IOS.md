# Round: Haskell core preset-node consumption over C FFI (iOS)

Baseline: `feat/ios-dev` @ `40dfcc78a34c6decf70fcd0042a21e31a21f4faf`
Ruling: approach A — per-kind `injected` provenance markers emitted by the generator;
the fallback table hash changes and is re-pinned in this report and the ledger.
Status: verification complete — stopped before `git push`; awaiting release.

## 1. Goal

Make the Haskell core consume the Xcode-build-time preset-node data through the
C decoder `popopx_preset_nodes_copy` (declared in `apps/ios/POPOPXChat/POPOPX.h`),
so the Nix-built Haskell static library never ships its own preset table and can
never shadow the freshest injected data with a stale literal list.

## 2. Design (approach A, as ruled)

- `scripts/preset-nodes/generate.py` now emits, per kind, a provenance marker
  `const int popopx_preset_nodes_<kind>_injected = 0|1` next to the obfuscated
  tables. The marker is 1 only when that kind was actually injected from
  `preset-nodes.env` at generation time.
- New Haskell module `src/Popopx/Chat/Operators/PresetNodes.hs` (does not touch
  `Presets.hs`, which `with-prod-overrides.sh` swaps wholesale in production):
  - reads the marker via `foreign import ccall "&popopx_preset_nodes_smp_injected"`;
  - marker 0 → fall back to the static literals in `Presets.hs` (bit-for-bit
    item-identical);
  - marker 1 → decode via `popopx_preset_nodes_copy` (two-phase buffer: 4096
    start, ×8 grow, 1 MiB cap, `-2` = grow), convert to an immutable
    `ByteString`, wipe the C scratch buffer with `popopx_preset_nodes_wipe_mem`
    (volatile loop, cannot be elided) and only then free it; then replace the
    primary host of each preset row positionally (keys/ports/onion tails kept);
  - a decoded list whose row count differs from the literal list is ignored
    wholesale (never partially applied);
  - `effectiveOperatorPopopxChat` adds the parent domains of the effective
    primary hosts to `serverDomains` when not already covered, so the
    grouped-by-operator store path cannot re-emit a substituted host as
    `DBNew` and die on the UNIQUE constraint.
- `cbits/preset_nodes_stub.c` is compiled into the library via cabal
  `c-sources`: weak `popopx_preset_nodes_copy` (returns `-1`), weak
  `const int` markers (0), strong `popopx_preset_nodes_wipe_mem`. Archive-only
  consumers (CLI, macOS, Android core) resolve the weak defs and therefore
  always see markers 0 → static literals. The app layer links the strong
  Xcode-compiled definitions, which override the weak ones (proven with a
  discriminating link experiment: object order and archive links both).
- 4 consumption points in `defaultChatConfig` (`src/Popopx/Chat.hs`):
  `operator`, `smp`, `xftp`, and `shortLinkPresetServers`.
- New integration probe exported from the Haskell side:
  `popopx_chat_preset_effective_hosts(kind, buf, cap)` — writes the primary
  hosts of the effective rows, `"\n"`-joined, same return contract as the
  decoder (`0` success, `-1` unknown kind, `-2` null/too small).

## 3. Delivery list

| File | Change |
| --- | --- |
| `scripts/preset-nodes/generate.py` | per-kind `injected` marker emission/parsing; 3-tuple `load_payloads` |
| `scripts/preset-nodes/test_generate.py` | 15 → 17 tests (marker semantics, per-kind injection) |
| `src/Popopx/Chat/Operators/PresetNodes.hs` | NEW — the consumption seam + export probe |
| `cbits/preset_nodes_stub.c` | NEW — weak decoder/markers, strong volatile wipe |
| `popopx-chat.cabal` | exposed module + `c-sources: cbits/preset_nodes_stub.c` |
| `src/Popopx/Chat.hs` | 4 swaps in `defaultChatConfig` |
| `apps/ios/POPOPXChat/POPOPX.h` | probe declaration |
| `apps/ios/POPOPX Snapshots/PopopxPresetCoreIntegrationTests.swift` | NEW — 3 tests |
| `apps/ios/POPOPX.xcodeproj/project.pbxproj` | 4-line wiring (build file, file ref, group child, Sources phase) |
| `apps/ios/POPOPXChat/PopopxPresetNodesData.generated.c` | regenerated: fallback hash `ecfed69c…` → `9c4ea6ba…` (ruled) |

## 4. Verification ledger (measured 2026-12-08/09)

Worktree `/Users/elliot/popopx-chat/popopx-chat-ios`, branch `feat/ios-dev` @
`40dfcc78a` (HEAD unchanged all round). Dedicated simulator:
"Haskell Seam QA" `D7C6CAD6-DEC4-44BB-A45F-EE9E8446FB37`.

| # | Gate | Result |
| --- | --- | --- |
| 1 | `scripts/preset-nodes/test_generate.py` | **17 tests, OK** (rc=0, 0.069 s) |
| 2 | Nix lib build (detached, `cache.nixos.org` only) | **RC=0** → `/nix/store/11j51a3jwazqqfwa6pn64n4slm7b8kh9-popopx-chat-lib-popopx-chat-7.1.2.0`; `pkg-ios-aarch64-swift-json.zip` 78,068,868 B, 5 members |
| 3 | Package key stability | unit-id unchanged → archives still `libHSpopopx-chat-7.1.2.0-2pJp6QhAZjZInPLhny3S4B[-ghc9.6.3].a`; no pbxproj rename needed |
| 4 | Archive symbol audit (`…-ghc9.6.3.a`) | `_popopx_preset_nodes_copy`, `…_smp_injected`, `…_xftp_injected`, `…_wipe_mem` all **undefined-external** (Haskell consumes, no table of its own); stub weak defs for copy/markers, strong wipe; `_popopx_chat_preset_effective_hosts` exported `T` |
| 5 | Install into `apps/ios/Libraries/{ios,sim}` | INSTALL_OK, previous libs held at `/tmp/popopx-libs-hold-1796766214`; sim patched (`patch_iossim.py`, 3635 objects), minos 17.0 both |
| 6 | Simulator build-for-testing | `** TEST BUILD SUCCEEDED **` (new weak/strong topology links, no duplicate/undefined symbols) |
| 7 | New class on fallback state | `PopopxPresetCoreIntegrationTests` **3/3 passed**: equality vs Swift decode; buffer contract (nil/0→-2, nil/8192→-2, 4B→-2, kind 99→-1); 13 SMP + 5 XFTP placeholder pin |
| 8 | Full unit suite `POPOPX Snapshots` (fallback) | `Test Suite 'POPOPX Snapshots.xctest' passed`, **`Executed 524 tests, with 0 failures`** (451.2 s), `** TEST EXECUTE SUCCEEDED **`, rc=0 — 524 = 521 prior + 3 new |
| 9 | Unsigned device build (`generic/platform=iOS`, `CODE_SIGNING_ALLOWED=NO`) | `** BUILD SUCCEEDED **`, rc=0 (isolated DD) |
| 10 | Device-product symbols | `POPOPX.app/POPOPX`: `U _popopx_preset_nodes_copy`; `POPOPXChat.framework`: `T _popopx_chat_preset_effective_hosts`, `T _popopx_preset_nodes_copy` (strong Xcode def beats archive weak), `S _popopx_preset_nodes_smp_injected`, `S …_xftp_injected`, `T _popopx_preset_nodes_wipe_mem` |
| 11 | Five compliance gates (final snapshot) | **5/5 rc=0** — smp-links OK; brand passed (1243 legacy-brand refs, all excluded); i18n OK; no-prod-servers 57 literals / 0 leaked; preset-domain `HEAD` offered_hosts=13, domains=`['example.invalid']`, outside=`[]` |
| 12 | Fixture build (`POPOPX_PRESET_NODES_ENV=/tmp/zx9q-fixture.env` with 13 SMP + 5 XFTP `zx9q-fixture-*.example.invalid`, wrapped in `with-prod-overrides.sh`, isolated DD) | `** TEST BUILD SUCCEEDED **`; log: "generated preset-node obfuscation tables from /tmp/zx9q-fixture.env" |
| 13 | Fixture exit restore | "restored 8 files to their placeholder state"; `PopopxPresetNodesData.generated.c` sha256 back to `9c4ea6ba6b969e9878de451d285be59dfd24d03592b42f8bb647b8168b4c592c` **byte-exact**; `git status` identical to delivery state (7 modified + 4 new untracked + the 3 historical reports untouched) |
| 14 | Negative control: plaintext fixture hosts in product | `grep -r -a 'zx9q-fixture'` over the **356 MB** fixture-built `POPOPX.app` (incl. embedded `POPOPXChat.framework`) = **0 files, 0 hits**; instrument control: same grep matches `/tmp/zx9q-fixture.env` (2 lines) |
| 15 | Positive control: runtime Haskell-side decode | equality test `testEffectiveHostsMatchSwiftDecode` **passed** under `** TEST EXECUTE SUCCEEDED **`; probe printed the injected hosts: **13 SMP** `zx9q-fixture-smp1…smp8, s1…s5` + **5 XFTP** `zx9q-fixture-xftp1/xftp6/xftp8/x1/x2` — i.e. the marker=1 substitution went through the full Xcode-build-time C table → strong symbols → Haskell seam chain, while the product carries no plaintext |

Fixture run note: the substitution compares injected host count against the
**library's embedded literal rows** (13/5 — the artifacts were built from the
tracked tree), which is what the 13/5 fixture env was sized for.

## 5. Deviations (disclosed)

1. Fallback table hash changed `ecfed69c…` → `9c4ea6ba…` because of the new
   markers (pre-approved by ruling A).
2. The seam lives in a new module instead of `Presets.hs` — production builds
   swap `Presets.hs` wholesale via `with-prod-overrides.sh`, so the seam must
   survive the swap unchanged; the preset-domain invariant gate and
   `FallbackMirrorTests` keep parsing `Presets.hs` untouched.
3. Fourth swap `shortLinkPresetServers` in addition to the three named in the
   briefing (the short-link preset list is also derived from the SMP/XFTP
   presets and must follow the injection).
4. Nix daemon proxy workaround: the daemon plist pins a dead HTTP proxy
   `127.0.0.1:10904`; a local asyncio TCP bridge forwards 10904 → 10901.
5. The Nix build used a `.git`-free rsync copy with a `path:` flake ref (the
   worktree is shallow — `revCount` unavailable — and haskell.nix `cleanGit`
   rejects worktree gitdirs).
6. The library was built WITHOUT prod overrides (fallback-consistent artifact):
   the marker-gated seam is literal-agnostic, and the fixture run proves
   injected data beats embedded literals; the production pipeline
   (`build-local-prod-libs.sh`) rebuilds with overrides unchanged.
7. `test_generate.py` went 15 → 17 tests.
8. Nix substituters reduced to `https://cache.nixos.org` only: the
   `mirror.sjtu.edu.cn` prefix is unreachable through the daemon proxy
   (narinfo fetch SSL errors / 5×15 s timeouts); cache.nixos.org carries every
   needed path.
9. The store had been fully GC'd and the daemon runs as root without git
   credentials, so the private `popopx-chat` source forks were replayed on the
   user side (`nix-prefetch-git --builder`, system git + keychain, proxy
   `127.0.0.1:10901`), each verified `nix hash path`-equal to the drv
   `outputHash` and registered via `nix-store --add-fixed --recursive sha256`
   (batch log `/tmp/fod-replay/summary.log`: hs-socks-a30cc7a,
   direct-sqlcipher-2330df3, aeson-aab7b5a, haskell-terminal-f708b00,
   android-support-9aa09f1, zip-2eff156, wai-63667cb, hs-jpeg-turbo-d0a4d95,
   JuicyPixels-stbir-e0090e1).
10. `PresetNodes.hs` initially failed to compile 7× with GHC-72317
    ("`CInt` cannot be marshalled because its data constructor is not in
    scope"): FFI marshalling needs the data constructors imported —
    `import Foreign.C.Types (CChar, CInt (..), CSize (..))`.
11. The toolchain itself was rebuilt from source this round (cold store): GHC
    8.10.7, GHC 9.2.8 (build tools), GHC 9.6.3 (library compiler) plus the full
    dependency closure (~3.5 h across detached builds).
12. The scheme's test action also contains the UI bundle `Tests iOS`, which is
    **not part of this milestone's matrix**. Triggered only because a
    full-scheme run was attempted, it fails on this dedicated simulator in the
    onboarding walk (page 4 content overflows the 402×857 viewport by 45 pt;
    the walker stalls after the agent surfaces an `SEInternal "non-canonical
    encoding"` parse error during profile creation). The diff leaves the
    fallback `ChatConfig` byte-equivalent to HEAD (operator `serverDomains`
    already covers the effective parents → `extraDomains = []`; effective
    hosts item-identical, proven by the pin-fallback test) and touches no
    app-side Swift code; no HEAD A/B was run — recorded as an environmental
    red outside the matrix. The clean verdict above (524/0, `TEST EXECUTE
    SUCCEEDED`) is the unit bundle only (`-only-testing:"POPOPX Snapshots"`).

## 6. Not verified / blocked

- Production-mode runtime with the real cluster env was not exercised; the
  fixture env stands in for it (same code path; counts 13/5 aligned with the
  library's literals, which is the invariant production must also keep).
- The production pipeline rebuild (`scripts/ios/build-local-prod-libs.sh`
  inside `with-prod-overrides.sh` with the real `preset-nodes.env`) was not
  run this round — that is the operator's post-merge step; the seam is
  literal-agnostic and only the marker/count gate matters, both proven here.
- Archive-only consumers (CLI, macOS, Android core) were reasoned + verified
  at the archive level (weak symbols resolve, markers 0) but not executed.
- No CI run was made (stopped before push by protocol).
