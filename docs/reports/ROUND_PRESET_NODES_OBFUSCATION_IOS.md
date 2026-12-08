# ROUND PRESET-NODES — cross-platform build-time preset node obfuscation (iOS first implementation)

- Date: 2026-12-08
- Branch: `feat/ios-dev` (worktree `popopx-chat-ios`), base HEAD `804bcb816`
- Status: implementation complete, tests/gates verified; **not committed / not pushed — awaiting explicit release**
- Red lines observed: `master`/`stable` = `7e8ce3726`, tag `v1.2.0` = `36b3a2e` untouched; the three historical untracked reports untouched; `Presets.hs` static placeholders unchanged; no credentials printed.

## 1. What was asked and what this delivers

The round: align iOS with the (to-be-built) macOS / Android mechanism — keep the
`Presets.hs` static `example.invalid` placeholders untouched, read the git-ignored
`local/private-servers/preset-nodes.env` (`NODE_SMP_SERVERS` / `NODE_XFTP_SERVERS`) at
**build time**, and generate a C obfuscation block (deterministic derived key, segmented XOR,
shuffled segment order, zero-after-use) that the runtime unpacks. Without the private file a
deterministic fallback to the placeholders ships, so CI / open-source builds behave exactly as
before.

Delivered pieces (the cross-platform contract lives in the generator, which is the canonical
first implementation — see the deviation note in §5):

1. `scripts/preset-nodes/generate.py` — canonical generator (Python stdlib only).
2. `scripts/preset-nodes/test_generate.py` — 15 tests: random/boundary roundtrips through an
   independent reference decoder, determinism, kind separation, plaintext absence from
   emitted bytes, env-contract parsing/validation, CLI write + on-disk self-check, and a
   mirror test that pins the fallback host lists to `Presets.hs`.
3. `apps/ios/POPOPXChat/PopopxPresetNodesData.generated.c` — committed deterministic
   fallback tables (payload = the 13 SMP + 5 XFTP `example.invalid` hosts, obfuscated
   through the same pipeline; the file contains no plaintext hostnames).
