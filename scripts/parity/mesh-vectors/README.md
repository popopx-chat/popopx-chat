# Cross-platform mesh vectors — ground truth and freeze

`PopopxMeshSwiftVectors.kt`
(`apps/multiplatform/common/src/desktopTest/kotlin/chat/popopx/app/mesh/`) is the Kotlin mirror of
values produced by the **iOS MeshKit sources themselves**, compiled for macOS with Apple Swift 6.4.2
and run. It is the baseline the Android port's mesh tests compare against.

## Provenance (minted 2026-11-26)

The original minting pipeline lived under `/tmp/meshvec/` and was deleted with `/tmp` cleanup; it is
**not** in the repository (verified absent on 2026-12-04). What the generating header records and
what we could still reconstruct:

- **sources** — `apps/ios/PopopxMeshKit/Sources/PopopxMeshKit`, verbatim, plus one added probe file
  `_VecBridge.swift` (`diff -r` reported exactly that one file as the difference; the iOS tree
  itself stayed clean).
- **mint** — a SwiftPM executable product `MeshVec` wrapping the sources:
  `swift build --product MeshVec && .build/debug/MeshVec > vectors.txt`.
- **format** — `/tmp/meshvec/gen_kotlin_vectors.py` turned `vectors.txt` into Kotlin
  `"key" to "value"` rows grouped into 19 sections (noise, identity, xxEmpty, xxPayload, xxFail,
  session, window, packet, packetBad, decode, pad, envelope, announceOrder, announceShape,
  envelopeDecode, control, fragment, gcs, config) plus the flattened `ALL` map and
  `SECTION_NAMES`. A value is written **verbatim** when it is printable ASCII without quote,
  backslash or `$`; anything else is prefixed `%` and holds **UTF-8 hex** (CJK, emoji, JSON).
- **evidence level** — this is iOS protocol/crypto code running on macOS, not on a device. It
  proves the Kotlin port agrees with the Swift source and with CryptoKit as compiled there; it
  proves nothing about BLE hardware behaviour.

## Freeze gate

Because regeneration is not reproducible from the repo alone, `freeze.py` pins the pair:

- sha256 of the Kotlin vectors file (an unaccompanied hand edit fails), and
- sha256 of **every** `*.swift` under `apps/ios/PopopxMeshKit/Sources/PopopxMeshKit` (a protocol
  edit without a re-mint fails instead of drifting silently).

```
python3 scripts/parity/mesh-vectors/freeze.py            # check — run by .github/workflows/parity-checks.yml
python3 scripts/parity/mesh-vectors/freeze.py --update   # rewrite manifest.json after a re-mint
```

`manifest.json` is the frozen state; it is rewritten only by `--update`.

## Re-minting (when a protocol change is intentional)

1. Rebuild the probe: create a temporary SwiftPM executable that depends on `PopopxMeshKit`,
   re-create the `_VecBridge.swift` scenarios section by section against the current
   `PopopxMeshSwiftVectors.kt` keys, and run it to produce `vectors.txt`.
2. Apply the format rule above and regenerate the Kotlin file (19 sections + `ALL` +
   `SECTION_NAMES`, values in the recorded order).
3. Run the mesh unit tests on both platforms (`swift test` in `apps/ios/PopopxMeshKit`,
   `:common:desktopTest` for the Kotlin side).
4. Run `python3 scripts/parity/mesh-vectors/freeze.py --update` and commit the vectors file, the
   manifest, and the protocol change together.

The companion invite-link vectors (`apps/ios/PopopxMeshKit/Tests/.../PopopxOpaqueInviteVectors.swift`
↔ `apps/multiplatform/common/src/desktopTest/kotlin/chat/popopx/app/invite/PopopxOpaqueInviteVectors.kt`)
are checked by `scripts/parity/check-invite-vectors.py`, not by this freeze.