4. `apps/ios/POPOPXChat/PopopxPresetNodes.c` — runtime decoder: reorders segments by the
   embedded permutation and XORs each 16-byte segment with its per-segment keystream slice;
   scratch plaintext is wiped with a volatile-store loop before `free` (no crypto code in C,
   no reliance on `explicit_bzero` being exposed under the target's C dialect).
5. `apps/ios/POPOPXChat/POPOPX.h` — public declaration `popopx_preset_nodes_copy(int kind,
   char *buf, size_t cap)` so every Swift file sees it via `import POPOPXChat` (same pattern
   as the existing `chat_*` C API).
6. `apps/ios/Shared/Model/Coordination/PopopxPresetNodes.swift` — Swift read surface
   (`hosts(.smp)`, `hosts(.xftp)`), decoding into a caller buffer with a grow-on-`-2` loop.
7. `apps/ios/POPOPX Snapshots/PopopxPresetNodesTests.swift` — 9 XCTests pinning the C decoder
   against the committed payload and the contract (see §3).
8. `scripts/ios/with-prod-overrides.sh` — the build wrapper now (`POPOPX_PRESET_NODES_ENV` or
   the default private env file) regenerates the data `.c` before the wrapped command and
   restores it byte-identically (hash-verified) on exit, alongside the 7 file swaps; the
   restore count and trap behavior are unchanged otherwise.
9. `project.pbxproj` — 16-line wiring: two `.c` in the `POPOPXChat` framework Sources, the
   Swift accessor in the app Sources, the test in the test target, group memberships,
   `plutil -lint` OK.

## 2. Wire format (the contract macOS / Android must reproduce)

```
payload   = hosts joined with "\n" (UTF-8, no trailing newline)
key       = SHA-256("popopx-preset-nodes-v1|" + kind + "|" + payload)
segments  = ceil(len(payload)/16), zero-padded, <= 255 (payload <= 4080 B)
stream[i] = SHA-256("stream|" + key + u32le(i))[:16]
order[i]  = slot of logical segment i in a key-derived permutation of 0..n-1
data[order[i]*16 .. +16] = plaintext_segment[i] XOR stream[i]
```

Decoder contract: `kind 0 = SMP`, `kind 1 = XFTP`; success returns 0 and a NUL-terminated
`"\n"`-separated host list; `-1` unknown kind, `-2` buffer < length+1 (or NULL), `-3`
malformed table, `-4` allocation failure. The threat model is strings-extraction resistance,
not secrecy against a reverse engineer — the generator docstring says so.

## 3. Verification

### 3.1 Generator tests (Python)

`python3 scripts/preset-nodes/test_generate.py` → 15/15 OK, including the `Presets.hs`
mirror (13 SMP + 5 XFTP hosts parsed from the Haskell list literals) and the on-disk
self-check in `main()` (render → write → re-read → parse → reference-decode).

### 3.2 Build + XCTest

- Build-for-testing on sim `F6B0E8CE-6691-4A83-8D68-5FDA310D3EC9`:
  `** TEST BUILD SUCCEEDED **` (first attempt failed on `explicit_bzero` not declared under
  the target's C dialect — fixed by the portable volatile wipe; the wipe semantics are
  unchanged).
- `POPOPX Snapshots` suite: **Executed 521 tests, with 0 failures (0 unexpected) in
  1205.344 s** — count identity = previous baseline 512 + `PopopxPresetNodesTests` (+9).
  (The wall-clock is inflated by the fixture scan build that ran concurrently on the same
  machine; the suite itself is unchanged.)
- Isolated new-class run first: `PopopxPresetNodesTests` **9/9 passed** in 0.005 s.
- New-test coverage: fallback SMP/XFTP host lists, joined-payload roundtrip, hostname shape,
  determinism, buffer-too-small (buffer untouched), NULL buffer, unknown kind, ASCII-only.

### 3.3 Strings negative control (product binary)

Fixture env (`/tmp/preset-fixture.env`, tokens `zx9q-fixture-smp1.presetfixture.test` etc.)
fed to the same generator; the token-bearing tables compiled into a simulator build
(`-derivedDataPath /tmp/dd-fixture-scan`, `** BUILD SUCCEEDED **`, build log shows the data
`.c` compiled), then the committed fallback was restored (hash `ecfed69c…` again). Scan:

- `grep -r -a -c 'zx9q-fixture' POPOPX.app` (all nested binaries) → **0** hits.
- Positive control 1, same grep on the fixture env file → **2** line hits (instrument
  detects the token shape).
- Positive control 2, `grep -a -c 'popopx_preset_nodes_copy'` on
  `POPOPX.app/Frameworks/POPOPXChat.framework/POPOPXChat` → **1**; `nm -gU` on the same
  binary lists the function plus all 8 table symbols → the scan really covers the binary
  that carries the tables. Fixture token in that same binary → **0**.
- (`strings -a` proved the weaker instrument here — it reported 0 for symbol names that
  `nm` and raw `grep -a` both find; the ledger uses the raw-grep/`nm` pair instead.)
- Wrapper E2E: inside `with-prod-overrides.sh` the generated file reads
  `source: preset-nodes.env` and contains 0 fixture hits; after exit the file hash equals the
  committed fallback (`ecfed69c…`), and `restored 8 files to their placeholder state`.

### 3.4 Compliance gates

`smp-links` 0 · `brand-clean` 0 (pinned word count unchanged, 1243) · `i18n-complete` 0 ·
`no-prod-servers` 0 (`57 literals, 0 leaked`) · `preset-domain-invariant HEAD` 0
(`offered_hosts=13 domains=['example.invalid'] outside=[]`) → **5/5 rc=0**.

## 4. Files

- new: `scripts/preset-nodes/generate.py`, `scripts/preset-nodes/test_generate.py`,
  `apps/ios/POPOPXChat/PopopxPresetNodes.c`,
  `apps/ios/POPOPXChat/PopopxPresetNodesData.generated.c`,
  `apps/ios/Shared/Model/Coordination/PopopxPresetNodes.swift`,
  `apps/ios/POPOPX Snapshots/PopopxPresetNodesTests.swift`
- modified: `apps/ios/POPOPXChat/POPOPX.h`, `scripts/ios/with-prod-overrides.sh`,
  `apps/ios/POPOPX.xcodeproj/project.pbxproj` (16 insertions)

## 5. Deviations / not verified

- **No macOS / Android precedent exists on this machine.** `git grep NODE_SMP_SERVERS` on
  `feat/macos-client` and `feat/android-parity`, and the `local/private-servers/` trees of the
  sibling worktrees, show no `preset-nodes.env` and no implementation. "与 macOS / Android
  保持完全同构" therefore ships as: **this generator is the canonical contract**; the sibling
  lanes must reproduce the byte format in §2 (the Python tests are the oracle).
- **No real `preset-nodes.env` exists yet** (only the fixture written for verification), so the
  prod-payload path is proven with a fixture, not the operator's real cluster. The format is
  documented in the generator docstring.
- **Core-preset consumption seam is not wired.** On iOS the actual preset *addresses* live in
  the Nix-built Haskell core (`Libraries/{ios,sim}/libpopopx*.a`, from `Presets.hs`); the app
  layer has no runtime consumer of bare node addresses (the `smp://` literals in
  `AppAPITypes.swift` are sample data; `SettingsView` and the official-config links are full
  URIs assembled around placeholder keys, whose keys would not match injected hosts). Wiring
  the decoded list into `Presets.hs`/the core requires rebuilding the 398 MB Nix static libs
  through the override flow — a separate, operator-owned round. The accessor is compiled into
  the product and fully tested; the seam decision for the core is named here, not hidden.
- The fixture scan build is a simulator Debug build; the same scan on a device/Release build
  was not run this round (the tables are the same `.c`; the Debug binary additionally keeps
  symbol names, which is why the symbol control works there).
- Physical-device run was not repeated this round: the change adds a new C file and accessor
  but does not alter any existing runtime path, and the previous C4 build is the last
  device-verified artifact.
- No commit, no push: awaiting explicit release. When released: push only `feat/ios-dev`,
  never `--tags`, never force; re-verify frozen refs first.
